package com.example.core.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure Kotlin wire codec matching the verified Go reference (`cs2/conn.go` and `bridge/session.go`) byte-for-byte.
 *
 * - CS2 frame header: `[0xF1][msgType][BE16 payloadLen][payload]`
 * - CS2 TCP wrapper: `[BE16 frameLen][0x68][00 00 00 00 00][frame]` (RX reads 8-byte header, uses BE16 len)
 * - CS2 `marshalCmd`: `[0xF1][0xD0][BE16 (12+size)][0xD1][ch][BE16 seq][BE32 (4+size)][BE32 cmd][payload]`
 * - CS2 `WritePacket` (ch=3): `[0xF1][0xD0][BE16 (n+8)][0xD1][0x03][BE16 seq][BE32 n][hdr(32B)][payload]`
 * - CS2 `WriteRDT` (ch=1): `[0xF1][0xD0][BE16 (8+len)][0xD1][0x01][BE16 seq][BE32 len][data]`
 * - Channels: 0=cmd, 1=RDT, 2=media RX, 3=audio TX
 * - MISS auth (`0x100`): `{"public_key":"<hex>","sign":"<hex>","uuid":"","support_encrypt":0}`
 * - Encrypted MISS commands: outer opcode `0x1001`, body = `seal([BE32 op][jsonBody], sessionKey)`
 */
object MissWireCodec {

    const val MAGIC_F1: Byte = 0xF1.toByte()
    const val MAGIC_DRW: Byte = 0xD1.toByte()
    const val MAGIC_TCP: Byte = 0x68.toByte()

    const val MSG_LAN_SEARCH: Byte = 0x30
    const val MSG_PUNCH_PKT: Byte = 0x41
    const val MSG_P2P_RDY_UDP: Byte = 0x42
    const val MSG_P2P_RDY_TCP: Byte = 0x43
    const val MSG_DRW: Byte = 0xD0.toByte()
    const val MSG_DRW_ACK: Byte = 0xD1.toByte()
    const val MSG_PING: Byte = 0xE0.toByte()
    const val MSG_PONG: Byte = 0xE1.toByte()
    const val MSG_CLOSE_F0: Byte = 0xF0.toByte()
    const val MSG_CLOSE: Byte = 0xF1.toByte()

    const val CH_CMD = 0
    const val CH_RDT = 1
    const val CH_MEDIA_RX = 2
    const val CH_AUDIO_TX = 3

    const val MEDIA_HDR_SIZE = 32
    const val CMD_ENCRYPTED_WRAPPER = 0x1001

    data class HevcNalSummary(
        val vpsCount: Int,
        val spsCount: Int,
        val ppsCount: Int,
        val idrCount: Int,
        val nonIdrCount: Int,
        val isKeyframe: Boolean
    )

    fun readBe16(b: ByteArray, offset: Int): Int =
        ((b[offset].toInt() and 0xFF) shl 8) or (b[offset + 1].toInt() and 0xFF)

    fun putBe16(b: ByteArray, offset: Int, value: Int) {
        b[offset] = ((value ushr 8) and 0xFF).toByte()
        b[offset + 1] = (value and 0xFF).toByte()
    }

    fun readBe32(b: ByteArray, offset: Int): Int =
        ((b[offset].toInt() and 0xFF) shl 24) or
            ((b[offset + 1].toInt() and 0xFF) shl 16) or
            ((b[offset + 2].toInt() and 0xFF) shl 8) or
            (b[offset + 3].toInt() and 0xFF)

    fun readLe32(b: ByteArray, offset: Int): Int =
        (b[offset].toInt() and 0xFF) or
            ((b[offset + 1].toInt() and 0xFF) shl 8) or
            ((b[offset + 2].toInt() and 0xFF) shl 16) or
            ((b[offset + 3].toInt() and 0xFF) shl 24)

