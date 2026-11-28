package com.applemusic.android.apple

import com.applemusic.android.hls.HlsByteRange
import com.applemusic.android.hls.HlsMediaInfo
import com.applemusic.android.net.Http
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AppleDownloaderStreamingTest {

    private fun buildPayload(size: Int, seed: Long = 42L): ByteArray {
        val rng = Random(seed)
        return ByteArray(size).also { rng.nextBytes(it) }
    }

    private fun buildMediaInfo(totalLen: Int, initLen: Int, segSize: Int): HlsMediaInfo {
        val media = HlsMediaInfo()
        media.mediaUri = "song.mp4"
        media.initUri = "song.mp4"
        media.initRange = HlsByteRange().apply {
            offset = 0
            length = initLen
            uri = "song.mp4"
        }
        var off = initLen
        while (off < totalLen) {
            val len = minOf(segSize, totalLen - off)
            media.segments.add(
                HlsByteRange().apply {
                    offset = off
                    length = len
                    uri = "song.mp4"
                }
            )
            off += len
        }
        return media
    }

    private fun readHttpHeaders(input: BufferedInputStream): Map<String, String>? {
        val lineBuf = ByteArrayOutputStream()
        fun readLine(): String? {
            lineBuf.reset()
            var prev = -1
            while (true) {
                val b = input.read()
                if (b < 0) {
                    return if (lineBuf.size() == 0) null else lineBuf.toString(Charsets.ISO_8859_1.name())
                }
                if (prev == '\r'.code && b == '\n'.code) {
                    val bytes = lineBuf.toByteArray()
                    return String(bytes, 0, bytes.size - 1, Charsets.ISO_8859_1)
                }
                lineBuf.write(b)
                prev = b
            }
        }
        val requestLine = readLine() ?: return null
        if (requestLine.isBlank()) return null
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine() ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
        }
        return headers
    }

    private fun withServer(
        handler: (rangeHeader: String?, reqIndex: Int) -> Pair<Int, ByteArray>,
        block: (url: String) -> Unit
    ) {
        val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val running = AtomicBoolean(true)
        val counter = AtomicInteger(0)
        val pool = Executors.newCachedThreadPool { r -> Thread(r, "test-http").apply { isDaemon = true } }

        val acceptThread = Thread({
            while (running.get()) {
                val socket = try {
                    server.accept()
                } catch (_: Throwable) {
                    break
                }
                pool.execute {
                    socket.use { sock ->
                        val input = BufferedInputStream(sock.getInputStream())
                        val out = sock.getOutputStream()
                        val headers = readHttpHeaders(input) ?: return@use
                        val idx = counter.incrementAndGet()
                        val range = headers["range"]
                        val (code, body) = handler(range, idx)
                        val reason = when (code) {
                            200 -> "OK"
                            206 -> "Partial Content"
                            503 -> "Service Unavailable"
                            else -> "Status"
                        }
                        val respHeaders = buildString {
                            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
                            append("Content-Length: ").append(body.size).append("\r\n")
                            if (code == 206) {
                                append("Accept-Ranges: bytes\r\n")
                            }
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(respHeaders.toByteArray(Charsets.ISO_8859_1))
                        if (body.isNotEmpty()) out.write(body)
                        out.flush()
                    }
                }
            }
        }, "test-http-accept").apply { isDaemon = true }
        acceptThread.start()

        try {
            block("http://127.0.0.1:${server.localPort}/song.mp4")
        } finally {
            running.set(false)
            try {
                server.close()
            } catch (_: Throwable) {
            }
            pool.shutdownNow()
        }
    }

    private fun parseRange(range: String?, payload: ByteArray): ByteArray {
        requireNotNull(range)
        val parts = range.removePrefix("bytes=").split("-")
        val start = parts[0].toInt()
        val end = parts[1].toInt()
        return payload.copyOfRange(start, end + 1)
    }

    @Test
    fun parallelRangeDownloadStreamsExactBytesToFile() {
        val payload = buildPayload(384 * 1024 + 137)
        val media = buildMediaInfo(payload.size, initLen = 4096, segSize = 48 * 1024)
        val dir = Files.createTempDirectory("wristam-dl-206").toFile()
        val dest = File(dir, "song.m4a.enc.part")
        val fullTmp = File(dir, "song.m4a.enc.full.part")

        try {
            val prevParallel = AppleDownloader.parallelChunks
            AppleDownloader.parallelChunks = 4
            try {
                withServer({ range, _ ->
                    206 to parseRange(range, payload)
                }) { url ->
                    val written = AppleDownloader.downloadMediaToFile(
                        url = url,
                        headers = emptyMap(),
                        media = media,
                        totalLen = payload.size,
                        destFile = dest,
                        fullFallbackFile = fullTmp
                    ) { }
                    assertEquals(payload.size.toLong(), written)
                    assertArrayEquals(payload, dest.readBytes())
                }
            } finally {
                AppleDownloader.parallelChunks = prevParallel
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun initRequestReturningFull200StreamsDirectlyWithoutWorkers() {
        val payload = buildPayload(200 * 1024 + 19)
        val media = buildMediaInfo(payload.size, initLen = 2048, segSize = 32 * 1024)
        val dir = Files.createTempDirectory("wristam-dl-init200").toFile()
        val dest = File(dir, "song.m4a.enc.part")
        val reqCount = AtomicInteger(0)

        try {
            withServer({ _, _ ->
                reqCount.incrementAndGet()
                200 to payload
            }) { url ->
                val written = AppleDownloader.downloadMediaToFile(
                    url = url,
                    headers = emptyMap(),
                    media = media,
                    totalLen = payload.size,
                    destFile = dest
                ) { }
                assertEquals(payload.size.toLong(), written)
                assertEquals(1, reqCount.get())
                assertArrayEquals(payload, dest.readBytes())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun workerReceiving200SwapsAtomicFallbackCleanly() {
        val payload = buildPayload(256 * 1024 + 7)
        val media = buildMediaInfo(payload.size, initLen = 4096, segSize = 32 * 1024)
        val dir = Files.createTempDirectory("wristam-dl-worker200").toFile()
        val dest = File(dir, "song.m4a.enc.part")
        val fullTmp = File(dir, "song.m4a.enc.full.part")

        try {
            withServer({ range, reqIndex ->
                if (reqIndex == 1) {
                    206 to parseRange(range, payload)
                } else {
                    200 to payload
                }
            }) { url ->
                val written = AppleDownloader.downloadMediaToFile(
                    url = url,
                    headers = emptyMap(),
                    media = media,
                    totalLen = payload.size,
                    destFile = dest,
                    fullFallbackFile = fullTmp
                ) { }
                assertEquals(payload.size.toLong(), written)
                assertArrayEquals(payload, dest.readBytes())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun transient503RetryRecoversWithoutCorruptingOffsets() {
        val payload = buildPayload(192 * 1024 + 33)
        val media = buildMediaInfo(payload.size, initLen = 4096, segSize = 32 * 1024)
        val dir = Files.createTempDirectory("wristam-dl-retry503").toFile()
        val dest = File(dir, "song.m4a.enc.part")
        val injected503 = AtomicBoolean(false)

        try {
            withServer({ range, reqIndex ->
                if (reqIndex > 1 && injected503.compareAndSet(false, true)) {
                    503 to "Service Unavailable".toByteArray()
                } else {
                    206 to parseRange(range, payload)
                }
            }) { url ->
                val written = AppleDownloader.downloadMediaToFile(
                    url = url,
                    headers = emptyMap(),
                    media = media,
                    totalLen = payload.size,
                    destFile = dest
                ) { }
                assertTrue(injected503.get())
                assertEquals(payload.size.toLong(), written)
                assertArrayEquals(payload, dest.readBytes())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun abortFlagCancelsDownloadImmediately() {
        val payload = buildPayload(256 * 1024)
        val media = buildMediaInfo(payload.size, initLen = 4096, segSize = 32 * 1024)
        val dir = Files.createTempDirectory("wristam-dl-abort").toFile()
        val dest = File(dir, "song.m4a.enc.part")
        val abort = AtomicBoolean(true)

        try {
            withServer({ range, _ ->
                206 to parseRange(range, payload)
            }) { url ->
                try {
                    AppleDownloader.downloadMediaToFile(
                        url = url,
                        headers = emptyMap(),
                        media = media,
                        totalLen = payload.size,
                        destFile = dest,
                        abortFlag = abort
                    ) { }
                    fail("Expected RequestAbortedException")
                } catch (e: Http.RequestAbortedException) {
                    assertTrue(e.message.orEmpty().isNotEmpty())
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun singleRequestFallbackStreamsWholeFile() {
        val payload = buildPayload(150 * 1024 + 55)
        val media = buildMediaInfo(payload.size, initLen = 4096, segSize = 32 * 1024)
        val dir = Files.createTempDirectory("wristam-dl-single").toFile()
        val dest = File(dir, "song.m4a.enc.part")
        val prevParallel = AppleDownloader.parallelChunks
        AppleDownloader.parallelChunks = 1

        try {
            withServer({ _, _ ->
                200 to payload
            }) { url ->
                val written = AppleDownloader.downloadMediaToFile(
                    url = url,
                    headers = emptyMap(),
                    media = media,
                    totalLen = payload.size,
                    destFile = dest
                ) { }
                assertEquals(payload.size.toLong(), written)
                assertArrayEquals(payload, dest.readBytes())
            }
        } finally {
            AppleDownloader.parallelChunks = prevParallel
            dir.deleteRecursively()
        }
    }
}
