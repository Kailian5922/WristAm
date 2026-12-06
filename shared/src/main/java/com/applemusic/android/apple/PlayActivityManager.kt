package com.applemusic.android.apple

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.applemusic.android.net.Http
import com.applemusic.android.sys.PowerMonitor
import com.applemusic.android.util.Logx
import org.json.JSONArray
import org.json.JSONObject
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Apple Music 播放历史与推荐闭环上报器（参考 Cider PlayActivityManager / e66）：
 * - 向 `https://universal-activity-service.itunes.apple.com/play` 批量上报 `JSCLIENT` / `JSPLAY` 事件；
 * - 让手表上的听歌记录实时回写至 Apple Music「最近播放」、Replay 年度报告与个性推荐算法；
 * - 攒满 10 条立即发送，或亮屏防抖 5s / 息屏防抖 15s 批量发送，极度省电。
 */
object PlayActivityManager {
    private const val TAG = "PlayActivityManager"
    private const val ENDPOINT = "https://universal-activity-service.itunes.apple.com/play"
    private const val PREF_NAME = "wristam_play_activity"
    private const val KEY_PERSISTENT_ID = "persistent_id"
    private const val BATCH_THRESHOLD = 10
    private const val FLUSH_DELAY_INTERACTIVE_MS = 5_000L
    private const val FLUSH_DELAY_IDLE_MS = 15_000L

    // end-reason-type 常量（与 Apple Music Web Client 一致）
    const val END_REASON_NATURAL = 1
    const val END_REASON_SKIP = 2
    const val END_REASON_PAUSE = 3
    const val END_REASON_QUEUE_CHANGE = 4

    /** 播放来源容器上下文（用于上报 container-type 与 container-ids）。 */
    data class PlayContext(
        val type: String = "library", // station / playlist / album / artist / library / search
        val id: String = "",
        val title: String = ""
    )

    private data class ActivePlay(
        val catalogId: String,
        val libraryId: String,
        val durationMs: Long,
        val startPosMs: Long,
        val startedElapsedMs: Long,
        val offline: Boolean,
        val context: PlayContext
    )

