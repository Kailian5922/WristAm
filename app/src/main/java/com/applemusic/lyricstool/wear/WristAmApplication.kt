package com.applemusic.lyricstool.wear

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.util.Log
import coil.Coil
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.applemusic.android.apple.PageCache
import com.applemusic.android.apple.PlayActivityManager
import com.applemusic.android.apple.PlaybackPreferences
import com.applemusic.android.apple.WebPlaybackCache
import com.applemusic.android.drm.WidevineSupport
import com.applemusic.android.sys.NetworkMonitor
import com.applemusic.android.sys.PowerMonitor
import com.applemusic.android.util.Logx
import com.applemusic.lyricstool.wear.di.WearAppContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class WristAmApplication : Application(), ImageLoaderFactory {

    lateinit var container: WearAppContainer
        private set

    @Volatile
    var startupError: String? = null
        private set

    /**
     * 预留 256KB OOM 应急缓冲（参考 Cider Application）：
     * 触发 OutOfMemoryError 时立即释放，确保有足够堆内存写出崩溃现场日志。
     */
    @Volatile
    private var oomReserveBuffer: ByteArray? = ByteArray(256 * 1024)

    override fun onCreate() {
        super.onCreate()
        Logx.init(filesDir)

        val versionName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        }.getOrDefault("2.0.7").ifBlank { "2.0.7" }

        PlaybackPreferences.init(this)
        PageCache.init(this)
        NetworkMonitor.init(this)
        PowerMonitor.init(this)
        WidevineSupport.init(this)
        PlayActivityManager.init(this, versionName)

        // 链式保存崩溃日志（含 OOM 应急堆释放与最近 5 份崩溃文件轮转）并交还给系统默认处理器
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            oomReserveBuffer = null
            try {
                Log.e(TAG, "Uncaught exception on thread ${thread.name}", throwable)
                Logx.e(TAG, "Crash on ${thread.name}: ${throwable.message}", throwable)
                writeCrashReport(thread, throwable)
            } catch (_: Throwable) {
            }
            previousHandler?.uncaughtException(thread, throwable)
        }

        try {
            container = WearAppContainer(this)
        } catch (t: Throwable) {
            Log.e(TAG, "Application startup failed", t)
            startupError = "${t.javaClass.simpleName}: ${t.message}\n" +
                t.stackTrace.take(5).joinToString("\n")
        }
    }

    /**
     * Wear OS 内存感知型 Coil ImageLoader（参考 Cider Application Coil 策略，按手表低内存严格限流）：
     * - 低内存表型内存缓存占比 16%、启用 RGB_565 减半位图体积；普通表型 20%；
     * - 磁盘封面缓存上限 64MB；
     * - 并发图片解码限流至 2 线程，防止快速滑动列表时引发内存尖峰。
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun newImageLoader(): ImageLoader {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val isLowRam = am?.isLowRamDevice == true || (am?.memoryClass ?: 128) <= 128
        val memPercent = if (isLowRam) 0.16 else 0.20

        return ImageLoader.Builder(this)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(memPercent)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "image_cache"))
                    .maxSizeBytes(64L * 1024 * 1024)
                    .build()
            }
            .decoderDispatcher(Dispatchers.IO.limitedParallelism(2))
            .allowRgb565(isLowRam)
            .crossfade(false)
            .respectCacheHeaders(false)
            .build()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        ) {
            PageCache.trimMemory()
            if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
                WebPlaybackCache.clear()
                runCatching { Coil.imageLoader(this).memoryCache?.clear() }
            }
            Logx.i(TAG, "onTrimMemory(level=$level): 已释放非关键内存缓存")
        }
    }

    private fun writeCrashReport(thread: Thread, throwable: Throwable) {
        val crashDir = File(filesDir, "crash")
        if (!crashDir.exists()) crashDir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(crashDir, "crash-$stamp.log")
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val text = "time=$stamp\nthread=${thread.name}\n\n$sw"
        file.writeText(text, Charsets.UTF_8)

        // 仅保留最近 5 份崩溃日志，避免占用手表有限存储
        crashDir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("crash-") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(5)
            ?.forEach { it.delete() }
    }

    companion object {
        private const val TAG = "WristAmApp"

        fun from(context: Context): WristAmApplication =
            context.applicationContext as WristAmApplication
    }
}
