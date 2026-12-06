package com.applemusic.android.drm

import android.content.Context
import android.media.DeniedByServerException
import android.media.MediaDrm
import android.media.MediaDrmException
import android.media.NotProvisionedException
import android.media.ResourceBusyException
import android.media.UnsupportedSchemeException
import android.os.Build
import com.applemusic.android.util.Logx
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.Executors

/**
 * 系统 Widevine DRM 能力探测与故障诊断（参考 Cider WidevineSupport）：
 * - 应用启动时后台探测设备 Widevine 支持情况、安全级别（L1/L3）与版本；
 * - 区分 4 类故障原因（UNSUPPORTED / REVOKED / SETUP_FAILED / BROKEN），输出清晰中文诊断；
 * - 当系统 Widevine 不可用或运行时出现致命故障时，自动标记回落 WristAm 内置 WVD 解密通道，
 *   并在设置页提供“重置 Widevine 探测”按钮。
 */
object WidevineSupport {
    private const val TAG = "WidevineSupport"
    private const val PREF_NAME = "wristam_widevine_diag"
    private const val KEY_RUNTIME_FAILED_REASON = "runtime_failed_reason"
    private const val KEY_RUNTIME_FAILED_DETAIL = "runtime_failed_detail"

    val WIDEVINE_UUID: UUID = UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")

    enum class FailureReason(val title: String, val advice: String) {
        UNSUPPORTED("设备不支持 Widevine", "将自动使用内置 WVD 解密播放"),
        REVOKED("设备 Widevine 证书受限", "已自动回落内置 WVD 通道"),
        SETUP_FAILED("Widevine 会话初始化失败", "已自动回落内置 WVD 通道，可在设置中重试"),
        BROKEN("系统 Widevine 服务异常", "已自动回落内置 WVD 通道，重启手表可恢复")
    }

    data class Report(
        val probed: Boolean = false,
        val supported: Boolean = false,
        val securityLevel: String = "未知",
        val version: String = "",
        val vendor: String = "",
        val maxSessionCount: Int = 0,
        val failureReason: FailureReason? = null,
        val failureDetail: String = ""
    ) {
        val canUseSystemWidevine: Boolean
            get() = supported && failureReason == null

        fun summaryLine(): String = when {
            !probed -> "正在探测系统 Widevine…"
            failureReason != null -> "${failureReason.title}（${securityLevel}）"
            supported -> "可用 · $securityLevel" + if (version.isNotBlank()) " · v$version" else ""
            else -> "不可用（使用内置 WVD）"
        }
    }

