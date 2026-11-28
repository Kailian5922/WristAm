package com.applemusic.android.decrypt

/**
 * Pure-Kotlin MP4 DRM header cleaner matching WristAm's Mp4Cleaner.
 */
internal object Mp4CleanerCore {

    private val CONTAINERS = setOf(
        "moov", "trak", "mdia", "minf", "stbl", "dinf", "udta", "mvex", "edts",
        "sinf", "schi", "meta", "ilst"
    )

    private val DROP = setOf("pssh")

    private val FRAGMENT_DRM_BOXES = setOf("senc", "saiz", "saio", "sdtp", "sgpd", "sbgp")

    fun stripDrmHeaders(data: ByteArray): ByteArray {
        val noPssh = stripPssh(data)
        val noSinf = stripSampleEntryEncryption(noPssh)
        val fixedTrex = normalizeTrex(noSinf)
        return stripFragmentEncryption(fixedTrex)
    }

    fun normalizeTrex(data: ByteArray): ByteArray {
        val moov = Mp4Core.findTop(data, "moov") ?: return data
        val mvex = Mp4Core.find(data, "mvex", moov.bodyStart, moov.bodyEnd) ?: return data
        var out: ByteArray? = null
        var fixed = 0
        for (trex in Mp4Core.boxes(data, mvex.bodyStart, mvex.bodyEnd)) {
            if (trex.type != "trex" || trex.size < 32 || trex.start + 32 > data.size) continue
            val boxStart = trex.start
            val descIdx = be32(data, boxStart + 16)
            val duration = be32(data, boxStart + 20)
            if (descIdx < 1 || duration <= 0) {
                val target = out ?: data.copyOf().also { out = it }
                if (descIdx < 1) {
                    setBoxSize(target, boxStart + 16, 1)
                    fixed++
                }
                if (duration <= 0) {
                    setBoxSize(target, boxStart + 20, 1024)
                    fixed++
                }
            }
        }
        if (fixed == 0) return data
        return out ?: data
    }

    fun stripPssh(data: ByteArray): ByteArray {
        if (data.size < 16) return data
        val top = Mp4Core.boxes(data, 0, data.size)
        var hasPssh = false
        val parts = ArrayList<ByteArray>(top.size)
        for (b in top) {
            if (b.type != "moov") {
                parts.add(data.copyOfRange(b.start, b.bodyEnd))
                continue
            }
            if (countPssh(data, b.bodyStart, b.bodyEnd) == 0) {
                parts.add(data.copyOfRange(b.start, b.bodyEnd))
                continue
            }
            hasPssh = true
            val body = rebuild(data, b.bodyStart, b.bodyEnd)
            parts.add(makeBox("moov", body))
        }
        if (!hasPssh) return data
        return concatList(parts)
    }

