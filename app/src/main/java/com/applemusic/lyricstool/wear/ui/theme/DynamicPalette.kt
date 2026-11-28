package com.applemusic.lyricstool.wear.ui.theme

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.util.LruCache
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.toBitmap
import androidx.palette.graphics.Palette
import androidx.wear.compose.material3.ColorScheme
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val dynamicColorCache = LruCache<String, ColorScheme>(32)

private fun getCachedColorScheme(artworkUrl: String?): ColorScheme? {
    val key = artworkUrl?.takeIf(String::isNotBlank) ?: return null
    return synchronized(dynamicColorCache) { dynamicColorCache.get(key) }
}

/** 预提取并缓存歌曲封面动态色板，切歌时可直接零等待平滑过渡。 */
suspend fun prefetchDynamicColorScheme(context: Context, artworkUrl: String?) {
    if (artworkUrl.isNullOrBlank()) return
    if (getCachedColorScheme(artworkUrl) != null) return
    extractDynamicColorScheme(context.applicationContext, artworkUrl)
}

private suspend fun extractDynamicColorScheme(context: Context, artworkUrl: String): ColorScheme? {
    return try {
        val drawable = withContext(Dispatchers.IO) {
            val request = ImageRequest.Builder(context)
                .data(artworkUrl)
                .size(48, 48)
                .allowHardware(false)
                .build()
            (context.imageLoader.execute(request) as? SuccessResult)?.drawable
        } ?: return null

        var ownedBitmap: Bitmap? = null
        val bitmap = try {
            when (drawable) {
                is BitmapDrawable -> drawable.bitmap?.takeIf { !it.isRecycled && it.config != Bitmap.Config.HARDWARE }
                else -> null
            } ?: drawable.toBitmap(width = 48, height = 48, config = Bitmap.Config.ARGB_8888).also {
                ownedBitmap = it
            }
        } catch (_: Throwable) {
            null
        } ?: return null

        try {
            if (bitmap.isRecycled) return null
            val extracted = withContext(Dispatchers.Default) {
                buildSchemeFromBitmap(bitmap)
            }
            synchronized(dynamicColorCache) { dynamicColorCache.put(artworkUrl, extracted) }
            extracted
        } finally {
            ownedBitmap?.let { if (!it.isRecycled) it.recycle() }
        }
    } catch (_: Throwable) {
        null
    }
}

/**
 * 从歌曲封面提取动态 Material 3 强调色方案：
 * - 命中 LRU 缓存时同步切换目标色，切歌零延迟；
 * - 未命中缓存时保持上一首主题色直到新封面提取完成，彻底杜绝切歌瞬间闪回默认紫色；
 * - 48x48 低分辨率 Coil 解码（IO 线程）+ Palette 聚类（Default 线程）；
 * - 切歌配色平滑过渡动画。
 */
@Composable
fun rememberDynamicColorScheme(artworkUrl: String?): ColorScheme {
    val context = LocalContext.current
    val cachedForCurrent = remember(artworkUrl) { getCachedColorScheme(artworkUrl) }
    var extractedScheme by remember { mutableStateOf(cachedForCurrent ?: HorologistColors) }

    LaunchedEffect(artworkUrl) {
        if (artworkUrl.isNullOrBlank()) {
            extractedScheme = HorologistColors
            return@LaunchedEffect
        }
        val existing = getCachedColorScheme(artworkUrl)
        if (existing != null) {
            extractedScheme = existing
            return@LaunchedEffect
        }
        val extracted = extractDynamicColorScheme(context.applicationContext, artworkUrl)
        if (extracted != null) {
            extractedScheme = extracted
        }
    }

    val targetScheme = cachedForCurrent ?: extractedScheme

    val spec = remember { tween<Color>(durationMillis = 360, easing = FastOutSlowInEasing) }
    val primary by animateColorAsState(targetScheme.primary, spec, label = "dynPrimary")
    val primaryDim by animateColorAsState(targetScheme.primaryDim, spec, label = "dynPrimaryDim")
    val primaryContainer by animateColorAsState(targetScheme.primaryContainer, spec, label = "dynPrimaryContainer")
    val onPrimary by animateColorAsState(targetScheme.onPrimary, spec, label = "dynOnPrimary")
    val surfaceContainer by animateColorAsState(targetScheme.surfaceContainer, spec, label = "dynSurface")
    val surfaceContainerHigh by animateColorAsState(targetScheme.surfaceContainerHigh, spec, label = "dynSurfaceHigh")

    return remember(primary, primaryDim, primaryContainer, onPrimary, surfaceContainer, surfaceContainerHigh) {
        HorologistColors.copy(
            primary = primary,
            primaryDim = primaryDim,
            primaryContainer = primaryContainer,
            onPrimary = onPrimary,
            onPrimaryContainer = Color.White,
            surfaceContainer = surfaceContainer,
            surfaceContainerHigh = surfaceContainerHigh,
            onSurface = Color(0xFFE6E1E5),
            onSurfaceVariant = Color(0xFFCAC4D0),
            background = Color.Black
        )
    }
}

private fun buildSchemeFromBitmap(bitmap: Bitmap): ColorScheme {
    val palette = Palette.from(bitmap).clearFilters().generate()
    val accentSwatch = palette.vibrantSwatch
        ?: palette.dominantSwatch
        ?: palette.lightVibrantSwatch
        ?: palette.darkVibrantSwatch
        ?: palette.mutedSwatch
        ?: palette.lightMutedSwatch
        ?: palette.darkMutedSwatch
        ?: palette.swatches.maxByOrNull { it.population }
    val baseSwatch = palette.darkMutedSwatch
        ?: palette.mutedSwatch
        ?: palette.darkVibrantSwatch
        ?: palette.dominantSwatch
        ?: accentSwatch

    val accentArgb = accentSwatch?.rgb ?: 0xFFD0BCFF.toInt()
    val baseArgb = baseSwatch?.rgb ?: 0xFF2A2831.toInt()

    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(accentArgb, hsl)
    // 确保高对比度与饱满饱和度，在黑色 OLED 表盘上清晰醒目
    if (hsl[2] < 0.62f) hsl[2] = 0.66f
    if (hsl[1] < 0.42f) hsl[1] = 0.56f
    val brightAccentArgb = ColorUtils.HSLToColor(hsl)

    val primaryColor = Color(brightAccentArgb)
    val primaryDim = lerp(primaryColor, Color.Black, 0.20f)
    val baseColor = Color(baseArgb)
    val surfaceTone = lerp(baseColor, Color.Black, 0.45f)

    return HorologistColors.copy(
        primary = primaryColor,
        primaryDim = primaryDim,
        primaryContainer = lerp(surfaceTone, primaryColor, 0.35f),
        onPrimary = if (ColorUtils.calculateLuminance(brightAccentArgb) > 0.5) Color.Black else Color.White,
        onPrimaryContainer = Color.White,
        surfaceContainer = lerp(surfaceTone, Color.White, 0.12f),
        surfaceContainerHigh = lerp(surfaceTone, Color.White, 0.22f),
        onSurface = Color(0xFFE6E1E5),
        onSurfaceVariant = Color(0xFFCAC4D0),
        background = Color.Black
    )
}
