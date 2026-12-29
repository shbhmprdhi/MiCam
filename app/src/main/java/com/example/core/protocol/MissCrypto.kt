package com.example.core.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure Kotlin cryptographic primitives matching the verified Go reference (`bridge/session.go`):
 * - NaCl `box.Precompute` = Curve25519 (X25519) + HSalsa20(shared, zero16, "expand 32-byte k")
 * - `crypt(src, key, nonce8)` = RFC 8439 ChaCha20 with `iv = [0,0,0,0] + nonce8` and counter = 0
 * - `seal(b, k)` = random8ByteNonce || crypt(b, k, random8ByteNonce)
 * - `unseal(b, k)` = crypt(b[8..], k, b[0..7])
 *
 * ZERO native .so dependencies.
 */
object MissCrypto {

    private val SIGMA = intArrayOf(
        0x61707865, // "expa"
        0x3320646e, // "nd 3"
        0x79622d32, // "2-by"
        0x6b206574  // "te k"
    )

    private val secureRandom = SecureRandom()

    /**
     * Exact port of NaCl `crypto_box_beforenm` / Go `box.Precompute(&key, pub, pri)`:
     * `HSalsa20(X25519(privateKey, peerPublicKey), [0]*16)` with `"expand 32-byte k"`.
     */
    fun boxPrecompute(peerPublicKey: ByteArray, privateKey: ByteArray): ByteArray {
        require(peerPublicKey.size == 32) { "peerPublicKey must be 32 bytes (got ${peerPublicKey.size})" }
        require(privateKey.size == 32) { "privateKey must be 32 bytes (got ${privateKey.size})" }
        val shared = PureKotlinCodecs.x25519SharedSecret(privateKey, peerPublicKey)
        return hsalsa20(shared, ByteArray(16))
    }

    /**
     * Pure Kotlin HSalsa20 core (20 rounds, no feed-forward addition).
     */
    fun hsalsa20(key32: ByteArray, nonce16: ByteArray): ByteArray {
        require(key32.size == 32) { "HSalsa20 key must be 32 bytes" }
        require(nonce16.size == 16) { "HSalsa20 nonce must be 16 bytes" }

        val k = ByteBuffer.wrap(key32).order(ByteOrder.LITTLE_ENDIAN)
        val n = ByteBuffer.wrap(nonce16).order(ByteOrder.LITTLE_ENDIAN)

        var x0 = SIGMA[0]
        var x1 = k.getInt(0)
        var x2 = k.getInt(4)
        var x3 = k.getInt(8)
        var x4 = k.getInt(12)
        var x5 = SIGMA[1]
        var x6 = n.getInt(0)
        var x7 = n.getInt(4)
        var x8 = n.getInt(8)
        var x9 = n.getInt(12)
        var x10 = SIGMA[2]
        var x11 = k.getInt(16)
        var x12 = k.getInt(20)
        var x13 = k.getInt(24)
        var x14 = k.getInt(28)
        var x15 = SIGMA[3]

        repeat(10) {
            // Column rounds
            x4 = x4 xor rotl(x0 + x12, 7)
            x8 = x8 xor rotl(x4 + x0, 9)
            x12 = x12 xor rotl(x8 + x4, 13)
            x0 = x0 xor rotl(x12 + x8, 18)

            x9 = x9 xor rotl(x5 + x1, 7)
            x13 = x13 xor rotl(x9 + x5, 9)
            x1 = x1 xor rotl(x13 + x9, 13)
            x5 = x5 xor rotl(x1 + x13, 18)

            x14 = x14 xor rotl(x10 + x6, 7)
            x2 = x2 xor rotl(x14 + x10, 9)
            x6 = x6 xor rotl(x2 + x14, 13)
            x10 = x10 xor rotl(x6 + x2, 18)

            x3 = x3 xor rotl(x15 + x11, 7)
            x7 = x7 xor rotl(x3 + x15, 9)
            x11 = x11 xor rotl(x7 + x3, 13)
            x15 = x15 xor rotl(x11 + x7, 18)

            // Row rounds
            x1 = x1 xor rotl(x0 + x3, 7)
            x2 = x2 xor rotl(x1 + x0, 9)
            x3 = x3 xor rotl(x2 + x1, 13)
            x0 = x0 xor rotl(x3 + x2, 18)

            x6 = x6 xor rotl(x5 + x4, 7)
            x7 = x7 xor rotl(x6 + x5, 9)
            x4 = x4 xor rotl(x7 + x6, 13)
            x5 = x5 xor rotl(x4 + x7, 18)

            x11 = x11 xor rotl(x10 + x9, 7)
            x8 = x8 xor rotl(x11 + x10, 9)
            x9 = x9 xor rotl(x8 + x11, 13)
            x10 = x10 xor rotl(x9 + x8, 18)

            x12 = x12 xor rotl(x15 + x14, 7)
            x13 = x13 xor rotl(x12 + x15, 9)
            x14 = x14 xor rotl(x13 + x12, 13)
            x15 = x15 xor rotl(x14 + x13, 18)
        }

        val out = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(x0)
        out.putInt(x5)
        out.putInt(x10)
        out.putInt(x15)
        out.putInt(x6)
        out.putInt(x7)
        out.putInt(x8)
        out.putInt(x9)
        return out.array()
    }

