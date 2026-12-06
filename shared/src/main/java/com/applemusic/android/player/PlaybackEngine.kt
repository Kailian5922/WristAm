package com.applemusic.android.player

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import com.applemusic.android.apple.AppleCache
import com.applemusic.android.apple.AppleConst
import com.applemusic.android.apple.AppleDownloader
import com.applemusic.android.apple.AppleLibrarySync
import com.applemusic.android.apple.MusicRepository
import com.applemusic.android.apple.PlayActivityManager
import com.applemusic.android.apple.PlaybackPreferences
import com.applemusic.android.apple.WebPlaybackCache
import com.applemusic.android.drm.AppleMusicMediaDrmCallback
import com.applemusic.android.drm.WidevineSupport
import com.applemusic.android.hls.AppleHlsRewritingDataSource
import com.applemusic.android.util.Logx
import com.applemusic.shared.R
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 播放引擎（单例）：
 * - 双通道混合播放：优先本地离线/缓存 -> 次选 HLS 系统 Widevine 流式秒播（重写 ISO-23001-7）-> 自动无感回落内置 WVD 本地解密；
 * - 内置纯 Kotlin ITU-R BS.1770 SoundCheck 响度均衡器；
 * - 完整播放模式：单曲/列表循环、无损随机（保留原序）、Play Next / Play Later、队列删除、尾端 Autoplay 智能续播、连续失败熔断器；
 * - 30 分钟 WebPlayback 预热（队列后 1~3 首）+ PlayActivity 播放记录回写；
 * - MediaSession 自定义快捷按钮（收藏 / 开启电台），与 Wear OS 系统媒体控件同步。
 */
@OptIn(UnstableApi::class)
object PlaybackEngine {

    private const val TAG = "PlaybackEngine"
    const val ACTION_OPEN_NOW_PLAYING = "com.applemusic.android.action.OPEN_NOW_PLAYING"
    const val CMD_TOGGLE_FAVORITE = "com.applemusic.android.cmd.TOGGLE_FAVORITE"
    const val CMD_START_RADIO = "com.applemusic.android.cmd.START_RADIO"

    private const val QUEUE_LOW_WATER = 4
    private const val AUTOPLAY_LOW_WATER = 5
    private const val MAX_CONSECUTIVE_FAILURES = 5
    private const val GAPLESS_ONLINE_LEAD_MS = 20_000L
    private const val GAPLESS_SHORT_TRACK_THRESHOLD_MS = 25_000L
    private const val SMOOTH_SKIP_FADE_OUT_MS = 220L
    private const val SMOOTH_SKIP_FADE_IN_MS = 280L
    private const val SMOOTH_SKIP_STEP_MS = 22L
    private const val PLAYBACK_PREFERENCES = "playback_state"
    private const val PLAYBACK_STATE_KEY = "queue_snapshot"
    private const val KEY_REPEAT_MODE = "repeat_mode"
    private const val KEY_SHUFFLE_ENABLED = "shuffle_enabled"
    private const val PERSIST_INTERVAL_MS = 5_000L
    private const val MAX_PERSISTED_WINDOW = 60

    enum class RepeatMode(val code: Int, val label: String) {
        OFF(0, "顺序"),
        ALL(1, "列表循环"),
        ONE(2, "单曲循环")
    }

    enum class PlaybackChannel {
        NONE,
        LOCAL_FILE,
        HLS_STREAM
    }

    private data class GaplessCandidate(
        val gen: Long,
        val targetQueueIndex: Int,
        val uri: String,
        val channel: PlaybackChannel,
        val bitrateLabel: String,
        val offline: Boolean
    )

    data class Snapshot(
        val queue: List<String> = emptyList(),
        val queueIndex: Int = -1,
        val playingIndex: Int = -1,
        val currentSong: AppleLibrarySync.SongRow? = null,
        val targetSong: AppleLibrarySync.SongRow? = null,
        val isPlaying: Boolean = false,
        val playbackState: Int = Player.STATE_IDLE,
        val preparing: Boolean = false,
        val preparingNote: String = "",
        val durationMs: Long = 0L,
        val seekRevision: Long = 0L,
        val revision: Long = 0L,
        val repeatMode: RepeatMode = RepeatMode.OFF,
        val shuffleEnabled: Boolean = false,
        val autoplayEnabled: Boolean = true,
        val playbackChannel: PlaybackChannel = PlaybackChannel.NONE,
        val streamBitrateLabel: String = ""
    )

    @Volatile
    var player: ExoPlayer? = null
        private set

