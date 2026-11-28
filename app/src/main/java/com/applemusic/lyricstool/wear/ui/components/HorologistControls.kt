package com.applemusic.lyricstool.wear.ui.components

import android.graphics.Matrix
import android.graphics.Path as AndroidPath
import android.os.SystemClock
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.materialIcon
import androidx.compose.material.icons.materialPath
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.CornerRounding
import androidx.graphics.shapes.Morph
import androidx.graphics.shapes.MutableCubic
import androidx.graphics.shapes.RoundedPolygon
import androidx.graphics.shapes.TransformResult
import androidx.graphics.shapes.pillStar
import androidx.wear.compose.material3.FilledIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.MaterialTheme
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 官方 Google Horologist 专用矢量素材集合。
 */
object HorologistIcons {
    val Play: ImageVector by lazy {
        materialIcon(name = "HorologistPlay") {
            materialPath {
                moveTo(18.072f, 13.04f)
                lineToRelative(-8.336f, 5.272f)
                curveToRelative(-1.3760f, 0.8160f, -2.1040f, 0.1760f, -2.0880f, -0.7680f)
                verticalLineTo(6.24f)
                curveToRelative(0f, -1.2720f, 0.680f, -1.6320f, 1.840f, -1.0080f)
                curveToRelative(0.160f, 0.0640f, 1.760f, 1.0960f, 3.5680f, 2.2160f)
                lineToRelative(4.984f, 3.112f)
                curveToRelative(1.1520f, 0.7920f, 1.1840f, 1.6640f, 0.0320f, 2.4960f)
                verticalLineToRelative(-0.016f)
                close()
            }
        }
    }

    val Pause: ImageVector by lazy {
        materialIcon(name = "HorologistPause") {
            materialPath {
                moveTo(7.68f, 4.416f)
                horizontalLineToRelative(-0.008f)
                arcToRelative(2.16f, 2.16f, 0.0f, false, false, -2.16f, 2.16f)
                verticalLineToRelative(10.8f)
                arcToRelative(2.16f, 2.16f, 0.0f, false, false, 2.16f, 2.16f)
                horizontalLineToRelative(0.008f)
                arcToRelative(2.16f, 2.16f, 0.0f, false, false, 2.16f, -2.16f)
                verticalLineToRelative(-10.8f)
                arcToRelative(2.16f, 2.16f, 0.0f, false, false, -2.16f, -2.16f)
                close()
                moveTo(16.328f, 4.416f)
                horizontalLineToRelative(-0.008f)
                arcToRelative(2.16f, 2.16f, 0.0f, false, false, -2.16f, 2.16f)
                verticalLineToRelative(10.8f)
                arcToRelative(2.16f, 2.16f, 0.0f, false, false, 2.16f, 2.16f)
                horizontalLineToRelative(0.008f)
                arcToRelative(2.16f, 2.16f, 0.0f, false, false, 2.16f, -2.16f)
                verticalLineToRelative(-10.8f)
                arcToRelative(2.16f, 2.16f, 0.0f, false, false, -2.16f, -2.16f)
                close()
            }
        }
    }

    val Radio: ImageVector by lazy {
        materialIcon(name = "HorologistRadio") {
            materialPath {
                moveTo(3.24f, 6.15f)
                curveTo(2.51f, 6.43f, 2.0f, 7.17f, 2.0f, 8.0f)
                verticalLineToRelative(12.0f)
                curveToRelative(0.0f, 1.1f, 0.9f, 2.0f, 2.0f, 2.0f)
                horizontalLineToRelative(16.0f)
                curveToRelative(1.1f, 0.0f, 2.0f, -0.9f, 2.0f, -2.0f)
                verticalLineTo(8.0f)
                curveToRelative(0.0f, -1.1f, -0.9f, -2.0f, -2.0f, -2.0f)
                horizontalLineTo(8.3f)
                lineToRelative(8.26f, -3.34f)
                curveToRelative(0.47f, -0.19f, 0.71f, -0.73f, 0.52f, -1.21f)
                curveToRelative(-0.19f, -0.48f, -0.73f, -0.71f, -1.21f, -0.52f)
                lineTo(3.24f, 6.15f)
                close()
                moveTo(7.0f, 20.0f)
                curveToRelative(-1.66f, 0.0f, -3.0f, -1.34f, -3.0f, -3.0f)
                reflectiveCurveToRelative(1.34f, -3.0f, 3.0f, -3.0f)
                reflectiveCurveToRelative(3.0f, 1.34f, 3.0f, 3.0f)
                reflectiveCurveToRelative(-1.34f, 3.0f, -3.0f, 3.0f)
                close()
                moveTo(20.0f, 12.0f)
                horizontalLineTo(4.0f)
                verticalLineTo(8.0f)
                horizontalLineToRelative(16.0f)
                verticalLineToRelative(4.0f)
                close()
            }
        }
    }