    /**
     * Exact port of Go `crypt(src, key, nonce)`:
     * `iv := make([]byte, 12); copy(iv[4:], nonce)` with ChaCha20 initial counter = 0.
     */
    fun crypt(src: ByteArray, key: ByteArray, nonce8: ByteArray): ByteArray {
        require(nonce8.size == 8) { "MISS ChaCha20 nonce must be 8 bytes (got ${nonce8.size})" }
        return chacha20TransformOffsetNonce(
            key = key,
            nonceSrc = nonce8,
            nonceOffset = 0,
            initialCounter = 0,
            input = src,
            inputOffset = 0,
            inputLen = src.size
        )
    }

    /**
     * Exact port of Go `seal(b, k)`: prepends an 8-byte random nonce and XORs with ChaCha20.
     */
    fun seal(plain: ByteArray, key: ByteArray, explicitNonce8: ByteArray? = null): ByteArray {
        val nonce = explicitNonce8?.also { require(it.size == 8) }
            ?: ByteArray(8).also { secureRandom.nextBytes(it) }
        val out = ByteArray(8 + plain.size)
        System.arraycopy(nonce, 0, out, 0, 8)
        chacha20TransformInto(
            key = key,
            nonceWord0 = 0,
            nonceWord1 = readLeInt(nonce, 0),
            nonceWord2 = readLeInt(nonce, 4),
            initialCounter = 0,
            input = plain,
            inputOffset = 0,
            inputLen = plain.size,
            output = out,
            outputOffset = 8
        )
        return out
    }

    /**
     * Exact port of Go `unseal(b, k)`: reads 8-byte prefix nonce and decrypts the remaining bytes
     * without allocating intermediate nonce/body slice copies.
     */
    fun unseal(sealed: ByteArray, key: ByteArray): ByteArray {
        require(sealed.size >= 8) { "truncated encrypted frame (${sealed.size}B)" }
        return chacha20TransformOffsetNonce(
            key = key,
            nonceSrc = sealed,
            nonceOffset = 0,
            initialCounter = 0,
            input = sealed,
            inputOffset = 8,
            inputLen = sealed.size - 8
        )
    }

    /**
     * Generates a single 64-byte RFC 8439 ChaCha20 keystream block.
     */
    fun chacha20Block(key: ByteArray, counter: Int, nonce12: ByteArray): ByteArray {
        require(key.size == 32) { "ChaCha20 key must be 32 bytes (got ${key.size})" }
        require(nonce12.size == 12) { "RFC 8439 ChaCha20 nonce must be 12 bytes (got ${nonce12.size})" }

        val state = IntArray(16)
        initChaChaState(
            state = state,
            key = key,
            counter = counter,
            nonceWord0 = readLeInt(nonce12, 0),
            nonceWord1 = readLeInt(nonce12, 4),
            nonceWord2 = readLeInt(nonce12, 8)
        )
        val working = IntArray(16)
        val out = ByteArray(64)
        generateKeystreamBlock(state, working, out)
        return out
    }

    /**
     * Encrypts or decrypts [input] using RFC 8439 ChaCha20 (32-byte key, 12-byte nonce, 32-bit LE counter).
     * Reuses a single state/working/keystream buffer across all 64-byte blocks.
     */
    fun chacha20Transform(
        key: ByteArray,
        nonce12: ByteArray,
        initialCounter: Int = 0,
        input: ByteArray
    ): ByteArray {
        require(key.size == 32) { "ChaCha20 key must be 32 bytes (got ${key.size})" }
        require(nonce12.size == 12) { "RFC 8439 ChaCha20 nonce must be 12 bytes (got ${nonce12.size})" }

        val out = ByteArray(input.size)
        chacha20TransformInto(
            key = key,
            nonceWord0 = readLeInt(nonce12, 0),
            nonceWord1 = readLeInt(nonce12, 4),
            nonceWord2 = readLeInt(nonce12, 8),
            initialCounter = initialCounter,
            input = input,
            inputOffset = 0,
            inputLen = input.size,
            output = out,
            outputOffset = 0
        )
        return out
    }

