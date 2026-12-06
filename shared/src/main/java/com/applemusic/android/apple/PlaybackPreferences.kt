package com.applemusic.android.apple

import android.content.Context
import android.content.SharedPreferences
import com.applemusic.android.sys.NetworkMonitor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 播放、音频与界面体验偏好中心（进程内单例 + SharedPreferences 持久化）：
 * - 音质自适应（Wi-Fi 256k / 蜂窝 64k / 固定高音质 / 固定省流）
 * - HLS 流式秒播开关（系统 Widevine 失败时自动无感回落 WVD 本地解密）
 * - SoundCheck 响度均衡开关（EBU R128 / ITU-R BS.1770 K-weighting）
 * - Autoplay 队列尾端自动续播开关
 * - 歌词副行模式（中文译文 / 罗马音 / 关闭）
 * - 省电/高温动效降级策略（自动 / 始终精简 / 关闭）
 */
object PlaybackPreferences {

    enum class AudioQuality(val label: String, val desc: String) {
        AUTO("自动省流", "Wi-Fi 256k · 蜂窝 64k"),
        HIGH_256("高音质 256k", "始终优先 AAC 256kbps"),
        DATA_SAVER_64("省流 64k", "始终优先 HE-AAC 64kbps")
    }

    enum class LyricsSubtitleMode(val label: String) {
        TRANSLATION("译文"),
        ROMANIZATION("罗马音"),
        OFF("关闭")
    }

    enum class ReduceEffectsMode(val label: String) {
        AUTO("自动"),
        ON("始终精简"),
        OFF("关闭")
    }

    data class Snapshot(
        val audioQuality: AudioQuality = AudioQuality.AUTO,
        val hlsStreamingEnabled: Boolean = true,
        val gaplessPlaybackEnabled: Boolean = false,
        val smoothSkipEnabled: Boolean = false,
        val soundCheckEnabled: Boolean = true,
        val autoplayEnabled: Boolean = true,
        val lyricsSubtitleMode: LyricsSubtitleMode = LyricsSubtitleMode.TRANSLATION,
        val reduceEffectsMode: ReduceEffectsMode = ReduceEffectsMode.AUTO
    )

    private const val PREF_NAME = "wristam_playback_prefs"
    private const val KEY_AUDIO_QUALITY = "audio_quality"
    private const val KEY_HLS_STREAMING = "hls_streaming_enabled"
    private const val KEY_GAPLESS_PLAYBACK = "gapless_playback_enabled"
    private const val KEY_SMOOTH_SKIP = "smooth_skip_enabled"
    private const val KEY_SOUND_CHECK = "sound_check_enabled"
    private const val KEY_AUTOPLAY = "autoplay_enabled"
    private const val KEY_LYRICS_SUBTITLE = "lyrics_subtitle_mode"
    private const val KEY_REDUCE_EFFECTS = "reduce_effects_mode"

    @Volatile
    private var prefs: SharedPreferences? = null

    private val _state = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = _state.asStateFlow()

    val audioQuality: AudioQuality get() = _state.value.audioQuality
    val hlsStreamingEnabled: Boolean get() = _state.value.hlsStreamingEnabled
    val gaplessPlaybackEnabled: Boolean get() = _state.value.gaplessPlaybackEnabled
    val smoothSkipEnabled: Boolean get() = _state.value.smoothSkipEnabled
    val soundCheckEnabled: Boolean get() = _state.value.soundCheckEnabled
    val autoplayEnabled: Boolean get() = _state.value.autoplayEnabled
    val lyricsSubtitleMode: LyricsSubtitleMode get() = _state.value.lyricsSubtitleMode
    val reduceEffectsMode: ReduceEffectsMode get() = _state.value.reduceEffectsMode