    val Shuffle: ImageVector by lazy {
        materialIcon(name = "HorologistShuffle") {
            materialPath {
                moveTo(10.59f, 9.17f)
                lineTo(5.41f, 4.0f)
                lineTo(4.0f, 5.41f)
                lineToRelative(5.17f, 5.17f)
                lineToRelative(1.42f, -1.41f)
                close()
                moveTo(14.5f, 4.0f)
                lineToRelative(2.04f, 2.04f)
                lineTo(4.0f, 18.59f)
                lineTo(5.41f, 20.0f)
                lineTo(17.96f, 7.46f)
                lineTo(20.0f, 9.5f)
                verticalLineTo(4.0f)
                horizontalLineToRelative(-5.5f)
                close()
                moveTo(14.83f, 13.41f)
                lineToRelative(-1.41f, 1.41f)
                lineToRelative(3.13f, 3.13f)
                lineTo(14.5f, 20.0f)
                horizontalLineTo(20.0f)
                verticalLineToRelative(-5.5f)
                lineToRelative(-2.04f, 2.04f)
                lineToRelative(-3.13f, -3.13f)
                close()
            }
        }
    }

    val Favorite: ImageVector by lazy {
        materialIcon(name = "HorologistFavorite") {
            materialPath {
                moveTo(12.0f, 21.35f)
                lineToRelative(-1.45f, -1.32f)
                curveTo(5.4f, 15.36f, 2.0f, 12.28f, 2.0f, 8.5f)
                curveTo(2.0f, 5.42f, 4.42f, 3.0f, 7.5f, 3.0f)
                curveToRelative(1.74f, 0.0f, 3.41f, 0.81f, 4.5f, 2.09f)
                curveTo(13.09f, 3.81f, 14.76f, 3.0f, 16.5f, 3.0f)
                curveTo(19.58f, 3.0f, 22.0f, 5.42f, 22.0f, 8.5f)
                curveToRelative(0.0f, 3.78f, -3.4f, 6.86f, -8.55f, 11.54f)
                lineTo(12.0f, 21.35f)
                close()
            }
        }
    }

    val FavoriteBorder: ImageVector by lazy {
        materialIcon(name = "HorologistFavoriteBorder") {
            materialPath {
                moveTo(16.5f, 3.0f)
                curveToRelative(-1.74f, 0.0f, -3.41f, 0.81f, -4.5f, 2.09f)
                curveTo(10.91f, 3.81f, 9.24f, 3.0f, 7.5f, 3.0f)
                curveTo(4.42f, 3.0f, 2.0f, 5.42f, 2.0f, 8.5f)
                curveToRelative(0.0f, 3.78f, 3.4f, 6.86f, 8.55f, 11.54f)
                lineTo(12.0f, 21.35f)
                lineToRelative(1.45f, -1.32f)
                curveTo(18.6f, 15.36f, 22.0f, 12.28f, 22.0f, 8.5f)
                curveTo(22.0f, 5.42f, 19.58f, 3.0f, 16.5f, 3.0f)
                close()
                moveTo(12.1f, 18.55f)
                lineToRelative(-0.1f, 0.1f)
                lineToRelative(-0.1f, -0.1f)
                curveTo(7.14f, 14.24f, 4.0f, 11.39f, 4.0f, 8.5f)
                curveTo(4.0f, 6.5f, 5.5f, 5.0f, 7.5f, 5.0f)
                curveToRelative(1.54f, 0.0f, 3.04f, 0.99f, 3.57f, 2.36f)
                horizontalLineToRelative(1.87f)
                curveTo(13.46f, 5.99f, 14.96f, 5.0f, 16.5f, 5.0f)
                curveToRelative(2.0f, 0.0f, 3.5f, 1.5f, 3.5f, 3.5f)
                curveToRelative(0.0f, 2.89f, -3.14f, 5.74f, -7.9f, 10.05f)
                close()
            }
        }
    }

