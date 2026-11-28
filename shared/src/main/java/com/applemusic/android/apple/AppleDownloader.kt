package com.applemusic.android.apple

import com.applemusic.android.decrypt.NativeSongDecryptor
import com.applemusic.android.drm.KeyFetcher
import com.applemusic.android.drm.MediaDrmKeyFetcher
import com.applemusic.android.drm.WvdKeyFetcher
import com.applemusic.android.hls.HlsByteRange
import com.applemusic.android.hls.HlsMediaInfo
import com.applemusic.android.hls.HlsParser
import com.applemusic.android.net.Http
import com.applemusic.android.util.ByteOps
import com.applemusic.android.util.Logx
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Apple Music 下载器（并行流式流水线）。
 *
 *   ① getWebPlayback          取资产清单（flavor 挑一条）
 *   ② downloadText(m3u8)      并行预取/复用缓存的 licenseServer（冷缓存零串行 RTT，热缓存 0 请求）
 *   ③ fetchKey ∥ downloadMedia Widevine license 交换与 HLS Range 分片直写 FileChannel 双路并发，
 *                             彻底消除 10~20 MB JVM 整曲 ByteArray 堆分配与临时文件二次落盘
 *   ④ NativeSongDecryptor     Rust JNI 原地并行 CENC AES-128-CTR 解密 + 去 DRM + 重封装 + 原子落盘
 */
object AppleDownloader {

    private const val TAG = "AppleDownloader"
    private const val LICENSE_SERVER_CACHE_TTL_MS = 30L * 60_000L

    enum class Stage { RESOLVING, LICENSING, DOWNLOADING, DECRYPTING, WRITING, DONE, FAILED }

    class Result {
        var ok = false
        var filePath = ""
        var message = ""
        var bytes = 0
        var keyHex = ""
    }

    private data class CachedLicenseServer(
        val storefront: String,
        val url: String,
        val fetchedAtMs: Long
    )

    private val auxThreadSeq = AtomicInteger(0)

