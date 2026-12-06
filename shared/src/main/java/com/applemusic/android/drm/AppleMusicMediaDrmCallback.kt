package com.applemusic.android.drm

import android.net.Uri
import android.os.SystemClock
import android.util.Base64
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.drm.MediaDrmCallback
import androidx.media3.exoplayer.drm.MediaDrmCallbackException
import com.applemusic.android.apple.AppleApi
import com.applemusic.android.apple.AppleConst
import com.applemusic.android.apple.AuthSessionGuard
import com.applemusic.android.net.Http
import com.applemusic.android.util.Logx
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Apple Music Widevine License 交换与 Media3 DRM 回调（参考 Cider AppleMusicDrmCallback）：
 * - 20 秒总预算 + 最多 3 次重试 + 线性退避 `min(attempt * 400ms, remaining)`；
 * - 429 遵守 `Retry-After`（1..5000ms 且不超过剩余预算，否则直接中止不空等）；
 * - `{400, 401, 403, 404, 410}` 立即判定为不可重试错误（401 刷新一次 dev token，持续 401/403 通知 AuthSessionGuard）；
 * - 响应同时兼容 `license` 与 `ckc` 字段；
 * - 完整实现 Widevine 设备 Provisioning 回调。
 */
@UnstableApi
class AppleMusicMediaDrmCallback(
    private val api: AppleApi,
    private val catalogId: String,
    private val keyUriFuture: CompletableFuture<String>,
    private val licenseUrl: String = AppleConst.LICENSE
) : MediaDrmCallback {

    override fun executeProvisionRequest(
        uuid: UUID,
        request: ExoMediaDrm.ProvisionRequest
    ): ByteArray {
        val signedRequest = String(request.data, Charsets.UTF_8)
        val sep = if (request.defaultUrl.contains("?")) "&" else "?"
        val url = "${request.defaultUrl}${sep}signedRequest=${URLEncoder.encode(signedRequest, "UTF-8")}"
        Logx.i(TAG, "Widevine Provision 请求 -> ${request.defaultUrl}")
        val resp = try {
            Http.request(
                url = url,
                method = "POST",
                headers = mapOf("Content-Type" to "application/json"),
                body = ByteArray(0),
                connectTimeoutMs = 15_000,
                readTimeoutMs = 20_000,
                retryNonIdempotent = true
            )
        } catch (t: Throwable) {
            throw wrapCallbackError(url, t)
        }
        if (resp.code !in 200..299 || resp.body.isEmpty()) {
            throw wrapCallbackError(
                url,
                IOException("Widevine Provision 失败: HTTP ${resp.code}")
            )
        }
        return resp.body
    }

    override fun executeKeyRequest(
        uuid: UUID,
        request: ExoMediaDrm.KeyRequest
    ): ByteArray {
        val targetUrl = licenseUrl.ifBlank { AppleConst.LICENSE }
        val keyUri = try {
            keyUriFuture.get(8, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            throw wrapCallbackError(targetUrl, IOException("未捕获到 HLS 密钥 URI", t))
        }
        if (keyUri.isBlank()) {
            throw wrapCallbackError(targetUrl, IOException("HLS 密钥 URI 为空"))
        }

        val challengeB64 = Base64.encodeToString(request.data, Base64.NO_WRAP)
        val payload = JSONObject().apply {
            put("challenge", challengeB64)
            put("key-system", "com.widevine.alpha")
            put("uri", keyUri)
            put("adamId", catalogId)
            put("isLibrary", false)
            put("user-initiated", true)
        }.toString()

        val respText = try {
            postAppleLicenseWithRetry(api, targetUrl, payload)
        } catch (t: Throwable) {
            throw wrapCallbackError(targetUrl, t)
        }

        val licB64 = extractLicenseBase64(respText)
            ?: throw wrapCallbackError(
                targetUrl,
                IOException("License 响应缺少 license/ckc 字段: ${respText.take(160)}")
            )

        return try {
            Base64.decode(licB64, Base64.DEFAULT)
        } catch (t: Throwable) {
            throw wrapCallbackError(targetUrl, IOException("License Base64 解码失败", t))
        }
    }

    private fun wrapCallbackError(url: String, cause: Throwable): MediaDrmCallbackException {
        val uri = Uri.parse(url)
        return MediaDrmCallbackException(
            DataSpec.Builder().setUri(uri).build(),
            uri,
            emptyMap(),
            0L,
            cause
        )
    }

    companion object {
        private const val TAG = "AppleDrmCallback"
        private const val TOTAL_BUDGET_MS = 20_000L
        private const val MAX_ATTEMPTS = 3
        private const val MAX_RETRY_AFTER_MS = 5_000L
        private val NON_RETRYABLE_CODES = setOf(400, 401, 403, 404, 410)

        /** 同时兼容 Apple License 响应中的 `license` 与 `ckc` 字段。 */
        fun extractLicenseBase64(responseText: String): String? {
            return try {
                val root = JSONObject(responseText)
                val lic = root.optString("license", "").trim()
                if (lic.isNotEmpty()) return lic
                val ckc = root.optString("ckc", "").trim()
                if (ckc.isNotEmpty()) ckc else null
            } catch (_: Throwable) {
                null
            }
        }

        /**
         * 带 20s 预算、最多 3 次退避重试、429 Retry-After 遵守与 401 自动刷新令牌的 Apple License 请求。
         * 被流式 HLS DRM 与离线 WVD/MediaDrm 下载共用。
         */
        fun postAppleLicenseWithRetry(
            api: AppleApi,
            targetUrl: String,
            jsonBody: String
        ): String {
            api.ensureReady()
            val url = targetUrl.ifBlank { AppleConst.LICENSE }
            val bodyBytes = jsonBody.toByteArray(Charsets.UTF_8)
            val deadlineMs = SystemClock.elapsedRealtime() + TOTAL_BUDGET_MS
            var refreshedDevToken = false
            var lastError: Throwable? = null

            for (attempt in 1..MAX_ATTEMPTS) {
                if (Thread.currentThread().isInterrupted) {
                    throw InterruptedException("License 请求已取消")
                }
                val remainingBefore = deadlineMs - SystemClock.elapsedRealtime()
                if (remainingBefore <= 0L) break

                val readTimeout = remainingBefore.coerceIn(4_000L, 15_000L).toInt()
                val connectTimeout = remainingBefore.coerceIn(3_000L, 10_000L).toInt()

                try {
                    val r = Http.request(
                        url = url,
                        method = "POST",
                        headers = api.licenseHeaders(),
                        body = bodyBytes,
                        connectTimeoutMs = connectTimeout,
                        readTimeoutMs = readTimeout,
                        retryNonIdempotent = false
                    )
                    Logx.i(TAG, "license attempt=$attempt/$MAX_ATTEMPTS http=${r.code} len=${r.body.size}")

                    if (r.code in 200..299) {
                        return r.text
                    }

                    // 401 先刷新一次 developer token 立即重试
                    if (r.code == 401 && !refreshedDevToken) {
                        refreshedDevToken = true
                        Logx.w(TAG, "license HTTP 401，刷新 developer token 后重试")
                        api.refreshDeveloperToken(force = true)
                        continue
                    }

                    if (r.code == 401 || r.code == 403) {
                        AuthSessionGuard.reportAuthFailure(api, r.code, "license")
                    }

                    // 429 遵守 Retry-After（若超过 5s 或超出预算则立即放弃，避免手表卡死）
                    if (r.code == 429) {
                        val retryAfterSec = r.headers["retry-after"]?.firstOrNull()?.trim()?.toLongOrNull()
                        val waitMs = retryAfterSec?.times(1000L) ?: (attempt * 400L)
                        val remaining = deadlineMs - SystemClock.elapsedRealtime()
                        if (attempt < MAX_ATTEMPTS && waitMs in 1L..MAX_RETRY_AFTER_MS && waitMs < remaining) {
                            Logx.w(TAG, "license HTTP 429，等待 ${waitMs}ms 后重试")
                            sleepInterruptibly(waitMs)
                            continue
                        }
                        throw IOException("License 服务器限流 (HTTP 429)")
                    }

                    if (r.code in NON_RETRYABLE_CODES) {
                        throw IOException("License 服务器拒绝 (HTTP ${r.code}): ${r.text.take(120)}")
                    }

                    lastError = IOException("License 服务器错误 (HTTP ${r.code}): ${r.text.take(120)}")
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw ie
                } catch (e: IOException) {
                    // 非重试 HTTP 错误直接抛出
                    if (e.message?.contains("License 服务器拒绝") == true ||
                        e.message?.contains("License 服务器限流") == true
                    ) {
                        throw e
                    }
                    lastError = e
                } catch (t: Throwable) {
                    lastError = t
                }

                val remainingAfter = deadlineMs - SystemClock.elapsedRealtime()
                if (attempt < MAX_ATTEMPTS && remainingAfter > 100L) {
                    val backoff = minOf(attempt * 400L, remainingAfter)
                    Logx.w(TAG, "license 请求失败，${backoff}ms 后重试 ($attempt/$MAX_ATTEMPTS): ${lastError?.message}")
                    sleepInterruptibly(backoff)
                } else {
                    break
                }
            }
            throw RuntimeException("License 获取失败：${lastError?.message ?: "超时"}", lastError)
        }

        private fun sleepInterruptibly(ms: Long) {
            try {
                Thread.sleep(ms)
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
                throw ie
            }
        }
    }
}
