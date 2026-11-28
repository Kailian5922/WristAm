package com.applemusic.android.decrypt

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Kotlin AES-128-CTR decryptor (JCE preferred with pure-Kotlin fallback).
 */
internal object AesCtrCore {

    private val jceAvailable: Boolean by lazy {
        try {
            Cipher.getInstance("AES/CTR/NoPadding")
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun decrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        return Decryptor(key).decrypt(iv, data, 0, data.size)
    }

    class Decryptor(key: ByteArray) {
        private val keyBytes = key.copyOf()
        private val secretKey: SecretKeySpec
        private val cipher: Cipher?
        private var useJce: Boolean

        init {
            if (key.size != 16) {
                throw IllegalArgumentException("AES-128 key must be 16 bytes, got ${key.size}")
            }
            secretKey = SecretKeySpec(keyBytes, "AES")
            cipher = if (jceAvailable) {
                try {
                    Cipher.getInstance("AES/CTR/NoPadding")
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
            useJce = cipher != null
        }

        fun decrypt(iv: ByteArray, data: ByteArray, offset: Int, length: Int): ByteArray {
            if (iv.size != 16) {
                throw IllegalArgumentException("AES-CTR IV must be 16 bytes, got ${iv.size}")
            }
            if (offset < 0 || length < 0 || offset > data.size - length) {
                throw IllegalArgumentException("Decrypt range out of bounds")
            }
            if (length == 0) return ByteArray(0)
            if (useJce) {
                try {
                    val activeCipher = cipher
                    if (activeCipher != null) {
                        activeCipher.init(Cipher.DECRYPT_MODE, secretKey, IvParameterSpec(iv))
                        return activeCipher.doFinal(data, offset, length)
                    }
                } catch (_: Exception) {
                    useJce = false
                }
            }
            return decryptPure(keyBytes, iv, data, offset, length)
        }
    }

    private fun decryptPure(
        key: ByteArray,
        iv: ByteArray,
        data: ByteArray,
        inputOffset: Int,
        length: Int
    ): ByteArray {
        val expanded = expandKey(key)
        val out = ByteArray(length)
        val counter = iv.copyOf()
        val keystream = ByteArray(16)
        var offset = 0
        while (offset < length) {
            encryptBlock(expanded, counter, keystream)
            val n = minOf(16, length - offset)
            for (i in 0 until n) {
                out[offset + i] =
                    (data[inputOffset + offset + i].toInt() xor keystream[i].toInt()).toByte()
            }
            offset += n
            var i = 15
            while (i >= 0) {
                counter[i] = (counter[i] + 1).toByte()
                if (counter[i].toInt() != 0) break
                i--
            }
        }
        return out
    }

    private val SBOX = IntArray(256)

    init {
        for (i in 0 until 256) {
            val inv = if (i == 0) 0 else gfInverse(i)
            var s = inv
            var acc = inv
            for (k in 0 until 4) {
                acc = ((acc shl 1) or (acc ushr 7)) and 0xFF
                s = s xor acc
            }
            s = s xor 0x63
            SBOX[i] = s and 0xFF
        }
    }

    private fun gfMul(a0: Int, b0: Int): Int {
        var a = a0
        var b = b0
        var p = 0
        for (i in 0 until 8) {
            if (b and 1 != 0) p = p xor a
            val hi = a and 0x80
            a = (a shl 1) and 0xFF
            if (hi != 0) a = a xor 0x1B
            b = b ushr 1
        }
        return p
    }

    private fun gfInverse(v: Int): Int {
        if (v == 0) return 0
        for (x in 1 until 256) {
            if (gfMul(v, x) == 1) return x
        }
        return 0
    }

    private val RCON = intArrayOf(0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1B, 0x36)

    private fun expandKey(key: ByteArray): ByteArray {
        val expanded = ByteArray(176)
        System.arraycopy(key, 0, expanded, 0, 16)
        var bytesGenerated = 16
        var rconIndex = 0
        val temp = ByteArray(4)
        while (bytesGenerated < 176) {
            System.arraycopy(expanded, bytesGenerated - 4, temp, 0, 4)
            if (bytesGenerated % 16 == 0) {
                val t0 = temp[0]
                temp[0] = (SBOX[temp[1].toInt() and 0xFF] xor RCON[rconIndex]).toByte()
                temp[1] = SBOX[temp[2].toInt() and 0xFF].toByte()
                temp[2] = SBOX[temp[3].toInt() and 0xFF].toByte()
                temp[3] = SBOX[t0.toInt() and 0xFF].toByte()
                rconIndex++
            }
            for (i in 0 until 4) {
                expanded[bytesGenerated] =
                    (expanded[bytesGenerated - 16].toInt() xor temp[i].toInt()).toByte()
                bytesGenerated++
            }
        }
        return expanded
    }

    private fun encryptBlock(expanded: ByteArray, input: ByteArray, output: ByteArray) {
        val state = ByteArray(16)
        System.arraycopy(input, 0, state, 0, 16)
        addRoundKey(state, expanded, 0)
        for (round in 1..9) {
            subBytes(state)
            shiftRows(state)
            mixColumns(state)
            addRoundKey(state, expanded, round * 16)
        }
        subBytes(state)
        shiftRows(state)
        addRoundKey(state, expanded, 160)
        System.arraycopy(state, 0, output, 0, 16)
    }

    private fun addRoundKey(state: ByteArray, expanded: ByteArray, offset: Int) {
        for (i in 0 until 16) {
            state[i] = (state[i].toInt() xor expanded[offset + i].toInt()).toByte()
        }
    }

    private fun subBytes(state: ByteArray) {
        for (i in 0 until 16) state[i] = SBOX[state[i].toInt() and 0xFF].toByte()
    }

    private fun shiftRows(state: ByteArray) {
        val tmp = ByteArray(16)
        for (r in 0 until 4) {
            for (c in 0 until 4) {
                tmp[c * 4 + r] = state[((c + r) % 4) * 4 + r]
            }
        }
        System.arraycopy(tmp, 0, state, 0, 16)
    }

    private fun mixColumns(state: ByteArray) {
        for (c in 0 until 4) {
            val a0 = state[c * 4].toInt() and 0xFF
            val a1 = state[c * 4 + 1].toInt() and 0xFF
            val a2 = state[c * 4 + 2].toInt() and 0xFF
            val a3 = state[c * 4 + 3].toInt() and 0xFF
            state[c * 4] = (xtime(a0) xor (xtime(a1) xor a1) xor a2 xor a3).toByte()
            state[c * 4 + 1] = (a0 xor xtime(a1) xor (xtime(a2) xor a2) xor a3).toByte()
            state[c * 4 + 2] = (a0 xor a1 xor xtime(a2) xor (xtime(a3) xor a3)).toByte()
            state[c * 4 + 3] = ((xtime(a0) xor a0) xor a1 xor a2 xor xtime(a3)).toByte()
        }
    }

    private fun xtime(v: Int): Int {
        val r = (v shl 1) and 0xFF
        return if (v and 0x80 != 0) r xor 0x1B else r
    }
}