    private val lock = Any()
    private val pendingEvents = ArrayList<JSONObject>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sendExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "play-activity").apply { isDaemon = true }
    }

    @Volatile
    private var persistentId: String = ""

    @Volatile
    private var buildVersion: String = "WristAm/2.0.8"

    @Volatile
    private var activePlay: ActivePlay? = null

    @Volatile
    private var lastContainerKey: String = ""

    private val scheduledFlush = Runnable { flush() }

    fun init(context: Context, versionName: String = "2.0.8") {
        val appCtx = context.applicationContext
        buildVersion = "WristAm/$versionName"
        val sp = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        var pid = sp.getString(KEY_PERSISTENT_ID, "").orEmpty()
        if (pid.isBlank()) {
            pid = UUID.randomUUID().toString().replace("-", "")
            sp.edit().putString(KEY_PERSISTENT_ID, pid).apply()
        }
        persistentId = pid
    }

    /** 记录开始播放事件（event-type = 1）。 */
    fun onTrackStart(
        song: AppleLibrarySync.SongRow?,
        positionMs: Long,
        durationMs: Long,
        offline: Boolean,
        context: PlayContext,
        autoplayEnabled: Boolean,
        repeatMode: Int,
        shuffleEnabled: Boolean
    ) {
        if (song == null) return
        val catalogId = song.catalogId.ifBlank { song.appleId.takeUnless { it.startsWith("i.") }.orEmpty() }
        val libraryId = if (song.appleId.startsWith("i.")) song.appleId else ""
        if (catalogId.isBlank() && libraryId.isBlank()) return

        // 如果上一首尚未结束，先补发结束事件
        if (activePlay != null) {
            onTrackEnd(
                endPositionMs = activePlay?.startPosMs ?: 0L,
                endReasonType = END_REASON_SKIP,
                autoplayEnabled = autoplayEnabled,
                repeatMode = repeatMode,
                shuffleEnabled = shuffleEnabled
            )
        }

        val containerKey = "${context.type}:${context.id}"
        val containerChanged = containerKey != lastContainerKey
        lastContainerKey = containerKey

        val started = ActivePlay(
            catalogId = catalogId,
            libraryId = libraryId,
            durationMs = durationMs.coerceAtLeast(song.durationMs).coerceAtLeast(0L),
            startPosMs = positionMs.coerceAtLeast(0L),
            startedElapsedMs = SystemClock.elapsedRealtime(),
            offline = offline,
            context = context
        )
        activePlay = started

        val event = buildEventJson(
            play = started,
            eventType = 1,
            endPositionMs = null,
            endReasonType = null,
            eventReasonHintType = if (containerChanged) 1 else 0,
            autoplayEnabled = autoplayEnabled,
            repeatMode = repeatMode,
            shuffleEnabled = shuffleEnabled
        ) ?: return
        enqueueEvent(event)
    }

    /** 记录播放结束/暂停/切歌事件（event-type = 0）。 */
    fun onTrackEnd(
        endPositionMs: Long,
        endReasonType: Int,
        autoplayEnabled: Boolean,
        repeatMode: Int,
        shuffleEnabled: Boolean
    ) {
        val play = activePlay ?: return
        activePlay = null
        val event = buildEventJson(
            play = play,
            eventType = 0,
            endPositionMs = endPositionMs.coerceAtLeast(0L),
            endReasonType = endReasonType,
            eventReasonHintType = null,
            autoplayEnabled = autoplayEnabled,
            repeatMode = repeatMode,
            shuffleEnabled = shuffleEnabled
        ) ?: return
        enqueueEvent(event)
    }

    private fun buildEventJson(
        play: ActivePlay,
        eventType: Int,
        endPositionMs: Long?,
        endReasonType: Int?,
        eventReasonHintType: Int?,
        autoplayEnabled: Boolean,
        repeatMode: Int,
        shuffleEnabled: Boolean
    ): JSONObject? {
        if (!MusicRepository.isInitialized()) return null
        val api = MusicRepository.api
        if (!api.isAuthorized()) return null

        val isStation = play.context.type == "station" || play.context.type == "radio"
        val ids = JSONObject().apply {
            if (play.catalogId.isNotBlank()) {
                put(if (isStation) "radio-adam-id" else "subscription-adam-id", play.catalogId)
            }
            if (play.libraryId.isNotBlank()) {
                put("cloud-id", play.libraryId)
            }
        }
        val playMode = JSONObject().apply {
            put("auto-play-mode", if (autoplayEnabled) 2 else 0)
            put("repeat-play-mode", repeatMode.coerceIn(0, 2))
            put("shuffle-play-mode", if (shuffleEnabled) 1 else 0)
        }
        val elapsedSincePlay = (SystemClock.elapsedRealtime() - play.startedElapsedMs).coerceAtLeast(0L)
        val utcOffsetSec = TimeZone.getDefault().rawOffset / 1000
        val ua = "$buildVersion (Android ${Build.VERSION.RELEASE ?: "13"})"

        val obj = JSONObject().apply {
            put("build-version", buildVersion)
            put("developer-token", api.devToken)
            put("user-token", api.userToken)
            put("event-type", eventType)
            put("ids", ids)
            put("internal-build", false)
            put("media-duration-in-milliseconds", play.durationMs)
            put("media-type", 0)
            put("milliseconds-since-play", elapsedSincePlay)
            put("offline", play.offline)
            put("persistent-id", persistentId.ifBlank { "wristam-default" })
            put("play-mode", playMode)
            put("private-enabled", false)
            put("sb-enabled", true)
            put("siri-initiated", false)
            put("source-type", 16)
            put("start-position-in-milliseconds", play.startPosMs)
            put("store-front", api.effectiveStorefront())
            put("type", if (isStation) 4 else 1)
            put("user-agent", ua)
            put("utc-offset-in-seconds", utcOffsetSec)
            if (eventType == 1 && eventReasonHintType != null) {
                put("event-reason-hint-type", eventReasonHintType)
            }
            if (eventType == 0 && endPositionMs != null) {
                put("end-position-in-milliseconds", endPositionMs)
            }
            if (eventType == 0 && endReasonType != null) {
                put("end-reason-type", endReasonType)
            }
            val featureName = when (play.context.type) {
                "album" -> "home / album_detail"
                "playlist" -> "home / playlist_detail"
                "station", "radio" -> "home / radio_detail"
                "artist" -> "home / artist_detail"
                "search" -> "search"
                else -> "library"
            }
            put("feature-name", featureName)
            attachContainerFields(this, play.context)
        }
        return obj
    }

    private fun attachContainerFields(target: JSONObject, ctx: PlayContext) {
        if (ctx.id.isBlank()) return
        val containerIds = JSONObject()
        val containerType = when (ctx.type) {
            "station", "radio" -> {
                if (ctx.id.startsWith("ra.u-")) {
                    containerIds.put("station-personalized-id", ctx.id)
                } else {
                    containerIds.put("station-id", ctx.id)
                }
                1
            }
            "playlist" -> {
                if (ctx.id.startsWith("p.")) {
                    containerIds.put("universal-library-id", ctx.id)
                } else {
                    containerIds.put("global-playlist-id", ctx.id)
                }
                2
            }
            "album" -> {
                if (ctx.id.startsWith("l.")) {
                    containerIds.put("cloud-album-id", ctx.id)
                } else {
                    containerIds.put("album-adam-id", ctx.id)
                }
                3
            }
            "artist" -> {
                containerIds.put("artist-id", ctx.id)
                4
            }
            else -> 0
        }
        if (containerType > 0) {
            target.put("container-type", containerType)
            target.put("container-ids", containerIds)
        }
    }

    private fun enqueueEvent(event: JSONObject) {
        val shouldFlushNow: Boolean
        synchronized(lock) {
            if (pendingEvents.size >= 50) {
                pendingEvents.removeAt(0)
            }
            pendingEvents.add(event)
            shouldFlushNow = pendingEvents.size >= BATCH_THRESHOLD
        }
        if (shouldFlushNow) {
            mainHandler.removeCallbacks(scheduledFlush)
            flush()
        } else {
            val delay = if (PowerMonitor.isInteractive) FLUSH_DELAY_INTERACTIVE_MS else FLUSH_DELAY_IDLE_MS
            mainHandler.removeCallbacks(scheduledFlush)
            mainHandler.postDelayed(scheduledFlush, delay)
        }
    }

    /** 立即异步发送所有已缓存的 PlayActivity 事件。 */
    fun flush() {
        val batch: List<JSONObject> = synchronized(lock) {
            if (pendingEvents.isEmpty()) return
            val copy = ArrayList(pendingEvents)
            pendingEvents.clear()
            copy
        }
        sendExecutor.execute {
            if (!MusicRepository.isInitialized()) return@execute
            val api = MusicRepository.api
            if (!api.isAuthorized()) return@execute
            try {
                api.ensureReady()
                val arr = JSONArray()
                for (ev in batch) {
                    ev.put("developer-token", api.devToken)
                    ev.put("user-token", api.userToken)
                    arr.put(ev)
                }
                val envelope = JSONObject().apply {
                    put("client_id", "JSCLIENT")
                    put("event_type", "JSPLAY")
                    put("data", arr)
                }.toString()

                val headers = mapOf(
                    "Authorization" to "Bearer ${api.devToken}",
                    "X-Apple-Music-User-Token" to api.userToken,
                    "Origin" to AppleConst.HOME,
                    "Referer" to "${AppleConst.HOME}/",
                    "Content-Type" to "application/json",
                    "User-Agent" to AppleConst.UA
                )
                val resp = Http.request(
                    url = ENDPOINT,
                    method = "POST",
                    headers = headers,
                    body = envelope.toByteArray(Charsets.UTF_8),
                    connectTimeoutMs = 10_000,
                    readTimeoutMs = 12_000,
                    retryNonIdempotent = false
                )
                if (resp.code in 200..299) {
                    Logx.i(TAG, "PlayActivity batch sent (${batch.size} events), status=${resp.code}")
                } else {
                    Logx.w(TAG, "PlayActivity batch failed (${batch.size} events), status=${resp.code}")
                    if (resp.code == 401) {
                        runCatching { api.refreshDeveloperToken(force = true) }
                    }
                }
            } catch (t: Throwable) {
                Logx.w(TAG, "PlayActivity send failed (${batch.size} events): ${t.message}")
            }
        }
    }

    /** 退出账号时清空未上报事件。 */
    fun clearForLogout() {
        mainHandler.removeCallbacks(scheduledFlush)
        activePlay = null
        lastContainerKey = ""
        synchronized(lock) {
            pendingEvents.clear()
        }
    }
}
