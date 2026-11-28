package com.applemusic.android.net

import com.applemusic.android.util.Logx
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * 极简 HTTP 客户端（java.net.HttpURLConnection，保持连接池 Keep-Alive 复用）。
 */
object Http {

    private const val TAG = "Http"

    class Response(
        val code: Int,
        val body: ByteArray,
        val headers: Map<String, List<String>>
    ) {
        val text: String get() = String(body, Charsets.UTF_8)
    }

    class StreamResult(
        val code: Int,
        val bytesWritten: Long,
        val headers: Map<String, List<String>>,
        val errorBody: String = ""
    )

    class RequestAbortedException(message: String) : java.io.IOException(message)

    /**
     * 流式下载写入目标：将网络字节直接落盘（如 FileChannel / OutputStream），避免在 JVM 堆上拼装整首大数组。
     */
    interface ByteSink {
        /** 收到 2xx 响应头时回调；返回 true 继续流式写入，返回 false 主动中止本次响应体读取。 */
        fun onStart(code: Int, contentLength: Long, headers: Map<String, List<String>>): Boolean

        /** 写入一段网络缓冲区数据。 */
        fun write(buffer: ByteArray, offset: Int, length: Int)

        /** 本次尝试发生瞬态网络异常、即将重试前回调，供调用方复位偏移或进度计数。 */
        fun onRetryReset() {}
    }

    /**
     * 发起一次 HTTP 请求。
     *
     * @param rangeStart >=0 时带 Range 头；rangeEnd >=0 时是 `bytes=start-end`，否则 `bytes=start-`
     * @param retryNonIdempotent POST 等非幂等方法是否允许网络瞬断重试（默认 false）
     */
    fun request(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        connectTimeoutMs: Int = 15000,
        readTimeoutMs: Int = 30000,
        rangeStart: Int = -1,
        rangeEnd: Int = -1,
        retryNonIdempotent: Boolean = false,
        onBytesRead: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null
    ): Response {
        val upperMethod = method.uppercase()
        val canRetry = retryNonIdempotent ||
            upperMethod == "GET" || upperMethod == "HEAD" || upperMethod == "DELETE" || upperMethod == "PUT"
        val maxAttempts = if (canRetry) 3 else 1
        var attempts = 0

        while (true) {
            attempts++
            var conn: HttpURLConnection? = null
            try {
                if (Thread.currentThread().isInterrupted) {
                    throw InterruptedException("HTTP request cancelled before start")
                }
                conn = (URL(url).openConnection() as HttpURLConnection)
                conn.requestMethod = upperMethod
                conn.connectTimeout = connectTimeoutMs
                conn.readTimeout = readTimeoutMs
                conn.instanceFollowRedirects = true
                conn.useCaches = false
                for ((k, v) in headers) {
                    conn.setRequestProperty(k, v)
                }
                if (rangeStart >= 0) {
                    conn.setRequestProperty(
                        "Range",
                        if (rangeEnd >= 0) "bytes=$rangeStart-$rangeEnd" else "bytes=$rangeStart-"
                    )
                }
                if (body != null) {
                    conn.doOutput = true
                    conn.setFixedLengthStreamingMode(body.size)
                    conn.outputStream.use { it.write(body) }
                } else if (upperMethod == "POST" || upperMethod == "PUT") {
                    conn.doOutput = true
                    conn.setFixedLengthStreamingMode(0)
                    conn.outputStream.use { }
                }

                val code = conn.responseCode
                val contentLen = conn.contentLengthLong.takeIf { it > 0L } ?: -1L
                val stream: InputStream? = try {
                    conn.inputStream
                } catch (_: Exception) {
                    conn.errorStream
                }
                // 使用 .use 归还底层连接到 Keep-Alive 连接池，绝不盲目 disconnect()
                val progressCb = if (code in 200..299) onBytesRead else null
                val bytes = stream?.use { it.readBytesSafe(contentLen, progressCb) } ?: ByteArray(0)

                val hs = HashMap<String, List<String>>()
                for ((k, v) in conn.headerFields) {
                    if (k != null) hs[k.lowercase()] = v ?: emptyList()
                }

                // 针对瞬态限流/网关错误（429/502/503/504）自动退避重试
                if (canRetry && attempts < maxAttempts &&
                    (code == 429 || code == 502 || code == 503 || code == 504)
                ) {
                    val retryAfterSec = hs["retry-after"]?.firstOrNull()?.trim()?.toLongOrNull()
                    val delayMs = ((retryAfterSec?.times(1000L)) ?: (500L * attempts)).coerceIn(300L, 5000L)
                    Logx.w(TAG, "$upperMethod $url -> HTTP $code，${delayMs}ms 后重试 ($attempts/$maxAttempts)")
                    sleepInterruptibly(delayMs)
                    continue
                }

                if (code >= 400) {
                    Logx.w(TAG, "$upperMethod $url -> HTTP $code body=${String(bytes, Charsets.UTF_8).take(160)}")
                }
                return Response(code, bytes, hs)
            } catch (t: Throwable) {
                try {
                    conn?.disconnect()
                } catch (_: Throwable) {
                }
                if (t is InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw t
                }
                val isTransient = t is UnknownHostException ||
                    t is SocketTimeoutException ||
                    t is ConnectException ||
                    t is SocketException ||
                    t is EOFException ||
                    t is SSLException
                if (isTransient && canRetry && attempts < maxAttempts) {
                    val delayMs = 400L * attempts
                    Logx.w(TAG, "$upperMethod $url 网络重试 ($attempts/$maxAttempts): ${t.javaClass.simpleName}: ${t.message}")
                    sleepInterruptibly(delayMs)
                    continue
                }
                throw t
            }
        }
    }

