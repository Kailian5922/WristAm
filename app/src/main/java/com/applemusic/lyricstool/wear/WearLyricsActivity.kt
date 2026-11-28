package com.applemusic.lyricstool.wear

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.wear.compose.foundation.LocalAmbientModeManager
import androidx.wear.compose.foundation.rememberAmbientModeManager
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import com.applemusic.android.apple.MusicRepository
import com.applemusic.android.player.PlaybackEngine
import com.applemusic.android.util.Logx
import com.applemusic.lyricstool.wear.di.WearLaunchTarget
import com.applemusic.lyricstool.wear.ui.navigation.WearAppRoot
import com.applemusic.lyricstool.wear.ui.theme.HorologistColors

/**
 * Wear OS 入口 Activity：
 * - 集成 Jetpack SplashScreen（遵循 WO-V15 纯黑底 48dp 品牌启动画面）；
 * - 在根部提供 [LocalAmbientModeManager]，全量适配 Wear OS 氛围模式（AOD）与 Wear OS 6 全局常亮；
 * - 正确响应 `onNewIntent`（表盘持续性活动图标回跳、功能块快捷入口直达播放/电台/离线页）；
 * - 支持实体多功能侧键（KEYCODE_STEM_1 播放/暂停，KEYCODE_STEM_2 下一首）。
 */
class WearLyricsActivity : ComponentActivity() {

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* 权限结果无需弹窗阻塞，媒体控件与通知自动生效 */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawableResource(android.R.color.black)

        val app = WristAmApplication.from(this)
        val startupError = app.startupError

        if (startupError == null) {
            PlaybackEngine.init(applicationContext, WearMusicService::class.java)
            try {
                startService(Intent(this, WearMusicService::class.java))
            } catch (e: Exception) {
                Logx.w(TAG, "无法拉起 WearMusicService：${e.message}")
            }
            maybeRequestNotificationsPermission()
            handleIncomingIntent(intent, app)
        }

        setContent {
            val ambientModeManager = rememberAmbientModeManager()
            CompositionLocalProvider(LocalAmbientModeManager provides ambientModeManager) {
                if (startupError != null) {
                    MaterialTheme(colorScheme = HorologistColors) {
                        AppScaffold {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(Color.Black)
                                    .padding(16.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "应用启动错误：\n$startupError",
                                    style = MaterialTheme.typography.bodySmall,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    }
                } else {
                    WearAppRoot(container = app.container)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val app = WristAmApplication.from(this)
        if (app.startupError == null) {
            handleIncomingIntent(intent, app)
        }
    }

    override fun onResume() {
        super.onResume()
        val app = WristAmApplication.from(this)
        if (app.startupError == null) {
            app.container.audioOutputManager.refresh()
            app.container.authRepository.onExternalTokenReceived()
            if (MusicRepository.isInitialized()) {
                WearRadioPlayback.restore(applicationContext, MusicRepository.api)
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val app = WristAmApplication.from(this)
        if (event?.repeatCount == 0 &&
            app.startupError == null &&
            app.container.authRepository.state.value.signedIn
        ) {
            when (keyCode) {
                KeyEvent.KEYCODE_STEM_1 -> {
                    Logx.i(TAG, "实体侧键 KEYCODE_STEM_1：切换播放/暂停")
                    app.container.playbackRepository.toggle()
                    return true
                }
                KeyEvent.KEYCODE_STEM_2 -> {
                    Logx.i(TAG, "实体侧键 KEYCODE_STEM_2：下一首")
                    app.container.playbackRepository.next()
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun handleIncomingIntent(intent: Intent?, app: WristAmApplication) {
        val action = intent?.getStringExtra(EXTRA_TILE_ACTION)?.takeIf { it.isNotBlank() }
            ?: intent?.action
            ?: return
        when (action) {
            PlaybackEngine.ACTION_OPEN_NOW_PLAYING, ACTION_TILE_OPEN_LOGIN -> {
                app.container.emitLaunchCommand(WearLaunchTarget.NOW_PLAYING)
            }
            ACTION_TILE_PLAY_PAUSE -> {
                if (app.container.authRepository.state.value.signedIn) {
                    app.container.playbackRepository.toggle()
                }
                app.container.emitLaunchCommand(WearLaunchTarget.NOW_PLAYING)
            }
            ACTION_TILE_OPEN_RADIO -> {
                app.container.emitLaunchCommand(WearLaunchTarget.RADIO)
            }
            ACTION_TILE_OPEN_DOWNLOADS -> {
                app.container.emitLaunchCommand(WearLaunchTarget.DOWNLOADS)
            }
        }
    }

    private fun maybeRequestNotificationsPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    companion object {
        private const val TAG = "WearLyricsActivity"
        const val EXTRA_TILE_ACTION = "com.kailian.wristam.extra.TILE_ACTION"
        const val ACTION_TILE_OPEN_LOGIN = "com.kailian.wristam.action.TILE_OPEN_LOGIN"
        const val ACTION_TILE_PLAY_PAUSE = "com.kailian.wristam.action.TILE_PLAY_PAUSE"
        const val ACTION_TILE_OPEN_RADIO = "com.kailian.wristam.action.TILE_OPEN_RADIO"
        const val ACTION_TILE_OPEN_DOWNLOADS = "com.kailian.wristam.action.TILE_OPEN_DOWNLOADS"
    }
}