    private val main = Handler(Looper.getMainLooper())
    private val prepareExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "audio-prepare").apply { isDaemon = true }
    }
    private val gaplessExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "audio-gapless").apply { isDaemon = true }
    }
    private val maintenanceExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "playback-maint").apply { isDaemon = true }
    }
    private val autoplayExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "autoplay-refill").apply { isDaemon = true }
    }

    @Volatile
    private var activePrepareFuture: Future<*>? = null

    @Volatile
    private var gaplessPrepareFuture: Future<*>? = null

    @Volatile
    private var queuedGapless: GaplessCandidate? = null

    @Volatile
    private var gaplessPreparingKey: String? = null

    @Volatile
    private var hlsConcurrentGaplessBlocked: Boolean = false

    @Volatile
    private var activeTrackReachedReady: Boolean = false

    @Volatile
    private var activeTrackDurationHintMs: Long = 0L

    private val gaplessCheckRunnable = Runnable {
        maybePrepareGaplessNext()
    }

    // 轻量 Smooth Skip 音量包络状态（仅在主线程读写，避免静音卡死）
    @Volatile
    private var pendingSmoothFadeInGen: Long = -1L

    @Volatile
    private var fadeOutInProgress: Boolean = false

    @Volatile
    private var fadeOutUntilElapsedMs: Long = 0L

    private var activeVolumeFadeRunnable: Runnable? = null
    private var deferredLaunchRunnable: Runnable? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var restorePositionMs = 0L

    @Volatile
    private var restorePlayWhenReady = false

    @Volatile
    private var pendingPlaybackRestore = false

    private val playGeneration = AtomicLong(0L)
    private val queueEpoch = AtomicLong(0L)
    private val seekCounter = AtomicLong(0L)
    private val stateRevision = AtomicLong(0L)

    private val persistSnapshotRunnable = object : Runnable {
        override fun run() {
            persistQueueState()
            if (isPlaying()) main.postDelayed(this, PERSIST_INTERVAL_MS)
        }
    }

    private val queue = ArrayList<String>()
    private val originalQueueOrder = ArrayList<String>()

    @Volatile
    var queueIndex = -1
        private set

    @Volatile
    private var skipPendingForQueueContinuation = false

    @Volatile
    private var playingIndex = -1

    @Volatile
    var preparing = false
        private set

    @Volatile
    var preparingNote = ""

    @Volatile
    var repeatMode: RepeatMode = RepeatMode.OFF
        private set

    @Volatile
    var shuffleEnabled: Boolean = false
        private set

    @Volatile
    private var activePlaybackChannel: PlaybackChannel = PlaybackChannel.NONE

    @Volatile
    private var activeStreamBitrateLabel: String = ""

    @Volatile
    private var activePlayContext: PlayActivityManager.PlayContext = PlayActivityManager.PlayContext()

    @Volatile
    private var activeTrackOffline: Boolean = false

    @Volatile
    private var trackActivityReported = false

    @Volatile
    private var consecutiveFailures = 0

    private val badUris = HashSet<String>()

    @Volatile
    private var lastIoRetryUri: String? = null

    @Volatile
    private var lastStreamFallbackUri: String? = null

    // Autoplay 智能续播状态
    private val autoplayFetching = AtomicBoolean(false)

    @Volatile
    private var autoplayStationId: String = ""

    @Volatile
    private var autoplayStationEpoch: Long = -1L

    private val autoplaySeenIds = HashSet<String>()

    // MediaSession 自定义按钮状态
    @Volatile
    private var currentFavoriteFlag = false

    private val _stateFlow = MutableStateFlow(Snapshot())
    val stateFlow: StateFlow<Snapshot> = _stateFlow.asStateFlow()

    private val stateListeners = CopyOnWriteArraySet<() -> Unit>()

    @Volatile
    var onStateChanged: (() -> Unit)? = null

    @Volatile
    var onQueueLow: ((remaining: Int) -> Unit)? = null

    @Volatile
    var onQueueEnded: (() -> Boolean)? = null

    @Volatile
    var onPrefetchLyrics: ((String) -> Unit)? = null

    /** MediaSession 通知栏/系统控件点击“收藏”按钮时的回调。 */
    @Volatile
    var onToggleFavoriteCommand: (() -> Unit)? = null

    /** MediaSession 通知栏/系统控件点击“以此歌开电台”按钮时的回调。 */
    @Volatile
    var onStartRadioCommand: (() -> Unit)? = null

    private var mediaSession: MediaSession? = null
    private var selfControllerFuture: ListenableFuture<MediaController>? = null
    private var selfController: MediaController? = null
    private var mediaSessionServiceClass: Class<out MediaSessionService>? = null

    fun addStateListener(listener: () -> Unit) {
        stateListeners.add(listener)
    }

    fun removeStateListener(listener: () -> Unit) {
        stateListeners.remove(listener)
    }

    fun session(): MediaSession? = mediaSession

    /** 更新系统媒体控件（通知栏/表盘媒体控制器）的收藏心形状态。 */
    fun updateMediaSessionFavoriteState(isFavorited: Boolean) {
        if (currentFavoriteFlag == isFavorited && mediaSession != null) return
        currentFavoriteFlag = isFavorited
        main.post { applyCustomMediaSessionLayout() }
    }

    private fun applyCustomMediaSessionLayout() {
        val session = mediaSession ?: return
        try {
            val favIcon = if (currentFavoriteFlag) {
                R.drawable.ic_apple_music_favorite_filled
            } else {
                R.drawable.ic_apple_music_favorite_outline
            }
            val favButton = CommandButton.Builder()
                .setDisplayName(if (currentFavoriteFlag) "取消收藏" else "收藏")
                .setIconResId(favIcon)
                .setSessionCommand(SessionCommand(CMD_TOGGLE_FAVORITE, Bundle.EMPTY))
                .build()
            val radioButton = CommandButton.Builder()
                .setDisplayName("电台")
                .setIconResId(R.drawable.ic_apple_music_radio)
                .setSessionCommand(SessionCommand(CMD_START_RADIO, Bundle.EMPTY))
                .build()
            session.setCustomLayout(ImmutableList.of(favButton, radioButton))
        } catch (t: Throwable) {
            Logx.w(TAG, "更新 MediaSession 自定义按钮失败：${t.message}")
        }
    }

    private fun dispatchStateChanged() {
        val emit = Runnable {
            val snap = buildSnapshot()
            _stateFlow.value = snap
            try {
                onStateChanged?.invoke()
            } catch (_: Throwable) {
            }
            for (l in stateListeners) {
                try {
                    l()
                } catch (_: Throwable) {
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            emit.run()
        } else {
            main.post(emit)
        }
    }

    private fun buildSnapshot(): Snapshot {
        val qCopy: List<String>
        val qIdx: Int
        val pIdx: Int
        val playingUri: String?
        val targetUri: String?
        synchronized(queue) {
            qCopy = ArrayList(queue)
            qIdx = queueIndex
            pIdx = playingIndex
            playingUri = queue.getOrNull(pIdx)
            targetUri = queue.getOrNull(qIdx)
        }
        val curSong = playingUri?.let { MusicRepository.findSong(it) }
            ?: targetUri?.let { MusicRepository.findSong(it) }
        val tgtSong = targetUri?.let { MusicRepository.findSong(it) }
        val p = player
        val exoDur = p?.duration?.takeIf { it > 0L } ?: 0L
        val dur = if (exoDur > 0L) exoDur else (curSong?.durationMs ?: 0L)
        return Snapshot(
            queue = qCopy,
            queueIndex = qIdx,
            playingIndex = pIdx,
            currentSong = curSong,
            targetSong = tgtSong,
            isPlaying = p?.isPlaying == true,
            playbackState = p?.playbackState ?: Player.STATE_IDLE,
            preparing = preparing,
            preparingNote = preparingNote,
            durationMs = dur,
            seekRevision = seekCounter.get(),
            revision = stateRevision.incrementAndGet(),
            repeatMode = repeatMode,
            shuffleEnabled = shuffleEnabled,
            autoplayEnabled = PlaybackPreferences.autoplayEnabled,
            playbackChannel = activePlaybackChannel,
            streamBitrateLabel = activeStreamBitrateLabel
        )
    }

    fun init(
        context: Context,
        serviceClass: Class<out MediaSessionService>? = null
    ) {
        appContext = context.applicationContext
        if (serviceClass != null) {
            mediaSessionServiceClass = serviceClass
        } else if (mediaSessionServiceClass == null) {
            mediaSessionServiceClass = try {
                @Suppress("UNCHECKED_CAST")
                Class.forName("com.applemusic.lyricstool.wear.WearMusicService") as Class<out MediaSessionService>
            } catch (_: Throwable) {
                MusicService::class.java
            }
        }
        if (player != null) {
            dispatchStateChanged()
            return
        }

        // 注入纯 Kotlin SoundCheck 响度均衡器（ITU-R BS.1770 K-weighting）
        val renderersFactory = object : DefaultRenderersFactory(context.applicationContext) {
            override fun buildAudioSink(
                ctx: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                return DefaultAudioSink.Builder(ctx)
                    .setAudioProcessors(arrayOf(SoundCheckAudioProcessor()))
                    .build()
            }
        }

        val p = ExoPlayer.Builder(context.applicationContext, renderersFactory).build()
        p.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            /* handleAudioFocus = */ true
        )
        p.setHandleAudioBecomingNoisy(true)
        // 灭屏播放保活，避免 Wear OS Doze 中断音频解码
        p.setWakeMode(C.WAKE_MODE_LOCAL)

        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                Logx.i(TAG, "playbackState=$playbackState (1=IDLE 2=BUFFERING 3=READY 4=ENDED)")
                if (playbackState == Player.STATE_READY) {
                    activeTrackReachedReady = true
                    val dur = p.duration.takeIf { it > 0L } ?: currentSong()?.durationMs ?: 0L
                    if (dur > 0L) activeTrackDurationHintMs = dur
                    preparing = false
                    preparingNote = ""
                    lastIoRetryUri = null
                    lastStreamFallbackUri = null
                    consecutiveFailures = 0
                    if (p.isPlaying) {
                        startSmoothFadeInIfArmed(p)
                    }
                    scheduleGaplessCheck()
                }
                if (playbackState == Player.STATE_ENDED) {
                    invalidateGaplessNext(reschedule = false)
                    reportTrackEnd(PlayActivityManager.END_REASON_NATURAL)
                    if (repeatMode == RepeatMode.ONE) {
                        p.seekTo(0L)
                        p.play()
                        trackActivityReported = false
                        reportTrackStartIfNeeded()
                    } else {
                        next(autoAdvance = true)
                    }
                }
                persistQueueState()
                dispatchStateChanged()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                Logx.i(TAG, "isPlaying=$isPlaying")
                main.removeCallbacks(persistSnapshotRunnable)
                persistQueueState()
                if (isPlaying) {
                    startSmoothFadeInIfArmed(p)
                    reportTrackStartIfNeeded()
                    main.postDelayed(persistSnapshotRunnable, PERSIST_INTERVAL_MS)
                    scheduleGaplessCheck()
                } else {
                    main.removeCallbacks(gaplessCheckRunnable)
                    if (!fadeOutInProgress && p.playbackState == Player.STATE_READY && trackActivityReported) {
                        reportTrackEnd(PlayActivityManager.END_REASON_PAUSE)
                    }
                }
                dispatchStateChanged()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) return
                val queued = queuedGapless ?: return
                val tag = mediaItem?.localConfiguration?.tag as? GaplessCandidate
                val matched = (tag != null && tag == queued) ||
                    (mediaItem?.mediaId == queued.uri && p.currentMediaItemIndex > 0)
                if (!matched) return
                handleGaplessAutoTransition(p, queued)
            }

            override fun onPlayerError(error: PlaybackException) {
                cancelVolumeFade(restoreUnity = true)
                Logx.e(TAG, "播放器错误：${error.errorCodeName} ${error.message}", error)
                var cause: Throwable? = error.cause
                var depth = 0
                while (cause != null && depth < 8) {
                    Logx.e(TAG, "  因果[$depth] ${cause.javaClass.simpleName}: ${cause.message}")
                    cause = cause.cause
                    depth++
                }

                val isDrmError = error.errorCode in 6000..6999 ||
                    error.errorCodeName.contains("DRM", ignoreCase = true)

                // 隔离保护：若主曲目已正常就绪播放，错误来自预挂的无缝下一首，则剥离下一首并无缝恢复主曲目
                val queued = queuedGapless
                if (queued != null && activeTrackReachedReady && p.currentMediaItemIndex == 0) {
                    if (queued.channel == PlaybackChannel.HLS_STREAM && isDrmError) {
                        hlsConcurrentGaplessBlocked = true
                        Logx.w(TAG, "设备双 Widevine 会话受限，已自动关闭 HLS→HLS 预挂（本地文件无缝仍生效）")
                    } else {
                        Logx.w(TAG, "无缝预挂曲目 ${queued.uri} 异常 (${error.errorCodeName})，剥离预挂并恢复主曲目播放")
                    }
                    val resumePos = p.currentPosition.coerceAtLeast(0L)
                    invalidateGaplessNext(reschedule = false)
                    try {
                        p.prepare()
                        if (resumePos > 0L) p.seekTo(resumePos)
                        p.playWhenReady = true
                        return
                    } catch (t: Throwable) {
                        Logx.w(TAG, "就地恢复主曲目失败，转为常规恢复：${t.message}")
                    }
                } else if (queued != null && p.currentMediaItemIndex > 0) {
                    // 播放器已切至预挂的下一首但发生错误：先同步引擎指针到下一首再走常规回落逻辑
                    val resolvedIdx = synchronized(queue) {
                        if (queue.getOrNull(queued.targetQueueIndex) == queued.uri) {
                            queued.targetQueueIndex
                        } else {
                            queue.indexOf(queued.uri).takeIf { it >= 0 } ?: playingIndex
                        }
                    }
                    synchronized(queue) {
                        playingIndex = resolvedIdx
                        queueIndex = resolvedIdx
                    }
                    activePlaybackChannel = queued.channel
                    activeStreamBitrateLabel = queued.bitrateLabel
                    activeTrackOffline = queued.offline
                    queuedGapless = null
                    gaplessPreparingKey = null
                }

                val curUri = currentUri()
                val expectedGen = playGeneration.get()
                val expectedIndex = if (playingIndex >= 0) playingIndex else queueIndex

                // 若当前是 HLS 系统 Widevine 流式直连失败，无感回落到内置 WVD 本地解密通道
                if (activePlaybackChannel == PlaybackChannel.HLS_STREAM &&
                    curUri != null &&
                    lastStreamFallbackUri != curUri
                ) {
                    lastStreamFallbackUri = curUri
                    if (isDrmError) {
                        WidevineSupport.recordRuntimeFailure(error)
                    } else {
                        val cleanId = curUri.removePrefix("apple:")
                        WebPlaybackCache.invalidate(cleanId)
                    }
                    Logx.w(TAG, "HLS 流式播放异常 (${error.errorCodeName})，自动无感回落本地 WVD 解密通道：$curUri")
                    preparing = true
                    preparingNote = "切换本地解码…"
                    dispatchStateChanged()
                    val resumePos = p.currentPosition.coerceAtLeast(0L)
                    main.post {
                        if (playGeneration.get() == expectedGen && currentUri() == curUri) {
                            queueIndex = expectedIndex.coerceAtLeast(0)
                            prepareAndPlay(
                                uri = curUri,
                                resumePositionMs = resumePos,
                                playWhenReady = true,
                                forceLocalFallback = true
                            )
                        }
                    }
                    return
                }

                if (error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ||
                    error.errorCodeName.contains("IO")
                ) {
                    if (curUri != null && lastIoRetryUri != curUri) {
                        lastIoRetryUri = curUri
                        Logx.w(TAG, "检测到 IO 文件错误，后台清理失效缓存后重载：$curUri")
                        val cleanId = curUri.removePrefix("apple:")
                        maintenanceExecutor.execute {
                            try {
                                MusicRepository.cache.invalidate(cleanId, includePinned = false)
                            } catch (_: Throwable) {
                            }
                            main.postDelayed({
                                if (playGeneration.get() == expectedGen && currentUri() == curUri) {
                                    queueIndex = expectedIndex.coerceAtLeast(0)
                                    prepareAndPlay(
                                        curUri,
                                        resumePositionMs = 0L,
                                        playWhenReady = true,
                                        forceLocalFallback = true
                                    )
                                }
                            }, 500L)
                        }
                        return
                    }
                }
                failPlayback(expectedIndex.coerceAtLeast(0), error.errorCodeName)
            }

            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                dispatchStateChanged()
            }
        })
        player = p
        restoreQueueState()
        Logx.i(TAG, "ExoPlayer 已初始化（SoundCheck + Gapless 无缝 + 混合 HLS/WVD 引擎就绪）")
        registerMediaSession(context.applicationContext, p)
        dispatchStateChanged()
    }

    private fun reportTrackStartIfNeeded() {
        if (trackActivityReported) return
        val song = currentSong() ?: return
        trackActivityReported = true
        PlayActivityManager.onTrackStart(
            song = song,
            positionMs = positionMs(),
            durationMs = durationMs(),
            offline = activeTrackOffline,
            context = activePlayContext,
            autoplayEnabled = PlaybackPreferences.autoplayEnabled,
            repeatMode = repeatMode.code,
            shuffleEnabled = shuffleEnabled
        )
    }

    private fun reportTrackEnd(reason: Int, overridePositionMs: Long? = null) {
        if (!trackActivityReported) return
        trackActivityReported = false
        PlayActivityManager.onTrackEnd(
            endPositionMs = overridePositionMs ?: positionMs(),
            endReasonType = reason,
            autoplayEnabled = PlaybackPreferences.autoplayEnabled,
            repeatMode = repeatMode.code,
            shuffleEnabled = shuffleEnabled
        )
    }

    private fun registerMediaSession(ctx: Context, p: Player) {
        if (mediaSession != null) return
        try {
            val callback = object : MediaSession.Callback {
                override fun onConnect(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo
                ): MediaSession.ConnectionResult {
                    val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
                        .buildUpon()
                        .add(SessionCommand(CMD_TOGGLE_FAVORITE, Bundle.EMPTY))
                        .add(SessionCommand(CMD_START_RADIO, Bundle.EMPTY))
                        .build()
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                        .setAvailableSessionCommands(sessionCommands)
                        .build()
                }

                override fun onCustomCommand(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    customCommand: SessionCommand,
                    args: Bundle
                ): ListenableFuture<SessionResult> {
                    when (customCommand.customAction) {
                        CMD_TOGGLE_FAVORITE -> {
                            Logx.i(TAG, "MediaSession 自定义命令：收藏切换")
                            onToggleFavoriteCommand?.invoke()
                        }
                        CMD_START_RADIO -> {
                            Logx.i(TAG, "MediaSession 自定义命令：以此歌开电台")
                            onStartRadioCommand?.invoke()
                        }
                    }
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
            }

            val builder = MediaSession.Builder(ctx, RadioPlayer(p))
                .setCallback(callback)
            val appIntent = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
            if (appIntent != null) {
                appIntent.action = ACTION_OPEN_NOW_PLAYING
                appIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                val openApp = PendingIntent.getActivity(
                    ctx,
                    0,
                    appIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                builder.setSessionActivity(openApp)
            }
            mediaSession = builder.build()
            applyCustomMediaSessionLayout()
            Logx.i(TAG, "MediaSession 已注册（含收藏/电台快捷指令）")
            connectSelfController(ctx)
        } catch (t: Throwable) {
            Logx.w(TAG, "MediaSession 注册失败：${t.message}")
        }
    }

    private fun connectSelfController(ctx: Context) {
        if (mediaSession == null || selfControllerFuture != null) return
        try {
            val targetService = mediaSessionServiceClass ?: MusicService::class.java
            val token = SessionToken(ctx, ComponentName(ctx, targetService))
            val future = MediaController.Builder(ctx, token).buildAsync()
            selfControllerFuture = future
            future.addListener(
                {
                    try {
                        selfController = future.get()
                        Logx.i(TAG, "已连接自身 MediaController（经 ${targetService.simpleName}）")
                    } catch (t: Throwable) {
                        Logx.w(TAG, "自身 MediaController 连接失败：${t.message}")
                    }
                },
                ContextCompat.getMainExecutor(ctx)
            )
        } catch (t: Throwable) {
            Logx.w(TAG, "构造自身 MediaController 失败：${t.message}")
        }
    }

    /** 服务准备 stopSelf 前先解绑 selfController，消除自绑定泄漏。 */
    fun releaseSelfController() {
        val future = selfControllerFuture
        selfControllerFuture = null
        if (future != null) {
            try {
                MediaController.releaseFuture(future)
            } catch (_: Throwable) {
            }
        }
        try {
            selfController?.release()
        } catch (_: Throwable) {
        }
        selfController = null
    }

    private class RadioPlayer(player: Player) : ForwardingPlayer(player) {
        private val extra = intArrayOf(
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_PLAY_PAUSE
        )

        override fun getAvailableCommands(): Player.Commands {
            var b = super.getAvailableCommands().buildUpon()
            for (c in extra) b = b.add(c)
            return b.build()
        }

        override fun isCommandAvailable(command: Int): Boolean {
            if (extra.contains(command)) return true
            return super.isCommandAvailable(command)
        }

        override fun hasNextMediaItem(): Boolean = true
        override fun hasPreviousMediaItem(): Boolean = true

        override fun play() {
            val p = wrappedPlayer
            if (pendingPlaybackRestore || p.mediaItemCount == 0 || p.playbackState == Player.STATE_IDLE ||
                p.playbackState == Player.STATE_ENDED
            ) {
                PlaybackEngine.playOrResume()
            } else {
                super.play()
            }
        }

        override fun seekToNext() {
            Logx.i(TAG, "媒体按键：下一首")
            PlaybackEngine.next()
        }

        override fun seekToNextMediaItem() = seekToNext()

        override fun seekToPrevious() {
            Logx.i(TAG, "媒体按键：上一首")
            PlaybackEngine.prev()
        }

        override fun seekToPreviousMediaItem() = seekToPrevious()
    }

    // ─────────────────────────── 播放模式与队列编辑 ───────────────────────────

    fun cycleRepeatMode(): RepeatMode {
        val next = when (repeatMode) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        setRepeatMode(next)
        return next
    }

    fun setRepeatMode(mode: RepeatMode) {
        repeatMode = mode
        appContext?.getSharedPreferences(PLAYBACK_PREFERENCES, Context.MODE_PRIVATE)
            ?.edit()?.putString(KEY_REPEAT_MODE, mode.name)?.apply()
        invalidateGaplessNext(reschedule = true)
        dispatchStateChanged()
    }

    /** 设置页切换无缝播放开关时即时生效（关闭时移除已预挂的下一首，开启时按需重排）。 */
    fun onGaplessPreferenceChanged(enabled: Boolean) {
        main.post {
            if (enabled) {
                scheduleGaplessCheck()
            } else {
                invalidateGaplessNext(reschedule = false)
            }
        }
    }

    /** 设置页关闭轻量平滑切歌时立即恢复满音量，避免残留音量包络。 */
    fun onSmoothSkipPreferenceChanged(enabled: Boolean) {
        if (!enabled) {
            cancelVolumeFade(restoreUnity = true)
        }
    }

    /** 切换随机播放并完整保留原始队列顺序，关闭随机时无损恢复原位置。 */
    fun toggleShuffle(): Boolean {
        val enable = !shuffleEnabled
        synchronized(queue) {
            if (queue.size <= 1) {
                shuffleEnabled = enable
            } else if (enable) {
                originalQueueOrder.clear()
                originalQueueOrder.addAll(queue)
                val curIdx = if (playingIndex in queue.indices) playingIndex else queueIndex.coerceIn(0, queue.lastIndex)
                val curUri = queue[curIdx]
                val rest = queue.filterIndexed { i, _ -> i != curIdx }.shuffled()
                queue.clear()
                queue.add(curUri)
                queue.addAll(rest)
                queueIndex = 0
                if (playingIndex >= 0) playingIndex = 0
                shuffleEnabled = true
            } else {
                val curUri = queue.getOrNull(playingIndex) ?: queue.getOrNull(queueIndex)
                if (originalQueueOrder.isNotEmpty()) {
                    // 保留随机期间通过 Play Next / Play Later / Autoplay 新追加的曲目
                    val currentSet = queue.toSet()
                    val restored = ArrayList<String>(queue.size)
                    for (u in originalQueueOrder) {
                        if (u in currentSet) restored.add(u)
                    }
                    val restoredSet = restored.toSet()
                    for (u in queue) {
                        if (u !in restoredSet) restored.add(u)
                    }
                    queue.clear()
                    queue.addAll(restored)
                }
                originalQueueOrder.clear()
                val newIdx = curUri?.let { queue.indexOf(it) }?.takeIf { it >= 0 } ?: 0
                queueIndex = newIdx
                if (playingIndex >= 0) playingIndex = newIdx
                shuffleEnabled = false
            }
        }
        appContext?.getSharedPreferences(PLAYBACK_PREFERENCES, Context.MODE_PRIVATE)
            ?.edit()?.putBoolean(KEY_SHUFFLE_ENABLED, shuffleEnabled)?.apply()
        invalidateGaplessNext(reschedule = true)
        persistQueueState()
        dispatchStateChanged()
        return shuffleEnabled
    }

    /** 插队到当前播放曲目的下一首位置（Play Next）。 */
    fun playNext(uri: String): Boolean {
        if (uri.isBlank()) return false
        var startImmediately = false
        synchronized(queue) {
            if (queue.isEmpty()) {
                queue.add(uri)
                queueIndex = 0
                playingIndex = -1
                startImmediately = true
            } else {
                val cursor = if (playingIndex in queue.indices) playingIndex else queueIndex.coerceIn(0, queue.lastIndex)
                val existing = queue.indexOf(uri)
                if (existing == cursor) return false
                var insertAt = (cursor + 1).coerceAtMost(queue.size)
                if (existing >= 0) {
                    queue.removeAt(existing)
                    if (existing < cursor) {
                        queueIndex = (queueIndex - 1).coerceAtLeast(0)
                        if (playingIndex > existing) playingIndex--
                        insertAt = (insertAt - 1).coerceAtLeast(0)
                    }
                }
                queue.add(insertAt.coerceIn(0, queue.size), uri)
                if (shuffleEnabled && uri !in originalQueueOrder) {
                    originalQueueOrder.add(uri)
                }
            }
        }
        persistQueueState()
        dispatchStateChanged()
        if (startImmediately) {
            playAt(0)
        } else {
            invalidateGaplessNext(reschedule = true)
        }
        return true
    }

    /** 追加到队列末尾（Play Later）。 */
    fun playLater(uri: String): Boolean {
        if (uri.isBlank()) return false
        var startImmediately = false
        synchronized(queue) {
            if (queue.isEmpty()) {
                queue.add(uri)
                queueIndex = 0
                playingIndex = -1
                startImmediately = true
            } else {
                if (uri in queue) return false
                queue.add(uri)
                if (shuffleEnabled) originalQueueOrder.add(uri)
            }
        }
        persistQueueState()
        dispatchStateChanged()
        if (startImmediately) {
            playAt(0)
        } else if (queuedGapless == null) {
            scheduleGaplessCheck()
        }
        return true
    }

    /** 从队列中移除指定下标的歌曲（安全维护 playingIndex / queueIndex）。 */
    fun removeFromQueue(index: Int): Boolean {
        var needRestartAt: Int? = null
        var needStop = false
        synchronized(queue) {
            if (index !in queue.indices) return false
            val removed = queue.removeAt(index)
            originalQueueOrder.remove(removed)
            when {
                queue.isEmpty() -> {
                    queueIndex = -1
                    playingIndex = -1
                    needStop = true
                }
                index < playingIndex -> {
                    playingIndex--
                    if (queueIndex > index) queueIndex--
                }
                index == playingIndex -> {
                    val nextIdx = index.coerceAtMost(queue.lastIndex)
                    queueIndex = nextIdx
                    playingIndex = -1
                    needRestartAt = nextIdx
                }
                index < queueIndex -> {
                    queueIndex--
                }
                index == queueIndex -> {
                    queueIndex = index.coerceAtMost(queue.lastIndex)
                }
            }
        }
        persistQueueState()
        dispatchStateChanged()
        if (needStop) {
            invalidateGaplessNext(reschedule = false)
            reportTrackEnd(PlayActivityManager.END_REASON_QUEUE_CHANGE)
            player?.stop()
            player?.clearMediaItems()
        } else if (needRestartAt != null) {
            playAt(needRestartAt!!)
        } else {
            invalidateGaplessNext(reschedule = true)
        }
        return true
    }

    fun appendToQueue(uris: List<String>): Int {
        if (uris.isEmpty()) return 0
        var added = 0
        var pendingIndex = -1
        var totalSize = 0
        synchronized(queue) {
            val existing = HashSet(queue)
            for (u in uris) {
                if (u.isEmpty() || !existing.add(u)) continue
                queue.add(u)
                if (shuffleEnabled) originalQueueOrder.add(u)
                added++
            }
            totalSize = queue.size
            if (added > 0 && skipPendingForQueueContinuation) {
                skipPendingForQueueContinuation = false
                val cursor = if (queueIndex >= 0) queueIndex else playingIndex
                val candidate = cursor + 1
                if (candidate in 0 until totalSize) {
                    pendingIndex = candidate
                }
            }
        }
        if (added > 0) {
            persistQueueState()
            Logx.i(TAG, "队列续杯 +$added 首（现共 $totalSize 首）")
            dispatchStateChanged()
            if (pendingIndex >= 0) {
                playAt(pendingIndex)
            } else if (queuedGapless == null) {
                scheduleGaplessCheck()
            }
        }
        return added
    }

    /** 通知引擎电台续杯失败或暂时无新曲，避免永久卡在等待续歌状态。 */
    fun onQueueContinuationFailed(reason: String) {
        val wasPending = synchronized(queue) {
            val v = skipPendingForQueueContinuation
            skipPendingForQueueContinuation = false
            v
        }
        if (wasPending) {
            preparing = false
            preparingNote = reason
            dispatchStateChanged()
        }
    }

    fun queueRemaining(): Int = synchronized(queue) {
        val cursor = if (queueIndex >= 0) queueIndex else playingIndex
        (queue.size - cursor - 1).coerceAtLeast(0)
    }

    private fun notifyIfQueueLow() {
        val remaining = queueRemaining()
        val cb = onQueueLow
        if (cb != null) {
            if (remaining <= QUEUE_LOW_WATER) {
                Logx.i(TAG, "电台队列只剩 $remaining 首，请求续杯")
                cb(remaining)
            }
            return
        }
        // 非电台模式下的 Autoplay 自动续播（参考 Cider AutoplayManager：余量 < 6 时触发）
        if (PlaybackPreferences.autoplayEnabled &&
            repeatMode != RepeatMode.ALL &&
            remaining <= AUTOPLAY_LOW_WATER
        ) {
            maybeTriggerAutoplay()
        }
    }

    private fun maybeTriggerAutoplay() {
        if (!MusicRepository.isInitialized() || !MusicRepository.api.isAuthorized()) return
        if (!autoplayFetching.compareAndSet(false, true)) return
        val expectedEpoch = queueEpoch.get()
        val seedRow = synchronized(queue) {
            val lastUri = queue.lastOrNull() ?: queue.getOrNull(queueIndex) ?: queue.getOrNull(playingIndex)
            lastUri?.let { MusicRepository.findSong(it) }
        }
        if (seedRow == null) {
            autoplayFetching.set(false)
            return
        }

        autoplayExecutor.execute {
            try {
                if (queueEpoch.get() != expectedEpoch || onQueueLow != null) return@execute
                val api = MusicRepository.api
                var stationId = if (autoplayStationEpoch == expectedEpoch) autoplayStationId else ""
                if (stationId.isBlank()) {
                    val catalogId = seedRow.catalogId.ifBlank {
                        if (seedRow.appleId.startsWith("i.")) {
                            api.librarySongCatalogId(seedRow.appleId)
                        } else {
                            seedRow.appleId
                        }
                    }
                    if (catalogId.isBlank()) return@execute
                    stationId = api.getItemStation("songs", catalogId).orEmpty()
                    if (stationId.isBlank()) return@execute
                    autoplayStationId = stationId
                    autoplayStationEpoch = expectedEpoch
                    Logx.i(TAG, "Autoplay 已生成种子电台：$stationId (seed=$catalogId)")
                }

                val resp = api.probeStationNextTracks(stationId, limit = 8)
                if (resp.statusCode !in 200..299) return@execute
                val songIds = parseStationTrackIds(resp.body)
                if (songIds.isEmpty()) return@execute

                val freshRows = ArrayList<AppleLibrarySync.SongRow>()
                val existingQueueIds = synchronized(queue) {
                    queue.mapTo(HashSet()) { it.removePrefix("apple:") }
                }
                for (id in songIds) {
                    if (queueEpoch.get() != expectedEpoch || onQueueLow != null) return@execute
                    if (id in existingQueueIds) continue
                    val added = synchronized(autoplaySeenIds) { autoplaySeenIds.add(id) }
                    if (!added) continue
                    val song = runCatching { api.getCatalogSongLocalized(id) }.getOrNull() ?: continue
                    freshRows.add(AppleLibrarySync.toRow(song).also { it.isLibrary = false })
                    if (freshRows.size >= 6) break
                }

                if (freshRows.isNotEmpty() && queueEpoch.get() == expectedEpoch && onQueueLow == null) {
                    main.post {
                        if (queueEpoch.get() != expectedEpoch || onQueueLow != null) return@post
                        MusicRepository.registerTransient(freshRows)
                        val appended = appendToQueue(freshRows.map { it.uri })
                        Logx.i(TAG, "Autoplay 自动续播追加 +$appended 首")
                    }
                }
            } catch (t: Throwable) {
                Logx.w(TAG, "Autoplay 续播跳过：${t.message}")
            } finally {
                autoplayFetching.set(false)
            }
        }
    }

    private fun parseStationTrackIds(body: String): List<String> {
        val root = try {
            JSONObject(body)
        } catch (_: Throwable) {
            return emptyList()
        }
        val out = LinkedHashSet<String>()
        fun visit(v: Any?) {
            when (v) {
                is JSONObject -> {
                    val type = v.optString("type", "")
                    val attrs = v.optJSONObject("attributes")
                    if (attrs != null && (type.contains("song", ignoreCase = true) ||
                            (attrs.has("artistName") && attrs.has("playParams")))
                    ) {
                        val id = attrs.optJSONObject("playParams")?.optString("catalogId", "").orEmpty()
                            .ifBlank { v.optString("id", "") }
                        if (id.isNotBlank() && !id.startsWith("i.")) out.add(id)
                    }
                    val keys = v.keys()
                    while (keys.hasNext()) visit(v.opt(keys.next()))
                }
                is JSONArray -> {
                    for (i in 0 until v.length()) visit(v.opt(i))
                }
            }
        }
        visit(root)
        return out.toList()
    }

    fun currentUri(): String? = synchronized(queue) {
        queue.getOrNull(playingIndex) ?: queue.getOrNull(queueIndex)
    }

    fun currentSong(): AppleLibrarySync.SongRow? = currentUri()?.let { MusicRepository.findSong(it) }

    fun targetUri(): String? = synchronized(queue) { queue.getOrNull(queueIndex) }

    fun targetSong(): AppleLibrarySync.SongRow? = targetUri()?.let { MusicRepository.findSong(it) }

    fun queueSnapshot(): List<String> = synchronized(queue) { ArrayList(queue) }

    fun currentQueueIndex(): Int = synchronized(queue) {
        if (playingIndex in 0 until queue.size) playingIndex else queueIndex
    }

    fun isPlaying(): Boolean = player?.isPlaying == true

    fun resumeRestoredPlayback() {
        if (!pendingPlaybackRestore) return
        val uri = synchronized(queue) { queue.getOrNull(queueIndex) } ?: return
        pendingPlaybackRestore = false
        restorePlayWhenReady = false
        prepareAndPlay(uri, restorePositionMs, playWhenReady = false)
    }

    fun pauseForTaskRemoval() {
        reportTrackEnd(PlayActivityManager.END_REASON_PAUSE)
        PlayActivityManager.flush()
        restorePlayWhenReady = false
        player?.pause()
        persistQueueState()
        dispatchStateChanged()
    }

    /** 退出账号时彻底停止播放并清理队列与持久化快照。 */
    fun stopAndClearForLogout() {
        reportTrackEnd(PlayActivityManager.END_REASON_QUEUE_CHANGE)
        playGeneration.incrementAndGet()
        queueEpoch.incrementAndGet()
        activePrepareFuture?.cancel(true)
        activePrepareFuture = null
        cancelVolumeFade(restoreUnity = true)
        invalidateGaplessNext(reschedule = false)
        activeTrackReachedReady = false
        activeTrackDurationHintMs = 0L
        main.removeCallbacks(persistSnapshotRunnable)
        synchronized(queue) {
            queue.clear()
            originalQueueOrder.clear()
            queueIndex = -1
            playingIndex = -1
            skipPendingForQueueContinuation = false
        }
        synchronized(badUris) { badUris.clear() }
        synchronized(autoplaySeenIds) { autoplaySeenIds.clear() }
        autoplayStationId = ""
        autoplayStationEpoch = -1L
        consecutiveFailures = 0
        pendingPlaybackRestore = false
        restorePositionMs = 0L
        restorePlayWhenReady = false
        preparing = false
        preparingNote = ""
        activePlaybackChannel = PlaybackChannel.NONE
        activeStreamBitrateLabel = ""
        lastIoRetryUri = null
        lastStreamFallbackUri = null
        onQueueLow = null
        onQueueEnded = null
        player?.let { p ->
            p.stop()
            p.clearMediaItems()
        }
        appContext?.getSharedPreferences(PLAYBACK_PREFERENCES, Context.MODE_PRIVATE)
            ?.edit()?.remove(PLAYBACK_STATE_KEY)?.apply()
        dispatchStateChanged()
    }

    /** 用一列 uri 播放下标 index 的歌。 */
    fun playQueue(
        uris: List<String>,
        index: Int,
        context: PlayActivityManager.PlayContext = PlayActivityManager.PlayContext()
    ) {
        val wasPlayingForSmooth = PlaybackPreferences.smoothSkipEnabled && player?.isPlaying == true
        reportTrackEnd(PlayActivityManager.END_REASON_QUEUE_CHANGE)
        // 先推进代际并取消在途准备任务，防止旧队列异步任务覆盖新队列
        playGeneration.incrementAndGet()
        queueEpoch.incrementAndGet()
        activePrepareFuture?.cancel(true)
        activePrepareFuture = null
        invalidateGaplessNext(reschedule = false)
        activeTrackReachedReady = false
        activeTrackDurationHintMs = 0L

        val cleanUris = uris.filter { it.isNotBlank() }
        val safeIndex = if (cleanUris.isEmpty()) -1 else index.coerceIn(0, cleanUris.lastIndex)
        activePlayContext = context
        autoplayStationId = ""
        autoplayStationEpoch = -1L
        synchronized(autoplaySeenIds) { autoplaySeenIds.clear() }
        consecutiveFailures = 0

        synchronized(queue) {
            queue.clear()
            originalQueueOrder.clear()
            if (safeIndex >= 0 && shuffleEnabled && cleanUris.size > 1) {
                originalQueueOrder.addAll(cleanUris)
                val chosen = cleanUris[safeIndex]
                val rest = cleanUris.filterIndexed { i, _ -> i != safeIndex }.shuffled()
                queue.add(chosen)
                queue.addAll(rest)
                queueIndex = 0
            } else {
                queue.addAll(cleanUris)
                queueIndex = safeIndex
            }
            playingIndex = -1
            skipPendingForQueueContinuation = false
        }
        pendingPlaybackRestore = false
        restorePositionMs = 0L
        restorePlayWhenReady = false
        preparing = false
        preparingNote = ""
        activePlaybackChannel = PlaybackChannel.NONE
        activeStreamBitrateLabel = ""
        lastIoRetryUri = null
        lastStreamFallbackUri = null
        synchronized(badUris) { badUris.clear() }

        val targetStart = synchronized(queue) { queueIndex }
        if (targetStart < 0) {
            cancelVolumeFade(restoreUnity = true)
            player?.let { p ->
                p.stop()
                p.clearMediaItems()
            }
            persistQueueState()
            dispatchStateChanged()
            return
        }
        if (!wasPlayingForSmooth) {
            cancelVolumeFade(restoreUnity = true)
            player?.let { p ->
                p.stop()
                p.clearMediaItems()
            }
        }
        playAt(targetStart, allowSmoothSkip = wasPlayingForSmooth)
    }

    fun playSingle(
        uri: String,
        context: PlayActivityManager.PlayContext = PlayActivityManager.PlayContext()
    ) = playQueue(listOf(uri), 0, context)

    /** 播放队列里的第 index 首（清理所有挂起恢复/续杯标志）。 */
    fun playAt(index: Int, allowSmoothSkip: Boolean = true) {
        if (trackActivityReported) {
            reportTrackEnd(PlayActivityManager.END_REASON_SKIP)
        }
        val uri = synchronized(queue) {
            val u = queue.getOrNull(index) ?: return
            queueIndex = index
            skipPendingForQueueContinuation = false
            u
        }
        invalidateGaplessNext(reschedule = false)
        activeTrackReachedReady = false
        activeTrackDurationHintMs = 0L
        pendingPlaybackRestore = false
        restorePositionMs = 0L
        restorePlayWhenReady = false
        lastStreamFallbackUri = null

        val p = player
        val useSmoothSkip = if (allowSmoothSkip && PlaybackPreferences.smoothSkipEnabled && p != null && p.isPlaying) {
            startSmoothFadeOutForSkip(p)
            true
        } else {
            cancelVolumeFade(restoreUnity = true)
            p?.pause()
            false
        }
        persistQueueState()
        dispatchStateChanged()
        notifyIfQueueLow()
        prepareAndPlay(uri, smoothFadeIn = useSmoothSkip)
    }

    private fun markBad(uri: String?) {
        if (uri.isNullOrEmpty()) return
        synchronized(badUris) { badUris.add(uri) }
    }

    private fun isBad(uri: String?): Boolean {
        if (uri.isNullOrEmpty()) return true
        return synchronized(badUris) { badUris.contains(uri) }
    }

    /** 仅严格向后扫描可播曲目（不回绕），找不到返回 -1。 */
    private fun findPlayableForward(from: Int, n: Int): Int {
        for (idx in (from + 1) until n) {
            val u = synchronized(queue) { queue.getOrNull(idx) }
            if (!isBad(u)) return idx
        }
        return -1
    }

    /** 环形查找可播曲目，全部为坏条目时返回 -1。 */
    private fun findPlayableWrapped(from: Int, step: Int, n: Int): Int {
        if (n <= 0) return -1
        var idx = ((from + step) % n + n) % n
        var guard = 0
        while (guard < n) {
            val u = synchronized(queue) { queue.getOrNull(idx) }
            if (!isBad(u)) return idx
            idx = ((idx + step) % n + n) % n
            guard++
        }
        return -1
    }

    fun next(autoAdvance: Boolean = false) {
        if (!autoAdvance) {
            consecutiveFailures = 0
        }
        val n = synchronized(queue) { queue.size }
        if (n == 0) return
        val cursor = if (queueIndex >= 0) queueIndex else playingIndex
        val forward = findPlayableForward(cursor, n)
        if (forward >= 0) {
            playAt(forward, allowSmoothSkip = !autoAdvance)
            val continuation = onQueueLow
            if (continuation != null) {
                val remaining = queueRemaining()
                if (remaining <= QUEUE_LOW_WATER + 2) {
                    continuation(remaining)
                }
            }
            return
        }
        // 后方已无可用曲目，先交给电台/外部续杯回调处理
        if (onQueueEnded?.invoke() == true) return
        val continuation = onQueueLow
        if (continuation != null) {
            synchronized(queue) { skipPendingForQueueContinuation = true }
            Logx.i(TAG, "电台队列暂无下一首，等待 Apple 续歌后跳转")
            continuation(0)
            dispatchStateChanged()
            return
        }
        // 若开启 Autoplay 且未在列表循环模式，尝试立即拉取一批相似推荐并挂起自动跳转
        if (PlaybackPreferences.autoplayEnabled && repeatMode != RepeatMode.ALL && autoAdvance) {
            synchronized(queue) { skipPendingForQueueContinuation = true }
            maybeTriggerAutoplay()
            dispatchStateChanged()
            return
        }
        // 列表循环开启或手动点下一首（多曲）时回绕至首首可播曲
        if (repeatMode == RepeatMode.ALL || (!autoAdvance && n > 1)) {
            val wrapped = findPlayableWrapped(cursor, 1, n)
            if (wrapped >= 0) {
                playAt(wrapped, allowSmoothSkip = !autoAdvance)
                return
            }
        }
        // 顺序播放结束
        preparing = false
        preparingNote = ""
        dispatchStateChanged()
    }

    fun prev() {
        consecutiveFailures = 0
        val p = player
        // 已播超过 4 秒按上一首回到本曲开头（主流音乐播放器习惯）
        if (p != null && p.currentPosition > 4_000L && p.isPlaying) {
            seekTo(0L)
            return
        }
        val n = synchronized(queue) { queue.size }
        if (n == 0) return
        val cursor = if (queueIndex >= 0) queueIndex else playingIndex
        val target = findPlayableWrapped(cursor, -1, n)
        if (target >= 0) {
            playAt(target, allowSmoothSkip = true)
        }
    }

    fun playOrResume() {
        if (player == null) {
            appContext?.let { init(it, mediaSessionServiceClass) }
        }
        val p = player ?: return
        val queueSize = synchronized(queue) { queue.size }
        if (queueSize == 0) return

        cancelVolumeFade(restoreUnity = true)
        val needsPrepare = pendingPlaybackRestore ||
            p.mediaItemCount == 0 ||
            (p.playbackState == Player.STATE_IDLE && playingIndex != queueIndex)
        if (needsPrepare) {
            val idx = when {
                queueIndex in 0 until queueSize -> queueIndex
                playingIndex in 0 until queueSize -> playingIndex
                else -> 0
            }
            val uri = synchronized(queue) { queue.getOrNull(idx) } ?: return
            val resumePos = if (pendingPlaybackRestore) restorePositionMs else 0L
            pendingPlaybackRestore = false
            restorePlayWhenReady = true
            synchronized(queue) { queueIndex = idx }
            prepareAndPlay(uri, resumePos, playWhenReady = true)
            return
        }

        when (p.playbackState) {
            Player.STATE_IDLE -> {
                p.prepare()
                p.play()
            }
            Player.STATE_ENDED -> {
                p.seekTo(0L)
                p.play()
            }
            else -> p.play()
        }
        persistQueueState()
        dispatchStateChanged()
    }

    fun toggle() {
        val p = player
        if (p != null && p.isPlaying) {
            cancelVolumeFade(restoreUnity = true)
            p.pause()
            persistQueueState()
            dispatchStateChanged()
        } else {
            playOrResume()
        }
    }

    /** 显式暂停播放（如睡眠定时结束）：同时取消在途准备任务与续播标记，防止缓冲完成后意外恢复播放。 */
    fun pause() {
        val runPause = Runnable {
            reportTrackEnd(PlayActivityManager.END_REASON_PAUSE)
            cancelVolumeFade(restoreUnity = true)
            main.removeCallbacks(gaplessCheckRunnable)
            val wasPreparing = preparing
            if (wasPreparing) {
                playGeneration.incrementAndGet()
                activePrepareFuture?.cancel(true)
                activePrepareFuture = null
                preparing = false
                preparingNote = ""
            }
            val mismatchIndex = synchronized(queue) {
                skipPendingForQueueContinuation = false
                playingIndex != queueIndex
            }
            restorePlayWhenReady = false
            player?.let { p ->
                p.pause()
                if (wasPreparing && mismatchIndex) {
                    invalidateGaplessNext(reschedule = false)
                    p.stop()
                    p.clearMediaItems()
                }
            }
            persistQueueState()
            dispatchStateChanged()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runPause.run()
        } else {
            main.post(runPause)
        }
    }

    fun seekTo(ms: Long) {
        val targetMs = ms.coerceAtLeast(0L)
        if (pendingPlaybackRestore) {
            restorePositionMs = targetMs
            seekCounter.incrementAndGet()
            persistQueueState()
            dispatchStateChanged()
            return
        }
        val p = player ?: return
        p.seekTo(targetMs)
        seekCounter.incrementAndGet()
        scheduleGaplessCheck()
        persistQueueState()
        dispatchStateChanged()
    }

    fun positionMs(): Long {
        if (pendingPlaybackRestore && restorePositionMs > 0L) return restorePositionMs
        return player?.currentPosition?.coerceAtLeast(0L) ?: 0L
    }

    fun durationMs(): Long {
        val d = player?.duration ?: 0L
        if (d > 0L) return d
        return currentSong()?.durationMs ?: 0L
    }

    private fun prepareAndPlay(
        uri: String,
        resumePositionMs: Long = 0L,
        playWhenReady: Boolean = true,
        forceLocalFallback: Boolean = false,
        smoothFadeIn: Boolean = false
    ) {
        if (player == null) {
            appContext?.let { init(it, mediaSessionServiceClass) }
        }
        val currentGen = playGeneration.incrementAndGet()
        activePrepareFuture?.cancel(true)
        invalidateGaplessNext(reschedule = false)
        activeTrackReachedReady = false
        activeTrackDurationHintMs = 0L
        pendingSmoothFadeInGen = if (smoothFadeIn && playWhenReady) currentGen else -1L
        if (!smoothFadeIn) {
            cancelVolumeFade(restoreUnity = true)
        }

        Logx.i(TAG, "prepareAndPlay [gen=$currentGen] uri=$uri fallback=$forceLocalFallback smooth=$smoothFadeIn")
        val song = MusicRepository.findSong(uri)
        if (song == null) {
            cancelVolumeFade(restoreUnity = true)
            Logx.w(TAG, "找不到这首歌：$uri（本地库 ${MusicRepository.songCount()} 首）")
            preparingNote = "找不到这首歌"
            preparing = false
            dispatchStateChanged()
            return
        }
        val rawId = if (song.appleId.isNotEmpty()) song.appleId else uri.removePrefix("apple:")
        val wantIndex = queueIndex
        preparing = true
        preparingNote = if (forceLocalFallback) "本地解码准备中…" else "准备中…"
        dispatchStateChanged()

        activePrepareFuture = prepareExecutor.submit {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val wakeLock = acquireTempWakeLock()
            try {
                if (currentGen != playGeneration.get() || Thread.currentThread().isInterrupted) return@submit

                // 通道 1：本地已下载或已缓存的解密 M4A 文件（最高优先、零流量、秒开）
                val cachedPath = MusicRepository.cache.getCachedPath(rawId, touchAccess = true)
                    ?: song.catalogId.takeIf { it.isNotBlank() && it != rawId }
                        ?.let { MusicRepository.cache.getCachedPath(it, touchAccess = true) }
                if (cachedPath != null) {
                    val isPinned = MusicRepository.cache.isPinned(rawId) ||
                        (song.catalogId.isNotBlank() && MusicRepository.cache.isPinned(song.catalogId))
                    launchLocalFilePlayback(
                        currentGen = currentGen,
                        wantIndex = wantIndex,
                        song = song,
                        path = cachedPath,
                        offline = isPinned,
                        label = if (isPinned) "离线" else "缓存",
                        resumePositionMs = resumePositionMs,
                        playWhenReady = playWhenReady
                    )
                    return@submit
                }

                // 通道 2：HLS 系统 Widevine 流式直连秒播（重写 ISO-23001-7 -> SAMPLE-AES-CTR）
                val tryHlsStreaming = !forceLocalFallback &&
                    PlaybackPreferences.hlsStreamingEnabled &&
                    WidevineSupport.canTrySystemWidevine()

                if (tryHlsStreaming) {
                    main.post {
                        if (currentGen == playGeneration.get()) {
                            preparingNote = "连接流媒体…"
                            dispatchStateChanged()
                        }
                    }
                    val streamReady = tryPrepareHlsStream(
                        currentGen = currentGen,
                        wantIndex = wantIndex,
                        song = song,
                        rawId = rawId,
                        resumePositionMs = resumePositionMs,
                        playWhenReady = playWhenReady
                    )
                    if (streamReady) return@submit
                }

                // 通道 3：内置 WVD / MediaDrm 本地解密 M4A 通道（100% 自包含兜底）
                if (currentGen != playGeneration.get() || Thread.currentThread().isInterrupted) return@submit
                val path = MusicRepository.cache.ensure(
                    songId = rawId,
                    isLibrary = song.isLibrary,
                    onProgress = { _, percent, note ->
                        if (currentGen != playGeneration.get()) return@ensure
                        main.post {
                            if (currentGen == playGeneration.get()) {
                                preparingNote = "$note $percent%"
                                dispatchStateChanged()
                            }
                        }
                    },
                    metadata = AppleCache.SongMetadata(
                        title = song.title,
                        artist = song.artist,
                        album = song.album
                    )
                )
                if (currentGen != playGeneration.get() || Thread.currentThread().isInterrupted) {
                    Logx.i(TAG, "gen=$currentGen 已被新请求覆盖，丢弃就绪结果")
                    return@submit
                }
                Logx.i(TAG, "本地解密缓存就绪：$path")
                launchLocalFilePlayback(
                    currentGen = currentGen,
                    wantIndex = wantIndex,
                    song = song,
                    path = path,
                    offline = false,
                    label = "本地解码",
                    resumePositionMs = resumePositionMs,
                    playWhenReady = playWhenReady
                )
            } catch (e: Throwable) {
                if (e is InterruptedException || currentGen != playGeneration.get()) {
                    Logx.i(TAG, "gen=$currentGen 准备任务已取消")
                    return@submit
                }
                Logx.e(TAG, "准备失败 $rawId: ${e.message}", e)
                main.post {
                    if (currentGen != playGeneration.get()) return@post
                    failPlayback(wantIndex, e.message ?: "准备失败")
                }
            } finally {
                releaseTempWakeLock(wakeLock)
            }
        }
    }

    /** 为指定歌曲构造带 ISO-23001-7 重写与 Widevine DRM 的 HLS MediaSource；同时供主播放与无缝预挂复用。 */
    private fun buildHlsMediaSource(
        song: AppleLibrarySync.SongRow,
        rawId: String,
        tagFactory: ((bitrateLabel: String) -> Any?)? = null
    ): Triple<HlsMediaSource, String, Any?>? {
        val api = MusicRepository.api
        val wb = WebPlaybackCache.resolve(api, rawId, song.isLibrary)
        val preferLow = PlaybackPreferences.preferLowBitrate()
        val target = AppleDownloader.pickAsset(wb.assets, preferLowBitrate = preferLow)
        if (target == null || target.url.isBlank()) return null

        val catalogId = wb.songId.ifBlank { song.catalogId.ifBlank { rawId } }
        val bitrateLabel = if (target.flavor.contains("64") || target.url.contains(".rpsl.", ignoreCase = true)) {
            "流式 64k"
        } else {
            "流式 256k"
        }
        val tag = tagFactory?.invoke(bitrateLabel)

        val keyUriFuture = CompletableFuture<String>()
        val upstreamFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(AppleConst.UA)
            .setDefaultRequestProperties(api.mediaHeaders())
            .setConnectTimeoutMs(12_000)
            .setReadTimeoutMs(20_000)
            .setAllowCrossProtocolRedirects(true)
        val rewritingFactory = AppleHlsRewritingDataSource.Factory(upstreamFactory, keyUriFuture)
        val drmCallback = AppleMusicMediaDrmCallback(
            api = api,
            catalogId = catalogId,
            keyUriFuture = keyUriFuture,
            licenseUrl = AppleConst.LICENSE
        )
        val drmManager = DefaultDrmSessionManager.Builder()
            .setUuidAndExoMediaDrmProvider(C.WIDEVINE_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
            .setMultiSession(false)
            .build(drmCallback)

        val md = buildMediaMetadata(song)
        val mediaItemBuilder = MediaItem.Builder()
            .setUri(Uri.parse(target.url))
            .setMediaId(song.uri)
            .setMediaMetadata(md)
        if (tag != null) {
            mediaItemBuilder.setTag(tag)
        }
        val hlsSource = HlsMediaSource.Factory(rewritingFactory)
            .setDrmSessionManagerProvider { drmManager }
            .setAllowChunklessPreparation(true)
            .createMediaSource(mediaItemBuilder.build())
        return Triple(hlsSource, bitrateLabel, tag)
    }

    /** 尝试构建并启动 HLS Widevine 流式直连；若解析资产或构造失败则回落通道 3 返回 false。 */
    private fun tryPrepareHlsStream(
        currentGen: Long,
        wantIndex: Int,
        song: AppleLibrarySync.SongRow,
        rawId: String,
        resumePositionMs: Long,
        playWhenReady: Boolean
    ): Boolean {
        return try {
            val built = buildHlsMediaSource(song, rawId) ?: return false
            if (currentGen != playGeneration.get() || Thread.currentThread().isInterrupted) return true
            val (hlsSource, bitrateLabel, _) = built
            Logx.i(TAG, "HLS 直连秒播：($bitrateLabel) rawId=$rawId")

            main.post {
                if (currentGen != playGeneration.get()) return@post
                runAfterFadeOutIfNeeded(currentGen) {
                    if (currentGen != playGeneration.get()) return@runAfterFadeOutIfNeeded
                    try {
                        if (player == null) {
                            appContext?.let { init(it, mediaSessionServiceClass) }
                        }
                        val p = player
                        if (p == null) {
                            failPlayback(wantIndex, "播放器未初始化")
                            return@runAfterFadeOutIfNeeded
                        }
                        activePlaybackChannel = PlaybackChannel.HLS_STREAM
                        activeStreamBitrateLabel = bitrateLabel
                        activeTrackOffline = false
                        activeTrackReachedReady = false
                        activeTrackDurationHintMs = song.durationMs
                        trackActivityReported = false

                        val armedFadeIn = playWhenReady && pendingSmoothFadeInGen == currentGen
                        p.volume = if (armedFadeIn) 0.02f else 1.0f
                        p.setMediaSource(hlsSource)
                        p.prepare()
                        if (resumePositionMs > 0L) p.seekTo(resumePositionMs)
                        p.playWhenReady = playWhenReady
                        synchronized(queue) {
                            playingIndex = wantIndex
                        }
                        restorePlayWhenReady = false
                        restorePositionMs = 0L
                        preparingNote = "缓冲中…"
                        persistQueueState()
                        dispatchStateChanged()
                        prefetchNextSongInQueue(wantIndex)
                    } catch (t: Throwable) {
                        Logx.w(TAG, "HLS MediaSource 启动异常，回落本地解密：${t.message}")
                        WidevineSupport.recordRuntimeFailure(t)
                        prepareAndPlay(song.uri, resumePositionMs, playWhenReady, forceLocalFallback = true)
                    }
                }
            }
            true
        } catch (t: Throwable) {
            if (t is InterruptedException) throw t
            Logx.w(TAG, "HLS 流式准备跳过，回落本地解密通道：${t.message}")
            false
        }
    }

    private fun launchLocalFilePlayback(
        currentGen: Long,
        wantIndex: Int,
        song: AppleLibrarySync.SongRow,
        path: String,
        offline: Boolean,
        label: String,
        resumePositionMs: Long,
        playWhenReady: Boolean
    ) {
        main.post {
            if (currentGen != playGeneration.get()) return@post
            runAfterFadeOutIfNeeded(currentGen) {
                if (currentGen != playGeneration.get()) return@runAfterFadeOutIfNeeded
                preparing = false
                try {
                    val local = File(path)
                    if (!local.exists() || local.length() < AppleCache.MIN_VALID_BYTES) {
                        failPlayback(wantIndex, "缓存文件异常（${local.length()}B）")
                        return@runAfterFadeOutIfNeeded
                    }
                    if (player == null) {
                        appContext?.let { init(it, mediaSessionServiceClass) }
                    }
                    val p = player
                    if (p == null) {
                        failPlayback(wantIndex, "播放器未初始化")
                        return@runAfterFadeOutIfNeeded
                    }
                    activePlaybackChannel = PlaybackChannel.LOCAL_FILE
                    activeStreamBitrateLabel = label
                    activeTrackOffline = offline
                    activeTrackReachedReady = false
                    activeTrackDurationHintMs = song.durationMs
                    trackActivityReported = false

                    val fileUri = Uri.fromFile(local)
                    val md = buildMediaMetadata(song)
                    val armedFadeIn = playWhenReady && pendingSmoothFadeInGen == currentGen
                    p.volume = if (armedFadeIn) 0.02f else 1.0f
                    p.setMediaItem(
                        MediaItem.Builder().setUri(fileUri).setMediaId(song.uri).setMediaMetadata(md).build()
                    )
                    p.prepare()
                    if (resumePositionMs > 0L) p.seekTo(resumePositionMs)
                    p.playWhenReady = playWhenReady
                    synchronized(queue) {
                        playingIndex = wantIndex
                    }
                    restorePlayWhenReady = false
                    restorePositionMs = 0L
                    preparingNote = ""
                    persistQueueState()
                    dispatchStateChanged()
                    prefetchNextSongInQueue(wantIndex)
                } catch (t: Throwable) {
                    Logx.e(TAG, "启动播放失败：${t.message}", t)
                    failPlayback(wantIndex, "启动播放失败：${t.message}")
                }
            }
        }
    }

    // ─────────────────────────── 单 ExoPlayer 真无缝播放（Gapless） ───────────────────────────

    private fun resolveGaplessNextIndex(curIdx: Int): Int {
        if (!PlaybackPreferences.gaplessPlaybackEnabled) return -1
        if (repeatMode == RepeatMode.ONE) return -1
        val n = synchronized(queue) { queue.size }
        if (n <= 1 || curIdx !in 0 until n) return -1
        val forward = findPlayableForward(curIdx, n)
        if (forward >= 0) return forward
        if (repeatMode == RepeatMode.ALL && onQueueLow == null) {
            val wrapped = findPlayableWrapped(curIdx, 1, n)
            if (wrapped >= 0 && wrapped != curIdx) return wrapped
        }
        return -1
    }

    /** 取消在途无缝预挂并剥离 ExoPlayer 尾部未播放的预挂条目（不中断当前曲目播放）。 */
    private fun invalidateGaplessNext(reschedule: Boolean) {
        gaplessPrepareFuture?.cancel(true)
        gaplessPrepareFuture = null
        gaplessPreparingKey = null
        queuedGapless = null
        main.removeCallbacks(gaplessCheckRunnable)

        val trimAndReschedule = Runnable {
            val p = player
            if (p != null) {
                val curItemIdx = p.currentMediaItemIndex
                if (curItemIdx >= 0 && p.mediaItemCount > curItemIdx + 1) {
                    try {
                        p.removeMediaItems(curItemIdx + 1, p.mediaItemCount)
                    } catch (_: Throwable) {
                    }
                }
            }
            if (reschedule) {
                scheduleGaplessCheck()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            trimAndReschedule.run()
        } else {
            main.post(trimAndReschedule)
        }
    }

    /**
     * 按时机调度无缝预挂：
     * - 下一首已有本地离线/缓存文件：零流量零 DRM 消耗，当前曲目 READY 后立即挂入；
     * - 下一首需在线拉流或等待后台解密：在曲目剩余 ≤ 20s（或短曲 ≤ 25s）时预挂，避免用户秒切浪费流量与电量。
     */
    private fun scheduleGaplessCheck() {
        val runCheck = Runnable {
            main.removeCallbacks(gaplessCheckRunnable)
            if (!PlaybackPreferences.gaplessPlaybackEnabled || queuedGapless != null) return@Runnable
            val p = player ?: return@Runnable
            if (!activeTrackReachedReady || p.playbackState != Player.STATE_READY) return@Runnable

            val curIdx = synchronized(queue) { playingIndex }
            val nextIdx = resolveGaplessNextIndex(curIdx)
            if (nextIdx < 0) return@Runnable
            val nextUri = synchronized(queue) { queue.getOrNull(nextIdx) } ?: return@Runnable
            val nextSong = MusicRepository.findSong(nextUri) ?: return@Runnable
            val nextRawId = nextSong.appleId.ifEmpty { nextUri.removePrefix("apple:") }

            val hasLocal = MusicRepository.isInitialized() && (
                MusicRepository.cache.has(nextRawId) ||
                    (nextSong.catalogId.isNotBlank() && MusicRepository.cache.has(nextSong.catalogId))
                )
            if (hasLocal) {
                maybePrepareGaplessNext()
                return@Runnable
            }

            val dur = p.duration.takeIf { it > 0L } ?: activeTrackDurationHintMs
            if (dur <= 0L) {
                if (p.isPlaying) main.postDelayed(gaplessCheckRunnable, 3_000L)
                return@Runnable
            }
            val pos = p.currentPosition.coerceAtLeast(0L)
            val remaining = (dur - pos).coerceAtLeast(0L)
            if (dur <= GAPLESS_SHORT_TRACK_THRESHOLD_MS || remaining <= GAPLESS_ONLINE_LEAD_MS) {
                maybePrepareGaplessNext()
            } else if (p.isPlaying) {
                val delayMs = (remaining - GAPLESS_ONLINE_LEAD_MS + 1_000L).coerceIn(2_000L, 15_000L)
                main.postDelayed(gaplessCheckRunnable, delayMs)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCheck.run()
        } else {
            main.post(runCheck)
        }
    }

    private fun maybePrepareGaplessNext() {
        if (!PlaybackPreferences.gaplessPlaybackEnabled || queuedGapless != null) return
        val p = player ?: return
        if (!activeTrackReachedReady || p.playbackState != Player.STATE_READY) return

        val currentGen = playGeneration.get()
        val curIdx = synchronized(queue) { playingIndex }
        val nextIdx = resolveGaplessNextIndex(curIdx)
        if (nextIdx < 0) return
        val nextUri = synchronized(queue) { queue.getOrNull(nextIdx) } ?: return
        val nextSong = MusicRepository.findSong(nextUri) ?: return

        val prepKey = "$currentGen:$nextIdx:$nextUri"
        if (gaplessPreparingKey == prepKey) return
        gaplessPreparingKey = prepKey

        val rawId = nextSong.appleId.ifEmpty { nextUri.removePrefix("apple:") }
        val currentIsHls = (activePlaybackChannel == PlaybackChannel.HLS_STREAM)

        gaplessPrepareFuture?.cancel(true)
        gaplessPrepareFuture = gaplessExecutor.submit {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            try {
                if (currentGen != playGeneration.get() || Thread.currentThread().isInterrupted) return@submit
                if (!PlaybackPreferences.gaplessPlaybackEnabled) return@submit

                // 通道 1：本地离线 / 已缓存 M4A（支持 Apple iTunSMPB 采样级无缝衔接）
                val cachedPath = MusicRepository.cache.getCachedPath(rawId, touchAccess = false)
                    ?: nextSong.catalogId.takeIf { it.isNotBlank() && it != rawId }
                        ?.let { MusicRepository.cache.getCachedPath(it, touchAccess = false) }
                if (cachedPath != null) {
                    val localFile = File(cachedPath)
                    if (localFile.exists() && localFile.length() >= AppleCache.MIN_VALID_BYTES) {
                        val isPinned = MusicRepository.cache.isPinned(rawId) ||
                            (nextSong.catalogId.isNotBlank() && MusicRepository.cache.isPinned(nextSong.catalogId))
                        val candidate = GaplessCandidate(
                            gen = currentGen,
                            targetQueueIndex = nextIdx,
                            uri = nextUri,
                            channel = PlaybackChannel.LOCAL_FILE,
                            bitrateLabel = if (isPinned) "离线" else "缓存",
                            offline = isPinned
                        )
                        val item = MediaItem.Builder()
                            .setUri(Uri.fromFile(localFile))
                            .setMediaId(nextSong.uri)
                            .setMediaMetadata(buildMediaMetadata(nextSong))
                            .setTag(candidate)
                            .build()
                        main.post { attachGaplessMediaItem(candidate, mediaItem = item, hlsSource = null) }
                        return@submit
                    }
                }

                // 通道 2：HLS Widevine 流式无缝预挂（检查设备是否支持并发 Widevine 会话）
                val allowHlsGapless = PlaybackPreferences.hlsStreamingEnabled &&
                    WidevineSupport.canTrySystemWidevine() &&
                    (!currentIsHls || (!hlsConcurrentGaplessBlocked && WidevineSupport.supportsConcurrentSessions()))
                if (allowHlsGapless && MusicRepository.isInitialized() && MusicRepository.api.isAuthorized()) {
                    val built = buildHlsMediaSource(nextSong, rawId) { bitrateLabel ->
                        GaplessCandidate(
                            gen = currentGen,
                            targetQueueIndex = nextIdx,
                            uri = nextUri,
                            channel = PlaybackChannel.HLS_STREAM,
                            bitrateLabel = bitrateLabel,
                            offline = false
                        )
                    }
                    if (built != null && currentGen == playGeneration.get() && !Thread.currentThread().isInterrupted) {
                        val (hlsSource, _, tagObj) = built
                        val candidate = tagObj as GaplessCandidate
                        main.post { attachGaplessMediaItem(candidate, mediaItem = null, hlsSource = hlsSource) }
                        return@submit
                    }
                }

                // 通道 3（非 HLS 模式下后台缓存仍在下载中）：短暂延迟后重试检测缓存落盘
                main.post {
                    if (gaplessPreparingKey == prepKey) {
                        gaplessPreparingKey = null
                    }
                    if (currentGen == playGeneration.get() &&
                        queuedGapless == null &&
                        player?.isPlaying == true
                    ) {
                        main.removeCallbacks(gaplessCheckRunnable)
                        main.postDelayed(gaplessCheckRunnable, 3_000L)
                    }
                }
            } catch (t: Throwable) {
                if (t !is InterruptedException) {
                    Logx.w(TAG, "Gapless 预挂跳过 ($nextUri)：${t.message}")
                }
                main.post {
                    if (gaplessPreparingKey == prepKey) {
                        gaplessPreparingKey = null
                    }
                }
            }
        }
    }

    private fun attachGaplessMediaItem(
        candidate: GaplessCandidate,
        mediaItem: MediaItem?,
        hlsSource: HlsMediaSource?
    ) {
        if (candidate.gen != playGeneration.get() ||
            !PlaybackPreferences.gaplessPlaybackEnabled ||
            queuedGapless != null
        ) {
            return
        }
        val p = player ?: return
        if (!activeTrackReachedReady || p.playbackState != Player.STATE_READY) return

        val curIdx = synchronized(queue) { playingIndex }
        val expectedNext = resolveGaplessNextIndex(curIdx)
        val expectedUri = synchronized(queue) { queue.getOrNull(expectedNext) }
        if (expectedNext != candidate.targetQueueIndex || expectedUri != candidate.uri) {
            gaplessPreparingKey = null
            scheduleGaplessCheck()
            return
        }

        try {
            val curItemIdx = p.currentMediaItemIndex
            if (curItemIdx >= 0 && p.mediaItemCount > curItemIdx + 1) {
                p.removeMediaItems(curItemIdx + 1, p.mediaItemCount)
            }
            when {
                hlsSource != null -> p.addMediaSource(hlsSource)
                mediaItem != null -> p.addMediaItem(mediaItem)
                else -> return
            }
            queuedGapless = candidate
            Logx.i(
                TAG,
                "Gapless 已预挂下一首 [index=${candidate.targetQueueIndex} channel=${candidate.channel} ${candidate.bitrateLabel}] ${candidate.uri}"
            )
        } catch (t: Throwable) {
            gaplessPreparingKey = null
            Logx.w(TAG, "Gapless 附加到 ExoPlayer 失败：${t.message}")
        }
    }

    private fun handleGaplessAutoTransition(p: ExoPlayer, candidate: GaplessCandidate) {
        cancelVolumeFade(restoreUnity = true)
        val prevDuration = activeTrackDurationHintMs.takeIf { it > 0L }
            ?: currentSong()?.durationMs
            ?: 0L
        reportTrackEnd(PlayActivityManager.END_REASON_NATURAL, overridePositionMs = prevDuration)

        gaplessPrepareFuture?.cancel(true)
        gaplessPrepareFuture = null
        gaplessPreparingKey = null
        queuedGapless = null
        main.removeCallbacks(gaplessCheckRunnable)
        playGeneration.incrementAndGet()

        val newIdx = synchronized(queue) {
            val resolved = when {
                queue.getOrNull(candidate.targetQueueIndex) == candidate.uri -> candidate.targetQueueIndex
                else -> queue.indexOf(candidate.uri)
            }
            if (resolved >= 0) {
                playingIndex = resolved
                queueIndex = resolved
            }
            resolved
        }
        activePlaybackChannel = candidate.channel
        activeStreamBitrateLabel = candidate.bitrateLabel
        activeTrackOffline = candidate.offline
        activeTrackReachedReady = (p.playbackState == Player.STATE_READY)
        activeTrackDurationHintMs = p.duration.takeIf { it > 0L } ?: currentSong()?.durationMs ?: 0L
        preparing = false
        preparingNote = ""
        lastIoRetryUri = null
        lastStreamFallbackUri = null
        consecutiveFailures = 0
        trackActivityReported = false

        // 释放上一首已播完的 MediaSource 与 Widevine DRM 会话（不打断当前新曲目播放）
        main.post {
            val curItemIdx = p.currentMediaItemIndex
            if (curItemIdx > 0) {
                try {
                    p.removeMediaItems(0, curItemIdx)
                } catch (_: Throwable) {
                }
            }
        }

        Logx.i(
            TAG,
            "Gapless 无缝切换完成 -> index=$newIdx (${currentSong()?.title.orEmpty()}) [${candidate.bitrateLabel}]"
        )
        if (p.isPlaying) {
            reportTrackStartIfNeeded()
        }
        persistQueueState()
        dispatchStateChanged()
        notifyIfQueueLow()
        if (newIdx >= 0) {
            prefetchNextSongInQueue(newIdx)
        }
        scheduleGaplessCheck()
    }

    // ─────────────────────────── 轻量 Smooth Skip（单播放器淡出淡入） ───────────────────────────

    private fun cancelVolumeFade(restoreUnity: Boolean) {
        val runCancel = Runnable {
            activeVolumeFadeRunnable?.let { main.removeCallbacks(it) }
            activeVolumeFadeRunnable = null
            deferredLaunchRunnable?.let { main.removeCallbacks(it) }
            deferredLaunchRunnable = null
            fadeOutInProgress = false
            fadeOutUntilElapsedMs = 0L
            pendingSmoothFadeInGen = -1L
            if (restoreUnity) {
                try {
                    player?.volume = 1.0f
                } catch (_: Throwable) {
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCancel.run()
        } else {
            main.post(runCancel)
        }
    }

    private fun startSmoothFadeOutForSkip(p: ExoPlayer) {
        val runFadeOut = Runnable {
            activeVolumeFadeRunnable?.let { main.removeCallbacks(it) }
            activeVolumeFadeRunnable = null
            deferredLaunchRunnable?.let { main.removeCallbacks(it) }
            deferredLaunchRunnable = null

            val startVol = runCatching { p.volume }.getOrDefault(1.0f).coerceIn(0.05f, 1.0f)
            val startAt = SystemClock.elapsedRealtime()
            fadeOutInProgress = true
            fadeOutUntilElapsedMs = startAt + SMOOTH_SKIP_FADE_OUT_MS

            val ticker = object : Runnable {
                override fun run() {
                    if (activeVolumeFadeRunnable !== this) return
                    val elapsed = (SystemClock.elapsedRealtime() - startAt).coerceAtLeast(0L)
                    val t = (elapsed.toFloat() / SMOOTH_SKIP_FADE_OUT_MS.toFloat()).coerceIn(0f, 1f)
                    if (t >= 1f || !p.isPlaying) {
                        activeVolumeFadeRunnable = null
                        fadeOutInProgress = false
                        fadeOutUntilElapsedMs = 0L
                        try {
                            p.volume = 0f
                            p.pause()
                        } catch (_: Throwable) {
                        }
                        val nextLaunch = deferredLaunchRunnable
                        deferredLaunchRunnable = null
                        nextLaunch?.run()
                    } else {
                        val remain = 1f - t
                        try {
                            p.volume = (startVol * remain * remain).coerceIn(0f, 1f)
                        } catch (_: Throwable) {
                        }
                        main.postDelayed(this, SMOOTH_SKIP_STEP_MS)
                    }
                }
            }
            activeVolumeFadeRunnable = ticker
            ticker.run()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runFadeOut.run()
        } else {
            main.post(runFadeOut)
        }
    }

    /** 若旧曲仍在短暂淡出窗口内，挂起新曲切换直到淡出结束（最多 ~220ms），避免硬切爆音。 */
    private fun runAfterFadeOutIfNeeded(expectedGen: Long, action: () -> Unit) {
        if (fadeOutInProgress) {
            val remaining = (fadeOutUntilElapsedMs - SystemClock.elapsedRealtime())
                .coerceIn(0L, SMOOTH_SKIP_FADE_OUT_MS)
            if (remaining > 16L) {
                deferredLaunchRunnable?.let { main.removeCallbacks(it) }
                deferredLaunchRunnable = Runnable {
                    deferredLaunchRunnable = null
                    if (expectedGen == playGeneration.get()) {
                        action()
                    }
                }
                return
            }
        }
        // 清理残余淡出状态（但保留当前代的 pendingSmoothFadeInGen）
        val wasFadingOut = fadeOutInProgress
        activeVolumeFadeRunnable?.let { main.removeCallbacks(it) }
        activeVolumeFadeRunnable = null
        deferredLaunchRunnable?.let { main.removeCallbacks(it) }
        deferredLaunchRunnable = null
        fadeOutInProgress = false
        fadeOutUntilElapsedMs = 0L
        if (wasFadingOut) {
            try {
                player?.pause()
            } catch (_: Throwable) {
            }
        }
        action()
    }

    private fun startSmoothFadeInIfArmed(p: ExoPlayer) {
        val armed = pendingSmoothFadeInGen == playGeneration.get() && PlaybackPreferences.smoothSkipEnabled
        if (!armed) {
            // 防静音卡死守卫：非淡出状态且不在淡入包络中时，强制确保满音量 1.0f
            if (!fadeOutInProgress && activeVolumeFadeRunnable == null) {
                try {
                    if (p.volume < 0.99f) p.volume = 1.0f
                } catch (_: Throwable) {
                }
            }
            return
        }
        pendingSmoothFadeInGen = -1L
        activeVolumeFadeRunnable?.let { main.removeCallbacks(it) }
        activeVolumeFadeRunnable = null

        val startAt = SystemClock.elapsedRealtime()
        val ticker = object : Runnable {
            override fun run() {
                if (activeVolumeFadeRunnable !== this) return
                val elapsed = (SystemClock.elapsedRealtime() - startAt).coerceAtLeast(0L)
                val t = (elapsed.toFloat() / SMOOTH_SKIP_FADE_IN_MS.toFloat()).coerceIn(0f, 1f)
                if (t >= 1f || !p.isPlaying) {
                    activeVolumeFadeRunnable = null
                    try {
                        p.volume = 1.0f
                    } catch (_: Throwable) {
                    }
                } else {
                    val easeOut = 1f - (1f - t) * (1f - t)
                    try {
                        p.volume = (0.02f + 0.98f * easeOut).coerceIn(0.02f, 1.0f)
                    } catch (_: Throwable) {
                    }
                    main.postDelayed(this, SMOOTH_SKIP_STEP_MS)
                }
            }
        }
        activeVolumeFadeRunnable = ticker
        ticker.run()
    }

    private fun buildMediaMetadata(song: AppleLibrarySync.SongRow): MediaMetadata =
        MediaMetadata.Builder()
            .setTitle(song.title)
            .setArtist(song.artist)
            .setAlbumTitle(song.album)
            .apply {
                if (song.coverUrl.isNotEmpty()) {
                    setArtworkUri(Uri.parse(song.coverUrl))
                }
            }
            .build()

    private fun acquireTempWakeLock(): PowerManager.WakeLock? {
        return try {
            val pm = appContext?.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WristAm:AudioPrepare").apply {
                setReferenceCounted(false)
                acquire(90_000L)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun releaseTempWakeLock(wl: PowerManager.WakeLock?) {
        try {
            if (wl?.isHeld == true) wl.release()
        } catch (_: Throwable) {
        }
    }

    fun pruneCacheAround(index: Int) {
        val allowedIds = HashSet<String>()
        synchronized(queue) {
            val start = (index - 15).coerceAtLeast(0)
            val end = (index + 15).coerceAtMost(queue.size - 1)
            for (i in start..end) {
                val uri = queue.getOrNull(i) ?: continue
                val song = MusicRepository.findSong(uri)
                val rawId = song?.appleId?.takeIf { it.isNotEmpty() } ?: uri.removePrefix("apple:")
                if (rawId.isNotEmpty()) allowedIds.add(rawId)
                song?.catalogId?.takeIf { it.isNotEmpty() }?.let { allowedIds.add(it) }
            }
        }
        currentUri()?.let { uri ->
            val song = MusicRepository.findSong(uri)
            val rawId = song?.appleId?.takeIf { it.isNotEmpty() } ?: uri.removePrefix("apple:")
            if (rawId.isNotEmpty()) allowedIds.add(rawId)
            song?.catalogId?.takeIf { it.isNotEmpty() }?.let { allowedIds.add(it) }
        }
        if (allowedIds.isEmpty()) return
        maintenanceExecutor.execute {
            try {
                MusicRepository.cache.retainOnly(allowedIds)
            } catch (e: Throwable) {
                Logx.w(TAG, "清理多余缓存异常: ${e.message}")
            }
        }
    }

    private fun prefetchNextSongInQueue(currentIndex: Int) {
        pruneCacheAround(currentIndex)

        val upcomingUris = synchronized(queue) {
            (1..3).mapNotNull { offset ->
                val idx = currentIndex + offset
                if (idx in 0 until queue.size) queue[idx] else null
            }
        }
        if (upcomingUris.isEmpty()) return

        val api = if (MusicRepository.isInitialized()) MusicRepository.api else null
        // 1) 静默预热队列后 1~3 首的 30 分钟 WebPlayback 资产，实现秒切
        if (api != null && api.isAuthorized()) {
            for (u in upcomingUris) {
                val row = MusicRepository.findSong(u)
                val rawId = row?.appleId?.takeIf { it.isNotEmpty() } ?: u.removePrefix("apple:")
                val isLibrary = row?.isLibrary ?: rawId.startsWith("i.")
                if (!MusicRepository.cache.has(rawId)) {
                    WebPlaybackCache.warmAsync(api, rawId, isLibrary)
                }
            }
        }

        // 2) 预取下一首歌词；仅在非 HLS 流式模式下预先整首下载解码到临时缓存
        val nextUri = upcomingUris.first()
        onPrefetchLyrics?.invoke(nextUri)

        val useHls = PlaybackPreferences.hlsStreamingEnabled && WidevineSupport.canTrySystemWidevine()
        if (!useHls) {
            val song = MusicRepository.findSong(nextUri)
            val rawId = song?.appleId?.takeIf { it.isNotEmpty() } ?: nextUri.removePrefix("apple:")
            val isLibrary = song?.isLibrary ?: rawId.startsWith("i.")
            val metadata = song?.let {
                AppleCache.SongMetadata(title = it.title, artist = it.artist, album = it.album)
            }
            Logx.i(TAG, "正在后台预加载下一首本地缓存: $nextUri (${song?.title ?: ""})")
            MusicRepository.cache.preload(rawId, isLibrary, metadata)
        }
    }

    private fun failPlayback(wantIndex: Int, reason: String) {
        cancelVolumeFade(restoreUnity = true)
        preparing = false
        val badUri = synchronized(queue) { queue.getOrNull(wantIndex) }
        markBad(badUri)
        consecutiveFailures++
        player?.stop()

        val n = synchronized(queue) { queue.size }
        val nextPlayable = findPlayableForward(wantIndex, n)
        if (consecutiveFailures < MAX_CONSECUTIVE_FAILURES && nextPlayable >= 0) {
            preparingNote = "跳过无法播放曲目（$reason）"
            Logx.w(TAG, "播放失败 ($consecutiveFailures/$MAX_CONSECUTIVE_FAILURES)，自动跳往 index=$nextPlayable：$reason")
            dispatchStateChanged()
            val expectedGen = playGeneration.get()
            main.postDelayed({
                if (playGeneration.get() == expectedGen) {
                    playAt(nextPlayable, allowSmoothSkip = false)
                }
            }, 600L)
            return
        }

        preparingNote = if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
            "连续多首无法播放，已停止"
        } else {
            "无法播放：$reason"
        }
        synchronized(queue) {
            queueIndex = if (playingIndex >= 0) playingIndex else wantIndex
        }
        Logx.w(TAG, "播放停止，index=$queueIndex（原因：$reason，连续失败=$consecutiveFailures）")
        persistQueueState()
        dispatchStateChanged()
    }

    private fun restoreQueueState() {
        val context = appContext ?: return
        val sp = context.getSharedPreferences(PLAYBACK_PREFERENCES, Context.MODE_PRIVATE)
        repeatMode = sp.getString(KEY_REPEAT_MODE, null)?.let {
            runCatching { RepeatMode.valueOf(it) }.getOrNull()
        } ?: RepeatMode.OFF
        shuffleEnabled = sp.getBoolean(KEY_SHUFFLE_ENABLED, false)

        val encoded = sp.getString(PLAYBACK_STATE_KEY, null) ?: return
        try {
            val snapshot = JSONObject(encoded)
            val uris = ArrayList<String>()
            val rows = ArrayList<AppleLibrarySync.SongRow>()
            val entries = snapshot.optJSONArray("items") ?: JSONArray()
            for (index in 0 until entries.length()) {
                val entry = entries.optJSONObject(index) ?: continue
                val uri = entry.optString("uri", "")
                if (uri.isEmpty()) continue
                uris.add(uri)
                entry.optJSONObject("song")?.let { rows.add(AppleLibrarySync.SongRow.fromJson(it)) }
            }
            if (uris.isEmpty()) return

            if (MusicRepository.isInitialized()) {
                MusicRepository.registerTransient(rows)
            }
            val selectedIndex = snapshot.optInt("queueIndex", -1).coerceIn(0, uris.lastIndex)
            val restoredPlayingIndex = snapshot.optInt("playingIndex", selectedIndex)
                .takeIf { it in uris.indices } ?: selectedIndex
            synchronized(queue) {
                queue.clear()
                queue.addAll(uris)
                queueIndex = selectedIndex
                playingIndex = restoredPlayingIndex
            }
            restorePositionMs = snapshot.optLong("positionMs", 0L).coerceAtLeast(0L)
            restorePlayWhenReady = false
            pendingPlaybackRestore = true
            Logx.i(TAG, "恢复播放队列 ${uris.size} 首，当前位置=$selectedIndex")
        } catch (error: Exception) {
            Logx.e(TAG, "恢复播放队列失败：${error.message}", error)
        }
    }

    /** 仅在主线程抓轻量变量，序列化与落盘全部卸载到后台单线程执行器（零主线程卡顿）。 */
    private fun persistQueueState() {
        val context = appContext ?: return
        val urisSnap: List<String>
        val qIdx: Int
        val pIdx: Int
        synchronized(queue) {
            urisSnap = ArrayList(queue)
            qIdx = queueIndex
            pIdx = playingIndex
        }
        val currentPosition = if (pendingPlaybackRestore && restorePositionMs > 0L) {
            restorePositionMs
        } else {
            player?.currentPosition?.coerceAtLeast(0L) ?: 0L
        }
        val playing = player?.playWhenReady ?: restorePlayWhenReady

        maintenanceExecutor.execute {
            try {
                val preferences = context.getSharedPreferences(PLAYBACK_PREFERENCES, Context.MODE_PRIVATE)
                if (urisSnap.isEmpty()) {
                    preferences.edit().remove(PLAYBACK_STATE_KEY).apply()
                    return@execute
                }
                // 裁剪超长电台队列窗口，防止 SharedPreferences JSON 无限膨胀
                val anchor = if (pIdx in urisSnap.indices) pIdx else qIdx.coerceIn(0, urisSnap.lastIndex)
                val start = (anchor - MAX_PERSISTED_WINDOW / 2).coerceAtLeast(0)
                val end = (start + MAX_PERSISTED_WINDOW).coerceAtMost(urisSnap.size)
                val sliced = urisSnap.subList(start, end)
                val adjQ = (qIdx - start).coerceIn(0, sliced.lastIndex)
                val adjP = (pIdx - start).coerceIn(0, sliced.lastIndex)

                val items = JSONArray()
                for (uri in sliced) {
                    val entry = JSONObject().put("uri", uri)
                    if (MusicRepository.isInitialized()) {
                        MusicRepository.findSong(uri)?.let { entry.put("song", it.toJson()) }
                    }
                    items.put(entry)
                }
                val snapshot = JSONObject()
                    .put("items", items)
                    .put("queueIndex", adjQ)
                    .put("playingIndex", adjP)
                    .put("positionMs", currentPosition)
                    .put("isPlaying", playing)
                preferences.edit().putString(PLAYBACK_STATE_KEY, snapshot.toString()).apply()
            } catch (t: Throwable) {
                Logx.w(TAG, "持久化播放队列失败: ${t.message}")
            }
        }
    }

    fun release() {
        reportTrackEnd(PlayActivityManager.END_REASON_PAUSE)
        PlayActivityManager.flush()
        playGeneration.incrementAndGet()
        activePrepareFuture?.cancel(true)
        activePrepareFuture = null
        cancelVolumeFade(restoreUnity = false)
        gaplessPrepareFuture?.cancel(true)
        gaplessPrepareFuture = null
        gaplessPreparingKey = null
        queuedGapless = null
        activeTrackReachedReady = false
        activeTrackDurationHintMs = 0L
        preparing = false
        main.removeCallbacks(gaplessCheckRunnable)
        main.removeCallbacks(persistSnapshotRunnable)
        persistQueueState()
        releaseSelfController()
        try {
            mediaSession?.release()
        } catch (_: Throwable) {
        }
        mediaSession = null
        try {
            player?.release()
        } catch (_: Throwable) {
        }
        player = null
        dispatchStateChanged()
    }
}
