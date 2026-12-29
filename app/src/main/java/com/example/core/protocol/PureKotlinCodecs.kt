package com.example.core.protocol

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 100% Pure Kotlin protocol codecs and data structures (NO native .so files):
 * 1. ITU-T G.711 PCMA8 (A-law) encoder (0x0000 -> 0xD5, ^ 0x55) for 8 kHz PTT
 * 2. ISO BMFF moov/mdat faststart inspector & relocator (updates stco/co64 offsets)
 * 3. RFC 7748 X25519 ephemeral key generation (pure BigInteger Curve25519)
 * 4. 256-slot drop-oldest ring buffer for CS2 command-drain coroutine
 */
object PureKotlinCodecs {

    private const val ALAW_CLIP = 32635
    private const val ALAW_SEG_END_COUNT = 8
    private val ALAW_SEG_END = intArrayOf(0x1F, 0x3F, 0x7F, 0xFF, 0x1FF, 0x3FF, 0x7FF, 0xFFF)

    /**
     * Encodes a single 16-bit signed linear PCM sample into ITU-T G.711 A-law byte.
     * Silence 0x0000 maps strictly to 0xD5 (after XOR 0x55).
     */
    fun encodePcm16SampleToAlaw(sample: Short): Byte {
        var pcm = sample.toInt()
        val mask: Int
        if (pcm >= 0) {
            mask = 0xD5
        } else {
            mask = 0x55
            pcm = -pcm - 1
            if (pcm < 0) pcm = 0
        }
        // Shift right to 12-bit magnitude domain
        pcm = pcm.coerceAtMost(ALAW_CLIP) shr 3

        var seg = 0
        while (seg < ALAW_SEG_END_COUNT && pcm > ALAW_SEG_END[seg]) {
            seg++
        }
        val alaw = if (seg >= ALAW_SEG_END_COUNT) {
            0x7F xor mask
        } else {
            var aval = seg shl 4
            aval = aval or if (seg < 2) {
                (pcm shr 1) and 0x0F
            } else {
                (pcm shr seg) and 0x0F
            }
            aval xor mask
        }
        return alaw.toByte()
    }

    /**
     * Converts 160 PCM16 samples (20 ms at 8 kHz mono) into 160 A-law bytes.
     */
    fun encodePcm16ToAlaw(pcm: ShortArray, count: Int = pcm.size): ByteArray {
        val out = ByteArray(count)
        for (i in 0 until count) {
            out[i] = encodePcm16SampleToAlaw(pcm[i])
        }
        return out
    }

    data class Mp4Box(
        val type: String,
        val offset: Long,
        val size: Long,
        val headerSize: Int
    )

    data class FaststartReport(
        val isValidMp4: Boolean,
        val isFaststart: Boolean,
        val moovOffset: Long,
        val mdatOffset: Long,
        val moovSize: Long,
        val boxOrder: List<String>
    )

    /**
     * Pure-Kotlin ISO BMFF box scanner inspecting whether moov precedes mdat.
     */
    fun inspectFaststart(mp4Bytes: ByteArray): FaststartReport {
        val boxes = parseTopLevelBoxes(mp4Bytes)
        val moov = boxes.firstOrNull { it.type == "moov" }
        val mdat = boxes.firstOrNull { it.type == "mdat" }
        val valid = boxes.any { it.type == "ftyp" } && moov != null && mdat != null
        val isFaststart = valid && moov!!.offset < mdat!!.offset
        return FaststartReport(
            isValidMp4 = valid,
            isFaststart = isFaststart,
            moovOffset = moov?.offset ?: -1L,
            mdatOffset = mdat?.offset ?: -1L,
            moovSize = moov?.size ?: 0L,
            boxOrder = boxes.map { it.type }
        )
    }

    /**
     * Relocates moov box ahead of mdat and shifts stco/co64 chunk offsets by moov.size.
     */
    fun relocateMoovFaststart(mp4Bytes: ByteArray): ByteArray {
        val boxes = parseTopLevelBoxes(mp4Bytes)
        val ftyp = boxes.firstOrNull { it.type == "ftyp" } ?: return mp4Bytes
        val moov = boxes.firstOrNull { it.type == "moov" } ?: return mp4Bytes
        val mdat = boxes.firstOrNull { it.type == "mdat" } ?: return mp4Bytes
        if (moov.offset < mdat.offset) return mp4Bytes

        val moovBytes = mp4Bytes.copyOfRange(moov.offset.toInt(), (moov.offset + moov.size).toInt())
        shiftChunkOffsetsInMoov(moovBytes, moov.size)

        val out = ByteArray(mp4Bytes.size)
        var cursor = 0
        // Copy ftyp first
        val ftypEnd = (ftyp.offset + ftyp.size).toInt()
        System.arraycopy(mp4Bytes, ftyp.offset.toInt(), out, cursor, ftyp.size.toInt())
        cursor += ftyp.size.toInt()
        // Place relocated moov immediately after ftyp
        System.arraycopy(moovBytes, 0, out, cursor, moovBytes.size)
        cursor += moovBytes.size
        // Copy all remaining boxes preserving order
        for (box in boxes) {
            if (box.offset == ftyp.offset || box.offset == moov.offset) continue
            val len = box.size.toInt()
            if (box.offset >= ftypEnd || box.offset < ftyp.offset) {
                System.arraycopy(mp4Bytes, box.offset.toInt(), out, cursor, len)
                cursor += len
            }
        }
        return out
    }