    private val _report = MutableStateFlow(Report())
    val report: StateFlow<Report> = _report.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    private val probeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "widevine-probe").apply { isDaemon = true }
    }

    fun init(context: Context) {
        appContext = context.applicationContext
        probeAsync()
    }

    /** 后台异步探测设备 Widevine 能力。 */
    fun probeAsync() {
        probeExecutor.execute {
            probeNow()
        }
    }

    fun probeNow(): Report {
        val sp = appContext?.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val savedFailName = sp?.getString(KEY_RUNTIME_FAILED_REASON, null)
        val savedFailReason = savedFailName?.let { runCatching { FailureReason.valueOf(it) }.getOrNull() }
        val savedFailDetail = sp?.getString(KEY_RUNTIME_FAILED_DETAIL, "").orEmpty()

        val result = try {
            if (!MediaDrm.isCryptoSchemeSupported(WIDEVINE_UUID)) {
                Report(
                    probed = true,
                    supported = false,
                    securityLevel = "无",
                    failureReason = FailureReason.UNSUPPORTED,
                    failureDetail = "MediaDrm.isCryptoSchemeSupported=false"
                )
            } else {
                var drm: MediaDrm? = null
                try {
                    drm = MediaDrm(WIDEVINE_UUID)
                    val secLevel = runCatching { drm.getPropertyString("securityLevel") }.getOrDefault("L3")
                    val ver = runCatching { drm.getPropertyString(MediaDrm.PROPERTY_VERSION) }.getOrDefault("")
                    val vendor = runCatching { drm.getPropertyString(MediaDrm.PROPERTY_VENDOR) }.getOrDefault("")
                    val maxSessions = runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            drm.maxSessionCount
                        } else {
                            drm.getPropertyString("maxNumberOfSessions").toIntOrNull() ?: 2
                        }
                    }.getOrDefault(2)
                    Report(
                        probed = true,
                        supported = true,
                        securityLevel = secLevel.ifBlank { "L3" },
                        version = ver,
                        vendor = vendor,
                        maxSessionCount = maxSessions,
                        failureReason = savedFailReason,
                        failureDetail = savedFailDetail
                    )
                } finally {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            drm?.close()
                        } else {
                            @Suppress("DEPRECATION")
                            drm?.release()
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (t: Throwable) {
            val reason = classify(t)
            Report(
                probed = true,
                supported = false,
                securityLevel = "异常",
                failureReason = reason,
                failureDetail = t.message ?: t.javaClass.simpleName
            )
        }

        _report.value = result
        Logx.i(
            TAG,
            "Widevine 探测结果: supported=${result.supported} level=${result.securityLevel} " +
                "ver=${result.version} maxSessions=${result.maxSessionCount} " +
                "failure=${result.failureReason} detail=${result.failureDetail}"
        )
        return result
    }

    /** 是否应尝试系统 Widevine HLS 流式直连。 */
    fun canTrySystemWidevine(): Boolean {
        val cur = _report.value
        if (!cur.probed) {
            return probeNow().canUseSystemWidevine
        }
        return cur.canUseSystemWidevine
    }

    /** 设备是否支持同时持有至少 2 个 Widevine 会话（用于 HLS→HLS 无缝衔接）。 */
    fun supportsConcurrentSessions(): Boolean {
        val cur = _report.value
        val rep = if (!cur.probed) probeNow() else cur
        return rep.canUseSystemWidevine && (rep.maxSessionCount == 0 || rep.maxSessionCount >= 2)
    }

    /** 记录一次流式播放期间发生的 Widevine 异常；若是持久性故障则持久化回落标记。 */
    fun recordRuntimeFailure(error: Throwable): FailureReason {
        val reason = classify(error)
        val detail = "${error.javaClass.simpleName}: ${error.message.orEmpty()}".take(180)
        Logx.w(TAG, "记录 Widevine 运行期异常: reason=$reason detail=$detail")
        if (reason == FailureReason.UNSUPPORTED || reason == FailureReason.REVOKED || reason == FailureReason.BROKEN) {
            appContext?.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                ?.edit()
                ?.putString(KEY_RUNTIME_FAILED_REASON, reason.name)
                ?.putString(KEY_RUNTIME_FAILED_DETAIL, detail)
                ?.apply()
            _report.value = _report.value.copy(
                failureReason = reason,
                failureDetail = detail
            )
        }
        return reason
    }

    /** 清除持久化的运行时故障记录并重新探测（供设置页手动恢复）。 */
    fun resetAndReprobe() {
        appContext?.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            ?.edit()
            ?.remove(KEY_RUNTIME_FAILED_REASON)
            ?.remove(KEY_RUNTIME_FAILED_DETAIL)
            ?.apply()
        probeAsync()
    }

    /** 将异常因果链归类为具体的 Widevine 故障原因。 */
    fun classify(error: Throwable): FailureReason {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 8) {
            val msg = cur.message.orEmpty().lowercase()
            when {
                cur is UnsupportedSchemeException -> return FailureReason.UNSUPPORTED
                cur is DeniedByServerException || msg.contains("revoked") || msg.contains("denied") ->
                    return FailureReason.REVOKED
                cur is NotProvisionedException || msg.contains("provision") ->
                    return FailureReason.SETUP_FAILED
                cur is ResourceBusyException || msg.contains("busy") ->
                    return FailureReason.SETUP_FAILED
                cur is MediaDrmException || cur is MediaDrm.MediaDrmStateException ||
                    msg.contains("drm") && (msg.contains("binder") || msg.contains("dead") || msg.contains("crypto")) ->
                    return FailureReason.BROKEN
            }
            cur = cur.cause
            depth++
        }
        return FailureReason.SETUP_FAILED
    }
}
