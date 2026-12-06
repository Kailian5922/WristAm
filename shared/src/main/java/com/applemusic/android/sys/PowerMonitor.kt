package com.applemusic.android.sys

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import com.applemusic.android.apple.PlaybackPreferences
import com.applemusic.android.util.Logx
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 电量、亮屏与热节流监听器（参考 Cider PowerStateMonitor）：
 * - 实时监听 SCREEN_ON / SCREEN_OFF / POWER_SAVE_MODE_CHANGED 以及 API 29+ ThermalStatus；
 * - 供 PlayActivityManager 调整息屏上报间隔（亮屏 5s / 息屏 15s）；
 * - 供 Wear UI 在省电模式或手表温升时自动降级动态背景/景深模糊动效。
 */
object PowerMonitor {
    private const val TAG = "PowerMonitor"

    data class Snapshot(
        val isInteractive: Boolean = true,
        val isPowerSaveMode: Boolean = false,
        val isThermallyThrottled: Boolean = false
    ) {
        val autoReduceEffects: Boolean get() = isPowerSaveMode || isThermallyThrottled
    }

    private val started = AtomicBoolean(false)
    private val _state = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = _state.asStateFlow()

    val isInteractive: Boolean get() = _state.value.isInteractive
    val isPowerSaveMode: Boolean get() = _state.value.isPowerSaveMode
    val isThermallyThrottled: Boolean get() = _state.value.isThermallyThrottled

    /** 综合用户偏好与系统功耗/热状态，判断是否应精简 GPU 动效。 */
    fun shouldReduceEffects(): Boolean = when (PlaybackPreferences.reduceEffectsMode) {
        PlaybackPreferences.ReduceEffectsMode.ON -> true
        PlaybackPreferences.ReduceEffectsMode.OFF -> false
        PlaybackPreferences.ReduceEffectsMode.AUTO -> _state.value.autoReduceEffects
    }

    fun init(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return

        val initialThermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
        } else {
            false
        }
        _state.value = Snapshot(
            isInteractive = pm.isInteractive,
            isPowerSaveMode = pm.isPowerSaveMode,
            isThermallyThrottled = initialThermal
        )

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                val cur = _state.value
                val next = when (action) {
                    Intent.ACTION_SCREEN_ON -> cur.copy(isInteractive = true)
                    Intent.ACTION_SCREEN_OFF -> cur.copy(isInteractive = false)
                    PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> cur.copy(isPowerSaveMode = pm.isPowerSaveMode)
                    else -> cur
                }
                if (next != cur) {
                    _state.value = next
                    Logx.i(TAG, "电源状态变化: interactive=${next.isInteractive} powerSave=${next.isPowerSaveMode}")
                }
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appCtx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appCtx.registerReceiver(receiver, filter)
            }
        } catch (t: Throwable) {
            Logx.w(TAG, "注册电源状态广播失败：${t.message}")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                pm.addThermalStatusListener { status ->
                    val throttled = status >= PowerManager.THERMAL_STATUS_MODERATE
                    val cur = _state.value
                    if (cur.isThermallyThrottled != throttled) {
                        _state.value = cur.copy(isThermallyThrottled = throttled)
                        Logx.i(TAG, "热节流状态变化: status=$status throttled=$throttled")
                    }
                }
            } catch (t: Throwable) {
                Logx.w(TAG, "注册热节流监听失败：${t.message}")
            }
        }
    }
}
