package com.applemusic.android.hls

import android.net.Uri
import android.util.Base64
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.applemusic.android.drm.Pssh
import com.applemusic.android.util.Logx
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CompletableFuture

/**
 * Apple Music HLS 清单即时重写 DataSource（参考 Cider HLS `#EXT-X-KEY` 拦截架构）：
 * - Apple WebPlayback 返回的子清单使用 `#EXT-X-KEY:METHOD=ISO-23001-7,URI="data:;base64,<kid_or_pssh>"`，
 *   ExoPlayer 原生 HlsPlaylistParser 不认识 `ISO-23001-7`；
 * - 本类拦截 `.m3u8` 响应，实时捕获原始 `data:;base64,...` 写入 [keyUriFuture] 供 License 服务器校验，
 *   同时将其包装为标准 Widevine PSSH v0 box 并重写为 ExoPlayer 原生支持的
 *   `#EXT-X-KEY:METHOD=SAMPLE-AES-CTR,URI="data:text/plain;base64,<pssh>",KEYFORMAT="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed",KEYFORMATVERSIONS="1"`；
 * - 所有音视频分片（.m4a/.mp4 等）直接零拷贝透传给上游 DataSource，无额外内存开销。
 */
@UnstableApi
class AppleHlsRewritingDataSource(
    private val upstream: DataSource,
    private val keyUriFuture: CompletableFuture<String>
) : DataSource {

    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val keyUriFuture: CompletableFuture<String>
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            AppleHlsRewritingDataSource(upstreamFactory.createDataSource(), keyUriFuture)
    }

    private var rewrittenBytes: ByteArray? = null
    private var readOffset = 0
    private var openedUri: Uri? = null
    private var responseHeaders: Map<String, List<String>> = emptyMap()

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        rewrittenBytes = null
        readOffset = 0
        openedUri = dataSpec.uri
        responseHeaders = emptyMap()

        val uriStr = dataSpec.uri.toString()
        val isPlaylistCandidate = uriStr.substringBefore('?').endsWith(".m3u8", ignoreCase = true) ||
            uriStr.contains(".m3u8", ignoreCase = true)

        if (!isPlaylistCandidate) {
            return upstream.open(dataSpec)
        }

        val rawBytes: ByteArray
        try {
            upstream.open(dataSpec)
            openedUri = upstream.uri ?: dataSpec.uri
            responseHeaders = upstream.responseHeaders
            val bos = ByteArrayOutputStream(8192)
            val buf = ByteArray(8192)
            while (true) {
                val n = upstream.read(buf, 0, buf.size)
                if (n == C.RESULT_END_OF_INPUT || n < 0) break
                if (n > 0) bos.write(buf, 0, n)
            }
            rawBytes = bos.toByteArray()
        } finally {
            try {
                upstream.close()
            } catch (_: Throwable) {
            }
        }

        val text = String(rawBytes, Charsets.UTF_8)
        if (!text.trimStart().startsWith("#EXTM3U")) {
            rewrittenBytes = rawBytes
            return rawBytes.size.toLong()
        }

        val rewritten = rewritePlaylist(text) { originalKeyUri ->
            if (!keyUriFuture.isDone && originalKeyUri.isNotBlank()) {
                keyUriFuture.complete(originalKeyUri)
            }
        }
        val out = rewritten.toByteArray(Charsets.UTF_8)
        rewrittenBytes = out
        return out.size.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val data = rewrittenBytes ?: return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        val remaining = data.size - readOffset
        if (remaining <= 0) return C.RESULT_END_OF_INPUT
        val toRead = minOf(length, remaining)
        System.arraycopy(data, readOffset, buffer, offset, toRead)
        readOffset += toRead
        return toRead
    }

    override fun getUri(): Uri? = if (rewrittenBytes != null) openedUri else upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (rewrittenBytes != null) responseHeaders else upstream.responseHeaders

    override fun close() {
        if (rewrittenBytes != null) {
            rewrittenBytes = null
            readOffset = 0
        } else {
            upstream.close()
        }
    }

    companion object {
        private const val TAG = "AppleHlsRewriter"
        private const val WIDEVINE_KEYFORMAT = "urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"

        private val WIDEVINE_SYSTEM_ID = byteArrayOf(
            0xED.toByte(), 0xEF.toByte(), 0x8B.toByte(), 0xA9.toByte(),
            0x79.toByte(), 0xD6.toByte(), 0x4A.toByte(), 0xCE.toByte(),
            0xA3.toByte(), 0xC8.toByte(), 0x27.toByte(), 0xDC.toByte(),
            0xD5.toByte(), 0x1D.toByte(), 0x21.toByte(), 0xED.toByte()
        )

        private val ISO_23001_7_KEY_RE =
            Regex("""#EXT-X-KEY:METHOD=ISO-23001-7,URI="data:;base64,([^"]+)"""")
        private val URI_ATTR_RE = Regex("""URI="([^"]*)"""")

        /**
         * 重写 Apple HLS 清单中的 Widevine `#EXT-X-KEY`，使其能被 ExoPlayer 原生 Widevine 解密播放。
         */
        fun rewritePlaylist(text: String, onOriginalKeyUri: (String) -> Unit): String {
            var rewrittenCount = 0
            val lines = text.split('\n')
            val out = ArrayList<String>(lines.size)

            for (rawLine in lines) {
                val line = rawLine.trimEnd('\r')
                if (!line.startsWith("#EXT-X-KEY:")) {
                    out.add(line)
                    continue
                }
                // 过滤 FairPlay 专用密钥行，防止 ExoPlayer 选择不兼容的 SKD 协议
                if (line.contains("com.apple.streamingkeydelivery", ignoreCase = true) ||
                    line.contains("skd://", ignoreCase = true)
                ) {
                    continue
                }

                val isoMatch = ISO_23001_7_KEY_RE.find(line)
                if (isoMatch != null) {
                    val b64Payload = isoMatch.groupValues[1].trim()
                    val originalUri = "data:;base64,$b64Payload"
                    onOriginalKeyUri(originalUri)
                    val psshB64 = ensurePsshBoxBase64(b64Payload)
                    val replacement =
                        """#EXT-X-KEY:METHOD=SAMPLE-AES-CTR,URI="data:text/plain;base64,$psshB64",KEYFORMAT="$WIDEVINE_KEYFORMAT",KEYFORMATVERSIONS="1""""
                    out.add(line.replaceRange(isoMatch.range, replacement))
                    rewrittenCount++
                    continue
                }

                if (line.contains(WIDEVINE_KEYFORMAT, ignoreCase = true)) {
                    val uriMatch = URI_ATTR_RE.find(line)
                    if (uriMatch != null) {
                        val uriVal = uriMatch.groupValues[1]
                        onOriginalKeyUri(uriVal)
                        val b64 = uriVal.substringAfter("base64,", "")
                        if (b64.isNotEmpty() && !isFullPsshBox(decodeBase64Lenient(b64))) {
                            val psshB64 = ensurePsshBoxBase64(b64)
                            out.add(line.replaceRange(uriMatch.range, """URI="data:text/plain;base64,$psshB64""""))
                            rewrittenCount++
                            continue
                        }
                    }
                }
                out.add(line)
            }

            if (rewrittenCount > 0) {
                Logx.i(TAG, "已重写 $rewrittenCount 条 Apple HLS Widevine #EXT-X-KEY")
            }
            return out.joinToString("\n")
        }

        /** 确保 base64 解码后是一个完整的 MP4 Widevine `pssh` v0 box。 */
        fun ensurePsshBoxBase64(b64: String): String {
            val raw = decodeBase64Lenient(b64) ?: return b64
            if (isFullPsshBox(raw)) return Base64.encodeToString(raw, Base64.NO_WRAP)
            val psshPayload = Pssh.payloadFromKeyUri("data:;base64,$b64")
            val box = buildWidevinePsshBox(psshPayload)
            return Base64.encodeToString(box, Base64.NO_WRAP)
        }

        fun isFullPsshBox(bytes: ByteArray?): Boolean =
            bytes != null && bytes.size >= 32 &&
                bytes[4] == 'p'.code.toByte() &&
                bytes[5] == 's'.code.toByte() &&
                bytes[6] == 's'.code.toByte() &&
                bytes[7] == 'h'.code.toByte()

        fun buildWidevinePsshBox(payload: ByteArray): ByteArray {
            val totalSize = 32 + payload.size
            val out = ByteArray(totalSize)
            putBe32(out, 0, totalSize)
            out[4] = 'p'.code.toByte()
            out[5] = 's'.code.toByte()
            out[6] = 's'.code.toByte()
            out[7] = 'h'.code.toByte()
            // version=0, flags=0 (bytes 8..11 already 0)
            System.arraycopy(WIDEVINE_SYSTEM_ID, 0, out, 12, 16)
            putBe32(out, 28, payload.size)
            System.arraycopy(payload, 0, out, 32, payload.size)
            return out
        }

        private fun putBe32(dst: ByteArray, off: Int, value: Int) {
            dst[off] = ((value ushr 24) and 0xFF).toByte()
            dst[off + 1] = ((value ushr 16) and 0xFF).toByte()
            dst[off + 2] = ((value ushr 8) and 0xFF).toByte()
            dst[off + 3] = (value and 0xFF).toByte()
        }

        private fun decodeBase64Lenient(b64: String): ByteArray? {
            val clean = b64.trim()
            if (clean.isEmpty()) return null
            return try {
                Base64.decode(clean, Base64.DEFAULT)
            } catch (_: Throwable) {
                val padded = clean.padEnd(((clean.length + 3) / 4) * 4, '=')
                runCatching { Base64.decode(padded, Base64.DEFAULT) }.getOrNull()
            }
        }
    }
}