    private fun lowerBackgroundThreadPriority() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        } catch (_: Throwable) {
            try {
                Thread.currentThread().priority = Thread.MIN_PRIORITY
            } catch (_: Throwable) {
            }
        }
    }

    /** 轻量后台并行池：用于并发拉取 getPlayAssets 与 Widevine license 交换（始终后台优先级，不抢占音频解码）。 */
    private val pipelineExecutor = Executors.newCachedThreadPool { runnable ->
        Thread({
            lowerBackgroundThreadPriority()
            runnable.run()
        }, "am-pipe-${auxThreadSeq.incrementAndGet()}").apply { isDaemon = true }
    }

    @Volatile
    private var cachedLicenseServer: CachedLicenseServer? = null

    /** 并发分片下载的并发度（1 = 整段单请求）。 */
    @Volatile
    var parallelChunks = 4

    /** license 交换用哪条路：优先内置 WVD（无需 MediaDrm streaming 限制），失败回落系统 MediaDrm。 */
    @Volatile
    var useBuiltinCdmFirst = true

    /** 最近一次实际使用的密钥获取方式（界面显示用）。 */
    @Volatile
    var lastKeySource = ""

    /** 清空 licenseServer 会话缓存（账号切换或测试重置时调用）。 */
    fun clearLicenseServerCache() {
        cachedLicenseServer = null
    }

    private fun getCachedLicenseServer(storefront: String): String? {
        val entry = cachedLicenseServer ?: return null
        if (entry.storefront != storefront) return null
        val age = System.currentTimeMillis() - entry.fetchedAtMs
        if (age < 0L || age > LICENSE_SERVER_CACHE_TTL_MS) return null
        return entry.url
    }

    private fun rememberLicenseServer(storefront: String, url: String) {
        if (url.isNotEmpty()) {
            cachedLicenseServer = CachedLicenseServer(
                storefront = storefront,
                url = url,
                fetchedAtMs = System.currentTimeMillis()
            )
        }
    }

    /**
     * 下载并解密一首歌。
     */
    fun downloadSong(
        api: AppleApi,
        songId: String,
        isLibrary: Boolean,
        outPath: String,
        onProgress: ((Stage, Int, String) -> Unit)? = null
    ): Result {
        val res = Result()
        val lastPct = AtomicInteger(-1)
        val report: (Stage, Int, String) -> Unit = { s, p, n ->
            val clamped = p.coerceIn(0, 100)
            if (s == Stage.FAILED || s == Stage.DONE) {
                onProgress?.invoke(s, clamped, n)
            } else {
                // 保证同一首歌进度单调递增，避免多线程并发导致进度条倒退闪烁
                var prev = lastPct.get()
                while (clamped > prev && !lastPct.compareAndSet(prev, clamped)) {
                    prev = lastPct.get()
                }
                if (clamped >= prev) {
                    onProgress?.invoke(s, clamped, n)
                }
            }
        }
        val encTmpPath = "$outPath.enc.part"
        val encFullTmpPath = "$outPath.enc.full.part"
        var licenseServerFuture: Future<String>? = null
        var keyFuture: Future<ByteArray>? = null

        try {
            checkNotInterrupted()
            // ① 拿播放资产
            report(Stage.RESOLVING, 2, "解析播放地址")
            val wb = api.getWebPlayback(songId, isLibrary)
            val target = pickAsset(wb.assets)
            if (target == null || target.url.isEmpty()) {
                throw RuntimeException("该歌曲没有可用的音频资源（可能需要订阅）")
            }
            val catalogId = if (wb.songId.isNotEmpty()) wb.songId else songId
            val storefront = api.effectiveStorefront()
            Logx.i(TAG, "asset flavor=${target.flavor} libraryId=$songId catalogId=$catalogId")

            checkNotInterrupted()
            // ② 拉取子清单（m3u8）；若 licenseServer 未命中缓存，则并行预取 getPlayAssets 隐藏串行 RTT
            report(Stage.RESOLVING, 6, "解析音频清单")
            val cachedServer = getCachedLicenseServer(storefront)
            val usedCachedServer = cachedServer != null
            if (!usedCachedServer) {
                licenseServerFuture = pipelineExecutor.submit(Callable {
                    runCatching { api.getPlayAssets(catalogId).keyServerUrl }.getOrDefault("")
                })
            }

            val subText = api.downloadText(target.url)
            val media = HlsParser.parseMedia(subText, target.url)
            if (media.keyUri.isEmpty()) throw RuntimeException("清单里没有密钥信息")
            Logx.i(
                TAG,
                "子清单: method=${media.keyMethod} init=${media.initUri} segs=${media.segments.size} " +
                    "kid=${com.applemusic.android.drm.Pssh.kidHex(media.keyUri)}"
            )

            checkNotInterrupted()
            // ③ ∥ ④ Widevine 取密钥与分片音频流式写盘双路并行（任一失败立即联动中止另一路）
            report(Stage.DOWNLOADING, 14, "下载音频数据")
            val abortDownload = AtomicBoolean(false)
            val keyFailure = AtomicReference<Throwable?>(null)
            val lsFutureRef = licenseServerFuture

            keyFuture = pipelineExecutor.submit(Callable {
                try {
                    val resolvedServer = if (usedCachedServer) {
                        cachedServer!!
                    } else {
                        val fetched = try {
                            lsFutureRef?.get().orEmpty()
                        } catch (ee: ExecutionException) {
                            Logx.w(TAG, "getPlayAssets 并行获取异常，回退默认地址: ${ee.cause?.message}")
                            ""
                        }
                        if (fetched.isNotEmpty()) rememberLicenseServer(storefront, fetched)
                        fetched
                    }
                    try {
                        fetchKey(api, catalogId, media.keyUri, resolvedServer)
                    } catch (firstErr: Throwable) {
                        if (firstErr is InterruptedException) throw firstErr
                        if (!usedCachedServer) throw firstErr
                        // 若缓存的 licenseServer 失效，清缓存后实时刷新一次再重试
                        Logx.w(TAG, "缓存的 licenseServer 取钥失败，刷新 getPlayAssets 后重试: ${firstErr.message}")
                        clearLicenseServerCache()
                        val freshServer = runCatching { api.getPlayAssets(catalogId).keyServerUrl }.getOrDefault("")
                        if (freshServer.isNotEmpty()) rememberLicenseServer(storefront, freshServer)
                        if (freshServer.isNotEmpty() && freshServer != resolvedServer) {
                            fetchKey(api, catalogId, media.keyUri, freshServer)
                        } else {
                            throw firstErr
                        }
                    }
                } catch (t: Throwable) {
                    keyFailure.compareAndSet(null, t)
                    abortDownload.set(true)
                    throw t
                }
            })

            val mediaUrl = HlsParser.absolute(media.baseUrl, media.mediaUri)
            val totalLen = totalLength(media)
            val decRes = try {
                try {
                    downloadMediaToFile(
                        url = mediaUrl,
                        headers = api.mediaHeaders(),
                        media = media,
                        totalLen = totalLen,
                        destFile = File(encTmpPath),
                        fullFallbackFile = File(encFullTmpPath),
                        abortFlag = abortDownload
                    ) { p ->
                        report(Stage.DOWNLOADING, 14 + (p * 66f).toInt(), "下载音频数据")
                    }
                } catch (dlErr: Throwable) {
                    keyFuture.cancel(true)
                    val kErr = keyFailure.get()
                    if (kErr != null && dlErr is Http.RequestAbortedException) {
                        throw kErr
                    }
                    if (kErr != null && dlErr !is InterruptedException) {
                        throw kErr
                    }
                    throw dlErr
                }

                checkNotInterrupted()
                if (!keyFuture.isDone) {
                    report(Stage.LICENSING, 80, "获取解密密钥")
                }
                val key = try {
                    keyFuture.get()
                } catch (ee: ExecutionException) {
                    throw (ee.cause ?: ee)
                }
                res.keyHex = ByteOps.toHex(key)
                Logx.i(TAG, "content key = ${res.keyHex}")

                checkNotInterrupted()
                // ⑤~⑥ Rust JNI 原地并行解密 + 清 DRM 残留 + 重封装成普通 MP4 + ftyp 归一化 + 原子落盘
                // 限制 2 线程解密并维持后台优先级，为手表 4 核 SoC 留出音频解码与 UI 余量，避免播放期间预载/下载导致声音卡顿
                report(Stage.DECRYPTING, 84, "解密音频数据")
                report(Stage.WRITING, 88, "解密并封装音频")
                lowerBackgroundThreadPriority()
                NativeSongDecryptor.decryptSongFile(
                    keyHex = res.keyHex,
                    inputPath = encTmpPath,
                    outputPath = outPath,
                    workers = 2,
                    remux = true
                )
            } finally {
                try {
                    File(encTmpPath).delete()
                } catch (_: Throwable) {
                }
                try {
                    File(encFullTmpPath).delete()
                } catch (_: Throwable) {
                }
            }
            Logx.i(
                TAG,
                "解密封装完成(${decRes.engine}): fragments=${decRes.fragments} samples=${decRes.samples} " +
                    "decBytes=${decRes.decryptedBytes} outBytes=${decRes.outputBytes} remux=${decRes.remuxed}"
            )
            report(Stage.WRITING, 100, "准备就绪")

            res.ok = true
            res.filePath = outPath
            res.bytes = decRes.outputBytes
            res.message = "frags=${decRes.fragments} samples=${decRes.samples} decBytes=${decRes.decryptedBytes} " +
                "key-source=$lastKeySource remux=${decRes.remuxed} engine=${decRes.engine}"
            report(Stage.DONE, 100, "完成")
            Logx.i(TAG, "已写出 $outPath (${decRes.outputBytes} bytes, remux=${decRes.remuxed}, engine=${decRes.engine})")
        } catch (e: Throwable) {
            licenseServerFuture?.cancel(true)
            keyFuture?.cancel(true)
            val msg = e.message ?: e.toString()
            res.ok = false
            res.message = msg
            report(Stage.FAILED, 0, msg)
            if (e is InterruptedException) {
                Thread.currentThread().interrupt()
                Logx.i(TAG, "downloadSong cancelled: $songId")
            } else {
                Logx.e(TAG, "downloadSong failed: $msg", e)
            }
            try {
                File("$outPath.part").delete()
            } catch (_: Throwable) {
            }
            try {
                File(encTmpPath).delete()
            } catch (_: Throwable) {
            }
            try {
                File(encFullTmpPath).delete()
            } catch (_: Throwable) {
            }
        }
        return res
    }

    private fun checkNotInterrupted() {
        if (Thread.currentThread().isInterrupted) {
            throw InterruptedException("下载已取消")
        }
    }

    /** 从 assets 里挑 256kbps 的 aac-web（28:ctrp256），退而求其次选任意 256 / 第一条。 */
    fun pickAsset(assets: List<AppleAsset>): AppleAsset? {
        if (assets.isEmpty()) return null
        assets.firstOrNull { it.flavor.contains("ctrp256") }?.let { return it }
        assets.firstOrNull { it.flavor.contains("256") }?.let { return it }
        return assets[0]
    }

    /**
     * 走 Widevine 取 content key：优先内置 WVD，失败再回落系统 MediaDrm。
     * License POST 严格检查 HTTP 2xx，遇到 401 自动刷新开发者令牌并重试一次。
     */
    private fun fetchKey(api: AppleApi, catalogId: String, keyUri: String, licenseServer: String): ByteArray {
        val targetUrl = licenseServer.ifEmpty { com.applemusic.android.drm.DEFAULT_LICENSE_SERVER }
        val post: (String) -> String = { body ->
            api.ensureReady()
            var r = Http.request(
                url = targetUrl,
                method = "POST",
                headers = api.licenseHeaders(),
                body = body.toByteArray(Charsets.UTF_8),
                connectTimeoutMs = 15000,
                readTimeoutMs = 30000
            )
            if (r.code == 401) {
                Logx.w(TAG, "license HTTP 401，刷新 developer token 后重试")
                api.refreshDeveloperToken(force = true)
                r = Http.request(
                    url = targetUrl,
                    method = "POST",
                    headers = api.licenseHeaders(),
                    body = body.toByteArray(Charsets.UTF_8),
                    connectTimeoutMs = 15000,
                    readTimeoutMs = 30000
                )
            }
            Logx.i(TAG, "license http=${r.code} len=${r.body.size}")
            if (r.code !in 200..299) {
                throw RuntimeException("License 服务器拒绝 (HTTP ${r.code}): ${r.text.take(120)}")
            }
            r.text
        }
        val mediaDrm: KeyFetcher = MediaDrmKeyFetcher(post)
        val wvd: KeyFetcher = WvdKeyFetcher(post)
        val order: List<KeyFetcher> =
            if (useBuiltinCdmFirst) listOf(wvd, mediaDrm) else listOf(mediaDrm, wvd)

        var lastError: Throwable? = null
        for (f in order) {
            checkNotInterrupted()
            try {
                val key = f.fetchKey(keyUri, catalogId, licenseServer)
                lastKeySource = f.name
                return key
            } catch (t: Throwable) {
                if (t is InterruptedException) throw t
                lastError = t
                Logx.w(TAG, "密钥获取失败（${f.name}）：${t.message}")
            }
        }
        throw RuntimeException("密钥获取失败：${lastError?.message ?: "未知原因"}", lastError)
    }

    /** 计算整段媒体的总长度（init + 全部分片）。 */
    fun totalLength(media: HlsMediaInfo): Int {
        var max = media.initRange.offset + media.initRange.length
        for (s in media.segments) {
            val end = s.offset + s.length
            if (end > max) max = end
        }
        return max
    }

    private fun rangesCover(init: HlsByteRange, segs: List<HlsByteRange>, totalLen: Int): Boolean {
        if (totalLen <= 0) return false
        var expect = init.offset + init.length
        for (seg in segs) {
            if (seg.length <= 0) return false
            if (seg.offset != expect) return false
            expect = seg.offset + seg.length
        }
        return expect == totalLen
    }

    private fun writeAllAt(channel: FileChannel, buffer: ByteArray, offset: Int, length: Int, filePos: Long) {
        val bb = ByteBuffer.wrap(buffer, offset, length)
        var pos = filePos
        while (bb.hasRemaining()) {
            val written = channel.write(bb, pos)
            if (written <= 0) throw IOException("FileChannel 写入失败: written=$written pos=$pos")
            pos += written
        }
    }

    /**
     * 流式下载整段媒体直写到 [destFile]（零 JVM 整曲 ByteArray 堆分配）：
     * - 支持 HLS Range 并发分片无锁定位写入（`FileChannel.write(bb, pos)`）；
     * - 严格校验 HTTP 206 与分片字节长度，绝不产出零填充损坏音频；
     * - 若 CDN 对 Range 返回完整 HTTP 200 文件则直接复用（并发期间写入独立临时文件后原子替换）。
     */
    internal fun downloadMediaToFile(
        url: String,
        headers: Map<String, String>,
        media: HlsMediaInfo,
        totalLen: Int,
        destFile: File,
        fullFallbackFile: File = File("${destFile.absolutePath}.full"),
        abortFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: (Float) -> Unit
    ): Long {
        destFile.parentFile?.mkdirs()
        val segs = media.segments
        val distinctUris = segs.any { it.uri.isNotEmpty() && it.uri != media.mediaUri }
        if (parallelChunks <= 1 || segs.size <= 1 || distinctUris || !rangesCover(media.initRange, segs, totalLen)) {
            Logx.i(TAG, "downloadMediaToFile: 回退整段单请求流式直写")
            onProgress(0.03f)
            return downloadWholeToFile(url, headers, totalLen, destFile, abortFlag, onProgress)
        }

        val counter = AtomicInteger(0)
        val doneBytes = AtomicLong(0L)
        val failed = AtomicBoolean(false)
        val fullFileClaimed = AtomicBoolean(false)
        val fullFileReady = AtomicBoolean(false)
        val fullFileSize = AtomicLong(0L)

        RandomAccessFile(destFile, "rw").use { raf ->
            raf.setLength(totalLen.toLong())
            val channel = raf.channel

            // 先拉取 init segment（同时探测 CDN 是否支持 Range 206）
            val initLen = media.initRange.length
            if (initLen > 0) {
                checkNotInterrupted()
                if (abortFlag.get()) throw Http.RequestAbortedException("下载已中止")

                var initGot200 = false
                var initWritePos = media.initRange.offset.toLong()
                val initSink = object : Http.ByteSink {
                    override fun onStart(code: Int, contentLength: Long, headers: Map<String, List<String>>): Boolean {
                        return when (code) {
                            200 -> {
                                if (contentLength > 0L && contentLength != totalLen.toLong()) {
                                    false
                                } else {
                                    initGot200 = true
                                    initWritePos = 0L
                                    true
                                }
                            }
                            206 -> {
                                initGot200 = false
                                initWritePos = media.initRange.offset.toLong()
                                true
                            }
                            else -> false
                        }
                    }

                    override fun write(buffer: ByteArray, offset: Int, length: Int) {
                        val maxEnd = if (initGot200) totalLen.toLong() else media.initRange.offset.toLong() + initLen.toLong()
                        if (initWritePos + length > maxEnd) {
                            throw IOException("init 分片超出预期长度: pos=$initWritePos len=$length limit=$maxEnd")
                        }
                        writeAllAt(channel, buffer, offset, length, initWritePos)
                        initWritePos += length
                    }

                    override fun onRetryReset() {
                        initWritePos = if (initGot200) 0L else media.initRange.offset.toLong()
                    }
                }

                val initRes = Http.streamGet(
                    url = url,
                    headers = headers,
                    rangeStart = media.initRange.offset,
                    rangeEnd = media.initRange.offset + initLen - 1,
                    readTimeoutMs = 60000,
                    sink = initSink,
                    abortCheck = { abortFlag.get() },
                    onBytesRead = { read, total ->
                        if (total > initLen * 2L || read > initLen * 2L) {
                            val denom = if (total > 0L) total.toFloat() else totalLen.toFloat()
                            if (denom > 0f) {
                                onProgress((read.toFloat() / denom).coerceIn(0.02f, 0.99f))
                            }
                        }
                    }
                )
                if (initRes.code == 200 && initRes.bytesWritten == totalLen.toLong()) {
                    // CDN 直接返回整首歌，已流式写满 destFile，无需再并发拉取分片
                    raf.setLength(initRes.bytesWritten)
                    onProgress(1f)
                    return initRes.bytesWritten
                }
                if (initRes.code != 206 || initRes.bytesWritten != initLen.toLong()) {
                    throw IOException(
                        "init 分片不完整: http=${initRes.code}, expected=$initLen, actual=${initRes.bytesWritten}"
                    )
                }
                val d = doneBytes.addAndGet(initLen.toLong())
                onProgress(minOf(1f, d.toFloat() / totalLen))
            }

            val effectiveParallel = if (com.applemusic.android.player.PlaybackEngine.isPlaying()) {
                minOf(parallelChunks, 2)
            } else {
                parallelChunks
            }
            val workers = minOf(effectiveParallel, segs.size)
            val threads = ArrayList<Thread>(workers)
            val errors = Collections.synchronizedList(ArrayList<Throwable>())

            for (w in 0 until workers) {
                val t = Thread({
                    lowerBackgroundThreadPriority()
                    while (!failed.get() && !abortFlag.get() && !Thread.currentThread().isInterrupted && !fullFileReady.get()) {
                        val i = counter.getAndIncrement()
                        if (i >= segs.size) return@Thread
                        val seg = segs[i]
                        var claimedFullThisChunk = false
                        var fullRaf: RandomAccessFile? = null
                        var chunkAdded = 0L
                        try {
                            var writePos = seg.offset.toLong()
                            val chunkSink = object : Http.ByteSink {
                                override fun onStart(
                                    code: Int,
                                    contentLength: Long,
                                    headers: Map<String, List<String>>
                                ): Boolean {
                                    if (code == 206) {
                                        claimedFullThisChunk = false
                                        writePos = seg.offset.toLong()
                                        return true
                                    }
                                    if (code == 200 && (contentLength <= 0L || contentLength == totalLen.toLong())) {
                                        if (fullFileClaimed.compareAndSet(false, true)) {
                                            fullFallbackFile.parentFile?.mkdirs()
                                            val f = RandomAccessFile(fullFallbackFile, "rw")
                                            f.setLength(0L)
                                            fullRaf = f
                                            claimedFullThisChunk = true
                                            writePos = 0L
                                            return true
                                        }
                                        return false
                                    }
                                    return false
                                }

                                override fun write(buffer: ByteArray, offset: Int, length: Int) {
                                    val maxEnd = if (claimedFullThisChunk) totalLen.toLong() else seg.offset.toLong() + seg.length.toLong()
                                    if (writePos + length > maxEnd) {
                                        throw IOException("分片 #$i 超出预期长度: pos=$writePos len=$length limit=$maxEnd")
                                    }
                                    val targetChannel = if (claimedFullThisChunk) fullRaf!!.channel else channel
                                    writeAllAt(targetChannel, buffer, offset, length, writePos)
                                    writePos += length
                                    if (!claimedFullThisChunk) {
                                        chunkAdded += length
                                        val d = doneBytes.addAndGet(length.toLong())
                                        onProgress(minOf(0.99f, d.toFloat() / totalLen))
                                    } else {
                                        onProgress(minOf(0.99f, writePos.toFloat() / totalLen))
                                    }
                                }

                                override fun onRetryReset() {
                                    if (claimedFullThisChunk) {
                                        writePos = 0L
                                        try {
                                            fullRaf?.setLength(0L)
                                        } catch (_: Throwable) {
                                        }
                                    } else {
                                        if (chunkAdded > 0L) {
                                            doneBytes.addAndGet(-chunkAdded)
                                            chunkAdded = 0L
                                        }
                                        writePos = seg.offset.toLong()
                                    }
                                }
                            }

                            val resp = Http.streamGet(
                                url = url,
                                headers = headers,
                                rangeStart = seg.offset,
                                rangeEnd = seg.offset + seg.length - 1,
                                readTimeoutMs = 60000,
                                sink = chunkSink,
                                abortCheck = {
                                    failed.get() || abortFlag.get() || (!claimedFullThisChunk && fullFileReady.get())
                                }
                            )

                            if (claimedFullThisChunk) {
                                fullRaf?.setLength(resp.bytesWritten)
                                fullRaf?.close()
                                fullRaf = null
                                if (resp.code == 200 && resp.bytesWritten == totalLen.toLong()) {
                                    fullFileSize.set(resp.bytesWritten)
                                    fullFileReady.set(true)
                                    return@Thread
                                }
                                fullFileClaimed.set(false)
                                throw IOException(
                                    "整曲 200 回退不完整: http=${resp.code}, expected=$totalLen, actual=${resp.bytesWritten}"
                                )
                            }

                            if (resp.code == 200 && fullFileClaimed.get()) {
                                // 其他线程已接管整曲 200 下载，本线程安静退出等待汇总
                                return@Thread
                            }
                            if (resp.code != 206 || resp.bytesWritten != seg.length.toLong()) {
                                throw IOException(
                                    "分片 #$i 不完整: http=${resp.code}, expected=${seg.length}, actual=${resp.bytesWritten}"
                                )
                            }
                        } catch (t2: Throwable) {
                            try {
                                fullRaf?.close()
                            } catch (_: Throwable) {
                            }
                            if (chunkAdded > 0L) {
                                doneBytes.addAndGet(-chunkAdded)
                            }
                            if (claimedFullThisChunk) {
                                fullFileClaimed.set(false)
                            }
                            if (t2 is Http.RequestAbortedException && (abortFlag.get() || fullFileReady.get())) {
                                return@Thread
                            }
                            if (failed.compareAndSet(false, true)) {
                                errors.add(t2)
                                threads.forEach { other -> if (other !== Thread.currentThread()) other.interrupt() }
                            }
                            return@Thread
                        }
                    }
                }, "am-dl-$w")
                t.isDaemon = true
                threads.add(t)
            }
            threads.forEach { it.start() }

            val deadline = System.currentTimeMillis() + 180_000L
            try {
                for (t in threads) {
                    val remain = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
                    t.join(remain)
                }
            } catch (ie: InterruptedException) {
                failed.set(true)
                threads.forEach { it.interrupt() }
                Thread.currentThread().interrupt()
                throw ie
            }

            val stillAlive = threads.any { it.isAlive }
            if (stillAlive) {
                failed.set(true)
                threads.forEach { it.interrupt() }
                throw IOException("分片下载超时（超过 180 秒）")
            }

            if (abortFlag.get()) {
                throw Http.RequestAbortedException("下载因并行任务失败而中止")
            }

            if (!fullFileReady.get()) {
                if (errors.isNotEmpty()) {
                    throw RuntimeException("分片下载失败：${errors[0].message}", errors[0])
                }
                if (doneBytes.get() != totalLen.toLong()) {
                    throw IOException("音频下载不完整：expected=$totalLen, actual=${doneBytes.get()}")
                }
                onProgress(1f)
                return totalLen.toLong()
            }
        }

        // 若有工作线程接管了整曲 HTTP 200，关闭 destFile 后原子替换为 fullFallbackFile
        if (destFile.exists()) destFile.delete()
        if (!fullFallbackFile.renameTo(destFile)) {
            fullFallbackFile.copyTo(destFile, overwrite = true)
            fullFallbackFile.delete()
        }
        onProgress(1f)
        return fullFileSize.get()
    }

    private fun downloadWholeToFile(
        url: String,
        headers: Map<String, String>,
        totalLenHint: Int,
        destFile: File,
        abortFlag: AtomicBoolean,
        onProgress: (Float) -> Unit
    ): Long {
        RandomAccessFile(destFile, "rw").use { raf ->
            raf.setLength(0L)
            val channel = raf.channel
            var writePos = 0L
            val sink = object : Http.ByteSink {
                override fun onStart(code: Int, contentLength: Long, headers: Map<String, List<String>>): Boolean {
                    writePos = 0L
                    return code == 200 || code == 206
                }

                override fun write(buffer: ByteArray, offset: Int, length: Int) {
                    writeAllAt(channel, buffer, offset, length, writePos)
                    writePos += length
                }

                override fun onRetryReset() {
                    writePos = 0L
                    try {
                        raf.setLength(0L)
                    } catch (_: Throwable) {
                    }
                }
            }

            val res = Http.streamGet(
                url = url,
                headers = headers,
                rangeStart = -1,
                rangeEnd = -1,
                readTimeoutMs = 60000,
                sink = sink,
                abortCheck = { abortFlag.get() },
                onBytesRead = { read, total ->
                    val denom = when {
                        total > 0L -> total.toFloat()
                        totalLenHint > 0 -> totalLenHint.toFloat()
                        else -> 0f
                    }
                    val frac = if (denom > 0f) {
                        (read.toFloat() / denom).coerceIn(0.03f, 0.99f)
                    } else {
                        (0.05 + 0.88 * (1.0 - kotlin.math.exp(-read.toDouble() / (4.0 * 1024 * 1024)))).toFloat()
                    }
                    onProgress(frac)
                }
            )
            if (res.code != 200 && res.code != 206) {
                throw IOException("整段音频下载失败: HTTP ${res.code}")
            }
            if (res.bytesWritten <= 0L) {
                throw IOException("整段音频下载为空")
            }
            raf.setLength(res.bytesWritten)
            onProgress(1f)
            return res.bytesWritten
        }
    }
}