    val Download: ImageVector by lazy {
        materialIcon(name = "HorologistDownload") {
            materialPath {
                moveTo(19.35f, 10.04f)
                curveTo(18.67f, 6.59f, 15.64f, 4.0f, 12.0f, 4.0f)
                curveTo(9.11f, 4.0f, 6.6f, 5.64f, 5.35f, 8.04f)
                curveTo(2.34f, 8.36f, 0.0f, 10.91f, 0.0f, 14.0f)
                curveToRelative(0.0f, 3.31f, 2.69f, 6.0f, 6.0f, 6.0f)
                horizontalLineToRelative(13.0f)
                curveToRelative(2.76f, 0.0f, 5.0f, -2.24f, 5.0f, -5.0f)
                curveToRelative(0.0f, -2.64f, -2.05f, -4.78f, -4.65f, -4.96f)
                close()
                moveTo(17.0f, 13.0f)
                lineToRelative(-5.0f, 5.0f)
                lineToRelative(-5.0f, -5.0f)
                horizontalLineToRelative(3.0f)
                verticalLineTo(9.0f)
                horizontalLineToRelative(4.0f)
                verticalLineToRelative(4.0f)
                horizontalLineToRelative(3.0f)
                close()
            }
        }
    }

    val DownloadDone: ImageVector by lazy {
        materialIcon(name = "HorologistDownloadDone") {
            materialPath {
                moveTo(19.35f, 10.04f)
                curveTo(18.67f, 6.59f, 15.64f, 4.0f, 12.0f, 4.0f)
                curveTo(9.11f, 4.0f, 6.6f, 5.64f, 5.35f, 8.04f)
                curveTo(2.34f, 8.36f, 0.0f, 10.91f, 0.0f, 14.0f)
                curveToRelative(0.0f, 3.31f, 2.69f, 6.0f, 6.0f, 6.0f)
                horizontalLineToRelative(13.0f)
                curveToRelative(2.76f, 0.0f, 5.0f, -2.24f, 5.0f, -5.0f)
                curveToRelative(0.0f, -2.64f, -2.05f, -4.78f, -4.65f, -4.96f)
                close()
                moveTo(10.0f, 17.0f)
                lineToRelative(-3.5f, -3.5f)
                lineToRelative(1.41f, -1.41f)
                lineTo(10.0f, 14.17f)
                lineToRelative(6.59f, -6.59f)
                lineTo(18.0f, 9.0f)
                lineToRelative(-8.0f, 8.0f)
                close()
            }
        }
    }
}

object HorologistShapes {
    fun pillPolygon(width: Float, height: Float): RoundedPolygon =
        RoundedPolygon(
            vertices = floatArrayOf(
                0f, -height / 2f,
                width / 2f, -height / 2f,
                width / 2f, 0f,
                width / 2f, height / 2f,
                0f, height / 2f,
                -width / 2f, height / 2f,
                -width / 2f, 0f,
                -width / 2f, -height / 2f
            ),
            rounding = CornerRounding(min(width / 2f, height / 2f)),
            centerX = 0f,
            centerY = 0f
        )

    fun outerScallopPolygon(sizePx: Float, cornerRadiusPx: Float): RoundedPolygon =
        RoundedPolygon.pillStar(
            numVerticesPerRadius = 10,
            width = sizePx / 2f,
            height = sizePx / 2f,
            innerRadiusRatio = 0.85f,
            rounding = CornerRounding(cornerRadiusPx)
        )

