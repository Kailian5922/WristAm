package com.applemusic.lyricstool.wear.work

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.applemusic.android.util.Logx
import com.applemusic.lyricstool.data.SongHit
import com.applemusic.lyricstool.wear.WristAmApplication
import com.applemusic.lyricstool.wear.data.DownloadOutcome
import kotlinx.coroutines.CancellationException

/**
 * 持久化单曲离线下载 Worker（基于 WorkManager）：
 * - 遵循 Wear OS「高带宽网络与省电」指南：下载期间自动借用高带宽 Wi-Fi 租约，结束后立即释放；
 * - 即使应用切后台、息屏或系统短暂进入 Doze，仍由 WorkManager 保障可靠完成并在完成后发本地结果通知；
 * - 与 [com.applemusic.lyricstool.wear.data.DownloadRepository] 共享进度状态流，所有页面实时联动。
 */
class SongDownloadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        } catch (_: Throwable) {
        }
        val songId = inputData.getString(KEY_SONG_ID).orEmpty().trim()
        if (songId.isEmpty()) return Result.failure()

        val song = SongHit(
            id = songId,
            title = inputData.getString(KEY_TITLE).orEmpty().ifBlank { "未知歌曲" },
            artist = inputData.getString(KEY_ARTIST).orEmpty(),
            album = inputData.getString(KEY_ALBUM).orEmpty(),
            artworkUrl = inputData.getString(KEY_ARTWORK_URL).orEmpty(),
            durationMs = inputData.getLong(KEY_DURATION_MS, 0L),
            providerSongId = inputData.getString(KEY_PROVIDER_SONG_ID)?.takeIf { it.isNotBlank() },
            isrc = inputData.getString(KEY_ISRC)?.takeIf { it.isNotBlank() }
        )

        val app = applicationContext as? WristAmApplication
        val container = app?.container ?: return Result.retry()
        val wifiManager = container.wifiNetworkManager

        wifiManager.acquireLease("download:$songId")
        val notifId = NOTIF_BASE_ID + (songId.hashCode() and 0x3FF)
        var lastNotifiedPercent = -10
        try {
            val outcome = container.downloadRepository.runDownloadTask(
                song = song,
                taskId = songId,
                onProgressNotify = { percent, stageLabel ->
                    if (percent - lastNotifiedPercent >= 15 || percent == 100) {
                        lastNotifiedPercent = percent
                        postProgressNotification(song.title, stageLabel, percent, notifId)
                    }
                }
            )
            cancelNotification(notifId)
            return when (outcome) {
                DownloadOutcome.SUCCEEDED -> Result.success()
                DownloadOutcome.CANCELLED -> Result.success()
                DownloadOutcome.RETRYABLE_FAILURE -> {
                    if (runAttemptCount < MAX_RETRY_ATTEMPTS) Result.retry() else Result.failure()
                }
                DownloadOutcome.PERMANENT_FAILURE -> Result.failure()
            }
        } catch (ce: CancellationException) {
            cancelNotification(notifId)
            throw ce
        } catch (t: Throwable) {
            cancelNotification(notifId)
            Logx.w(TAG, "WorkManager 下载异常 ($songId): ${t.message}")
            return if (runAttemptCount < MAX_RETRY_ATTEMPTS) Result.retry() else Result.failure()
        } finally {
            wifiManager.releaseLease()
        }
    }

    private fun postProgressNotification(title: String, stage: String, percent: Int, notifId: Int) {
        val nm = applicationContext.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !nm.areNotificationsEnabled()) return
        ensureChannel(nm)
        try {
            val notif = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("下载中：$title")
                .setContentText("$stage · ${percent.coerceIn(0, 100)}%")
                .setProgress(100, percent.coerceIn(0, 100), false)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setLocalOnly(true)
                .setSilent(true)
                .build()
            nm.notify(notifId, notif)
        } catch (_: Throwable) {
        }
    }

    private fun cancelNotification(notifId: Int) {
        try {
            applicationContext.getSystemService(NotificationManager::class.java)?.cancel(notifId)
        } catch (_: Throwable) {
        }
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "离线歌曲下载",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "显示离线音频缓存下载进度"
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
            )
        }
    }

    companion object {
        private const val TAG = "SongDownloadWorker"
        private const val CHANNEL_ID = "wristam_offline_downloads"
        private const val NOTIF_BASE_ID = 5200
        private const val MAX_RETRY_ATTEMPTS = 2
        private const val KEY_SONG_ID = "song_id"
        private const val KEY_TITLE = "title"
        private const val KEY_ARTIST = "artist"
        private const val KEY_ALBUM = "album"
        private const val KEY_ARTWORK_URL = "artwork_url"
        private const val KEY_DURATION_MS = "duration_ms"
        private const val KEY_PROVIDER_SONG_ID = "provider_song_id"
        private const val KEY_ISRC = "isrc"

        fun uniqueWorkName(taskId: String): String = "wristam_dl_$taskId"

        fun enqueue(context: Context, song: SongHit, taskId: String) {
            val data = Data.Builder()
                .putString(KEY_SONG_ID, taskId)
                .putString(KEY_TITLE, song.title)
                .putString(KEY_ARTIST, song.artist)
                .putString(KEY_ALBUM, song.album)
                .putString(KEY_ARTWORK_URL, song.artworkUrl)
                .putLong(KEY_DURATION_MS, song.durationMs)
                .putString(KEY_PROVIDER_SONG_ID, song.providerSongId.orEmpty())
                .putString(KEY_ISRC, song.isrc.orEmpty())
                .build()

            val request = OneTimeWorkRequestBuilder<SongDownloadWorker>()
                .setInputData(data)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .addTag("wristam_download")
                .build()

            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                uniqueWorkName(taskId),
                ExistingWorkPolicy.KEEP,
                request
            )
        }

        fun cancel(context: Context, taskId: String) {
            try {
                WorkManager.getInstance(context.applicationContext)
                    .cancelUniqueWork(uniqueWorkName(taskId))
            } catch (_: Throwable) {
            }
        }
    }
}
