package com.applemusic.lyricstool.wear.net

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.applemusic.android.util.Logx
import java.util.concurrent.atomic.AtomicInteger

/**
 * Wear OS 高带宽 Wi-Fi 按需租约管理器（遵循「高带宽网络访问」官方省电指南）：
 * - 手表通过手机蓝牙代理上网时带宽极低；离线批量下载音频期间按需调用 `requestNetwork(TRANSPORT_WIFI)`
 *   并绑定进程网络，加速下载并减少超时；
 * - 采用引用计数管理：最后一个下载/大同步任务结束时立即解绑 `bindProcessToNetwork(null)`
 *   并注销 `NetworkCallback`，让系统迅速关闭手表 Wi-Fi 无线电省电。
 */
class WearWifiNetworkManager(context: Context) {

    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val leaseCount = AtomicInteger(0)
    private val lock = Any()
    private var activeCallback: ConnectivityManager.NetworkCallback? = null
    private var boundNetwork: Network? = null

    fun acquireLease(reason: String) {
        val count = leaseCount.incrementAndGet()
        if (count > 1) return
        val cm = connectivityManager ?: return
        synchronized(lock) {
            if (activeCallback != null) return
            // 若当前默认网络已具备 Wi-Fi 高带宽且畅通，仍登记回调确保下载期间不被回落至蓝牙代理
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    synchronized(lock) {
                        if (leaseCount.get() <= 0) {
                            releaseLocked(cm)
                            return
                        }
                        boundNetwork = network
                        try {
                            cm.bindProcessToNetwork(network)
                            Logx.i(TAG, "已绑定高带宽 Wi-Fi 网络（用途：$reason）")
                        } catch (t: Throwable) {
                            Logx.w(TAG, "绑定 Wi-Fi 网络失败：${t.message}")
                        }
                    }
                }

                override fun onLost(network: Network) {
                    synchronized(lock) {
                        if (boundNetwork == network) {
                            boundNetwork = null
                            try {
                                cm.bindProcessToNetwork(null)
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
            }
            try {
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                cm.requestNetwork(request, callback)
                activeCallback = callback
                Logx.i(TAG, "已申请高带宽 Wi-Fi 租约：$reason")
            } catch (t: Throwable) {
                Logx.w(TAG, "申请 Wi-Fi 网络失败（继续走默认网络）：${t.message}")
                activeCallback = null
            }
        }
    }

    fun releaseLease() {
        val remaining = leaseCount.decrementAndGet().coerceAtLeast(0)
        if (remaining > 0) return
        leaseCount.set(0)
        val cm = connectivityManager ?: return
        synchronized(lock) {
            if (leaseCount.get() == 0) {
                releaseLocked(cm)
            }
        }
    }

    private fun releaseLocked(cm: ConnectivityManager) {
        val cb = activeCallback
        activeCallback = null
        boundNetwork = null
        try {
            cm.bindProcessToNetwork(null)
        } catch (_: Throwable) {
        }
        if (cb != null) {
            try {
                cm.unregisterNetworkCallback(cb)
                Logx.i(TAG, "已释放高带宽 Wi-Fi 租约")
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val TAG = "WearWifiLease"
        private const val ACTION_ADD_WIFI_NETWORK =
            "com.google.android.clockwork.settings.connectivity.wifi.ADD_NETWORK_SETTINGS"

        /** 无已保存 Wi-Fi 时引导用户打开手表添加 Wi-Fi 页面（需 CHANGE_WIFI_STATE 权限）。 */
        fun launchAddWifiSettings(context: Context): Boolean {
            val intent = Intent(ACTION_ADD_WIFI_NETWORK).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return try {
                if (intent.resolveActivity(context.packageManager) != null) {
                    context.startActivity(intent)
                    true
                } else {
                    false
                }
            } catch (t: Throwable) {
                Logx.w(TAG, "无法打开手表 Wi-Fi 设置：${t.message}")
                false
            }
        }
    }
}