    fun stripSampleEntryEncryption(data: ByteArray): ByteArray {
        if (data.size < 16) return data
        val moovBox = Mp4Core.findTop(data, "moov") ?: return data
        val moovSlice = data.copyOfRange(moovBox.start, moovBox.bodyEnd)
        val ascii = String(moovSlice, Charsets.ISO_8859_1)

        val sinfPositions = ArrayList<Int>(4)
        var searchFrom = 0
        while (true) {
            val p = ascii.indexOf("sinf", searchFrom)
            if (p < 0) break
            sinfPositions.add(p)
            searchFrom = p + 1
        }
        if (sinfPositions.isEmpty()) return data

        val ancestors = collectSizeFieldOffsets(moovSlice)

        val chunks = ArrayList<ByteArray>(8)
        var copiedUpTo = 0
        var handled = 0
        var removedTotal = 0

        for (pos in sinfPositions) {
            if (pos < 4) continue
            val sinfSize = be32(moovSlice, pos - 4)
            if (sinfSize < 16) continue
            val sinfStart = pos - 4
            val sinfEnd = sinfStart + sinfSize
            if (sinfEnd > moovSlice.size) continue
            if (pos + 12 > moovSlice.size) continue
            val firstChild = ascii.substring(pos + 8, pos + 12)
            if (firstChild != "frma" && firstChild != "schm") continue

            val h = findSampleEntryStart(ascii, sinfStart)
            if (h < 0 || h < copiedUpTo) continue
            val eSize = be32(moovSlice, h)
            val eEnd = h + eSize
            if (eSize <= sinfSize || eEnd > moovSlice.size) continue

            val frmaPos = ascii.indexOf("frma", pos)
            if (frmaPos < 0 || frmaPos + 8 > sinfEnd) continue
            val orig = ascii.substring(frmaPos + 4, frmaPos + 8)
            if (orig.length != 4) continue

            chunks.add(moovSlice.copyOfRange(copiedUpTo, h))
            val entry = moovSlice.copyOfRange(h, eEnd)
            val rel = sinfStart - h
            val sinfEndInEntry = rel + sinfSize
            val tailLen = maxOf(0, entry.size - sinfEndInEntry)
            val outEntry = ByteArray(entry.size - sinfSize)
            if (tailLen > 0) {
                System.arraycopy(entry, entry.size - tailLen, outEntry, outEntry.size - tailLen, tailLen)
            }
            if (rel > 0) {
                System.arraycopy(entry, 0, outEntry, 0, minOf(rel, outEntry.size))
            }
            for (k in 0 until 4) outEntry[4 + k] = orig[k].code.toByte()
            setBoxSize(outEntry, 0, outEntry.size)
            chunks.add(outEntry)
            copiedUpTo = eEnd
            handled++
            removedTotal += sinfSize
        }

        if (handled == 0) return data
        chunks.add(moovSlice.copyOfRange(copiedUpTo, moovSlice.size))
        val newMoov = concatList(chunks)

        for (off in ancestors) {
            if (off < 0 || off + 4 > newMoov.size) continue
            val old = be32(newMoov, off)
            if (old < 8 + removedTotal) continue
            setBoxSize(newMoov, off, old - removedTotal)
        }

        val out = ByteArray(data.size - moovSlice.size + newMoov.size)
        if (moovBox.start > 0) {
            System.arraycopy(data, 0, out, 0, moovBox.start)
        }
        System.arraycopy(newMoov, 0, out, moovBox.start, newMoov.size)
        val tailStart = moovBox.bodyEnd
        if (tailStart < data.size) {
            System.arraycopy(data, tailStart, out, moovBox.start + newMoov.size, data.size - tailStart)
        }
        return out
    }

    fun stripFragmentEncryption(data: ByteArray): ByteArray {
        if (data.size < 16) return data
        val top = Mp4Core.boxes(data, 0, data.size)
        val parts = ArrayList<ByteArray>(top.size)
        var changed = false

        val mdatHeader = IntArray(top.size) { 8 }
        for (i in top.indices) {
            if (top[i].type != "moof") continue
            val next = top.getOrNull(i + 1)
            if (next != null && next.type == "mdat") {
                mdatHeader[i] = (next.bodyStart - next.start).coerceAtLeast(8)
            }
        }

        for ((bi, b) in top.withIndex()) {
            if (b.type != "moof") {
                parts.add(data.copyOfRange(b.start, b.bodyEnd))
                continue
            }
            val moofKids = Mp4Core.boxes(data, b.bodyStart, b.bodyEnd)
            if (moofKids.isEmpty()) {
                parts.add(data.copyOfRange(b.start, b.bodyEnd))
                continue
            }
            var moofChanged = false
            val moofParts = ArrayList<ByteArray>(moofKids.size)
            for (k in moofKids) {
                if (k.type != "traf") {
                    moofParts.add(data.copyOfRange(k.start, k.bodyEnd))
                    continue
                }
                val trafKids = Mp4Core.boxes(data, k.bodyStart, k.bodyEnd)
                var trafChanged = false
                val trafParts = ArrayList<ByteArray>(trafKids.size)
                for (c in trafKids) {
                    if (FRAGMENT_DRM_BOXES.contains(c.type)) {
                        trafChanged = true
                        continue
                    }
                    trafParts.add(data.copyOfRange(c.start, c.bodyEnd))
                }
                if (trafChanged) {
                    moofChanged = true
                    moofParts.add(makeBox("traf", concatList(trafParts)))
                } else {
                    moofParts.add(data.copyOfRange(k.start, k.bodyEnd))
                }
            }
            if (moofChanged) {
                changed = true
                val newMoof = makeBox("moof", concatList(moofParts))
                val shrinkDelta = b.size - newMoof.size
                val minWant = newMoof.size + mdatHeader[bi]
                retargetTrunDataOffset(newMoof, shrinkDelta, minWant)
                parts.add(newMoof)
            } else {
                parts.add(data.copyOfRange(b.start, b.bodyEnd))
            }
        }

        if (!changed) return data
        return concatList(parts)
    }

