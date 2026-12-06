package com.applemusic.android.sys

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.applemusic.android.util.Logx
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 网络连通性与计费状态监听（参考 Cider ConnectivityMonitor）：
 * - 基于 ConnectivityManager.registerDefaultNetworkCallback 实时感知在线/离线与 Wi-Fi/蜂窝切换；
 * - 供音频码率自适应（Wi-Fi 256k / 蜂窝 64k）与断网自动等待恢复使用。
 */
object NetworkMonitor {
    private const val TAG = "NetworkMonitor"

    data class Snapshot(
        val isOnline: Boolean = true,
        val isMetered: Boolean = false,
        val transportLabel: String = "未知"
    )

    private val started = AtomicBoolean(false)
    private val _state = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = _state.asStateFlow()

    val isOnline: Boolean get() = _state.value.isOnline
    val isMetered: Boolean get() = _state.value.isMetered

    private var connectivityManager: ConnectivityManager? = null

    fun init(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        connectivityManager = cm
        refreshSnapshot(cm)
        try {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    refreshSnapshot(cm)
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    updateFromCapabilities(caps)
                }

                override fun onLost(network: Network) {
                    refreshSnapshot(cm)
                }

                override fun onUnavailable() {
                    _state.value = Snapshot(isOnline = false, isMetered = false, transportLabel = "离线")
                }
            })
        } catch (t: Throwable) {
            Logx.w(TAG, "注册默认网络回调失败：${t.message}")
        }
    }

    private fun refreshSnapshot(cm: ConnectivityManager) {
        try {
            val active = cm.activeNetwork
            val caps = active?.let { cm.getNetworkCapabilities(it) }
            if (caps == null) {
                _state.value = Snapshot(isOnline = false, isMetered = false, transportLabel = "离线")
            } else {
                updateFromCapabilities(caps)
            }
        } catch (_: Throwable) {
        }
    }

    private fun updateFromCapabilities(caps: NetworkCapabilities) {
        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val online = hasInternet && validated
        val metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val label = when {
            !online -> "离线"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> if (metered) "热点 Wi-Fi" else "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "蜂窝网络"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "蓝牙代理"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "有线网络"
            else -> if (metered) "计费网络" else "在线"
        }
        val next = Snapshot(isOnline = online, isMetered = metered, transportLabel = label)
        if (_state.value != next) {
            _state.value = next
            Logx.i(TAG, "网络变化: online=$online metered=$metered transport=$label")
        }
    }

    /** 若当前离线，最多等待 [timeoutMs] 直到网络恢复；在线则立即返回 true。 */
    suspend fun awaitOnline(timeoutMs: Long = 8_000L): Boolean {
        if (isOnline) return true
        return withTimeoutOrNull(timeoutMs) {
            state.first { it.isOnline }
            true
        } ?: false
    }
}
