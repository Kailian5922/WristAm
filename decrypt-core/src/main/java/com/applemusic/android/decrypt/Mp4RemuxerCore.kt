package com.applemusic.android.decrypt

/**
 * Pure-Kotlin fMP4 -> standard MP4 remuxer matching WristAm's Mp4Remuxer.
 */
internal object Mp4RemuxerCore {

    private class Sample(val size: Int, val duration: Int, val offset: Int)

    private class Track(val id: Int) {
        var timescale = 0
        var tkhd: ByteArray? = null
        var mdhd: ByteArray? = null
        var hdlr: ByteArray? = null
        var mediaHeader: ByteArray? = null
        var dinf: ByteArray? = null
        var stsd: ByteArray? = null
        val keepStbl = ArrayList<ByteArray>()
        val samples = ArrayList<Sample>(8192)
        val chunkCounts = ArrayList<Int>(64)
    }

    private val REBUILT_STBL = setOf("stts", "stsc", "stsz", "stco", "co64")

    fun remux(data: ByteArray): ByteArray? {
        return try {
            doRemux(data)
        } catch (_: Throwable) {
            null
        }
    }

    private fun doRemux(data: ByteArray): ByteArray? {
        if (data.size < 64) return null
        val top = Mp4Core.boxes(data, 0, data.size)
        val ftyp = top.firstOrNull { it.type == "ftyp" } ?: return null
        val moov = top.firstOrNull { it.type == "moov" } ?: return null
        if (top.none { it.type == "moof" }) return null

        val mvhd = Mp4Core.find(data, "mvhd", moov.bodyStart, moov.bodyEnd) ?: return null
        val movieTimescale = readTimescale(data, mvhd)
        if (movieTimescale <= 0) return null

        val tracks = ArrayList<Track>(2)
        val trexDefaults = HashMap<Int, IntArray>()
        val trakBoxes = Mp4Core.boxes(data, moov.bodyStart, moov.bodyEnd).filter { it.type == "trak" }
        if (trakBoxes.isEmpty()) return null

        for (trak in trakBoxes) {
            val tkhd = Mp4Core.find(data, "tkhd", trak.bodyStart, trak.bodyEnd) ?: return null
            val trackId = readTrackId(data, tkhd)
            if (trackId <= 0) return null
            val mdia = Mp4Core.find(data, "mdia", trak.bodyStart, trak.bodyEnd) ?: return null
            val mdhd = Mp4Core.find(data, "mdhd", mdia.bodyStart, mdia.bodyEnd) ?: return null
            val minf = Mp4Core.find(data, "minf", mdia.bodyStart, mdia.bodyEnd) ?: return null
            val stbl = Mp4Core.find(data, "stbl", minf.bodyStart, minf.bodyEnd) ?: return null

            val t = Track(trackId)
            t.timescale = readTimescale(data, mdhd)
            if (t.timescale <= 0) return null
            t.tkhd = data.copyOfRange(tkhd.start, tkhd.bodyEnd)
            t.mdhd = data.copyOfRange(mdhd.start, mdhd.bodyEnd)
            Mp4Core.find(data, "hdlr", mdia.bodyStart, mdia.bodyEnd)
                ?.let { t.hdlr = data.copyOfRange(it.start, it.bodyEnd) }
            for (mh in listOf("smhd", "vmhd", "nmhd", "gmhd")) {
                Mp4Core.find(data, mh, minf.bodyStart, minf.bodyEnd)?.let {
                    t.mediaHeader = data.copyOfRange(it.start, it.bodyEnd)
                }
            }
            Mp4Core.find(data, "dinf", minf.bodyStart, minf.bodyEnd)
                ?.let { t.dinf = data.copyOfRange(it.start, it.bodyEnd) }
            Mp4Core.find(data, "stsd", stbl.bodyStart, stbl.bodyEnd)
                ?.let { t.stsd = data.copyOfRange(it.start, it.bodyEnd) }
            for (b in Mp4Core.boxes(data, stbl.bodyStart, stbl.bodyEnd)) {
                if (b.type == "stsd" || b.type in REBUILT_STBL) continue
                t.keepStbl.add(data.copyOfRange(b.start, b.bodyEnd))
            }
            tracks.add(t)
        }

        Mp4Core.find(data, "mvex", moov.bodyStart, moov.bodyEnd)?.let { mvex ->
            for (trex in Mp4Core.boxes(data, mvex.bodyStart, mvex.bodyEnd)) {
                if (trex.type != "trex" || trex.bodyStart + 20 > trex.bodyEnd) continue
                val tid = Mp4Core.u32(data, trex.bodyStart + 4).toInt()
                val dur = Mp4Core.u32(data, trex.bodyStart + 12).toInt()
                val size = Mp4Core.u32(data, trex.bodyStart + 16).toInt()
                trexDefaults[tid] = intArrayOf(dur, size)
            }
        }

        var moofCount = 0
        for ((i, b) in top.withIndex()) {
            if (b.type != "moof") continue
            val mdat = top.getOrNull(i + 1)?.takeIf { it.type == "mdat" }
            if (!collectFragment(data, b, mdat, tracks, trexDefaults)) return null
            moofCount++
        }
        if (moofCount == 0) return null
        for (t in tracks) if (t.samples.isEmpty()) return null

        var cursor = 0
        val chunkOffsets = HashMap<Int, IntArray>()
        for (t in tracks) {
            val offs = IntArray(t.chunkCounts.size)
            var idx = 0
            for (c in t.chunkCounts.indices) {
                offs[c] = cursor
                for (k in 0 until t.chunkCounts[c]) {
                    cursor += t.samples[idx].size
                    idx++
                }
            }
            chunkOffsets[t.id] = offs
        }
        val mdatPayload = cursor
        val ftypOut = data.copyOfRange(ftyp.start, ftyp.bodyEnd)

        val mediaDurations = HashMap<Int, Long>()
        val movieDurations = HashMap<Int, Long>()
        var maxMovieDuration = 0L
        for (t in tracks) {
            val md = t.samples.sumOf { it.duration.toLong() }
            if (md <= 0) return null
            val mv = md * movieTimescale / t.timescale
            mediaDurations[t.id] = md
            movieDurations[t.id] = mv
            if (mv > maxMovieDuration) maxMovieDuration = mv
        }

        fun buildMoov(mdatAbsolute: Int): ByteArray {
            val trakOut = ArrayList<ByteArray>(tracks.size)
            for (t in tracks) {
                val mediaDuration = mediaDurations[t.id] ?: return ByteArray(0)
                val movieDuration = movieDurations[t.id] ?: return ByteArray(0)
                val rel = chunkOffsets[t.id] ?: return ByteArray(0)
                val abs = IntArray(rel.size) { rel[it] + mdatAbsolute }

                val stbl = makeBox(
                    "stbl",
                    concat(
                        *(t.stsd?.let { arrayOf(it) } ?: emptyArray()),
                        *t.keepStbl.toTypedArray(),
                        makeStts(t.samples),
                        makeStsc(t.chunkCounts),
                        makeStsz(t.samples),
                        makeStco(abs)
                    )
                )
                val minf = makeBox(
                    "minf",
                    concat(
                        *(t.mediaHeader?.let { arrayOf(it) } ?: emptyArray()),
                        *(t.dinf?.let { arrayOf(it) } ?: emptyArray()),
                        stbl
                    )
                )
                val mdia = makeBox(
                    "mdia",
                    concat(
                        patchDuration(t.mdhd ?: return ByteArray(0), mediaDuration),
                        *(t.hdlr?.let { arrayOf(it) } ?: emptyArray()),
                        minf
                    )
                )
                trakOut.add(
                    makeBox(
                        "trak",
                        concat(patchDuration(t.tkhd ?: return ByteArray(0), movieDuration), mdia)
                    )
                )
            }
            val newMvhd = patchMvhdDuration(data, mvhd, maxMovieDuration)
            return makeBox("moov", concat(newMvhd, *trakOut.toTypedArray()))
        }

        val probeMoov = buildMoov(0)
        if (probeMoov.isEmpty()) return null
        val mdatAbsolute = ftypOut.size + probeMoov.size + 8
        val moovOut = buildMoov(mdatAbsolute)
        if (moovOut.size != probeMoov.size) return null

        val mdatOut = ByteArray(8 + mdatPayload)
        putU32(mdatOut, 0, mdatOut.size)
        System.arraycopy("mdat".toByteArray(Charsets.US_ASCII), 0, mdatOut, 4, 4)
        var w = 8
        for (t in tracks) {
            for (s in t.samples) {
                System.arraycopy(data, s.offset, mdatOut, w, s.size)
                w += s.size
            }
        }
        if (w != mdatOut.size) return null

        return concat(ftypOut, moovOut, mdatOut)
    }

