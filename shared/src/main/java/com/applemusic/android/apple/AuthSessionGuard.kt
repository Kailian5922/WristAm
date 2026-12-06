package com.applemusic.android.apple

import com.applemusic.android.net.Http
import com.applemusic.android.util.Logx
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 全局 401/403 登录态失效单飞守卫（参考 Cider AuthSessionGuard）：
 * - 当任意 API 或 DRM 密钥请求在刷新 developer token 后仍然返回 401/403 时触发校验；
 * - 使用 AtomicBoolean 单飞防风暴：刷新 dev token 并探测 `/v1/me/storefront`，
 *   仅在确认 media-user-token 已失效时才置位 [sessionExpiredFlow] 弹窗提示用户去手机端重新同步。
 */
object AuthSessionGuard {
    private const val TAG = "AuthSessionGuard"

    private val checking = AtomicBoolean(false)
    private val _sessionExpired = MutableStateFlow(false)
    val sessionExpiredFlow: StateFlow<Boolean> = _sessionExpired.asStateFlow()

    @Volatile
    private var lastCheckedAtMs = 0L

    private val probeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "auth-session-guard").apply { isDaemon = true }
    }

    /** 报告某次已携带最新令牌的请求仍收到 401/403。 */
    fun reportAuthFailure(api: AppleApi, statusCode: Int, source: String = "") {
        if (statusCode != 401 && statusCode != 403) return
        if (!api.isAuthorized()) return
        if (_sessionExpired.value) return
        val now = System.currentTimeMillis()
        if (now - lastCheckedAtMs < 10_000L) return
        if (!checking.compareAndSet(false, true)) return

        lastCheckedAtMs = now
        probeExecutor.execute {
            try {
                Logx.w(TAG, "收到持续 HTTP $statusCode ($source)，开始验证账号登录态")
                runCatching { api.refreshDeveloperToken(force = true) }
                val headers = LinkedHashMap<String, String>().apply {
                    put("Origin", AppleConst.HOME)
                    put("User-Agent", AppleConst.UA)
                    put("Authorization", "Bearer ${api.devToken}")
                    put("Cookie", "media-user-token=${api.userToken}")
                    put("X-Apple-Music-User-Token", api.userToken)
                    put("media-user-token", api.userToken)
                }
                val probe = Http.request(
                    url = AppleConst.AMP + "/v1/me/storefront",
                    method = "GET",
                    headers = headers,
                    connectTimeoutMs = 10_000,
                    readTimeoutMs = 12_000
                )
                if (probe.code == 401 || probe.code == 403) {
                    Logx.e(TAG, "探测 /v1/me/storefront 返回 HTTP ${probe.code}，确认用户登录态已过期")
                    _sessionExpired.value = true
                } else {
                    Logx.i(TAG, "探测 /v1/me/storefront 返回 HTTP ${probe.code}，登录态仍有效（可能是单曲/区服权限）")
                }
            } catch (t: Throwable) {
                Logx.w(TAG, "登录态探测异常（忽略，不误报过期）：${t.message}")
            } finally {
                checking.set(false)
            }
        }
    }

    /** 直接标记会话失效（如 webPlayback 返回明确的重新登录错误码）。 */
    fun markExpired(reason: String) {
        Logx.e(TAG, "标记登录态已过期：$reason")
        _sessionExpired.value = true
    }

    /** 用户关闭提醒弹窗（不清除登录，仅隐藏本次提示）。 */
    fun dismiss() {
        _sessionExpired.value = false
    }

    /** 重新登录或收到手机端新令牌后重置。 */
    fun resetOnLogin() {
        _sessionExpired.value = false
        lastCheckedAtMs = 0L
    }
}