    private fun parseTopLevelBoxes(data: ByteArray): List<Mp4Box> {
        val list = mutableListOf<Mp4Box>()
        var offset = 0L
        val total = data.size.toLong()
        while (offset + 8L <= total) {
            val bb = ByteBuffer.wrap(data, offset.toInt(), 8).order(ByteOrder.BIG_ENDIAN)
            var size = bb.int.toLong() and 0xFFFFFFFFL
            val typeBytes = ByteArray(4)
            bb.get(typeBytes)
            val type = String(typeBytes, Charsets.US_ASCII)
            var headerSize = 8
            if (size == 1L) {
                if (offset + 16L > total) break
                size = ByteBuffer.wrap(data, (offset + 8L).toInt(), 8).order(ByteOrder.BIG_ENDIAN).long
                headerSize = 16
            } else if (size == 0L) {
                size = total - offset
            }
            if (size < headerSize || offset + size > total) break
            list.add(Mp4Box(type = type, offset = offset, size = size, headerSize = headerSize))
            offset += size
        }
        return list
    }

    private fun shiftChunkOffsetsInMoov(moov: ByteArray, delta: Long) {
        fun walk(start: Int, end: Int) {
            var pos = start
            while (pos + 8 <= end) {
                val bb = ByteBuffer.wrap(moov, pos, 8).order(ByteOrder.BIG_ENDIAN)
                val size = (bb.int.toLong() and 0xFFFFFFFFL).toInt()
                val type = String(moov, pos + 4, 4, Charsets.US_ASCII)
                if (size < 8 || pos + size > end) break
                when (type) {
                    "trak", "mdia", "minf", "stbl", "edts", "udta" -> walk(pos + 8, pos + size)
                    "stco" -> {
                        if (pos + 16 <= end) {
                            val count = ByteBuffer.wrap(moov, pos + 12, 4).order(ByteOrder.BIG_ENDIAN).int
                            var entryPos = pos + 16
                            repeat(count) {
                                if (entryPos + 4 <= pos + size) {
                                    val oldOffset = ByteBuffer.wrap(moov, entryPos, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
                                    ByteBuffer.wrap(moov, entryPos, 4).order(ByteOrder.BIG_ENDIAN).putInt((oldOffset + delta).toInt())
                                    entryPos += 4
                                }
                            }
                        }
                    }
                    "co64" -> {
                        if (pos + 16 <= end) {
                            val count = ByteBuffer.wrap(moov, pos + 12, 4).order(ByteOrder.BIG_ENDIAN).int
                            var entryPos = pos + 16
                            repeat(count) {
                                if (entryPos + 8 <= pos + size) {
                                    val oldOffset = ByteBuffer.wrap(moov, entryPos, 8).order(ByteOrder.BIG_ENDIAN).long
                                    ByteBuffer.wrap(moov, entryPos, 8).order(ByteOrder.BIG_ENDIAN).putLong(oldOffset + delta)
                                    entryPos += 8
                                }
                            }
                        }
                    }
                }
                pos += size
            }
        }
        if (moov.size > 8) walk(8, moov.size)
    }

    /**
     * Generates an ephemeral RFC 7748 X25519 key pair in pure Kotlin (for /v2/device/miss_get_vendor).
     */
    data class X25519KeyPair(val privateKey: ByteArray, val publicKey: ByteArray)

    private val P_25519 = BigInteger.valueOf(2).pow(255).subtract(BigInteger.valueOf(19))
    private val A24 = BigInteger.valueOf(121665)
    private val BASE_U = BigInteger.valueOf(9)

    fun generateEphemeralX25519KeyPair(): X25519KeyPair {
        val priv = ByteArray(32)
        SecureRandom().nextBytes(priv)
        priv[0] = (priv[0].toInt() and 248).toByte()
        priv[31] = ((priv[31].toInt() and 127) or 64).toByte()
        val pub = x25519ScalarMult(priv, BASE_U)
        return X25519KeyPair(privateKey = priv, publicKey = pub)
    }

    /**
     * Computes the 32-byte RFC 7748 X25519 Diffie-Hellman shared secret.
     */
    fun x25519SharedSecret(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray {
        require(privateKey.size == 32) { "X25519 private key must be 32 bytes (got ${privateKey.size})" }
        require(peerPublicKey.size == 32) { "X25519 peer public key must be 32 bytes (got ${peerPublicKey.size})" }
        val clamped = privateKey.copyOf()
        clamped[0] = (clamped[0].toInt() and 248).toByte()
        clamped[31] = ((clamped[31].toInt() and 127) or 64).toByte()

        val peerCopy = peerPublicKey.copyOf()
        peerCopy[31] = (peerCopy[31].toInt() and 127).toByte()
        val peerU = BigInteger(1, peerCopy.reversedArray())
        return x25519ScalarMult(clamped, peerU)
    }

    /**
     * Derives a 32-byte MISS session key from the X25519 shared secret and sign material using SHA-256.
     */
    fun deriveMissSessionKey(
        sharedSecret: ByteArray,
        clientPublicKey: ByteArray,
        devicePublicKey: ByteArray,
        sign: ByteArray = ByteArray(0)
    ): ByteArray {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.update(sharedSecret)
        md.update(clientPublicKey)
        md.update(devicePublicKey)
        if (sign.isNotEmpty()) md.update(sign)
        return md.digest()
    }

    fun sha256(data: ByteArray): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256").digest(data)

    fun bytesToHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            append(HEX[v ushr 4])
            append(HEX[v and 0x0F])
        }
    }