    private fun collectFragment(
        data: ByteArray,
        moof: Mp4BoxNode,
        mdat: Mp4BoxNode?,
        tracks: List<Track>,
        trexDefaults: Map<Int, IntArray>
    ): Boolean {
        for (traf in Mp4Core.boxes(data, moof.bodyStart, moof.bodyEnd)) {
            if (traf.type != "traf") continue
            val tfhd = Mp4Core.find(data, "tfhd", traf.bodyStart, traf.bodyEnd) ?: return false
            if (tfhd.bodyStart + 8 > tfhd.bodyEnd) return false
            val tFlags = (Mp4Core.u32(data, tfhd.bodyStart) and 0xFFFFFF).toInt()
            val trackId = Mp4Core.u32(data, tfhd.bodyStart + 4).toInt()
            val track = tracks.firstOrNull { it.id == trackId } ?: return false

            var p = tfhd.bodyStart + 8
            var baseDataOffset = -1L
            if (tFlags and 0x000001 != 0) {
                if (p + 8 > tfhd.bodyEnd) return false
                baseDataOffset = Mp4Core.u64(data, p)
                p += 8
            }
            if (tFlags and 0x000002 != 0) {
                if (p + 4 > tfhd.bodyEnd) return false
                p += 4
            }
            var defDuration = trexDefaults[trackId]?.get(0) ?: 0
            var defSize = trexDefaults[trackId]?.get(1) ?: 0
            if (tFlags and 0x000008 != 0) {
                if (p + 4 > tfhd.bodyEnd) return false
                defDuration = Mp4Core.u32(data, p).toInt()
                p += 4
            }
            if (tFlags and 0x000010 != 0) {
                if (p + 4 > tfhd.bodyEnd) return false
                defSize = Mp4Core.u32(data, p).toInt()
                p += 4
            }
            if (tFlags and 0x000020 != 0) {
                if (p + 4 > tfhd.bodyEnd) return false
                p += 4
            }

            val base = if (baseDataOffset >= 0) baseDataOffset else moof.start.toLong()
            var nextImplicitAt = mdat?.bodyStart ?: -1

            for (trun in Mp4Core.boxes(data, traf.bodyStart, traf.bodyEnd)) {
                if (trun.type != "trun") continue
                if (trun.bodyStart + 8 > trun.bodyEnd) return false
                val rFlags = (Mp4Core.u32(data, trun.bodyStart) and 0xFFFFFF).toInt()
                val countLong = Mp4Core.u32(data, trun.bodyStart + 4)
                if (countLong <= 0L || countLong > 2_000_000L) continue
                val count = countLong.toInt()
                var q = trun.bodyStart + 8
                var dataOffset = Int.MIN_VALUE
                if (rFlags and 0x000001 != 0) {
                    if (q + 4 > trun.bodyEnd) return false
                    dataOffset = Mp4Core.i32(data, q)
                    q += 4
                }
                if (rFlags and 0x000004 != 0) {
                    if (q + 4 > trun.bodyEnd) return false
                    q += 4
                }

                val at0Long = if (dataOffset != Int.MIN_VALUE) {
                    base + dataOffset.toLong()
                } else {
                    if (nextImplicitAt < 0) return false
                    nextImplicitAt.toLong()
                }
                if (at0Long < 0L || at0Long > data.size.toLong()) return false
                var at = at0Long.toInt()

                val startCount = track.samples.size
                for (k in 0 until count) {
                    var dur = defDuration
                    var size = defSize
                    if (rFlags and 0x000100 != 0) {
                        if (q + 4 > trun.bodyEnd) return false
                        dur = Mp4Core.u32(data, q).toInt()
                        q += 4
                    }
                    if (rFlags and 0x000200 != 0) {
                        if (q + 4 > trun.bodyEnd) return false
                        size = Mp4Core.u32(data, q).toInt()
                        q += 4
                    }
                    if (rFlags and 0x000400 != 0) {
                        if (q + 4 > trun.bodyEnd) return false
                        q += 4
                    }
                    if (rFlags and 0x000800 != 0) {
                        if (q + 4 > trun.bodyEnd) return false
                        q += 4
                    }
                    if (size <= 0 || size > data.size - at) return false
                    track.samples.add(Sample(size, if (dur > 0) dur else 1024, at))
                    at += size
                }
                nextImplicitAt = at
                if (track.samples.size == startCount) return false
                track.chunkCounts.add(track.samples.size - startCount)
            }
        }
        return true
    }