    private fun chacha20TransformOffsetNonce(
        key: ByteArray,
        nonceSrc: ByteArray,
        nonceOffset: Int,
        initialCounter: Int,
        input: ByteArray,
        inputOffset: Int,
        inputLen: Int
    ): ByteArray {
        require(key.size == 32) { "ChaCha20 key must be 32 bytes (got ${key.size})" }
        val out = ByteArray(inputLen)
        chacha20TransformInto(
            key = key,
            nonceWord0 = 0,
            nonceWord1 = readLeInt(nonceSrc, nonceOffset),
            nonceWord2 = readLeInt(nonceSrc, nonceOffset + 4),
            initialCounter = initialCounter,
            input = input,
            inputOffset = inputOffset,
            inputLen = inputLen,
            output = out,
            outputOffset = 0
        )
        return out
    }

    private fun chacha20TransformInto(
        key: ByteArray,
        nonceWord0: Int,
        nonceWord1: Int,
        nonceWord2: Int,
        initialCounter: Int,
        input: ByteArray,
        inputOffset: Int,
        inputLen: Int,
        output: ByteArray,
        outputOffset: Int
    ) {
        if (inputLen <= 0) return
        val baseState = IntArray(16)
        initChaChaState(baseState, key, initialCounter, nonceWord0, nonceWord1, nonceWord2)
        val working = IntArray(16)
        val keystream = ByteArray(64)

        var counter = initialCounter
        var pos = 0
        while (pos < inputLen) {
            baseState[12] = counter
            generateKeystreamBlock(baseState, working, keystream)
            val blockLen = minOf(64, inputLen - pos)
            val inBase = inputOffset + pos
            val outBase = outputOffset + pos
            for (i in 0 until blockLen) {
                output[outBase + i] = ((input[inBase + i].toInt() and 0xFF) xor (keystream[i].toInt() and 0xFF)).toByte()
            }
            pos += blockLen
            counter++
        }
    }

    private fun initChaChaState(
        state: IntArray,
        key: ByteArray,
        counter: Int,
        nonceWord0: Int,
        nonceWord1: Int,
        nonceWord2: Int
    ) {
        state[0] = SIGMA[0]
        state[1] = SIGMA[1]
        state[2] = SIGMA[2]
        state[3] = SIGMA[3]
        state[4] = readLeInt(key, 0)
        state[5] = readLeInt(key, 4)
        state[6] = readLeInt(key, 8)
        state[7] = readLeInt(key, 12)
        state[8] = readLeInt(key, 16)
        state[9] = readLeInt(key, 20)
        state[10] = readLeInt(key, 24)
        state[11] = readLeInt(key, 28)
        state[12] = counter
        state[13] = nonceWord0
        state[14] = nonceWord1
        state[15] = nonceWord2
    }

    private fun generateKeystreamBlock(initialState: IntArray, working: IntArray, out: ByteArray) {
        System.arraycopy(initialState, 0, working, 0, 16)
        repeat(10) {
            // Column rounds
            quarterRound(working, 0, 4, 8, 12)
            quarterRound(working, 1, 5, 9, 13)
            quarterRound(working, 2, 6, 10, 14)
            quarterRound(working, 3, 7, 11, 15)
            // Diagonal rounds
            quarterRound(working, 0, 5, 10, 15)
            quarterRound(working, 1, 6, 11, 12)
            quarterRound(working, 2, 7, 8, 13)
            quarterRound(working, 3, 4, 9, 14)
        }
        for (i in 0 until 16) {
            writeLeInt(out, i * 4, working[i] + initialState[i])
        }
    }

    private fun readLeInt(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun writeLeInt(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        bytes[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        bytes[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun quarterRound(s: IntArray, a: Int, b: Int, c: Int, d: Int) {
        s[a] += s[b]; s[d] = rotl(s[d] xor s[a], 16)
        s[c] += s[d]; s[b] = rotl(s[b] xor s[c], 12)
        s[a] += s[b]; s[d] = rotl(s[d] xor s[a], 8)
        s[c] += s[d]; s[b] = rotl(s[b] xor s[c], 7)
    }

    private fun rotl(v: Int, n: Int): Int = (v shl n) or (v ushr (32 - n))

    fun hkdfSha256(ikm: ByteArray, salt: ByteArray = ByteArray(0), info: ByteArray = ByteArray(0), length: Int = 32): ByteArray {
        val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(effectiveSalt, ikm)
        require(length in 1..(255 * 32)) { "HKDF length out of range: $length" }
        val macLen = 32
        val n = (length + macLen - 1) / macLen
        val okm = ByteArray(length)
        var t = ByteArray(0)
        var written = 0
        for (i in 1..n) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(t)
            mac.update(info)
            mac.update(i.toByte())
            t = mac.doFinal()
            val copyLen = minOf(macLen, length - written)
            System.arraycopy(t, 0, okm, written, copyLen)
            written += copyLen
        }
        return okm
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }
}
