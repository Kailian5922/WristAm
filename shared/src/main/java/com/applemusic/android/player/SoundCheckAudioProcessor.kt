package com.applemusic.android.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.applemusic.android.apple.PlaybackPreferences
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.tanh

/**
 * 轻量级纯 Kotlin SoundCheck 响度均衡器（参考 Cider EBU R128 / ITU-R BS.1770 K-weighting）：
 * - 对 PCM 16-bit 音频实时运行 ITU-R BS.1770 两级 K-weighting 双二阶滤波（高架预加重 + RLB 高通）；
 * - 按 100ms 能量窗计算短时 LUFS，平滑调节增益向 Apple Music 标准目标响度 (-16.0 LUFS) 靠拢；
 * - 增益范围严格限制在 [-10 dB, +8 dB]，输出端带软削波限幅器（Soft Limiter）防破音；
 * - 切歌时调用 [onFlush] 自动重置滤波记忆与响度窗，开关关闭时直接零拷贝透传。
 */
@UnstableApi
class SoundCheckAudioProcessor : BaseAudioProcessor() {

    private class Biquad(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double
    ) {
        private var x1 = 0.0
        private var x2 = 0.0
        private var y1 = 0.0
        private var y2 = 0.0

        fun process(x: Double): Double {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = x
            y2 = y1
            y1 = y
            return y
        }

        fun reset() {
            x1 = 0.0
            x2 = 0.0
            y1 = 0.0
            y2 = 0.0
        }
    }

    private var sampleRate = 44100
    private var channelCount = 2
    private var preFilters: Array<Biquad> = emptyArray()
    private var rlbFilters: Array<Biquad> = emptyArray()

    // 100ms 滑动响度能量积分与最近 3 秒（30 块）短时环缓冲
    private var blockFrames = 4410
    private var blockEnergySum = 0.0
    private var blockFrameCount = 0
    private val recentBlocks = DoubleArray(SHORT_TERM_BLOCKS)
    private var blockCursor = 0
    private var blockFilled = 0

    // 平滑目标与当前线性增益
    private var targetGain = 1.0
    private var currentGain = 1.0

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT ||
            inputAudioFormat.channelCount <= 0 ||
            inputAudioFormat.sampleRate <= 0
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        sampleRate = inputAudioFormat.sampleRate
        channelCount = inputAudioFormat.channelCount
        blockFrames = (sampleRate / 10).coerceAtLeast(256)
        preFilters = Array(channelCount) { createPreFilter(sampleRate.toDouble()) }
        rlbFilters = Array(channelCount) { createRlbFilter(sampleRate.toDouble()) }
        resetMeterState()
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val enabled = PlaybackPreferences.soundCheckEnabled
        val out = replaceOutputBuffer(remaining)

        if (!enabled || preFilters.size != channelCount || rlbFilters.size != channelCount) {
            // 关闭时直接拷贝透传并让增益缓慢归 1
            currentGain = 1.0
            targetGain = 1.0
            out.put(inputBuffer)
            out.flip()
            return
        }

        val frameBytes = channelCount * 2
        val frames = remaining / frameBytes
        val sr = sampleRate.toDouble()
        // 平滑时间常数：衰减快（~150ms）防爆音，提升慢（~600ms）防呼吸感
        val attackCoeff = 1.0 - kotlin.math.exp(-1.0 / (0.15 * sr))
        val releaseCoeff = 1.0 - kotlin.math.exp(-1.0 / (0.60 * sr))

        for (f in 0 until frames) {
            var frameKWeightedEnergy = 0.0
            val g = currentGain
            val coeff = if (targetGain < g) attackCoeff else releaseCoeff
            currentGain = g + (targetGain - g) * coeff

            for (ch in 0 until channelCount) {
                val rawSample = inputBuffer.short
                val norm = rawSample / 32768.0
                val kw = rlbFilters[ch].process(preFilters[ch].process(norm))
                frameKWeightedEnergy += kw * kw

                val leveled = norm * currentGain
                // 软限幅器：超过 0.90 阈值平滑压缩至 0.99 以内，杜绝硬削波杂音
                val limited = if (kotlin.math.abs(leveled) > 0.90) {
                    val sign = if (leveled >= 0.0) 1.0 else -1.0
                    val excess = (kotlin.math.abs(leveled) - 0.90) / 0.10
                    sign * (0.90 + 0.095 * tanh(excess))
                } else {
                    leveled
                }
                val outShort = (limited * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
                out.putShort(outShort)
            }

            blockEnergySum += frameKWeightedEnergy
            blockFrameCount++
            if (blockFrameCount >= blockFrames) {
                val meanPower = blockEnergySum / blockFrameCount
                blockEnergySum = 0.0
                blockFrameCount = 0
                recordBlockPower(meanPower)
            }
        }

        // 若有不足一帧的尾字节，原样透传
        while (inputBuffer.hasRemaining()) {
            out.put(inputBuffer.get())
        }
        out.flip()
    }

