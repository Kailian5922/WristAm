package com.applemusic.lyricstool.wear.ui.theme

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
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
import org.json.JSONArray
import org.json.JSONObject

private const val PALETTE_PREFS = "wristam_dynamic_palette"
private const val KEY_ENTRIES = "entries_v1"
private const val KEY_HAS_LAST = "has_last"
private const val KEY_LAST_ACCENT = "last_accent"
private const val KEY_LAST_BASE = "last_base"
private const val MAX_PERSISTED_ENTRIES = 64

private data class PaletteSeed(
    val accentArgb: Int,
    val baseArgb: Int
)

private data class CachedPaletteEntry(
    val seed: PaletteSeed,
    val scheme: ColorScheme
)

private val paletteCacheLock = Any()
private var paletteStoreLoaded = false
private var lastAppliedEntry: CachedPaletteEntry? = null
private val dynamicColorCache = object : LinkedHashMap<String, CachedPaletteEntry>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPaletteEntry>?): Boolean {
        return size > MAX_PERSISTED_ENTRIES
    }
}

private fun ensurePaletteStoreLoadedLocked(context: Context) {
    if (paletteStoreLoaded) return
    paletteStoreLoaded = true
    try {
        val prefs = context.applicationContext.getSharedPreferences(PALETTE_PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ENTRIES, null)
        if (!raw.isNullOrBlank()) {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optString("u", "")
                if (url.isBlank() || !obj.has("a") || !obj.has("b")) continue
                val seed = PaletteSeed(obj.optInt("a"), obj.optInt("b"))
                dynamicColorCache[url] = CachedPaletteEntry(seed, buildSchemeFromSeed(seed))
            }
        }
        if (prefs.getBoolean(KEY_HAS_LAST, false)) {
            val seed = PaletteSeed(
                accentArgb = prefs.getInt(KEY_LAST_ACCENT, 0xFFD0BCFF.toInt()),
                baseArgb = prefs.getInt(KEY_LAST_BASE, 0xFF2A2831.toInt())
            )
            lastAppliedEntry = CachedPaletteEntry(seed, buildSchemeFromSeed(seed))
        }
    } catch (_: Throwable) {
    }
}

private fun persistPaletteStoreLocked(context: Context) {
    try {
        val arr = JSONArray()
        for ((url, entry) in dynamicColorCache) {
            arr.put(
                JSONObject()
                    .put("u", url)
                    .put("a", entry.seed.accentArgb)
                    .put("b", entry.seed.baseArgb)
            )
        }
        val editor = context.applicationContext
            .getSharedPreferences(PALETTE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ENTRIES, arr.toString())
        val last = lastAppliedEntry
        if (last != null) {
            editor
                .putBoolean(KEY_HAS_LAST, true)
                .putInt(KEY_LAST_ACCENT, last.seed.accentArgb)
                .putInt(KEY_LAST_BASE, last.seed.baseArgb)
        } else {
            editor.putBoolean(KEY_HAS_LAST, false)
        }
        editor.apply()
    } catch (_: Throwable) {
    }
}

private fun getCachedColorScheme(context: Context, artworkUrl: String?): ColorScheme? {
    val key = artworkUrl?.takeIf(String::isNotBlank) ?: return null
    return synchronized(paletteCacheLock) {
        ensurePaletteStoreLoadedLocked(context)
        dynamicColorCache[key]?.scheme
    }
}

private fun getLastAppliedColorScheme(context: Context): ColorScheme? {
    return synchronized(paletteCacheLock) {
        ensurePaletteStoreLoadedLocked(context)
        lastAppliedEntry?.scheme
    }
}

private fun markLastApplied(context: Context, artworkUrl: String) {
    synchronized(paletteCacheLock) {
        ensurePaletteStoreLoadedLocked(context)
        val entry = dynamicColorCache[artworkUrl] ?: return
        if (lastAppliedEntry?.seed == entry.seed) return
        lastAppliedEntry = entry
        persistPaletteStoreLocked(context)
    }
}

