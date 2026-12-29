package com.example.core.protocol

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Pure Kotlin port of `cs2/conn.go` (adapted from go2rtc v1.9.14 pkg/xiaomi/miss/cs2).
 *
 * - Exact `F1 30` -> `F1 41` (24B punch) -> `F1 43` (TCP) / `F1 42` (UDP) handshake
 * - Unconnected UDP socket bound strictly to SoftAP IPv4 (2 MiB RX buffer, IP+port match)
 * - TCP 8-byte wrapper (`[BE16 len][0x68][00 00 00 00 00]`) bound strictly to SoftAP IPv4
 * - Continuous worker thread feeding length-prefixed `dataChannel` queues (0=cmd, 1=RDT, 2=media RX)
 * - Exact `WriteCommand` / `ReadCommand`, `WriteRDT` / `ReadRDT`, `ReadPacket` / `WritePacket` (#2679 fix)
 */
class Cs2Connection private constructor(
    private val transport: Transport,
    val isTcp: Boolean,
    val localAddressText: String,
    val remoteAddressText: String,
    val cameraIp: String
) : Closeable {

    private val closed = AtomicBoolean(false)
    private val cmdLock = ReentrantLock()
    private val writeLock = ReentrantLock()

    private val seqCh0 = AtomicInteger(0)
    private val rdtSeq = AtomicInteger(0)
    private val seqCh3 = AtomicInteger(0)

    private val ackQueue = ArrayBlockingQueue<Int>(64)
    val highWatermark = AtomicLong(0L)
    val reordered = AtomicLong(0L)
    val dropped = AtomicLong(0L)
    val received = AtomicLong(0L)
    val sent = AtomicLong(0L)
    val liveRttMs = AtomicInteger(0)
    private val maxAudioWriteNs = AtomicLong(0L)
    private val maxAudioLockWaitNs = AtomicLong(0L)
    private val channels = arrayOf(
        Cs2DataChannel(pushSize = 256, popSize = 256), // 0: commands
        Cs2DataChannel(pushSize = 256, popSize = 256), // 1: RDT
        Cs2DataChannel(
            pushSize = 256,
            popSize = 256,
            dropOldestOnFull = true,
            onOverflowDrop = { dropped.incrementAndGet() }
        ) // 2: media RX
    )
    private val lastPingSentNs = AtomicLong(0L)
    val lastRxHeader = AtomicReference("")
    val lastTxHeader = AtomicReference("")
    @Volatile var lastError: Throwable? = null
        private set

    private var workerThread: Thread? = null

    val protocolLabel: String get() = if (isTcp) "CS2+TCP" else "CS2+UDP"

    init {
        workerThread = Thread({ runWorker() }, "cs2-worker-$cameraIp").apply {
            isDaemon = true
            start()
        }
    }

    private fun runWorker() {
        var keepAliveDeadlineMs = 0L
        val buf = ByteArray(65536)
        try {
            while (!closed.get()) {
                val n = transport.readFrame(buf)
                if (n < 0) {
                    lastError = EOFException("CS2 peer closed connection")
                    return
                }
                if (n < 4 || buf[0] != MissWireCodec.MAGIC_F1 || MissWireCodec.readBe16(buf, 2) != n - 4) {
                    continue
                }
                val rxCount = received.incrementAndGet()
                if (rxCount <= 4L || rxCount % 512L == 0L) {
                    lastRxHeader.set(ConnectionTraceLog.hexPrefix(buf, 0, n, 8))
                }

                when (buf[1]) {
                    MissWireCodec.MSG_DRW -> {
                        if (n < 8 || buf[4] != MissWireCodec.MAGIC_DRW) continue
                        val ch = buf[5].toInt() and 0xFF
                        if (ch > 2) continue
                        val channel = channels[ch]
                        val payload = buf.copyOfRange(8, n)

                        val now = System.currentTimeMillis()
                        if (now >= keepAliveDeadlineMs) {
                            sendKeepalivePing()
                            keepAliveDeadlineMs = now + 1000L
                        }
                        if (isTcp) {
                            channel.push(payload)
                        } else {
                            val seq = MissWireCodec.readBe16(buf, 6)
                            val diff = (seq - channel.waitSeq).toShort().toInt()
                            if (diff > 0) reordered.incrementAndGet()
                            val pushed = channel.pushSeq(seq, payload)
                            if (pushed < 0) {
                                dropped.incrementAndGet()
                            } else {
                                val ack = MissWireCodec.buildCs2DrwAck(ch, seq)
                                runCatching { sendRaw(ack) }
                            }
                        }

                        val qSize = channel.queuedCount().toLong()
                        if (qSize > highWatermark.get()) highWatermark.set(qSize)
                    }
                    MissWireCodec.MSG_PING -> {
                        runCatching { sendRaw(byteArrayOf(MissWireCodec.MAGIC_F1, MissWireCodec.MSG_PONG, 0, 0)) }
                    }
                    MissWireCodec.MSG_PONG -> {
                        val sentNs = lastPingSentNs.getAndSet(0L)
                        if (sentNs > 0L) {
                            val rtt = ((System.nanoTime() - sentNs) / 1_000_000L).toInt().coerceIn(1, 30_000)
                            liveRttMs.set(rtt)
                        }
                    }
                    MissWireCodec.MSG_CLOSE, MissWireCodec.MSG_CLOSE_F0 -> {
                        lastError = EOFException("CS2 CLOSE (0x${(buf[1].toInt() and 0xFF).toString(16).uppercase()}) received")
                        return
                    }
                    MissWireCodec.MSG_DRW_ACK -> {
                        if (n >= 10 && (buf[5].toInt() and 0xFF) == MissWireCodec.CH_CMD) {
                            var i = 8
                            while (i + 2 <= n) {
                                val ackSeq = MissWireCodec.readBe16(buf, i)
                                ackQueue.offer(ackSeq)
                                i += 2
                            }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (!closed.get()) {
                lastError = t
            }
        } finally {
            channels.forEach { it.close() }
        }
    }

    private fun sendRaw(bytes: ByteArray, trackAudioTiming: Boolean = false) {
        val lockStartNs = if (trackAudioTiming) System.nanoTime() else 0L
        writeLock.lock()
        try {
            if (trackAudioTiming) {
                val waitNs = (System.nanoTime() - lockStartNs).coerceAtLeast(0L)
                updateMax(maxAudioLockWaitNs, waitNs)
            }
            val writeStartNs = if (trackAudioTiming) System.nanoTime() else 0L
            transport.writeFrame(bytes)
            if (trackAudioTiming) {
                val writeNs = (System.nanoTime() - writeStartNs).coerceAtLeast(0L)
                updateMax(maxAudioWriteNs, writeNs)
            }
        } finally {
            writeLock.unlock()
        }
        val count = sent.incrementAndGet()
        if (count <= 4L || count % 512L == 0L) {
            lastTxHeader.set(ConnectionTraceLog.hexPrefix(bytes, 0, bytes.size, 8))
        }
    }

    private fun updateMax(target: AtomicLong, value: Long) {
        while (true) {
            val cur = target.get()
            if (value <= cur || target.compareAndSet(cur, value)) break
        }
    }

    fun resetAudioWriteStats() {
        maxAudioWriteNs.set(0L)
        maxAudioLockWaitNs.set(0L)
    }

    fun audioWriteStatsMs(): Pair<Double, Double> =
        (maxAudioWriteNs.get() / 1_000_000.0) to (maxAudioLockWaitNs.get() / 1_000_000.0)

    fun sendKeepalivePing() {
        val nowNs = System.nanoTime()
        val prevNs = lastPingSentNs.get()
        if (prevNs == 0L || (nowNs - prevNs) > 5_000_000_000L) {
            lastPingSentNs.set(nowNs)
        }
        runCatching { sendRaw(byteArrayOf(MissWireCodec.MAGIC_F1, MissWireCodec.MSG_PING, 0, 0)) }
    }

    fun setSoTimeout(timeoutMs: Int) {
        transport.setSoTimeout(timeoutMs)
    }

    /**
     * Exact port of `cs2.Conn.ReadCommand()`.
     */
    fun readCommand(timeoutMs: Long = 0L): Pair<Int, ByteArray> {
        val frame = channels[MissWireCodec.CH_CMD].pop(timeoutMs)
            ?: throw (lastError ?: EOFException("CS2 command channel closed"))
        if (frame.size < 4) throw EOFException("Short CS2 command frame (${frame.size}B)")
        return MissWireCodec.decodeCommandFrame(frame)
    }

    /**
     * Exact port of `cs2.Conn.WriteCommand(cmd, data)`.
     * Sends once on TCP; retries up to 4×550ms waiting for matching `DRW_ACK` seq on UDP.
     */
    fun writeCommand(cmd: Int, data: ByteArray) {
        cmdLock.withLock {
            val seq = seqCh0.getAndIncrement() and 0xFFFF
            val req = MissWireCodec.marshalCmd(MissWireCodec.CH_CMD, seq, cmd, data)
            if (isTcp) {
                sendRaw(req)
                return
            }
            repeat(4) {
                val txNs = System.nanoTime()
                sendRaw(req)
                val deadline = System.currentTimeMillis() + 550L
                while (true) {
                    val waitMs = deadline - System.currentTimeMillis()
                    if (waitMs <= 0L) break
                    val ackSeq = ackQueue.poll(waitMs, TimeUnit.MILLISECONDS) ?: break
                    if ((ackSeq and 0xFFFF) == seq) {
                        val rtt = ((System.nanoTime() - txNs) / 1_000_000L).toInt().coerceIn(1, 30_000)
                        liveRttMs.set(rtt)
                        return
                    }
                }
            }
            throw IOException("No CS2 ACK for cmd 0x${cmd.toString(16)} (seq=$seq)")
        }
    }

    /**
     * Exact port of `cs2.Conn.WriteRDT(data)`.
     */
    fun writeRdt(data: ByteArray) {
        val seq = rdtSeq.getAndIncrement() and 0xFFFF
        val req = MissWireCodec.marshalRdt(seq, data)
        sendRaw(req)
    }

    /**
     * Exact port of `cs2.Conn.ReadRDT(deadline)`.
     */
    fun readRdt(timeoutMs: Long = 6000L): ByteArray =
        channels[MissWireCodec.CH_RDT].pop(timeoutMs)
            ?: throw IOException("RDT response timeout")

    /**
     * Exact port of `cs2.Conn.ReadPacket()` returning `(hdr32, payload)`.
     */
    fun readPacket(): Pair<ByteArray, ByteArray> {
        val data = channels[MissWireCodec.CH_MEDIA_RX].pop(0L)
            ?: throw (lastError ?: EOFException("CS2 media channel closed"))
        if (data.size < MissWireCodec.MEDIA_HDR_SIZE) {
            throw EOFException("Short CS2 media packet (${data.size}B)")
        }
        return data.copyOfRange(0, MissWireCodec.MEDIA_HDR_SIZE) to
            data.copyOfRange(MissWireCodec.MEDIA_HDR_SIZE, data.size)
    }

    /**
     * Exact port of `cs2.Conn.WritePacket(hdr, payload)` (ch=3, payload copied at offset+32 — #2679 fix).
     */
    fun writePacket(hdr: ByteArray, payload: ByteArray) {
        val seq = seqCh3.getAndIncrement() and 0xFFFF
        val req = MissWireCodec.marshalMediaPacket(seq, hdr, payload)
        sendRaw(req, trackAudioTiming = true)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { transport.close() }
            channels.forEach { it.close() }
            workerThread?.interrupt()
        }
    }

    companion object {
        const val CS2_DEFAULT_PORT = 32108

        /**
         * Exact port of `cs2.Dial(local, broadcast, host, transport, match)`.
         * Binds strictly to the RFC 1918 SoftAP IPv4 address.
         */
        fun dial(
            localIp: Inet4Address,
            broadcastIp: String,
            hostIp: String,
            useTcp: Boolean,
            expectedP2pId: String,
            cameraName: String,
            matchUid: (ByteArray) -> Boolean = { frame ->
                expectedP2pId.isBlank() || MissWireCodec.sameP2pId(expectedP2pId, MissWireCodec.punchIdFromFrame(frame))
            }
        ): Cs2Connection {
            val peerAddr = InetAddress.getByName(hostIp)
            val bcastAddr = InetAddress.getByName(broadcastIp)
            var peerPort = CS2_DEFAULT_PORT
            val sock = DatagramSocket(InetSocketAddress(localIp, 0))
            sock.receiveBufferSize = 2 * 1024 * 1024
            sock.broadcast = true

            fun exchange(req: ByteArray, stage: Byte, label: String): ByteArray {
                val buf = ByteArray(2048)
                val rxPkt = DatagramPacket(buf, buf.size)
                for (trial in 0 until 4) {
                    val dstAddr = if (stage == MissWireCodec.MSG_PUNCH_PKT && trial % 2 == 1) bcastAddr else peerAddr
                    val dstPort = if (dstAddr == bcastAddr) CS2_DEFAULT_PORT else peerPort
                    sock.send(DatagramPacket(req, req.size, dstAddr, dstPort))
                    val trialDeadlineMs = System.currentTimeMillis() + 750L
                    while (true) {
                        val remainingMs = (trialDeadlineMs - System.currentTimeMillis()).toInt()
                        if (remainingMs <= 0) break
                        sock.soTimeout = remainingMs.coerceAtLeast(1)
                        try {
                            sock.receive(rxPkt)
                        } catch (_: SocketTimeoutException) {
                            break
                        }
                        val n = rxPkt.length
                        val d = rxPkt.data
                        val o = rxPkt.offset
                        if (rxPkt.address != peerAddr) continue
                        if (n < 4 || d[o] != MissWireCodec.MAGIC_F1 || d[o + 1] != stage) continue
                        if (MissWireCodec.readBe16(d, o + 2) != n - 4) continue
                        val frame = d.copyOfRange(o, o + n)
                        if (stage == MissWireCodec.MSG_PUNCH_PKT && (n != 24 || !matchUid(frame))) continue
                        peerPort = rxPkt.port
                        val uidLabel = expectedP2pId.ifBlank { "any" }
                        ConnectionTraceLog.ok(
                            TraceTag.CS2,
                            "$cameraName: RX $label [F1 ${"%02X".format(stage)}] from $hostIp:$peerPort len=${n}B uid=$uidLabel"
                        )
                        return frame
                    }
                }
                throw IOException("No CS2 0x${"%02X".format(stage)} ($label) reply from $hostIp:$peerPort")
            }

            try {
                // Stage 1: LAN_SEARCH [F1 30 00 00] -> PUNCH_PKT [F1 41] (24 bytes)
                val lanSearch = byteArrayOf(MissWireCodec.MAGIC_F1, MissWireCodec.MSG_LAN_SEARCH, 0, 0)
                val punchReply = exchange(lanSearch, MissWireCodec.MSG_PUNCH_PKT, "PUNCH_PKT")
                com.example.core.data.StartupPerfTracker.markCameraPunch41(cameraName)

                // Stage 2: Echo exact 24B punch -> F1 43 (TCP) or F1 42 (UDP)
                val readyStage = if (useTcp) MissWireCodec.MSG_P2P_RDY_TCP else MissWireCodec.MSG_P2P_RDY_UDP
                val readyLabel = if (useTcp) "P2P_RDY_TCP" else "P2P_RDY_UDP"
                exchange(punchReply, readyStage, readyLabel)
                com.example.core.data.StartupPerfTracker.markCameraRdy43(cameraName)

                sock.soTimeout = 0

                if (useTcp) {
                    sock.close()
                    val tcp = Socket()
                    tcp.bind(InetSocketAddress(localIp, 0))
                    tcp.tcpNoDelay = true
                    tcp.receiveBufferSize = 2 * 1024 * 1024
                    tcp.connect(InetSocketAddress(peerAddr, peerPort), 3000)
                    com.example.core.data.StartupPerfTracker.markCameraTcp(cameraName)
                    val localText = "${tcp.localAddress?.hostAddress}:${tcp.localPort}"
                    val remoteText = "$hostIp:$peerPort"
                    ConnectionTraceLog.ok(TraceTag.CS2, "$cameraName: CS2+TCP connected $localText -> $remoteText")
                    return Cs2Connection(TcpTransport(tcp), true, localText, remoteText, hostIp)
                }

                com.example.core.data.StartupPerfTracker.markCameraTcp(cameraName)
                val localText = "${sock.localAddress?.hostAddress}:${sock.localPort}"
                val remoteText = "$hostIp:$peerPort"
                ConnectionTraceLog.ok(TraceTag.CS2, "$cameraName: CS2+UDP bound $localText -> $remoteText")
                return Cs2Connection(UdpTransport(sock, peerAddr, peerPort), false, localText, remoteText, hostIp)
            } catch (t: Throwable) {
                runCatching { sock.close() }
                throw t
            }
        }

        /**
         * Simple SoftAP LAN discovery probe for onboarding / Labs scan.
         */
        fun probeLanDiscovery(
            localIp: Inet4Address?,
            broadcastIp: String,
            knownIp: String
        ): Cs2DiscoveryReply? {
            val lanSearch = byteArrayOf(MissWireCodec.MAGIC_F1, MissWireCodec.MSG_LAN_SEARCH, 0, 0)
            val startNs = System.nanoTime()
            val sock = if (localIp != null) DatagramSocket(InetSocketAddress(localIp, 0)) else DatagramSocket()
            return sock.use { s ->
                runCatching {
                    s.broadcast = true
                    s.soTimeout = 700
                    if (knownIp.isNotBlank() && knownIp != "Pending LAN" && knownIp != "Unavailable") {
                        runCatching {
                            s.send(DatagramPacket(lanSearch, lanSearch.size, InetAddress.getByName(knownIp), CS2_DEFAULT_PORT))
                        }
                    }
                    s.send(DatagramPacket(lanSearch, lanSearch.size, InetAddress.getByName(broadcastIp), CS2_DEFAULT_PORT))
                    val buf = ByteArray(1024)
                    val pkt = DatagramPacket(buf, buf.size)
                    val deadline = System.currentTimeMillis() + 1800L
                    while (System.currentTimeMillis() < deadline) {
                        try {
                            s.receive(pkt)
                            val ip = pkt.address?.hostAddress.orEmpty()
                            if (localIp != null && ip == localIp.hostAddress) continue
                            if (pkt.length >= 24 && pkt.data[pkt.offset] == MissWireCodec.MAGIC_F1 &&
                                pkt.data[pkt.offset + 1] == MissWireCodec.MSG_PUNCH_PKT
                            ) {
                                val frame = pkt.data.copyOfRange(pkt.offset, pkt.offset + pkt.length)
                                val rtt = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
                                return@runCatching Cs2DiscoveryReply(
                                    cameraIp = ip,
                                    replyPort = pkt.port,
                                    rttMs = rtt,
                                    rawHex = ConnectionTraceLog.hexPrefix(frame, 0, frame.size, 24),
                                    p2pIdHint = MissWireCodec.punchIdFromFrame(frame),
                                    uidBytes20 = frame.copyOfRange(4, 24)
                                )
                            }
                        } catch (_: SocketTimeoutException) {
                            // keep waiting until deadline
                        }
                    }
                    null
                }.getOrNull()
            }
        }
    }

    private interface Transport : Closeable {
        fun readFrame(out: ByteArray): Int
        fun writeFrame(frame: ByteArray)
        fun setSoTimeout(timeoutMs: Int)
    }

    private class UdpTransport(
        private val socket: DatagramSocket,
        private val peerAddr: InetAddress,
        private val peerPort: Int
    ) : Transport {
        private val rxPkt = DatagramPacket(ByteArray(1), 1)

        override fun readFrame(out: ByteArray): Int {
            rxPkt.setData(out, 0, out.size)
            while (!socket.isClosed) {
                socket.receive(rxPkt)
                if (rxPkt.address == peerAddr && rxPkt.port == peerPort && rxPkt.length >= 4) {
                    return rxPkt.length
                }
            }
            return -1
        }

        override fun writeFrame(frame: ByteArray) {
            socket.send(DatagramPacket(frame, frame.size, peerAddr, peerPort))
        }

        override fun setSoTimeout(timeoutMs: Int) {
            socket.soTimeout = timeoutMs
        }

        override fun close() {
            socket.close()
        }
    }

    private class TcpTransport(
        private val socket: Socket
    ) : Transport {
        private val input = BufferedInputStream(socket.getInputStream(), 64 * 1024)
        private val output = socket.getOutputStream()
        private val hdr8 = ByteArray(8)

        override fun readFrame(out: ByteArray): Int {
            readFully(hdr8, 0, 8)
            val n = MissWireCodec.readBe16(hdr8, 0)
            if (n > out.size) throw IOException("CS2 TCP frame too large: ${n}B")
            if (n > 0) readFully(out, 0, n)
            return n
        }

        private fun readFully(buf: ByteArray, offset: Int, len: Int) {
            var read = 0
            while (read < len) {
                val got = input.read(buf, offset + read, len - read)
                if (got < 0) throw EOFException("CS2 TCP stream closed")
                read += got
            }
        }

        override fun writeFrame(frame: ByteArray) {
            val wrapped = MissWireCodec.wrapTcpFrame(frame)
            output.write(wrapped)
            output.flush()
        }

        override fun setSoTimeout(timeoutMs: Int) {
            socket.soTimeout = timeoutMs
        }

        override fun close() {
            socket.close()
        }
    }
}

/**
 * Exact port of `cs2.dataChannel`:
 * - Stream reassembly with 4-byte big-endian frame length prefix
 * - Out-of-order UDP reassembly with uint16 wraparound sequence tracking
 */
class Cs2DataChannel(
    private val pushSize: Int,
    popSize: Int,
    private val dropOldestOnFull: Boolean = false,
    private val onOverflowDrop: () -> Unit = {}
) {
    private val queue = ArrayBlockingQueue<ByteArray>(popSize.coerceAtLeast(1))
    private val closed = AtomicBoolean(false)
    private val pushBuf = HashMap<Int, ByteArray>(pushSize.coerceAtLeast(1))

    @Volatile var waitSeq: Int = 0
        private set
    private var waitSize: Int = 0
    private var waitData = ByteArray(0)
    private var waitLen = 0

    fun queuedCount(): Int = queue.size

    fun push(chunk: ByteArray) {
        if (chunk.isEmpty() || closed.get()) return
        ensureCapacity(waitLen + chunk.size)
        System.arraycopy(chunk, 0, waitData, waitLen, chunk.size)
        waitLen += chunk.size

        var cursor = 0
        while (waitLen - cursor >= 4 || (waitSize > 0 && waitLen - cursor >= waitSize)) {
            if (waitSize == 0) {
                waitSize = MissWireCodec.readBe32(waitData, cursor)
                cursor += 4
                if (waitSize <= 0 || waitSize > MAX_FRAME_SIZE) {
                    throw IOException("Invalid CS2 frame size $waitSize")
                }
            }
            if (waitSize > waitLen - cursor) break

            val frame = waitData.copyOfRange(cursor, cursor + waitSize)
            cursor += waitSize
            waitSize = 0
            if (!queue.offer(frame)) {
                if (dropOldestOnFull) {
                    queue.poll()
                    queue.offer(frame)
                    onOverflowDrop()
                } else {
                    throw IOException("CS2 channel pop buffer full")
                }
            }
        }

        if (cursor > 0) {
            val remaining = waitLen - cursor
            if (remaining > 0) {
                System.arraycopy(waitData, cursor, waitData, 0, remaining)
            }
            waitLen = remaining
        }
    }

    /**
     * Exact port of `dataChannel.PushSeq(seq, data)`:
     * - Returns `> 0` count of contiguous frames pushed
     * - Returns `0` if buffered for future or duplicate from past
     * - Returns `-1` if buffer is full/disabled and packet was dropped
     */
    fun pushSeq(seqRaw: Int, data: ByteArray): Int {
        val seq = seqRaw and 0xFFFF
        val diff = (seq - waitSeq).toShort().toInt()
        if (diff > 0) {
            if (pushSize == 0) return -1
            if (!pushBuf.containsKey(seq)) {
                if (pushBuf.size >= pushSize) return -1
                pushBuf[seq] = data.copyOf()
            }
            return 0
        }
        if (diff < 0) return 0

        var cur: ByteArray? = data
        var processed = 0
        while (cur != null) {
            processed++
            push(cur)
            waitSeq = (waitSeq + 1) and 0xFFFF
            cur = pushBuf.remove(waitSeq)
        }
        return processed
    }

    fun pop(timeoutMs: Long): ByteArray? {
        if (closed.get() && queue.isEmpty()) return null
        return try {
            if (timeoutMs > 0L) {
                queue.poll(timeoutMs, TimeUnit.MILLISECONDS)
            } else {
                while (!closed.get() || queue.isNotEmpty()) {
                    queue.poll(250L, TimeUnit.MILLISECONDS)?.let { return it }
                }
                null
            }
        } catch (_: InterruptedException) {
            null
        }
    }

    fun close() {
        closed.set(true)
        pushBuf.clear()
    }

    private fun ensureCapacity(needed: Int) {
        if (waitData.size >= needed) return
        val newCap = maxOf(needed, maxOf(4096, waitData.size * 2))
        waitData = waitData.copyOf(newCap)
    }

    companion object {
        private const val MAX_FRAME_SIZE = 4 shl 20
    }
}