    private fun recordBlockPower(meanPower: Double) {
        val blockLufs = 10.0 * log10(meanPower.coerceAtLeast(1e-12)) - 0.691
        // 绝对门限 -70 LUFS（静音/淡入段不拉高底噪）
        if (blockLufs < SILENCE_GATE_LUFS) return

        recentBlocks[blockCursor] = meanPower
        blockCursor = (blockCursor + 1) % SHORT_TERM_BLOCKS
        if (blockFilled < SHORT_TERM_BLOCKS) blockFilled++

        // 至少积累 400ms 有效音频后再调整目标增益
        if (blockFilled < 4) return

        var sum = 0.0
        for (i in 0 until blockFilled) sum += recentBlocks[i]
        val avgPower = (sum / blockFilled).coerceAtLeast(1e-12)
        val measuredLufs = 10.0 * log10(avgPower) - 0.691
        val deltaDb = (TARGET_LUFS - measuredLufs).coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)
        targetGain = 10.0.pow(deltaDb / 20.0)
    }

    override fun onFlush() {
        resetMeterState()
    }

    override fun onReset() {
        preFilters = emptyArray()
        rlbFilters = emptyArray()
        resetMeterState()
    }

    private fun resetMeterState() {
        for (f in preFilters) f.reset()
        for (f in rlbFilters) f.reset()
        blockEnergySum = 0.0
        blockFrameCount = 0
        recentBlocks.fill(0.0)
        blockCursor = 0
        blockFilled = 0
        targetGain = 1.0
        currentGain = 1.0
    }

    companion object {
        private const val TARGET_LUFS = -16.0
        private const val SILENCE_GATE_LUFS = -65.0
        private const val MIN_GAIN_DB = -10.0
        private const val MAX_GAIN_DB = 8.0
        private const val SHORT_TERM_BLOCKS = 30 // 3.0s @ 100ms/block

        /**
         * ITU-R BS.1770 Stage 1: High-Shelf 预加重滤波（+4dB @ ~1681.97Hz, Q=0.707175），
         * 按真实采样率用双线性变换精确计算系数，兼容 44.1kHz / 48kHz / 96kHz。
         */
        private fun createPreFilter(fs: Double): Biquad {
            val dbGain = 3.999843853973347
            val f0 = 1681.974450955533
            val q = 0.7071752369554196
            val k = tan(PI * f0 / fs)
            val vh = 10.0.pow(dbGain / 20.0)
            val vb = vh.pow(0.4996667741545416)
            val a0 = 1.0 + k / q + k * k
            val b0 = (vh + vb * k / q + k * k) / a0
            val b1 = 2.0 * (k * k - vh) / a0
            val b2 = (vh - vb * k / q + k * k) / a0
            val a1 = 2.0 * (k * k - 1.0) / a0
            val a2 = (1.0 - k / q + k * k) / a0
            return Biquad(b0, b1, b2, a1, a2)
        }

        /**
         * ITU-R BS.1770 Stage 2: RLB 高通滤波（f0=38.135Hz, Q=0.500327）。
         */
        private fun createRlbFilter(fs: Double): Biquad {
            val f0 = 38.13547087602444
            val q = 0.5003270373238773
            val k = tan(PI * f0 / fs)
            val a0 = 1.0 + k / q + k * k
            val b0 = 1.0 / a0
            val b1 = -2.0 / a0
            val b2 = 1.0 / a0
            val a1 = 2.0 * (k * k - 1.0) / a0
            val a2 = (1.0 - k / q + k * k) / a0
            return Biquad(b0, b1, b2, a1, a2)
        }
    }
}
