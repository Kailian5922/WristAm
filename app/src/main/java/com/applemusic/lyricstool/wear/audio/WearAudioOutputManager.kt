package com.applemusic.lyricstool.wear.audio

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.applemusic.android.util.Logx
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class WearAudioOutputState(
    val hasExternalOutput: Boolean = false,
    val hasBuiltinSpeaker: Boolean = false,
    val outputName: String = "",
    val outputType: Int = AudioDeviceInfo.TYPE_UNKNOWN
)

/**
 * Wear OS 音频输出设备监测与引导器（遵循 Wear OS 音频播放官方指南）：
 * - 实时监测蓝牙 A2DP / BLE Audio（Headset / Speaker / Broadcast）/ 有线与 USB 耳机；
 * - Wear OS 5+ 优先呼出系统媒体输出切换器，不支持或旧系统平滑回退至系统蓝牙音频配对设置；
 * - 配合 ExoPlayer `setSuppressPlaybackOnUnsuitableOutput(true)` 与
 *   `WearUnsuitableOutputPlaybackSuppressionResolverListener` 彻底防止手表外放误播。
 */
class WearAudioOutputManager(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(queryOutputState())
    val state: StateFlow<WearAudioOutputState> = _state.asStateFlow()

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refresh()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refresh()
        }
    }

    init {
        try {
            audioManager?.registerAudioDeviceCallback(deviceCallback, mainHandler)
        } catch (t: Throwable) {
            Logx.w(TAG, "注册音频设备监听失败：${t.message}")
        }
    }

    fun refresh() {
        _state.value = queryOutputState()
    }

    private fun queryOutputState(): WearAudioOutputState {
        val am = audioManager ?: return WearAudioOutputState()
        if (!appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_AUDIO_OUTPUT)) {
            return WearAudioOutputState()
        }
        val outputs = try {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        } catch (_: Throwable) {
            return WearAudioOutputState()
        }
        val external = outputs.firstOrNull { isPreferredExternalMediaOutput(it.type) }
        val hasSpeaker = outputs.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        val label = when {
            external != null -> external.productName?.toString()?.trim().orEmpty().ifBlank { "蓝牙音频" }
            hasSpeaker -> "手表扬声器"
            else -> "未连接音频"
        }
        return WearAudioOutputState(
            hasExternalOutput = external != null,
            hasBuiltinSpeaker = hasSpeaker,
            outputName = label,
            outputType = external?.type ?: if (hasSpeaker) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else AudioDeviceInfo.TYPE_UNKNOWN
        )
    }

    companion object {
        private const val TAG = "WearAudioOutput"
        private const val FILTER_TYPE_AUDIO = 1
        private const val ACTION_MEDIA_OUTPUT = "com.android.systemui.action.LAUNCH_MEDIA_OUTPUT_DIALOG"
        private const val EXTRA_PACKAGE_NAME = "package_name"

        private fun isPreferredExternalMediaOutput(type: Int): Boolean {
            if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                type == AudioDeviceInfo.TYPE_USB_DEVICE
            ) {
                return true
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
            ) {
                return true
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                type == AudioDeviceInfo.TYPE_BLE_BROADCAST
            ) {
                return true
            }
            return false
        }

        /**
         * 打开系统媒体输出切换器（Wear OS 5+），若当前 ROM 不支持则自动回退到蓝牙音频配对界面。
         */
        fun launchAudioOutputSelector(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val switcherIntent = Intent(ACTION_MEDIA_OUTPUT).apply {
                    setPackage("com.android.systemui")
                    putExtra(EXTRA_PACKAGE_NAME, context.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (tryStartActivity(context, switcherIntent)) {
                    return true
                }
            }
            return launchBluetoothAudioSettings(context, closeOnConnect = true)
        }

        /** 按官方音频指南携带 audio 过滤参数打开 Wear OS 蓝牙耳机连接设置页。 */
        fun launchBluetoothAudioSettings(context: Context, closeOnConnect: Boolean = true): Boolean {
            val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra("EXTRA_CONNECTION_ONLY", true)
                if (closeOnConnect) {
                    putExtra("EXTRA_CLOSE_ON_CONNECT", true)
                }
                putExtra("android.bluetooth.devicepicker.extra.FILTER_TYPE", FILTER_TYPE_AUDIO)
            }
            return tryStartActivity(context, intent)
        }

        private fun tryStartActivity(context: Context, intent: Intent): Boolean {
            return try {
                if (intent.resolveActivity(context.packageManager) != null) {
                    context.startActivity(intent)
                    true
                } else {
                    false
                }
            } catch (t: Throwable) {
                Logx.w(TAG, "启动音频输出设置失败：${t.message}")
                false
            }
        }
    }
}
