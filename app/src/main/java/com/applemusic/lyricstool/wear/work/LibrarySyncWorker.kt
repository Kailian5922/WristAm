package com.applemusic.lyricstool.wear.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.applemusic.android.apple.MusicRepository
import com.applemusic.android.util.Logx
import com.applemusic.lyricstool.wear.WristAmApplication
import java.util.concurrent.TimeUnit

/**
 * 省电型资料库周期后台同步 Worker（遵循 Wear OS 省电指南）：
 * - 仅在「设备正在充电 + 连接不按流量计费网络（Wi-Fi）」时静默同步一次 Apple Music 资料库，
 *   避免白天佩戴时在蓝牙/LTE 下耗电。
 */
class LibrarySyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? WristAmApplication ?: return Result.success()
        val container = try {
            app.container
        } catch (_: Throwable) {
            return Result.success()
        }
        if (!container.authRepository.state.value.signedIn) {
            return Result.success()
        }
        if (!MusicRepository.isInitialized() || !MusicRepository.api.isAuthorized()) {
            return Result.success()
        }
        Logx.i(TAG, "充电 + Wi-Fi 条件下执行静默资料库同步")
        val (ok, msg) = container.libraryRepository.syncAll()
        Logx.i(TAG, "周期资料库同步结束：ok=$ok, msg=$msg")
        return if (ok) Result.success() else Result.retry()
    }

    companion object {
        private const val TAG = "LibrarySyncWorker"
        private const val UNIQUE_NAME = "wristam_charging_wifi_library_sync"

        fun schedule(context: Context) {
            try {
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.UNMETERED)
                    .setRequiresCharging(true)
                    .build()
                val request = PeriodicWorkRequestBuilder<LibrarySyncWorker>(
                    repeatInterval = 24L,
                    repeatIntervalTimeUnit = TimeUnit.HOURS
                )
                    .setConstraints(constraints)
                    .build()
                WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                    UNIQUE_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
            } catch (t: Throwable) {
                Logx.w(TAG, "注册周期资料库同步任务失败：${t.message}")
            }
        }

        fun cancel(context: Context) {
            try {
                WorkManager.getInstance(context.applicationContext).cancelUniqueWork(UNIQUE_NAME)
            } catch (_: Throwable) {
            }
        }
    }
}