    fun innerScallopPolygon(density: Density, size: Dp): RoundedPolygon {
        with(density) {
            val cornerRadius = 8.dp.toPx()
            return RoundedPolygon.pillStar(
                numVerticesPerRadius = 10,
                width = size.toPx() / 2f,
                height = size.toPx() / 2f,
                innerRadiusRatio = 0.82f,
                rounding = CornerRounding(cornerRadius)
            )
        }
    }

    fun RoundedPolygon.scaleToSize(sizePx: Float): RoundedPolygon {
        val bounds = calculateMaxBounds()
        val polyHeight = bounds[3] - bounds[1]
        val scaleFactor = if (polyHeight > 0f) sizePx / polyHeight else 1f
        return transformed { x, y -> TransformResult(x * scaleFactor, y * scaleFactor) }
    }
}

internal fun Morph.toPath(
    progress: Float,
    path: AndroidPath = AndroidPath(),
    mutableCubic: MutableCubic = MutableCubic(),
): AndroidPath {
    path.rewind()
    var firstX = 0f
    var firstY = 0f
    var prevControl0X = 0f
    var prevControl0Y = 0f
    var prevControl1X = 0f
    var prevControl1Y = 0f
    var prevAnchor1X = 0f
    var prevAnchor1Y = 0f
    var first = true

    forEachCubic(progress, mutableCubic) {
        if (first) {
            path.moveTo(it.anchor0X, it.anchor0Y)
            firstX = it.anchor0X
            firstY = it.anchor0Y
            first = false
        } else {
            path.cubicTo(
                prevControl0X, prevControl0Y,
                prevControl1X, prevControl1Y,
                prevAnchor1X, prevAnchor1Y
            )
        }
        prevControl0X = it.control0X
        prevControl0Y = it.control0Y
        prevControl1X = it.control1X
        prevControl1Y = it.control1Y
        prevAnchor1X = it.anchor1X
        prevAnchor1Y = it.anchor1Y
    }
    if (!first) {
        path.cubicTo(prevControl0X, prevControl0Y, prevControl1X, prevControl1Y, firstX, firstY)
    }
    path.close()
    return path
}

class MorphedScallopShape(
    private val morph: Morph,
    private val morphProgress: State<Float>
) : Shape {
    private val matrix = Matrix()
    private val path = AndroidPath()
    private val mutableCubic = MutableCubic()

    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density
    ): Outline {
        matrix.reset()
        matrix.postTranslate(size.width / 2f, size.height / 2f)
        val morphedPath = morph.toPath(morphProgress.value, path, mutableCubic)
        morphedPath.transform(matrix)
        return Outline.Generic(morphedPath.asComposePath())
    }
}

private const val TWO_PI_F = (2.0 * PI).toFloat()
private const val START_TOP_RAD = (-PI / 2.0).toFloat()
private const val WAVY_CYCLE_COUNT = 12

private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
    val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/**
 * 零堆分配极坐标波浪圆弧采样（严格复现 Material 3 Expressive CircularWavyProgressIndicator）：
 * - 12 周期无缝正弦波沿播放方向流动，与平顺圆轨形成鲜明质感对比；
 * - 复用单个 Compose [Path] 实例，60fps 绘制期零对象分配。
 */
private fun buildCircularWavePath(
    path: Path,
    centerX: Float,
    centerY: Float,
    baseRadius: Float,
    waveAmplitude: Float,
    wavePhaseRad: Float,
    startAngleRad: Float,
    sweepAngleRad: Float,
    closeLoop: Boolean
) {
    path.reset()
    if (sweepAngleRad <= 0.001f || baseRadius <= 0f) return
    // 每步约 4.3°（整圆约 84 顶点），在 76dp 手表圆环上依然丝滑且将 Skia 路径细分开销减半
    val steps = max(4, ceil(sweepAngleRad / 0.075f).toInt())
    val invSteps = 1f / steps.toFloat()
    for (i in 0..steps) {
        val angle = startAngleRad + sweepAngleRad * (i * invSteps)
        val r = baseRadius + waveAmplitude * sin(WAVY_CYCLE_COUNT * angle - wavePhaseRad)
        val x = centerX + r * cos(angle)
        val y = centerY + r * sin(angle)
        if (i == 0) {
            path.moveTo(x, y)
        } else {
            path.lineTo(x, y)
        }
    }
    if (closeLoop) {
        path.close()
    }
}