    private fun makeStts(samples: List<Sample>): ByteArray {
        val entries = ArrayList<IntArray>(64)
        var cur = samples[0].duration
        var n = 0
        for (s in samples) {
            if (s.duration == cur) {
                n++
            } else {
                entries.add(intArrayOf(n, cur))
                cur = s.duration
                n = 1
            }
        }
        entries.add(intArrayOf(n, cur))

        val body = ByteArray(4 + entries.size * 8)
        putU32(body, 0, entries.size)
        var p = 4
        for (e in entries) {
            putU32(body, p, e[0])
            putU32(body, p + 4, e[1])
            p += 8
        }
        return makeFullBox("stts", 0, 0, body)
    }

    private fun makeStsc(chunkCounts: List<Int>): ByteArray {
        val entries = ArrayList<IntArray>(64)
        var i = 0
        while (i < chunkCounts.size) {
            val c = chunkCounts[i]
            var j = i
            while (j < chunkCounts.size && chunkCounts[j] == c) j++
            entries.add(intArrayOf(i + 1, c, 1))
            i = j
        }
        if (entries.isEmpty()) entries.add(intArrayOf(1, 1, 1))

        val body = ByteArray(4 + entries.size * 12)
        putU32(body, 0, entries.size)
        var p = 4
        for (e in entries) {
            putU32(body, p, e[0])
            putU32(body, p + 4, e[1])
            putU32(body, p + 8, e[2])
            p += 12
        }
        return makeFullBox("stsc", 0, 0, body)
    }