    fun init(context: Context) {
        val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs = sp
        _state.value = Snapshot(
            audioQuality = parseEnum(sp.getString(KEY_AUDIO_QUALITY, null), AudioQuality.AUTO),
            hlsStreamingEnabled = sp.getBoolean(KEY_HLS_STREAMING, true),
            gaplessPlaybackEnabled = sp.getBoolean(KEY_GAPLESS_PLAYBACK, false),
            smoothSkipEnabled = sp.getBoolean(KEY_SMOOTH_SKIP, false),
            soundCheckEnabled = sp.getBoolean(KEY_SOUND_CHECK, true),
            autoplayEnabled = sp.getBoolean(KEY_AUTOPLAY, true),
            lyricsSubtitleMode = parseEnum(sp.getString(KEY_LYRICS_SUBTITLE, null), LyricsSubtitleMode.TRANSLATION),
            reduceEffectsMode = parseEnum(sp.getString(KEY_REDUCE_EFFECTS, null), ReduceEffectsMode.AUTO)
        )
    }

    /** 根据当前音质偏好和网络计费状态，决定是否优先选择 64kbps 省流资产（ctrp64）。 */
    fun preferLowBitrate(isMetered: Boolean = NetworkMonitor.isMetered): Boolean = when (audioQuality) {
        AudioQuality.HIGH_256 -> false
        AudioQuality.DATA_SAVER_64 -> true
        AudioQuality.AUTO -> isMetered
    }

    fun setAudioQuality(value: AudioQuality) {
        update { it.copy(audioQuality = value) }
        prefs?.edit()?.putString(KEY_AUDIO_QUALITY, value.name)?.apply()
    }

    fun setHlsStreamingEnabled(enabled: Boolean) {
        update { it.copy(hlsStreamingEnabled = enabled) }
        prefs?.edit()?.putBoolean(KEY_HLS_STREAMING, enabled)?.apply()
    }

    fun setGaplessPlaybackEnabled(enabled: Boolean) {
        update { it.copy(gaplessPlaybackEnabled = enabled) }
        prefs?.edit()?.putBoolean(KEY_GAPLESS_PLAYBACK, enabled)?.apply()
    }

    fun setSmoothSkipEnabled(enabled: Boolean) {
        update { it.copy(smoothSkipEnabled = enabled) }
        prefs?.edit()?.putBoolean(KEY_SMOOTH_SKIP, enabled)?.apply()
    }

    fun setSoundCheckEnabled(enabled: Boolean) {
        update { it.copy(soundCheckEnabled = enabled) }
        prefs?.edit()?.putBoolean(KEY_SOUND_CHECK, enabled)?.apply()
    }

    fun setAutoplayEnabled(enabled: Boolean) {
        update { it.copy(autoplayEnabled = enabled) }
        prefs?.edit()?.putBoolean(KEY_AUTOPLAY, enabled)?.apply()
    }

    fun setLyricsSubtitleMode(mode: LyricsSubtitleMode) {
        update { it.copy(lyricsSubtitleMode = mode) }
        prefs?.edit()?.putString(KEY_LYRICS_SUBTITLE, mode.name)?.apply()
    }

    fun cycleLyricsSubtitleMode(): LyricsSubtitleMode {
        val next = when (lyricsSubtitleMode) {
            LyricsSubtitleMode.TRANSLATION -> LyricsSubtitleMode.ROMANIZATION
            LyricsSubtitleMode.ROMANIZATION -> LyricsSubtitleMode.OFF
            LyricsSubtitleMode.OFF -> LyricsSubtitleMode.TRANSLATION
        }
        setLyricsSubtitleMode(next)
        return next
    }

    fun setReduceEffectsMode(mode: ReduceEffectsMode) {
        update { it.copy(reduceEffectsMode = mode) }
        prefs?.edit()?.putString(KEY_REDUCE_EFFECTS, mode.name)?.apply()
    }

    private fun update(transform: (Snapshot) -> Snapshot) {
        _state.value = transform(_state.value)
    }

    private inline fun <reified T : Enum<T>> parseEnum(raw: String?, fallback: T): T {
        if (raw.isNullOrBlank()) return fallback
        return try {
            enumValueOf<T>(raw)
        } catch (_: Throwable) {
            fallback
        }
    }
}