    fun putBe32(b: ByteArray, offset: Int, value: Int) {
        b[offset] = ((value ushr 24) and 0xFF).toByte()
        b[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        b[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        b[offset + 3] = (value and 0xFF).toByte()
    }

    fun putLe32(b: ByteArray, offset: Int, value: Int) {
        b[offset] = (value and 0xFF).toByte()
        b[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        b[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        b[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    fun putLe64(b: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            b[offset + i] = ((value ushr (i * 8)) and 0xFFL).toByte()
        }
    }

    /**
     * Exact port of `cs2.marshalCmd(channel, seq, cmd, payload)`.
     */
    fun marshalCmd(channel: Int, seq: Int, cmd: Int, payload: ByteArray): ByteArray {
        val size = payload.size
        val req = ByteArray(16 + size)
        // 1. message header (4 bytes)
        req[0] = MAGIC_F1
        req[1] = MSG_DRW
        putBe16(req, 2, 12 + size)
        // 2. drw header (4 bytes)
        req[4] = MAGIC_DRW
        req[5] = (channel and 0xFF).toByte()
        putBe16(req, 6, seq and 0xFFFF)
        // 3. stream payload size (4 bytes BE)
        putBe32(req, 8, 4 + size)
        // 4. command opcode (4 bytes BE)
        putBe32(req, 12, cmd)
        // 5. payload
        if (size > 0) System.arraycopy(payload, 0, req, 16, size)
        return req
    }

    /**
     * Exact port of `cs2.Conn.WriteRDT(data)` (ch=1, BE32 length prefix = data.size, raw data copied at offset 12).
     */
    fun marshalRdt(seq: Int, data: ByteArray): ByteArray {
        require(data.size in 4..1032) { "RDT request length out of range: ${data.size}" }
        val req = ByteArray(12 + data.size)
        req[0] = MAGIC_F1
        req[1] = MSG_DRW
        putBe16(req, 2, 8 + data.size)
        req[4] = MAGIC_DRW
        req[5] = CH_RDT.toByte()
        putBe16(req, 6, seq and 0xFFFF)
        putBe32(req, 8, data.size)
        System.arraycopy(data, 0, req, 12, data.size)
        return req
    }

    /**
     * Exact port of `cs2.Conn.WritePacket(hdr, payload)` (ch=3, copies payload at offset+hdrSize — #2679 fix).
     */
    fun marshalMediaPacket(seq: Int, hdr: ByteArray, payload: ByteArray): ByteArray {
        require(hdr.size == MEDIA_HDR_SIZE) { "Media header must be $MEDIA_HDR_SIZE bytes" }
        val offset = 12
        val n = MEDIA_HDR_SIZE + payload.size
        val req = ByteArray(offset + n)
        req[0] = MAGIC_F1
        req[1] = MSG_DRW
        putBe16(req, 2, n + 8)
        req[4] = MAGIC_DRW
        req[5] = CH_AUDIO_TX.toByte()
        putBe16(req, 6, seq and 0xFFFF)
        putBe32(req, 8, n)
        System.arraycopy(hdr, 0, req, offset, MEDIA_HDR_SIZE)
        if (payload.isNotEmpty()) System.arraycopy(payload, 0, req, offset + MEDIA_HDR_SIZE, payload.size)
        return req
    }

    /**
     * Exact CS2 DRW_ACK: `F1 D1 00 06 D1 <ch> 00 01 <seqHI> <seqLO>`.
     */
    fun buildCs2DrwAck(channel: Int, seq: Int): ByteArray {
        val ack = ByteArray(10)
        ack[0] = MAGIC_F1
        ack[1] = MSG_DRW_ACK
        putBe16(ack, 2, 6)
        ack[4] = MAGIC_DRW
        ack[5] = (channel and 0xFF).toByte()
        ack[6] = 0x00
        ack[7] = 0x01
        putBe16(ack, 8, seq and 0xFFFF)
        return ack
    }

    /**
     * Exact port of `tcpConn.Write`: 8-byte wrapper `[BE16 len][0x68][00 00 00 00 00][req]`.
     */
    fun wrapTcpFrame(req: ByteArray): ByteArray {
        val buf = ByteArray(8 + req.size)
        putBe16(buf, 0, req.size)
        buf[2] = MAGIC_TCP
        System.arraycopy(req, 0, buf, 8, req.size)
        return buf
    }

    /**
     * Builds the exact MISS 0x100 auth JSON payload matching `bridge/session.go`:
     * `{"public_key":"<hex>","sign":"<hex>","uuid":"","support_encrypt":0}`
     */
    fun buildAuthRequestJson(clientPublicHex: String, signHex: String): ByteArray =
        """{"public_key":"$clientPublicHex","sign":"$signHex","uuid":"","support_encrypt":0}"""
            .toByteArray(Charsets.UTF_8)

    /**
     * Builds the exact encrypted inner command payload matching `bridge/session.go`:
     * `seal([BE32 op][jsonBody], sessionKey)`
     */
    fun sealCommandBody(op: Int, jsonBody: ByteArray, sessionKey: ByteArray): ByteArray {
        val plain = ByteArray(4 + jsonBody.size)
        putBe32(plain, 0, op)
        if (jsonBody.isNotEmpty()) System.arraycopy(jsonBody, 0, plain, 4, jsonBody.size)
        return MissCrypto.seal(plain, sessionKey)
    }

    /**
     * Exact port of `bridge/session.go` `commands()` opcode decoding inside `0x1001`.
     * Returns `(op, bodyBytes)`.
     */
    fun unsealCommandBody(sealed: ByteArray, sessionKey: ByteArray): Pair<Int, ByteArray> {
        val plain = MissCrypto.unseal(sealed, sessionKey)
        require(plain.size >= 4) { "decrypted command too short (${plain.size}B)" }
        var op = readBe32(plain, 0)
        if (op.toLong() and 0xFFFFFFFFL > 65535L) {
            op = readLe32(plain, 0)
        }
        return op to plain.copyOfRange(4, plain.size)
    }

    /**
     * Exact port of `cs2.Conn.ReadCommand()` opcode decoding on channel 0 frame.
     */
    fun decodeCommandFrame(frame: ByteArray): Pair<Int, ByteArray> {
        require(frame.size >= 4) { "command frame too short (${frame.size}B)" }
        var cmd = readLe32(frame, 0)
        if (cmd.toLong() and 0xFFFFFFFFL > 0xFFFFL) {
            cmd = readBe32(frame, 0)
        }
        return cmd to frame.copyOfRange(4, frame.size)
    }

    /**
     * Exact port of `bridge/session.go` `Start()` video-start JSON payload (`0x102`).
     */
    fun buildVideoStartJson(quality: Int): ByteArray =
        """{"videoquality":$quality,"subtype":$quality,"enableaudio":1}"""
            .toByteArray(Charsets.UTF_8)

    /**
     * Builds the 32-byte media header for outgoing speaker audio (`bridge/session.go` `SendAudio`).
     * Uses monotonic relative timestamp (LE32 @ 8 & LE64 @ 16) plus packet sequence (LE32 @ 12)
     * so camera firmware never drops/stalls frames due to wall-clock vs stream-time mismatch.
     */
    fun buildAudioTxHeader(
        sealedPayloadLen: Int,
        codec: Int,
        timestampMs: Long = 0L,
        seq: Int = 0
    ): ByteArray {
        val hdr = ByteArray(MEDIA_HDR_SIZE)
        putLe32(hdr, 0, sealedPayloadLen)
        putLe32(hdr, 4, codec)
        putLe32(hdr, 8, (timestampMs and 0xFFFFFFFFL).toInt())
        putLe32(hdr, 12, seq)
        putLe64(hdr, 16, timestampMs)
        return hdr
    }

    /**
     * Decodes a 20-byte CS2 PPPP binary UID ([8B prefix][4B BE serial][8B check])
     * into canonical "PREFIX-SERIAL-CHECK" form (e.g. `<CAMERA_A_UID>`).
     */
    fun decodeCs2Uid20(uidBytes: ByteArray): String {
        if (uidBytes.size < 20) return ""
        val prefix = String(uidBytes, 0, 8, Charsets.US_ASCII).trimEnd('\u0000')
        val serial = ByteBuffer.wrap(uidBytes, 8, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
        val check = String(uidBytes, 12, 8, Charsets.US_ASCII).trimEnd('\u0000')
        if (prefix.isBlank() || check.isBlank()) return ""
        return "$prefix-$serial-$check"
    }

    fun punchIdFromFrame(frame: ByteArray): String {
        if (frame.size < 24) return ""
        return decodeCs2Uid20(frame.copyOfRange(4, 24))
    }

    fun sameP2pId(a: String, b: String): Boolean {
        val na = a.replace("-", "").trim().uppercase()
        val nb = b.replace("-", "").trim().uppercase()
        return na.isNotEmpty() && na == nb
    }

    fun inspectHevcNals(frame: ByteArray): HevcNalSummary {
        var vps = 0; var sps = 0; var pps = 0; var idr = 0; var nonIdr = 0
        var i = 0
        while (i + 4 < frame.size) {
            val is4 = frame[i] == 0.toByte() && frame[i + 1] == 0.toByte() && frame[i + 2] == 0.toByte() && frame[i + 3] == 1.toByte()
            val is3 = !is4 && frame[i] == 0.toByte() && frame[i + 1] == 0.toByte() && frame[i + 2] == 1.toByte()
            if (is4 || is3) {
                val idx = if (is4) i + 4 else i + 3
                if (idx < frame.size) {
                    when ((frame[idx].toInt() shr 1) and 0x3F) {
                        32 -> vps++
                        33 -> sps++
                        34 -> pps++
                        19, 20, 21 -> idr++
                        in 0..9 -> nonIdr++
                    }
                }
                i = idx
            } else {
                i++
            }
        }
        return HevcNalSummary(vps, sps, pps, idr, nonIdr, isKeyframe = idr > 0)
    }
}