/**
 * Material 3 Expressive 流体波浪环形进度指示器（手表低功耗绘制期优化版）：
 * - 播放态：已播进度弧呈现持续流动的流体波浪（~1.1 波长/秒），未播轨道为平顺圆弧，两端留标准圆角间隙；
 * - 暂停态：弹性平滑收平为简洁圆环并停止波浪动画，零后台空转耗电；
 * - 缓冲态（[isPreparing]）：M3 Expressive 不确定波浪指示器，弧长在 48°~228° 间头尾呼吸伸缩、顺滑旋转并伴随波浪流动；
 * - 离屏或息屏（[isVisible] == false）自动冻结动画，保护 Wear OS 续航。
 */
@Composable
fun HorologistWavyProgressIndicator(
    progressProvider: () -> Float,
    isPlaying: Boolean,
    isPreparing: Boolean,
    isVisible: Boolean,
    waveAmplitudeFraction: State<Float>,
    strokeWidth: Dp,
    indicatorColor: Color,
    trackColor: Color,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val stroke = remember(density, strokeWidth) {
        Stroke(with(density) { strokeWidth.toPx() }, cap = StrokeCap.Round)
    }
    val maxWaveAmplitudePx = remember(density) { with(density) { 1.65.dp.toPx() } }
    val gapSizePx = remember(density) { with(density) { 4.dp.toPx() } }

    // 仅在界面可见且处于播放/缓冲态时以节能帧率驱动流动波浪（~20fps，较 60fps 降低 ~67% UI/GPU 唤醒），
    // 暂停、切页、拖拽滑动、息屏或切后台时彻底零唤醒，不与蓝牙音频解码争抢手表 CPU/GPU。
    val animateIndeterminate = isVisible && isPreparing
    val animateDeterminateWave = isVisible && !isPreparing && isPlaying

    val indeterminateCycleState = remember { mutableFloatStateOf(0f) }
    val determinateWavePhaseState = remember { mutableFloatStateOf(0f) }

    LaunchedEffect(animateIndeterminate) {
        if (!animateIndeterminate) return@LaunchedEffect
        var lastMs = SystemClock.uptimeMillis()
        while (true) {
            delay(42L)
            val nowMs = SystemClock.uptimeMillis()
            val dt = (nowMs - lastMs).coerceIn(0L, 250L)
            lastMs = nowMs
            indeterminateCycleState.floatValue = (indeterminateCycleState.floatValue + (dt / 1400f)) % 2f
        }
    }

    LaunchedEffect(animateDeterminateWave) {
        if (!animateDeterminateWave) return@LaunchedEffect
        var lastMs = SystemClock.uptimeMillis()
        while (true) {
            delay(50L)
            val nowMs = SystemClock.uptimeMillis()
            val dt = (nowMs - lastMs).coerceIn(0L, 250L)
            lastMs = nowMs
            determinateWavePhaseState.floatValue =
                (determinateWavePhaseState.floatValue + (dt / 950f) * TWO_PI_F) % TWO_PI_F
        }
    }

    val indicatorPath = remember { Path() }
    val lastWavePhase = remember { floatArrayOf(0f) }

    Spacer(
        modifier = modifier
            .fillMaxSize()
            .drawWithCache {
                val centerX = size.width * 0.5f
                val centerY = size.height * 0.5f
                val halfStroke = stroke.width * 0.5f
                val baseRadius = (size.minDimension * 0.5f - halfStroke - maxWaveAmplitudePx).coerceAtLeast(8f)
                val arcTopLeft = Offset(centerX - baseRadius, centerY - baseRadius)
                val arcSize = Size(baseRadius * 2f, baseRadius * 2f)
                val gapRad = ((stroke.width + gapSizePx) / baseRadius).coerceIn(0.06f, 0.55f)
                val gapDeg = Math.toDegrees(gapRad.toDouble()).toFloat()

                onDrawBehind {
                    val ampFrac = waveAmplitudeFraction.value.coerceIn(0f, 1f)

                    if (isPreparing) {
                        val cycle = if (animateIndeterminate) indeterminateCycleState.floatValue else 0f
                        val step = floor(cycle).toInt()
                        val frac = cycle - step
                        val stepBaseDeg = step * 180f
                        val baseRotDeg = (cycle * 0.5f) * 360f
                        val headEase = FastOutSlowInEasing.transform((frac * 2f).coerceIn(0f, 1f))
                        val tailEase = FastOutSlowInEasing.transform(((frac - 0.5f) * 2f).coerceIn(0f, 1f))
                        val tailDeg = -90f + baseRotDeg + stepBaseDeg + (tailEase * 180f)
                        val headDeg = -90f + baseRotDeg + stepBaseDeg + 48f + (headEase * 180f)
                        val sweepDeg = (headDeg - tailDeg).coerceIn(36f, 260f)

                        // 未激活段：平滑圆弧轨道
                        val trackSweepDeg = (360f - sweepDeg - gapDeg * 2f).coerceAtLeast(0f)
                        if (trackSweepDeg > 1f) {
                            drawArc(
                                color = trackColor,
                                startAngle = tailDeg + sweepDeg + gapDeg,
                                sweepAngle = trackSweepDeg,
                                useCenter = false,
                                topLeft = arcTopLeft,
                                size = arcSize,
                                style = stroke
                            )
                        }

                        // 激活段：流动波浪弧（3 完整周期/2800ms，头尾无缝衔接）
                        val wavePhase = (cycle * 0.5f) * (TWO_PI_F * 3f)
                        lastWavePhase[0] = wavePhase % TWO_PI_F
                        val effAmp = maxWaveAmplitudePx * ampFrac.coerceAtLeast(0.85f)
                        buildCircularWavePath(
                            path = indicatorPath,
                            centerX = centerX,
                            centerY = centerY,
                            baseRadius = baseRadius,
                            waveAmplitude = effAmp,
                            wavePhaseRad = wavePhase,
                            startAngleRad = Math.toRadians(tailDeg.toDouble()).toFloat(),
                            sweepAngleRad = Math.toRadians(sweepDeg.toDouble()).toFloat(),
                            closeLoop = false
                        )
                        drawPath(path = indicatorPath, color = indicatorColor, style = stroke)
                        return@onDrawBehind
                    }

                    val progress = progressProvider().coerceIn(0f, 1f)
                    if (progress <= 0.002f) {
                        drawArc(
                            color = trackColor,
                            startAngle = -90f,
                            sweepAngle = 360f,
                            useCenter = false,
                            topLeft = arcTopLeft,
                            size = arcSize,
                            style = stroke
                        )
                        return@onDrawBehind
                    }

                    if (progress >= 0.998f) {
                        drawArc(
                            color = indicatorColor,
                            startAngle = -90f,
                            sweepAngle = 360f,
                            useCenter = false,
                            topLeft = arcTopLeft,
                            size = arcSize,
                            style = stroke
                        )
                        return@onDrawBehind
                    }

                    val activeSweepDeg = progress * 360f
                    val activeSweepRad = progress * TWO_PI_F

                    // 未播轨道：Material 3 Expressive 标志性平顺圆弧，与已播流体波浪形成清晰对比
                    val trackSweepDeg = (360f - activeSweepDeg - gapDeg * 2f).coerceAtLeast(0f)
                    if (trackSweepDeg > 1f) {
                        drawArc(
                            color = trackColor,
                            startAngle = -90f + activeSweepDeg + gapDeg,
                            sweepAngle = trackSweepDeg,
                            useCenter = false,
                            topLeft = arcTopLeft,
                            size = arcSize,
                            style = stroke
                        )
                    }

                    // 遵循 M3 WavyProgressIndicatorDefaults.indicatorAmplitude：极短或临近结束时柔和收敛振幅
                    val edgeScale = smoothstep(0.0f, 0.08f, progress) * (1f - smoothstep(0.95f, 1.0f, progress))
                    val effAmp = maxWaveAmplitudePx * ampFrac * edgeScale

                    if (effAmp <= 0.12f) {
                        drawArc(
                            color = indicatorColor,
                            startAngle = -90f,
                            sweepAngle = activeSweepDeg,
                            useCenter = false,
                            topLeft = arcTopLeft,
                            size = arcSize,
                            style = stroke
                        )
                    } else {
                        val phase = if (animateDeterminateWave) {
                            determinateWavePhaseState.floatValue.also { lastWavePhase[0] = it }
                        } else {
                            // 暂停/离屏期间冻结在当前相位，避免相位跳变
                            lastWavePhase[0]
                        }
                        buildCircularWavePath(
                            path = indicatorPath,
                            centerX = centerX,
                            centerY = centerY,
                            baseRadius = baseRadius,
                            waveAmplitude = effAmp,
                            wavePhaseRad = phase,
                            startAngleRad = START_TOP_RAD,
                            sweepAngleRad = activeSweepRad,
                            closeLoop = false
                        )
                        drawPath(path = indicatorPath, color = indicatorColor, style = stroke)
                    }
                }
            }
    )
}