/** 退出登录时清理内存与本地持久化的动态色板缓存。 */
fun clearDynamicColorCache(context: Context) {
    synchronized(paletteCacheLock) {
        paletteStoreLoaded = true
        dynamicColorCache.clear()
        lastAppliedEntry = null
        try {
            context.applicationContext
                .getSharedPreferences(PALETTE_PREFS, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .apply()
        } catch (_: Throwable) {
        }
    }
}

/** 预提取并持久化缓存歌曲封面动态色板，切歌与冷启动均可直接零等待平滑过渡。 */
suspend fun prefetchDynamicColorScheme(context: Context, artworkUrl: String?) {
    if (artworkUrl.isNullOrBlank()) return
    val appCtx = context.applicationContext
    if (getCachedColorScheme(appCtx, artworkUrl) != null) return
    extractDynamicColorScheme(appCtx, artworkUrl, updateLastApplied = false)
}

private suspend fun extractDynamicColorScheme(
    context: Context,
    artworkUrl: String,
    updateLastApplied: Boolean
): ColorScheme? {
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
            val seed = withContext(Dispatchers.Default) {
                extractSeedFromBitmap(bitmap)
            }
            val scheme = buildSchemeFromSeed(seed)
            val entry = CachedPaletteEntry(seed, scheme)
            synchronized(paletteCacheLock) {
                ensurePaletteStoreLoadedLocked(context)
                dynamicColorCache[artworkUrl] = entry
                if (updateLastApplied) {
                    lastAppliedEntry = entry
                }
                persistPaletteStoreLocked(context)
            }
            scheme
        } finally {
            ownedBitmap?.let { if (!it.isRecycled) it.recycle() }
        }
    } catch (_: Throwable) {
        null
    }
}

/**
 * 从歌曲封面提取动态 Material 3 强调色方案：
 * - 持久化 LRU 色板缓存 + 上次生效色：冷启动首帧直接命中，绝不先闪回默认紫色；
 * - 切歌命中缓存同步切换目标色，未命中时保持上一首主题色等待新封面提取完成；
 * - 48x48 低分辨率 Coil 解码（IO 线程）+ Palette 聚类（Default 线程）；
 * - 切歌配色平滑过渡动画。
 */
@Composable
fun rememberDynamicColorScheme(artworkUrl: String?): ColorScheme {
    val appContext = LocalContext.current.applicationContext
    val cachedForCurrent = remember(artworkUrl) { getCachedColorScheme(appContext, artworkUrl) }
    var extractedScheme by remember {
        val initial = cachedForCurrent
            ?: (if (!artworkUrl.isNullOrBlank()) getLastAppliedColorScheme(appContext) else null)
            ?: HorologistColors
        mutableStateOf(initial)
    }

    LaunchedEffect(artworkUrl) {
        if (artworkUrl.isNullOrBlank()) {
            extractedScheme = HorologistColors
            return@LaunchedEffect
        }
        val existing = getCachedColorScheme(appContext, artworkUrl)
        if (existing != null) {
            extractedScheme = existing
            markLastApplied(appContext, artworkUrl)
            return@LaunchedEffect
        }
        val extracted = extractDynamicColorScheme(appContext, artworkUrl, updateLastApplied = true)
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

private fun extractSeedFromBitmap(bitmap: Bitmap): PaletteSeed {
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

    return PaletteSeed(
        accentArgb = accentSwatch?.rgb ?: 0xFFD0BCFF.toInt(),
        baseArgb = baseSwatch?.rgb ?: 0xFF2A2831.toInt()
    )
}

private fun buildSchemeFromSeed(seed: PaletteSeed): ColorScheme {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(seed.accentArgb, hsl)
    // 确保高对比度与饱满饱和度，在黑色 OLED 表盘上清晰醒目
    if (hsl[2] < 0.62f) hsl[2] = 0.66f
    if (hsl[1] < 0.42f) hsl[1] = 0.56f
    val brightAccentArgb = ColorUtils.HSLToColor(hsl)

    val primaryColor = Color(brightAccentArgb)
    val primaryDim = lerp(primaryColor, Color.Black, 0.20f)
    val baseColor = Color(seed.baseArgb)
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
