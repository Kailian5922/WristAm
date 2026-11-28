package com.applemusic.android.decrypt

import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

internal class SubSampleCore(
    val clear: Int,
    val encrypted: Int
)

internal class FragmentInfoCore {
    val sizes = ArrayList<Int>()
    val ivs = ArrayList<ByteArray>()
    val subsamples = ArrayList<List<SubSampleCore>>()
    var dataOffset = 0
    var moofStart = 0
}

internal class DecryptStatsCore {
    var fragments = 0
    var samples = 0
    var bytes = 0L
}

/**
 * Pure-Kotlin CENC (ISO/IEC 23001-7) decryptor matching WristAm's CencDecryptor.
 */
internal object CencDecryptorCore {

    private val decryptExecutor = Executors.newFixedThreadPool(8) { runnable ->
        Thread(runnable, "cenc-decrypt-core").apply { isDaemon = true }
    }

    fun parseFragment(buf: ByteArray, moofStart: Int): FragmentInfoCore? {
        val moof = Mp4Core.find(buf, "moof", moofStart, buf.size) ?: return null
        if (moof.start != moofStart) return null
        val traf = Mp4Core.find(buf, "traf", moof.bodyStart, moof.bodyEnd) ?: return null

        var defaultSampleSize = findTrexDefaultSampleSize(buf)
        Mp4Core.find(buf, "tfhd", traf.bodyStart, traf.bodyEnd)?.let { tfhd ->
            if (tfhd.bodyStart + 8 <= tfhd.bodyEnd) {
                val tfFlags = (Mp4Core.u32(buf, tfhd.bodyStart) and 0xFFFFFFL).toInt()
                var fp = tfhd.bodyStart + 8
                if (tfFlags and 0x000001 != 0) fp += 8
                if (tfFlags and 0x000002 != 0) fp += 4
                if (tfFlags and 0x000008 != 0) fp += 4
                if (tfFlags and 0x000010 != 0 && fp + 4 <= tfhd.bodyEnd) {
                    defaultSampleSize = Mp4Core.u32(buf, fp).toInt()
                }
            }
        }

        val trun = Mp4Core.find(buf, "trun", traf.bodyStart, traf.bodyEnd) ?: return null
        val info = FragmentInfoCore()
        info.moofStart = moof.start

        val tOff = trun.bodyStart
        if (tOff + 8 > trun.bodyEnd) return null
        val tFlags = (Mp4Core.u32(buf, tOff) and 0xFFFFFFL).toInt()
        var p = tOff + 4
        val sampleCountLong = Mp4Core.u32(buf, p)
        if (sampleCountLong > 2_000_000L) return null
        val sampleCount = sampleCountLong.toInt()
        p += 4

        var dataOffsetRel = -1
        if (tFlags and 0x000001 != 0) {
            if (p + 4 > trun.bodyEnd) return null
            dataOffsetRel = Mp4Core.i32(buf, p)
            p += 4
        }
        if (tFlags and 0x000004 != 0) {
            if (p + 4 > trun.bodyEnd) return null
            p += 4
        }

        val perEntryBytes = (if (tFlags and 0x000100 != 0) 4 else 0) +
            (if (tFlags and 0x000200 != 0) 4 else 0) +
            (if (tFlags and 0x000400 != 0) 4 else 0) +
            (if (tFlags and 0x000800 != 0) 4 else 0)
        if (perEntryBytes > 0 && sampleCount.toLong() * perEntryBytes > (trun.bodyEnd - p).toLong()) {
            return null
        }

        val sizes = ArrayList<Int>(sampleCount.coerceAtMost(16_384))
        for (i in 0 until sampleCount) {
            var size = defaultSampleSize
            if (tFlags and 0x000100 != 0) p += 4
            if (tFlags and 0x000200 != 0) {
                if (p + 4 > trun.bodyEnd) break
                size = Mp4Core.u32(buf, p).toInt()
                p += 4
            }
            if (tFlags and 0x000400 != 0) p += 4
            if (tFlags and 0x000800 != 0) p += 4
            sizes.add(size)
        }
        info.sizes.addAll(sizes)

        val senc = Mp4Core.find(buf, "senc", traf.bodyStart, traf.bodyEnd) ?: return null
        val sOff = senc.bodyStart
        if (sOff + 8 > senc.bodyEnd) return null
        val sFlags = (Mp4Core.u32(buf, sOff) and 0xFFFFFFL).toInt()
        var sp = sOff + 4
        val sencCountLong = Mp4Core.u32(buf, sp)
        if (sencCountLong > 2_000_000L) return null
        val sencCount = sencCountLong.toInt()
        sp += 4

        val hasSubsample = (sFlags and 0x000002) != 0
        val ivSize: Int = if (hasSubsample) {
            tencIvSize(buf)
        } else {
            val per = if (sencCount > 0) (senc.bodyEnd - sp) / sencCount else 0
            if (per == 8 || per == 16) per else tencIvSize(buf)
        }

        for (i in 0 until sencCount) {
            if (sp + ivSize > senc.bodyEnd) break
            val iv = ByteArray(16)
            System.arraycopy(buf, sp, iv, 0, ivSize)
            sp += ivSize
            val subs = ArrayList<SubSampleCore>()
            if (hasSubsample && sp + 2 <= senc.bodyEnd) {
                val n = Mp4Core.u16(buf, sp)
                sp += 2
                for (k in 0 until n) {
                    if (sp + 6 > senc.bodyEnd) break
                    val clear = Mp4Core.u16(buf, sp)
                    val encLong = Mp4Core.u32(buf, sp + 2)
                    val encrypted = if (encLong > Int.MAX_VALUE) 0 else encLong.toInt()
                    sp += 6
                    subs.add(SubSampleCore(clear, encrypted))
                }
            }
            info.ivs.add(iv)
            info.subsamples.add(subs)
        }

        info.dataOffset = if (dataOffsetRel >= 0) {
            moof.start + dataOffsetRel
        } else {
            val mdat = Mp4Core.find(buf, "mdat", moof.bodyEnd, buf.size)
            mdat?.bodyStart ?: moof.bodyEnd
        }
        return info
    }