    private fun retargetTrunDataOffset(moof: ByteArray, shrinkDelta: Int, minWant: Int): Boolean {
        var fixed = false
        var off = 8
        while (off + 8 <= moof.size) {
            val size = be32(moof, off)
            if (size < 8 || off + size > moof.size) break
            if (String(moof, off + 4, 4, Charsets.ISO_8859_1) == "traf") {
                var c = off + 8
                while (c + 8 <= off + size) {
                    val cs = be32(moof, c)
                    if (cs < 8 || c + cs > off + size) break
                    if (String(moof, c + 4, 4, Charsets.ISO_8859_1) == "trun") {
                        val flags = be32(moof, c + 8) and 0xFFFFFF
                        if (flags and 0x000001 != 0 && c + 20 <= off + size) {
                            val oldOffset = be32(moof, c + 16)
                            val adjusted = oldOffset - shrinkDelta
                            setBoxSize(moof, c + 16, if (adjusted >= minWant) adjusted else minWant)
                            fixed = true
                        }
                    }
                    c += cs
                }
            }
            off += size
        }
        return fixed
    }

    private fun collectSizeFieldOffsets(data: ByteArray): List<Int> {
        val out = ArrayList<Int>(12)
        val moov = findTopLevel(data, "moov") ?: return out
        collectStsdPath(data, moov, out, 0)
        return out
    }

    private fun collectStsdPath(data: ByteArray, boxStart: Int, out: MutableList<Int>, depth: Int): Boolean {
        if (depth > 8) return false
        val size = be32(data, boxStart)
        if (size < 8 || boxStart + size > data.size) return false
        val type = String(data, boxStart + 4, 4, Charsets.ISO_8859_1)
        if (type == "stsd") {
            if (!stsdHasSinf(data, boxStart, size)) return false
            out.add(boxStart)
            return true
        }
        if (type != "moov" && type != "trak" && type != "mdia" && type != "minf" && type != "stbl") {
            return false
        }
        var child = boxStart + 8
        val end = boxStart + size
        while (child + 8 <= end) {
            val cs = be32(data, child)
            if (cs < 8 || child + cs > end) break
            if (collectStsdPath(data, child, out, depth + 1)) {
                out.add(boxStart)
                return true
            }
            child += cs
        }
        return false
    }

    private fun stsdHasSinf(data: ByteArray, stsdStart: Int, stsdSize: Int): Boolean {
        val end = stsdStart + stsdSize
        var p = stsdStart + 16
        var guard = 0
        while (p + 8 <= end && guard < 16) {
            val es = be32(data, p)
            if (es < 8 || p + es > end) break
            val et = String(data, p + 4, 4, Charsets.ISO_8859_1)
            if (et == "enca" || et == "enct") {
                val entryEnd = minOf(p + es, data.size)
                var i = p + 8
                while (i + 4 <= entryEnd) {
                    if (data[i] == 's'.code.toByte() && data[i + 1] == 'i'.code.toByte() &&
                        data[i + 2] == 'n'.code.toByte() && data[i + 3] == 'f'.code.toByte()
                    ) {
                        return true
                    }
                    i++
                }
            }
            p += es
            guard++
        }
        return false
    }

    private fun findTopLevel(data: ByteArray, type: String): Int? {
        var off = 0
        while (off + 8 <= data.size) {
            val size = be32(data, off)
            if (size < 8 || off + size > data.size) return null
            val t = String(data, off + 4, 4, Charsets.ISO_8859_1)
            if (t == type) return off
            off += size
        }
        return null
    }

    private fun findSampleEntryStart(ascii: String, sinfStart: Int): Int {
        var best = -1
        var bestSize = Int.MAX_VALUE
        for (typeTag in listOf("enca", "enct")) {
            var from = 0
            while (true) {
                val typePos = ascii.indexOf(typeTag, from)
                if (typePos < 0) break
                from = typePos + 1
                if (typePos < 4) continue
                val h = typePos - 4
                val size = be32b(ascii, h)
                if (size < 16) continue
                val end = h + size
                if (end < sinfStart + 4) continue
                if (h > sinfStart) continue
                if (typePos + 4 > end) continue
                if (size < bestSize) {
                    best = h
                    bestSize = size
                }
            }
        }
        return best
    }

