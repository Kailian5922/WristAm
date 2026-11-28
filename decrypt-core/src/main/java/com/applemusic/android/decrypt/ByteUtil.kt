package com.applemusic.android.decrypt

/**
 * Pure-Kotlin byte & hex utilities for the decrypt-core unit (zero Android SDK imports).
 */
internal object ByteUtil {

    fun toHex(d: ByteArray, from: Int = 0, len: Int = d.size - from): String {
        val sb = StringBuilder(len * 2)
        for (i in from until from + len) {
            val v = d[i].toInt() and 0xFF
            if (v < 0x10) sb.append('0')
            sb.append(v.toString(16))
        }
        return sb.toString()
    }

    /**
     * Strict hex decoding: trims ASCII whitespace, rejects odd length or non-hex chars.
     */
    fun decodeHexStrict(hex: String, label: String): ByteArray {
        val clean = hex.trim()
        if (clean.length % 2 != 0) {
            throw IllegalArgumentException("$label must have even hex length")
        }
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = hexNibble(clean[i * 2])
            val lo = hexNibble(clean[i * 2 + 1])
            if (hi < 0 || lo < 0) {
                throw IllegalArgumentException("$label contains invalid hex characters")
            }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun hexNibble(c: Char): Int = when (c) {
        in '0'..'9' -> c.code - '0'.code
        in 'a'..'f' -> c.code - 'a'.code + 10
        in 'A'..'F' -> c.code - 'A'.code + 10
        else -> -1
    }

    fun u32(d: ByteArray, off: Int): Long {
        return ((d[off].toLong() and 0xFF) shl 24) or
            ((d[off + 1].toLong() and 0xFF) shl 16) or
            ((d[off + 2].toLong() and 0xFF) shl 8) or
            (d[off + 3].toLong() and 0xFF)
    }

    fun i32(d: ByteArray, off: Int): Int {
        return ((d[off].toInt() and 0xFF) shl 24) or
            ((d[off + 1].toInt() and 0xFF) shl 16) or
            ((d[off + 2].toInt() and 0xFF) shl 8) or
            (d[off + 3].toInt() and 0xFF)
    }

    fun u16(d: ByteArray, off: Int): Int {
        return ((d[off].toInt() and 0xFF) shl 8) or (d[off + 1].toInt() and 0xFF)
    }

    fun u64(d: ByteArray, off: Int): Long {
        val hi = u32(d, off)
        val lo = u32(d, off + 4)
        return (hi shl 32) or lo
    }

    fun fourcc(d: ByteArray, off: Int): String {
        return String(
            charArrayOf(
                (d[off].toInt() and 0xFF).toChar(),
                (d[off + 1].toInt() and 0xFF).toChar(),
                (d[off + 2].toInt() and 0xFF).toChar(),
                (d[off + 3].toInt() and 0xFF).toChar()
            )
        )
    }
}
