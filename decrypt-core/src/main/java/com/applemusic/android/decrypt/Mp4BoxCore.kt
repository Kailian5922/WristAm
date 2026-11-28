package com.applemusic.android.decrypt

/**
 * Pure-Kotlin ISO BMFF (MP4) box utilities.
 */
internal class Mp4BoxNode(
    val type: String,
    val start: Int,
    val size: Int,
    val bodyStart: Int,
    val bodyEnd: Int
)

internal object Mp4Core {

    fun u32(d: ByteArray, off: Int): Long = ByteUtil.u32(d, off)
    fun i32(d: ByteArray, off: Int): Int = ByteUtil.i32(d, off)
    fun u16(d: ByteArray, off: Int): Int = ByteUtil.u16(d, off)
    fun u64(d: ByteArray, off: Int): Long = ByteUtil.u64(d, off)
    fun fourcc(d: ByteArray, off: Int): String = ByteUtil.fourcc(d, off)

    fun boxes(d: ByteArray, start: Int, end: Int): List<Mp4BoxNode> {
        val out = ArrayList<Mp4BoxNode>(8)
        var off = start
        while (true) {
            if (off + 8 > end) break
            var boxSize = u32(d, off)
            val type = fourcc(d, off + 4)
            var headerLen = 8
            if (boxSize == 1L) {
                if (off + 16 > end) break
                boxSize = u64(d, off + 8)
                headerLen = 16
            } else if (boxSize == 0L) {
                boxSize = (end - off).toLong()
            }
            if (boxSize < headerLen) break
            if (boxSize > (end - off).toLong()) break

            val sizeInt = boxSize.toInt()
            out.add(Mp4BoxNode(type, off, sizeInt, off + headerLen, off + sizeInt))
            off += sizeInt
        }
        return out
    }

    fun find(d: ByteArray, type: String, start: Int, end: Int): Mp4BoxNode? {
        for (b in boxes(d, start, end)) {
            if (b.type == type) return b
        }
        return null
    }

    fun findTop(d: ByteArray, type: String): Mp4BoxNode? = find(d, type, 0, d.size)
}