    fun hexToBytesOrNull(hex: String): ByteArray? {
        val clean = hex.trim().removePrefix("0x").removePrefix("0X")
        if (clean.isEmpty() || clean.length % 2 != 0) return null
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = clean[i * 2].digitToIntOrNull(16) ?: return null
            val lo = clean[i * 2 + 1].digitToIntOrNull(16) ?: return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private const val HEX = "0123456789abcdef"

    private fun x25519ScalarMult(scalar: ByteArray, u: BigInteger): ByteArray {
        val k = BigInteger(1, scalar.reversedArray())
        var x1 = u.mod(P_25519)
        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = x1
        var z3 = BigInteger.ONE
        var swap = 0
        for (t in 254 downTo 0) {
            val kt = if (k.testBit(t)) 1 else 0
            swap = swap xor kt
            if (swap != 0) {
                val tx = x2; x2 = x3; x3 = tx
                val tz = z2; z2 = z3; z3 = tz
            }
            swap = kt
            val a = x2.add(z2).mod(P_25519)
            val aa = a.multiply(a).mod(P_25519)
            val b = x2.subtract(z2).mod(P_25519)
            val bb = b.multiply(b).mod(P_25519)
            val e = aa.subtract(bb).mod(P_25519)
            val c = x3.add(z3).mod(P_25519)
            val d = x3.subtract(z3).mod(P_25519)
            val da = d.multiply(a).mod(P_25519)
            val cb = c.multiply(b).mod(P_25519)
            val x3n = da.add(cb).mod(P_25519)
            x3 = x3n.multiply(x3n).mod(P_25519)
            val z3n = da.subtract(cb).mod(P_25519)
            z3 = x1.multiply(z3n.multiply(z3n).mod(P_25519)).mod(P_25519)
            x2 = aa.multiply(bb).mod(P_25519)
            z2 = e.multiply(aa.add(A24.multiply(e)).mod(P_25519)).mod(P_25519)
        }
        if (swap != 0) {
            val tx = x2; x2 = x3; x3 = tx
            val tz = z2; z2 = z3; z3 = tz
        }
        val res = x2.multiply(z2.modPow(P_25519.subtract(BigInteger.valueOf(2)), P_25519)).mod(P_25519)
        val raw = res.toByteArray().reversedArray()
        val out = ByteArray(32)
        val copyLen = minOf(raw.size, 32)
        System.arraycopy(raw, 0, out, 0, copyLen)
        return out
    }
}

/**
 * Thread-safe fixed-capacity drop-oldest ring buffer (256 slots for CS2 command-drain).
 */
class DropOldestRingBuffer<T>(val capacity: Int = 256) {
    private val lock = ReentrantLock()
    private val items = ArrayDeque<T>(capacity)
    var droppedCount: Long = 0L
        private set

    fun push(item: T) {
        lock.withLock {
            if (items.size >= capacity) {
                items.removeFirst()
                droppedCount++
            }
            items.addLast(item)
        }
    }

    fun poll(): T? = lock.withLock {
        if (items.isEmpty()) null else items.removeFirst()
    }

    fun size(): Int = lock.withLock { items.size }

    fun clear() = lock.withLock { items.clear() }
}