    private fun be32b(s: String, off: Int): Int {
        if (off < 0 || off + 4 > s.length) return -1
        return ((s[off].code and 0xFF) shl 24) or
            ((s[off + 1].code and 0xFF) shl 16) or
            ((s[off + 2].code and 0xFF) shl 8) or
            (s[off + 3].code and 0xFF)
    }

    private fun be32(d: ByteArray, off: Int): Int {
        if (off < 0 || off + 4 > d.size) return -1
        return ((d[off].toInt() and 0xFF) shl 24) or
            ((d[off + 1].toInt() and 0xFF) shl 16) or
            ((d[off + 2].toInt() and 0xFF) shl 8) or
            (d[off + 3].toInt() and 0xFF)
    }

    private fun setBoxSize(box: ByteArray, offset: Int, size: Int) {
        box[offset] = ((size ushr 24) and 0xFF).toByte()
        box[offset + 1] = ((size ushr 16) and 0xFF).toByte()
        box[offset + 2] = ((size ushr 8) and 0xFF).toByte()
        box[offset + 3] = (size and 0xFF).toByte()
    }

    private fun countPssh(data: ByteArray, start: Int, end: Int): Int {
        var n = 0
        for (b in Mp4Core.boxes(data, start, end)) {
            if (b.type == "pssh") {
                n++
            } else if (CONTAINERS.contains(b.type)) {
                n += countPssh(data, b.bodyStart, b.bodyEnd)
            }
        }
        return n
    }

    private fun rebuild(data: ByteArray, start: Int, end: Int): ByteArray {
        val parts = ArrayList<ByteArray>(8)
        for (b in Mp4Core.boxes(data, start, end)) {
            if (DROP.contains(b.type)) continue
            if (CONTAINERS.contains(b.type)) {
                parts.add(makeBox(b.type, rebuild(data, b.bodyStart, b.bodyEnd)))
            } else {
                parts.add(data.copyOfRange(b.start, b.bodyEnd))
            }
        }
        return concatList(parts)
    }

    private fun makeBox(type: String, payload: ByteArray): ByteArray {
        val out = ByteArray(payload.size + 8)
        setBoxSize(out, 0, out.size)
        for (i in 0 until 4) out[4 + i] = (type[i].code and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    private fun concatList(parts: List<ByteArray>): ByteArray {
        var total = 0
        for (p in parts) total += p.size
        val out = ByteArray(total)
        var off = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, off, p.size)
            off += p.size
        }
        return out
    }

    fun normalizeFtyp(data: ByteArray) {
        if (data.size < 16) return
        if (!(data[4] == 'f'.code.toByte() && data[5] == 't'.code.toByte() &&
                data[6] == 'y'.code.toByte() && data[7] == 'p'.code.toByte())
        ) {
            return
        }
        val size = Mp4Core.u32(data, 0)
        if (size < 16 || size > data.size) return
        if (data[8] == 'm'.code.toByte() && data[9] == 'p'.code.toByte() &&
            data[10] == '4'.code.toByte()
        ) {
            data[8] = 'i'.code.toByte()
            data[9] = 's'.code.toByte()
            data[10] = 'o'.code.toByte()
            data[11] = '5'.code.toByte()
        }
        var off = 16
        while (off + 4 <= size) {
            if (data[off] == 'm'.code.toByte() && data[off + 1] == 'p'.code.toByte() &&
                data[off + 2] == '4'.code.toByte()
            ) {
                when (data[off + 3]) {
                    '1'.code.toByte() -> {
                        data[off] = 'i'.code.toByte()
                        data[off + 1] = 's'.code.toByte()
                        data[off + 2] = 'o'.code.toByte()
                        data[off + 3] = '5'.code.toByte()
                    }
                    '2'.code.toByte() -> {
                        data[off] = 'i'.code.toByte()
                        data[off + 1] = 's'.code.toByte()
                        data[off + 2] = 'o'.code.toByte()
                        data[off + 3] = 'm'.code.toByte()
                    }
                }
            }
            off += 4
        }
    }
}