@Composable
fun HorologistPlayPauseProgressButton(
    isPlaying: Boolean,
    isPreparing: Boolean,
    progressProvider: () -> Float,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    isVisible: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
    containerSize: Dp = 76.dp,
    buttonSize: Dp = 58.dp,
    strokeWidth: Dp = 3.5.dp
) {
    val density = LocalDensity.current

    val buttonMorphProgress = animateFloatAsState(
        targetValue = if (isPlaying) 1f else 0f,
        animationSpec = tween(durationMillis = 400, easing = FastOutSlowInEasing),
        label = "ShapeMorphProgress"
    )

    val waveAmplitudeFraction = animateFloatAsState(
        targetValue = if (isPlaying || isPreparing) 1f else 0f,
        animationSpec = spring(
            dampingRatio = 0.72f,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "WaveAmplitude"
    )

    val buttonMorph = remember(density, buttonSize) {
        val buttonSizePx = with(density) { buttonSize.toPx() }
        val circle = HorologistShapes.pillPolygon(buttonSizePx, buttonSizePx)
        val scallop = HorologistShapes.innerScallopPolygon(density, buttonSize)
        val scaledScallop = with(HorologistShapes) { scallop.scaleToSize(buttonSizePx) }
        Morph(circle, scaledScallop)
    }

    val buttonShape = remember(buttonMorph) {
        MorphedScallopShape(buttonMorph, buttonMorphProgress)
    }

    Box(
        modifier = modifier.size(containerSize),
        contentAlignment = Alignment.Center
    ) {
        HorologistWavyProgressIndicator(
            progressProvider = progressProvider,
            isPlaying = isPlaying,
            isPreparing = isPreparing,
            isVisible = isVisible,
            waveAmplitudeFraction = waveAmplitudeFraction,
            strokeWidth = strokeWidth,
            indicatorColor = MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f),
            modifier = Modifier.fillMaxSize()
        )

        FilledIconButton(
            onClick = onToggle,
            onLongClick = onLongClick,
            onLongClickLabel = onLongClickLabel,
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary
            ),
            modifier = Modifier
                .size(buttonSize)
                .clip(buttonShape)
        ) {
            Icon(
                imageVector = if (isPlaying) HorologistIcons.Pause else HorologistIcons.Play,
                contentDescription = if (isPlaying) "暂停" else "播放",
                modifier = Modifier.size(IconButtonDefaults.LargeIconSize)
            )
        }
    }
}
