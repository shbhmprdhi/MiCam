package com.example.core.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MissProtocolCryptoTest {

    @Test
    fun x25519_matchesRfc7748Section61TestVectors() {
        val alicePriv = PureKotlinCodecs.hexToBytesOrNull(
            "77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a"
        )!!
        val aliceExpectedPub = PureKotlinCodecs.hexToBytesOrNull(
            "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a"
        )!!
        val bobPriv = PureKotlinCodecs.hexToBytesOrNull(
            "5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb"
        )!!
        val bobExpectedPub = PureKotlinCodecs.hexToBytesOrNull(
            "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f"
        )!!
        val expectedShared = PureKotlinCodecs.hexToBytesOrNull(
            "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"
        )!!

        val basePoint = ByteArray(32).also { it[0] = 9 }
        assertArrayEquals(aliceExpectedPub, PureKotlinCodecs.x25519SharedSecret(alicePriv, basePoint))
        assertArrayEquals(bobExpectedPub, PureKotlinCodecs.x25519SharedSecret(bobPriv, basePoint))
        assertArrayEquals(expectedShared, PureKotlinCodecs.x25519SharedSecret(alicePriv, bobExpectedPub))
        assertArrayEquals(expectedShared, PureKotlinCodecs.x25519SharedSecret(bobPriv, aliceExpectedPub))
    }

    @Test
    fun boxPrecompute_matchesNaClCryptoBoxBeforenmSymmetryAndHsalsa20() {
        val alicePriv = PureKotlinCodecs.hexToBytesOrNull(
            "77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a"
        )!!
        val bobPriv = PureKotlinCodecs.hexToBytesOrNull(
            "5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb"
        )!!
        val base = ByteArray(32).also { it[0] = 9 }
        val alicePub = PureKotlinCodecs.x25519SharedSecret(alicePriv, base)
        val bobPub = PureKotlinCodecs.x25519SharedSecret(bobPriv, base)

        val k1 = MissCrypto.boxPrecompute(bobPub, alicePriv)
        val k2 = MissCrypto.boxPrecompute(alicePub, bobPriv)
        assertArrayEquals(k1, k2)

        // Official NaCl HSalsa20 test vector from spec:
        // key = 0x1b27556473e985d462cd51197a9a46c76009549eac6474f206c4ee0844f68389 (wait: RFC 7748 + HSalsa20)
        // NaCl crypto_box_beforenm official vector (Alice/Bob from TweetNaCl / libsodium):
        val naclAlicePriv = PureKotlinCodecs.hexToBytesOrNull(
            "77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a"
        )!!
        val naclBobPub = PureKotlinCodecs.hexToBytesOrNull(
            "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f"
        )!!
        val expectedBoxKey = PureKotlinCodecs.hexToBytesOrNull(
            "1b27556473e985d462cd51197a9a46c76009549eac6474f206c4ee0844f68389"
        )!!
        assertArrayEquals(expectedBoxKey, MissCrypto.boxPrecompute(naclBobPub, naclAlicePriv))
    }

    @Test
    fun chacha20_matchesRfc8439Section242TestVector() {
        val key = ByteArray(32) { it.toByte() }
        val nonce = PureKotlinCodecs.hexToBytesOrNull("000000000000004a00000000")!!
        val plaintext = (
            "Ladies and Gentlemen of the class of '99: If I could offer you " +
                "only one tip for the future, sunscreen would be it."
            ).toByteArray(Charsets.US_ASCII)

        val expectedCipherHex =
            "6e2e359a2568f98041ba0728dd0d6981" +
                "e97e7aec1d4360c20a27afccfd9fae0b" +
                "f91b65c5524733ab8f593dabcd62b357" +
                "1639d624e65152ab8f530c359f0861d8" +
                "07ca0dbf500d6a6156a38e088a22b65e" +
                "52bc514d16ccf806818ce91ab7793736" +
                "5af90bbf74a35be6b40b8eedf2785e42" +
                "874d"
        val expectedCipher = PureKotlinCodecs.hexToBytesOrNull(expectedCipherHex)!!

        val actualCipher = MissCrypto.chacha20Transform(key, nonce, initialCounter = 1, input = plaintext)
        assertArrayEquals(expectedCipher, actualCipher)
        assertArrayEquals(plaintext, MissCrypto.chacha20Transform(key, nonce, initialCounter = 1, input = actualCipher))
    }

    @Test
    fun sealUnsealAndEncryptedCommand_roundTripMatchesGoSession() {
        val key = ByteArray(32) { (it + 7).toByte() }
        val nonce8 = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val body = """{"videoquality":1,"subtype":1,"enableaudio":1}""".toByteArray(Charsets.UTF_8)

        val sealed = MissWireCodec.sealCommandBody(MissCommands.CMD_VIDEO_START, body, key)
        val (op, unsealedBody) = MissWireCodec.unsealCommandBody(sealed, key)
        assertEquals(MissCommands.CMD_VIDEO_START, op)
        assertArrayEquals(body, unsealedBody)

        // Verify iv layout = [0,0,0,0, n0..n7] with counter=0
        val explicitSealed = MissCrypto.seal(body, key, explicitNonce8 = nonce8)
        val expectedIv12 = byteArrayOf(0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8)
        val expectedCipher = MissCrypto.chacha20Transform(key, expectedIv12, initialCounter = 0, input = body)
        assertArrayEquals(nonce8 + expectedCipher, explicitSealed)
        assertArrayEquals(body, MissCrypto.unseal(explicitSealed, key))
    }

    @Test
    fun cs2MarshalCmdTcpWrapperAndWritePacket_matchGoBytesExactly() {
        val authJson = MissWireCodec.buildAuthRequestJson("abcd", "1234")
        assertEquals("""{"public_key":"abcd","sign":"1234","uuid":"","support_encrypt":0}""", String(authJson, Charsets.UTF_8))

        val cmdFrame = MissWireCodec.marshalCmd(channel = 0, seq = 7, cmd = 0x100, payload = authJson)
        assertEquals(0xF1.toByte(), cmdFrame[0])
        assertEquals(0xD0.toByte(), cmdFrame[1])
        assertEquals(12 + authJson.size, MissWireCodec.readBe16(cmdFrame, 2))
        assertEquals(0xD1.toByte(), cmdFrame[4])
        assertEquals(0.toByte(), cmdFrame[5])
        assertEquals(7, MissWireCodec.readBe16(cmdFrame, 6))
        assertEquals(4 + authJson.size, MissWireCodec.readBe32(cmdFrame, 8))
        assertEquals(0x100, MissWireCodec.readBe32(cmdFrame, 12))
        assertArrayEquals(authJson, cmdFrame.copyOfRange(16, cmdFrame.size))

        val tcpWrapped = MissWireCodec.wrapTcpFrame(cmdFrame)
        assertEquals(cmdFrame.size, MissWireCodec.readBe16(tcpWrapped, 0))
        assertEquals(0x68.toByte(), tcpWrapped[2])
        assertArrayEquals(cmdFrame, tcpWrapped.copyOfRange(8, tcpWrapped.size))

        // Verify #2679 fix: WritePacket copies payload at offset+32 (NOT hdr twice)
        val hdr = ByteArray(32) { 0xAA.toByte() }
        val audioPayload = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val pkt = MissWireCodec.marshalMediaPacket(seq = 3, hdr = hdr, payload = audioPayload)
        assertEquals(0xF1.toByte(), pkt[0])
        assertEquals(0xD0.toByte(), pkt[1])
        assertEquals(3, pkt[5].toInt() and 0xFF) // ch=3 audio TX
        assertEquals(36 + 8, MissWireCodec.readBe16(pkt, 2))
        assertEquals(36, MissWireCodec.readBe32(pkt, 8))
        assertArrayEquals(hdr, pkt.copyOfRange(12, 44))
        assertArrayEquals(audioPayload, pkt.copyOfRange(44, 48))

        val ack = MissWireCodec.buildCs2DrwAck(channel = 0, seq = 7)
        assertEquals("f1d10006d10000010007", PureKotlinCodecs.bytesToHex(ack))
    }

    @Test
    fun cs2DataChannel_handlesOutOfOrderAndSplitFrames() {
        val ch = Cs2DataChannel(pushSize = 16, popSize = 16)
        val frame0 = ByteArray(10).also {
            MissWireCodec.putBe32(it, 0, 6)
            "hello!".toByteArray(Charsets.US_ASCII).copyInto(it, 4)
        }
        val frame1 = ByteArray(9).also {
            MissWireCodec.putBe32(it, 0, 5)
            "world".toByteArray(Charsets.US_ASCII).copyInto(it, 4)
        }
        // Push seq=1 BEFORE seq=0
        assertEquals(0, ch.pushSeq(1, frame1))
        // Push seq=0 -> should drain both seq=0 and buffered seq=1
        assertEquals(2, ch.pushSeq(0, frame0))
        assertEquals("hello!", String(ch.pop(100)!!, Charsets.US_ASCII))
        assertEquals("world", String(ch.pop(100)!!, Charsets.US_ASCII))

        // Split frame across two chunks
        val splitA = frame0.copyOfRange(0, 3)
        val splitB = frame0.copyOfRange(3, frame0.size)
        ch.push(splitA)
        ch.push(splitB)
        assertEquals("hello!", String(ch.pop(100)!!, Charsets.US_ASCII))
    }

    @Test
    fun cs2UidAndAlawSilence_matchExpectedValues() {
        val prefix = "DEMOABC"
        val check = "ZYXWV"
        val serial = 123456
        val buf = java.nio.ByteBuffer.allocate(20).order(java.nio.ByteOrder.BIG_ENDIAN)
        buf.put(prefix.toByteArray(Charsets.US_ASCII))
        buf.put(0.toByte())
        buf.putInt(serial)
        buf.put(check.toByteArray(Charsets.US_ASCII))
        buf.put(ByteArray(3))
        val expected = listOf(prefix, serial.toString(), check).joinToString("-")
        assertEquals(expected, MissWireCodec.decodeCs2Uid20(buf.array()))
        assertEquals(0xD5.toByte(), PureKotlinCodecs.encodePcm16SampleToAlaw(0))
        assertNotNull(MissWireCodec.inspectHevcNals(byteArrayOf(0, 0, 0, 1, 0x26, 0x01)))
        assertTrue(MissWireCodec.sameP2pId(expected, expected.replace("-", "").lowercase()))
    }
}