    /**
     * 流式 GET 请求：使用 32 KB 固定缓冲区直接写入 [sink]，避免大文件在 JVM 堆上分配 ByteArrayOutputStream / ByteArray。
     * 完整复用 Keep-Alive 连接池、429/502/503/504 退避重试、瞬态断连重试与中断/外部取消语义。
     */
    fun streamGet(
        url: String,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = 15000,
        readTimeoutMs: Int = 60000,
        rangeStart: Int = -1,
        rangeEnd: Int = -1,
        sink: ByteSink,
        abortCheck: (() -> Boolean)? = null,
        onBytesRead: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null
    ): StreamResult {
        val maxAttempts = 3
        var attempts = 0
        val buf = ByteArray(32 * 1024)

        while (true) {
            attempts++
            var conn: HttpURLConnection? = null
            var started = false
            try {
                if (Thread.currentThread().isInterrupted) {
                    throw InterruptedException("HTTP stream request cancelled before start")
                }
                if (abortCheck?.invoke() == true) {
                    throw RequestAbortedException("HTTP stream request aborted")
                }

                conn = (URL(url).openConnection() as HttpURLConnection)
                conn.requestMethod = "GET"
                conn.connectTimeout = connectTimeoutMs
                conn.readTimeout = readTimeoutMs
                conn.instanceFollowRedirects = true
                conn.useCaches = false
                for ((k, v) in headers) {
                    conn.setRequestProperty(k, v)
                }
                if (rangeStart >= 0) {
                    conn.setRequestProperty(
                        "Range",
                        if (rangeEnd >= 0) "bytes=$rangeStart-$rangeEnd" else "bytes=$rangeStart-"
                    )
                }

                val code = conn.responseCode
                val contentLen = conn.contentLengthLong.takeIf { it > 0L } ?: -1L
                val hs = HashMap<String, List<String>>()
                for ((k, v) in conn.headerFields) {
                    if (k != null) hs[k.lowercase()] = v ?: emptyList()
                }

                if (attempts < maxAttempts && (code == 429 || code == 502 || code == 503 || code == 504)) {
                    try {
                        (conn.errorStream ?: conn.inputStream)?.use { it.readSnippet(2048) }
                    } catch (_: Throwable) {
                    }
                    val retryAfterSec = hs["retry-after"]?.firstOrNull()?.trim()?.toLongOrNull()
                    val delayMs = ((retryAfterSec?.times(1000L)) ?: (500L * attempts)).coerceIn(300L, 5000L)
                    Logx.w(TAG, "GET(stream) $url -> HTTP $code，${delayMs}ms 后重试 ($attempts/$maxAttempts)")
                    sleepInterruptibly(delayMs)
                    continue
                }

                if (code !in 200..299) {
                    val errText = try {
                        (conn.errorStream ?: conn.inputStream)?.use { it.readSnippet(4096) } ?: ""
                    } catch (_: Throwable) {
                        ""
                    }
                    if (code >= 400) {
                        Logx.w(TAG, "GET(stream) $url -> HTTP $code body=${errText.take(160)}")
                    }
                    return StreamResult(code, 0L, hs, errText)
                }

                val proceed = sink.onStart(code, contentLen, hs)
                if (!proceed) {
                    try {
                        conn.disconnect()
                    } catch (_: Throwable) {
                    }
                    return StreamResult(code, 0L, hs)
                }
                started = true

                val stream: InputStream? = try {
                    conn.inputStream
                } catch (_: Exception) {
                    conn.errorStream
                }
                var downloaded = 0L
                var lastReported = 0L
                stream?.use { input ->
                    while (true) {
                        if (Thread.currentThread().isInterrupted) {
                            throw InterruptedException("HTTP stream read cancelled")
                        }
                        if (abortCheck?.invoke() == true) {
                            throw RequestAbortedException("HTTP stream read aborted")
                        }
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n > 0) {
                            sink.write(buf, 0, n)
                            downloaded += n
                            if (onBytesRead != null && downloaded - lastReported >= 32 * 1024L) {
                                lastReported = downloaded
                                try {
                                    onBytesRead(downloaded, contentLen)
                                } catch (_: Throwable) {
                                }
                            }
                        }
                    }
                }
                if (onBytesRead != null && downloaded > lastReported) {
                    try {
                        onBytesRead(downloaded, contentLen)
                    } catch (_: Throwable) {
                    }
                }
                return StreamResult(code, downloaded, hs)
            } catch (t: Throwable) {
                try {
                    conn?.disconnect()
                } catch (_: Throwable) {
                }
                if (t is InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw t
                }
                if (t is RequestAbortedException) {
                    throw t
                }
                val isTransient = t is UnknownHostException ||
                    t is SocketTimeoutException ||
                    t is ConnectException ||
                    t is SocketException ||
                    t is EOFException ||
                    t is SSLException
                if (isTransient && attempts < maxAttempts) {
                    if (started) {
                        try {
                            sink.onRetryReset()
                        } catch (_: Throwable) {
                        }
                    }
                    val delayMs = 400L * attempts
                    Logx.w(TAG, "GET(stream) $url 网络重试 ($attempts/$maxAttempts): ${t.javaClass.simpleName}: ${t.message}")
                    sleepInterruptibly(delayMs)
                    continue
                }
                throw t
            }
        }
    }

    private fun InputStream.readSnippet(maxBytes: Int): String {
        val out = ByteArrayOutputStream(minOf(maxBytes, 1024))
        val buf = ByteArray(minOf(maxBytes, 1024))
        var total = 0
        while (total < maxBytes) {
            val n = read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun sleepInterruptibly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ie
        }
    }

    /** GET 文本，非 2xx 抛异常。 */
    fun getText(url: String, headers: Map<String, String> = emptyMap(), readTimeoutMs: Int = 25000): String {
        val r = request(url, "GET", headers, null, 15000, readTimeoutMs)
        if (r.code !in 200..299) throw RuntimeException("HTTP ${r.code} @ $url")
        return r.text
    }

    /** GET Range，返回含状态码的完整 Response（调用方可区分 206 与 200）。 */
    fun getRange(
        url: String,
        headers: Map<String, String> = emptyMap(),
        rangeStart: Int = -1,
        rangeEnd: Int = -1,
        readTimeoutMs: Int = 60000,
        onBytesRead: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null
    ): Response {
        val r = request(
            url = url,
            method = "GET",
            headers = headers,
            body = null,
            connectTimeoutMs = 15000,
            readTimeoutMs = readTimeoutMs,
            rangeStart = rangeStart,
            rangeEnd = rangeEnd,
            onBytesRead = onBytesRead
        )
        if (r.code != 200 && r.code != 206) {
            throw RuntimeException("HTTP ${r.code} @ $url")
        }
        return r
    }

    /** GET 字节，接受 200/206。 */
    fun getBytes(
        url: String,
        headers: Map<String, String> = emptyMap(),
        rangeStart: Int = -1,
        rangeEnd: Int = -1,
        readTimeoutMs: Int = 60000,
        onBytesRead: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null
    ): ByteArray = getRange(url, headers, rangeStart, rangeEnd, readTimeoutMs, onBytesRead).body

    /** POST JSON，期望 2xx。 */
    fun postJson(
        url: String,
        jsonBody: String,
        headers: Map<String, String>,
        readTimeoutMs: Int = 30000
    ): String {
        val r = request(
            url, "POST", headers, jsonBody.toByteArray(Charsets.UTF_8), 15000, readTimeoutMs
        )
        if (r.code !in 200..299) {
            throw RuntimeException("HTTP ${r.code} @ $url body=${r.text.take(200)}")
        }
        return r.text
    }

    /** POST，返回原始 code（资料库写入要区分 200/202/204）。 */
    fun postRaw(
        url: String,
        jsonBody: String,
        headers: Map<String, String>,
        readTimeoutMs: Int = 20000
    ): Response = request(url, "POST", headers, jsonBody.toByteArray(Charsets.UTF_8), 15000, readTimeoutMs)

    private fun InputStream.readBytesSafe(
        totalBytes: Long = -1L,
        onBytesRead: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null
    ): ByteArray {
        val out = ByteArrayOutputStream(64 * 1024)
        val buf = ByteArray(32 * 1024)
        var downloaded = 0L
        var lastReported = 0L
        while (true) {
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedException("HTTP stream read cancelled")
            }
            val n = read(buf)
            if (n < 0) break
            if (n > 0) {
                out.write(buf, 0, n)
                downloaded += n
                if (onBytesRead != null && downloaded - lastReported >= 32 * 1024L) {
                    lastReported = downloaded
                    try {
                        onBytesRead(downloaded, totalBytes)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        if (onBytesRead != null && downloaded > lastReported) {
            try {
                onBytesRead(downloaded, totalBytes)
            } catch (_: Throwable) {
            }
        }
        return out.toByteArray()
    }
}
