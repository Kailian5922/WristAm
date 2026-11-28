package com.applemusic.lyricstool.wear

import android.content.Intent
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.applemusic.android.apple.MusicRepository
import com.applemusic.android.player.PlaybackEngine
import com.applemusic.android.util.Logx
import com.applemusic.lyricstool.wear.tile.WristAmPlaybackTileService

/**
 * Wear OS 后台媒体播放服务：
 * - 支持冷启动（系统媒体控件/蓝牙耳机/表盘功能块恢复播放时自动确保仓库与播放器初始化）；
 * - 遵循 Wear OS 7 后台音频安全加固规范，保持 `mediaPlayback` 前台服务与会话活跃；
 * - 监听播放曲目与播放状态变更，按需节流刷新 Wear OS 快捷播放功能块（Tile）；
 * - 播放或缓冲期间划掉最近任务不杀死音乐进程。
 */
class WearMusicService : MediaSessionService() {

    @Volatile
    private var lastTileSignature: String = ""

    private val tileSyncListener: () -> Unit = {
        val snap = PlaybackEngine.stateFlow.value
        val song = snap.currentSong ?: snap.targetSong
        val sig = "${song?.appleId.orEmpty()}|${song?.title.orEmpty()}|${snap.isPlaying}"
        if (sig != lastTileSignature) {
            lastTileSignature = sig
            WristAmPlaybackTileService.requestUpdate(applicationContext)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val app = applicationContext as? WristAmApplication
        if (!MusicRepository.isInitialized()) {
            val store = app?.container?.tokenStore ?: EncryptedTokenStore(applicationContext)
            MusicRepository.init(
                applicationContext,
                WearAppleApiTokenStore(applicationContext, store)
            )
        }
        PlaybackEngine.init(this, WearMusicService::class.java)
        PlaybackEngine.addStateListener(tileSyncListener)
        Logx.i(TAG, "Wear OS playback service created")
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        PlaybackEngine.session()

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        try {
            super.onUpdateNotification(session, startInForegroundRequired)
        } catch (t: Throwable) {
            Logx.w(
                TAG,
                "更新媒体前台通知受限（startInForegroundRequired=$startInForegroundRequired）：${t.message}"
            )
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 正在播放或缓冲时保留后台播放；仅在完全空闲暂停时清理自建控制器并退出服务
        if (!PlaybackEngine.isPlaying() && !PlaybackEngine.preparing) {
            PlaybackEngine.pauseForTaskRemoval()
            PlaybackEngine.releaseSelfController()
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        PlaybackEngine.removeStateListener(tileSyncListener)
        PlaybackEngine.release()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "WearMusicService"
    }
}