    private fun makeStsz(samples: List<Sample>): ByteArray {
        val body = ByteArray(8 + samples.size * 4)
        putU32(body, 0, 0)
        putU32(body, 4, samples.size)
        var p = 8
        for (s in samples) {
            putU32(body, p, s.size)
            p += 4
        }
        return makeFullBox("stsz", 0, 0, body)
    }

    private fun makeStco(offsets: IntArray): ByteArray {
        val body = ByteArray(4 + offsets.size * 4)
        putU32(body, 0, offsets.size)
        var p = 4
        for (o in offsets) {
            putU32(body, p, o)
            p += 4
        }
        return makeFullBox("stco", 0, 0, body)
    }

    private fun readTimescale(data: ByteArray, box: Mp4BoxNode): Int {
        if (box.bodyStart >= data.size) return -1
        val v = data[box.bodyStart].toInt() and 0xFF
        val off = if (v == 1) box.bodyStart + 20 else box.bodyStart + 12
        if (off + 4 > data.size) return -1
        return Mp4Core.u32(data, off).toInt()
    }

    private fun readTrackId(data: ByteArray, tkhd: Mp4BoxNode): Int {
        if (tkhd.bodyStart >= data.size) return -1
        val v = data[tkhd.bodyStart].toInt() and 0xFF
        val off = if (v == 1) tkhd.bodyStart + 20 else tkhd.bodyStart + 12
        if (off + 4 > data.size) return -1
        return Mp4Core.u32(data, off).toInt()
    }

    private fun patchDuration(box: ByteArray, duration: Long): ByteArray {
        val out = box.copyOf()
        if (out.size < 12) return out
        val v = out[8].toInt() and 0xFF
        val body = 8
        val type = String(out, 4, 4, Charsets.ISO_8859_1)
        val off = when (type) {
            "mdhd" -> if (v == 1) body + 24 else body + 16
            "tkhd" -> if (v == 1) body + 28 else body + 20
            else -> return out
        }
        val need = if (v == 1) 8 else 4
        if (off + need > out.size) return out
        if (v == 1) {
            putU32(out, off, (duration ushr 32).toInt())
            putU32(out, off + 4, duration.toInt())
        } else {
            putU32(out, off, duration.toInt())
        }
        return out
    }

    private fun patchMvhdDuration(data: ByteArray, mvhd: Mp4BoxNode, duration: Long): ByteArray {
        val out = data.copyOfRange(mvhd.start, mvhd.bodyEnd)
        if (out.size < 12) return out
        val v = out[8].toInt() and 0xFF
        val body = 8
        val off = if (v == 1) body + 24 else body + 16
        val need = if (v == 1) 8 else 4
        if (off + need > out.size) return out
        if (v == 1) {
            putU32(out, off, (duration ushr 32).toInt())
            putU32(out, off + 4, duration.toInt())
        } else {
            putU32(out, off, duration.toInt())
        }
        return out
    }

    private fun makeBox(type: String, payload: ByteArray): ByteArray {
        val out = ByteArray(8 + payload.size)
        putU32(out, 0, out.size)
        System.arraycopy(type.toByteArray(Charsets.US_ASCII), 0, out, 4, 4)
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    private fun makeFullBox(type: String, version: Int, flags: Int, payload: ByteArray): ByteArray {
        val body = ByteArray(4 + payload.size)
        body[0] = version.toByte()
        body[1] = ((flags ushr 16) and 0xFF).toByte()
        body[2] = ((flags ushr 8) and 0xFF).toByte()
        body[3] = (flags and 0xFF).toByte()
        System.arraycopy(payload, 0, body, 4, payload.size)
        return makeBox(type, body)
    }

    private fun putU32(d: ByteArray, off: Int, v: Int) {
        d[off] = ((v ushr 24) and 0xFF).toByte()
        d[off + 1] = ((v ushr 16) and 0xFF).toByte()
        d[off + 2] = ((v ushr 8) and 0xFF).toByte()
        d[off + 3] = (v and 0xFF).toByte()
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        var n = 0
        for (p in parts) n += p.size
        val out = ByteArray(n)
        var off = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, off, p.size)
            off += p.size
        }
        return out
    }
}