    fun decryptFragment(
        key: ByteArray,
        buf: ByteArray,
        info: FragmentInfoCore,
        workers: Int = 4
    ): Long {
        var cursor = info.dataOffset
        val n = minOf(info.sizes.size, info.ivs.size)
        var total = 0L

        class Job(val offset: Int, val encLen: Int, val iv: ByteArray)

        val jobs = ArrayList<Job>(n)
        for (i in 0 until n) {
            val size = info.sizes[i]
            if (size <= 0) continue
            if (cursor < 0 || size > buf.size - cursor) break
            val iv = expandIv(info.ivs[i])
            val subs = info.subsamples.getOrNull(i) ?: emptyList()
            if (subs.isEmpty()) {
                jobs.add(Job(cursor, size, iv))
            } else {
                var inner = cursor
                var consumed = 0
                val sampleEnd = cursor + size
                for (ss in subs) {
                    val clear = ss.clear.coerceAtLeast(0)
                    val enc = ss.encrypted.coerceAtLeast(0)
                    if (clear > sampleEnd - inner) break
                    val encStart = inner + clear
                    val clampedEnc = enc.coerceAtMost(sampleEnd - encStart)
                    if (clampedEnc > 0) {
                        jobs.add(Job(encStart, clampedEnc, iv))
                    }
                    inner = encStart + clampedEnc
                    consumed = inner - cursor
                }
                if (consumed < size && inner < sampleEnd) {
                    jobs.add(Job(inner, sampleEnd - inner, iv))
                }
            }
            cursor += size
        }

        if (jobs.isEmpty()) return 0

        val activeWorkers = minOf(workers.coerceIn(1, 8), jobs.size)
        if (activeWorkers == 1) {
            val decryptor = AesCtrCore.Decryptor(key)
            for (job in jobs) {
                val plain = decryptor.decrypt(job.iv, buf, job.offset, job.encLen)
                System.arraycopy(plain, 0, buf, job.offset, plain.size)
                total += job.encLen.toLong()
            }
            return total
        }

        val chunk = (jobs.size + activeWorkers - 1) / activeWorkers
        val futures = ArrayList<Future<*>>(activeWorkers)
        for (w in 0 until activeWorkers) {
            val from = w * chunk
            if (from >= jobs.size) break
            val to = minOf(from + chunk, jobs.size)
            futures.add(decryptExecutor.submit {
                val decryptor = AesCtrCore.Decryptor(key)
                for (j in from until to) {
                    val job = jobs[j]
                    val plain = decryptor.decrypt(job.iv, buf, job.offset, job.encLen)
                    System.arraycopy(plain, 0, buf, job.offset, plain.size)
                }
            })
        }
        try {
            for (future in futures) future.get(60, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            futures.forEach { it.cancel(true) }
            Thread.currentThread().interrupt()
            throw RuntimeException("CENC decrypt interrupted", e)
        } catch (e: Exception) {
            futures.forEach { it.cancel(true) }
            val cause = e.cause ?: e
            throw RuntimeException("CENC decrypt failed: ${cause.message}", cause)
        }
        for (j in jobs) total += j.encLen.toLong()
        return total
    }

    fun decryptWholeFile(key: ByteArray, buf: ByteArray, workers: Int = 4): DecryptStatsCore {
        val stats = DecryptStatsCore()
        val top = Mp4Core.boxes(buf, 0, buf.size)
        for (b in top) {
            if (b.type != "moof") continue
            val info = parseFragment(buf, b.start) ?: continue
            val bytes = decryptFragment(key, buf, info, workers)
            stats.fragments++
            stats.samples += info.sizes.size
            stats.bytes += bytes
        }
        return stats
    }

    private fun findTrexDefaultSampleSize(buf: ByteArray): Int {
        val moov = Mp4Core.findTop(buf, "moov") ?: return 0
        val mvex = Mp4Core.find(buf, "mvex", moov.bodyStart, moov.bodyEnd) ?: return 0
        val trex = Mp4Core.find(buf, "trex", mvex.bodyStart, mvex.bodyEnd) ?: return 0
        if (trex.bodyStart + 20 > trex.bodyEnd) return 0
        return Mp4Core.u32(buf, trex.bodyStart + 16).toInt()
    }

    private fun tencIvSize(buf: ByteArray): Int {
        val moov = Mp4Core.findTop(buf, "moov") ?: return 8
        val end = moov.bodyEnd
        var i = moov.bodyStart
        while (i + 12 <= end) {
            if (buf[i] == 't'.code.toByte() && buf[i + 1] == 'e'.code.toByte() &&
                buf[i + 2] == 'n'.code.toByte() && buf[i + 3] == 'c'.code.toByte()
            ) {
                val body = i + 4
                if (body + 8 <= end) {
                    val size = buf[body + 7].toInt() and 0xFF
                    if (size == 8 || size == 16) return size
                }
            }
            i++
        }
        return 8
    }

    fun expandIv(iv: ByteArray): ByteArray {
        val out = ByteArray(16)
        System.arraycopy(iv, 0, out, 0, minOf(8, iv.size))
        return out
    }
}
