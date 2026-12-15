package com.goolton.g520.core.eeg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * 0.1–45 Hz 零相位带通的验收测试。
 *
 * 对照基准是 Python 端（`pc脚本/bci_live_desktop.py` 的 `bandpass()`）：
 * 去均值 → 实数 FFT → 通带外置零 → 逆变换。这里用合成信号验证四个性质，
 * 并用 numpy 算出的**具体数值**做逐点对齐（见 [与 numpy 参考实现逐点一致]）。
 *
 * ## 关于硬截断的固有振铃
 *
 * 矩形窗 + 频域硬截断，窗口首尾不连续时必然有边缘泄漏——这是 brick-wall 的
 * 数学性质，Python 那边一模一样。例如 30 s 窗口内 0.02 Hz、幅值 500 的基线漂移，
 * 滤波后残余峰值约 42（numpy 实测 42.30），不是 0。测试按「衰减到 10% 以内」验收，
 * 而不是按「归零」。
 */
class EegBandpassFilterTest {

    private val fs = 512f

    private fun sine(freq: Float, n: Int, amplitude: Float = 1f, dc: Float = 0f): FloatArray =
        FloatArray(n) { i ->
            dc + amplitude * sin(2.0 * PI * freq * i / fs).toFloat()
        }

    private fun rms(values: FloatArray, from: Int, until: Int): Double {
        var sum = 0.0
        for (i in from until until) sum += values[i].toDouble() * values[i]
        return Math.sqrt(sum / (until - from))
    }

    private fun filter(src: FloatArray): FloatArray {
        val dst = FloatArray(src.size)
        EegBandpassFilter().process(
            src, src.size, fs,
            EegBandpassFilter.EEG_BAND_LOW_HZ,
            EegBandpassFilter.EEG_BAND_HIGH_HZ,
            dst
        )
        return dst
    }

    /** 边缘 1/8 会因循环卷积与补零互相串扰，指标一律只看中间段。 */
    private fun core(n: Int): IntRange = (n / 8) until (n - n / 8)

    @Test
    fun `通带内的 10 Hz 正弦几乎无损通过`() {
        val n = 5120 // 10 s
        val dst = filter(sine(10f, n))
        val r = core(n)
        // 1 V 幅值正弦的 RMS = 0.7071；numpy 实测 0.70713
        assertEquals(0.7071, rms(dst, r.first, r.last + 1), 0.002)
    }

    @Test
    fun `通带外的 50 Hz 工频被压到百分之一以下`() {
        val n = 5120
        val dst = filter(sine(50f, n))
        val r = core(n)
        val out = rms(dst, r.first, r.last + 1)
        assertTrue("50 Hz 残余 RMS = $out，应 < 0.007", out < 0.007)
    }

    @Test
    fun `直流偏置被完全去掉`() {
        val n = 5120
        val dst = filter(FloatArray(n) { 2000f }) // 满量程附近的直流漂移
        val r = core(n)
        val out = rms(dst, r.first, r.last + 1)
        assertTrue("DC 残余 RMS = $out", out < 1e-3)
    }

    @Test
    fun `零点一赫兹以下的基线游走衰减到十分之一以内`() {
        val n = 15360 // 30 s，与 Pad 脑电图窗口一致
        val drift = FloatArray(n) { i -> (500.0 * sin(2.0 * PI * 0.02 * i / fs)).toFloat() }
        val dst = filter(drift)
        val r = core(n)
        val peak = dst.copyOfRange(r.first, r.last + 1).maxOf { abs(it) }
        // numpy 参考实现：42.30
        assertTrue("漂移残余峰值 = $peak，应 < 50（输入幅值 500）", peak < 50f)
    }

    @Test
    fun `零相位：滤波后与输入同相（相关系数零点九九九九以上）`() {
        val n = 5120
        val src = sine(10f, n)
        val dst = filter(src)
        val from = n / 4
        val until = n * 3 / 4

        var sx = 0.0; var sy = 0.0
        var sxx = 0.0; var syy = 0.0; var sxy = 0.0
        val m = (until - from).toDouble()
        for (i in from until until) { sx += src[i]; sy += dst[i] }
        val mx = sx / m; val my = sy / m
        for (i in from until until) {
            val dx = src[i] - mx
            val dy = dst[i] - my
            sxy += dx * dy; sxx += dx * dx; syy += dy * dy
        }
        val corr = sxy / Math.sqrt(sxx * syy)
        // numpy 参考实现：0.9999964
        assertTrue("相关系数 = $corr，应 > 0.9999", corr > 0.9999)
    }

    /**
     * 与 numpy 的同一算法逐点对齐。
     *
     * 信号 = 300（直流）+ 1.0×5 Hz + 0.5×20 Hz + 0.8×60 Hz，10 秒。
     * 期望值由 `/tmp` 下的 numpy 脚本按「补零到 16384 → rfft → 置零 → irfft」算出，
     * 与 [EegBandpassFilter] 走的是完全相同的步骤。
     */
    @Test
    fun `与 numpy 参考实现逐点一致`() {
        val n = 5120
        val src = FloatArray(n) { i ->
            val t = i.toDouble() / fs.toDouble()
            (
                300.0 +
                    1.0 * sin(2.0 * PI * 5.0 * t) +
                    0.5 * sin(2.0 * PI * 20.0 * t) +
                    0.8 * sin(2.0 * PI * 60.0 * t)
                ).toFloat()
        }

        val dst = filter(src)
        val r = core(n)

        // 只剩 5 Hz(1.0) 与 20 Hz(0.5)：RMS = sqrt((1²+0.5²)/2) = 0.7906，numpy 实测 0.79200
        assertEquals(0.79200, rms(dst, r.first, r.last + 1), 0.002)

        // 抽样点（numpy 输出）
        val expected = mapOf(
            640 to 0.9921123,
            1024 to -0.0080643,
            3000 to 1.4215151,
            4096 to 0.0080643
        )
        for ((index, value) in expected) {
            assertEquals("index=$index", value.toFloat(), dst[index], 1e-3f)
        }
    }

    @Test
    fun `点太少时输出零而不是原始毛刺`() {
        val dst = FloatArray(3)
        EegBandpassFilter().process(floatArrayOf(100f, -200f, 300f), 3, fs, 0.1f, 45f, dst)
        assertEquals(0f, dst[0], 0f)
        assertEquals(0f, dst[1], 0f)
        assertEquals(0f, dst[2], 0f)
    }
}
