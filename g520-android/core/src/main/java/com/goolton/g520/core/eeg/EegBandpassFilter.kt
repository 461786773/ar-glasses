package com.goolton.g520.core.eeg

/**
 * 频域硬截断带通（brick-wall band-pass，零相位）。
 *
 * ## 为什么要有这个类
 *
 * 2026-12-05 用 Python（`pc脚本/bci_live_desktop.py`）验证过：眼镜下发的原始波形里
 * 混着 **直流漂移 + 极低频基线游走 + 49 Hz 以上的高频噪声**，直接画出来是一条
 * 上下乱窜的粗带，看不出脑电节律。只保留 **0.1–45 Hz**（临床标准脑电带宽）之后，
 * 波形才与真实脑电形态一致。本次把同一套算法搬到 Pad 端，保证「Pad 上看到的波形」
 * 与「Python 验证图」是同一个数学结果。
 *
 * ## 与 Python 端逐行对应的算法
 *
 * ```python
 * def bandpass(seg, lo, hi, fs):
 *     x = seg - seg.mean()                # ① 去均值，消掉直流
 *     sp = np.fft.rfft(x)                 # ② 实数 FFT
 *     f = np.fft.rfftfreq(len(x), 1/fs)
 *     sp[~((f >= lo) & (f < hi))] = 0.0   # ③ 通带外的频点直接置零
 *     return np.fft.irfft(sp, len(x))     # ④ 逆变换（零相位，不改相位）
 * ```
 *
 * 四个步骤一一对应到 [process]。因为是**频域置零**而不是 IIR 滤波，所以
 * ① 无相位延迟（波形不会整体右移）；
 * ② 截止是理想矩形（0.1 Hz 以下、45 Hz 以上直接归零，不是缓慢滚降）。
 * 这两点正是 Python 那张图能对上的原因。
 *
 * ## 与 Python 的唯一差异：FFT 长度
 *
 * numpy 的 `rfft` 支持任意长度（内部走 Bluestein / 混合基），这里用**补零到 2 的幂**
 * 再走基-2 FFT。举例：30 s × 512 Hz = 15360 点 → 补齐到 16384。
 *
 * 差异只体现在「频域栅格更细」（0.031 Hz/bin 而不是 0.033 Hz/bin），通带内几乎完全
 * 一致；边界表现与 numpy 相同（都是循环卷积，首尾会互相串一点，Python 那张图也有）。
 * 换来的是：纯 Kotlin 基-2 实现、无第三方依赖、代码可审计。
 *
 * ## 性能
 *
 * 缓冲区与旋转因子全部按 FFT 长度**预分配并复用**，`process()` 内零分配。
 * 16384 点正反两次 FFT 约 4–8 ms（中端平板），而调用方只在**收到新 `raw` 包**
 * （约 2 次/秒）时重算，摊到 10 fps 的绘制上约 1% 单核占用。
 *
 * ## 线程约束
 *
 * **非线程安全**：内部持有可复用的 FFT 工作区。每个持有者（如 `WaveChartView`）
 * 各建一个实例，只在同一线程（UI 线程）调用。
 */
class EegBandpassFilter {

    private var plan: Plan? = null
    private var re = FloatArray(0)
    private var im = FloatArray(0)

    /**
     * 对 `src[0, count)` 做 [lowHz, highHz) 的零相位带通，结果写入 `dst[0, count)`。
     *
     * - `src` 不会被修改；`dst` 必须至少有 `count` 个元素。
     * - `count < 4` 时无法做有意义的频谱变换，**直接输出 0**（与 Python 的
     *   `len(seg) < 8 → zeros` 同义：都没数据，画平线而不是画原始毛刺）。
     * - `highHz` 超过奈奎斯特频率时按奈奎斯特处理，不会越界。
     *
     * @param sampleRateHz 采样率，当前固件固定 512 Hz。
     * @return 实际写入的点数（等于 `count`）。
     */
    fun process(
        src: FloatArray,
        count: Int,
        sampleRateHz: Float,
        lowHz: Float,
        highHz: Float,
        dst: FloatArray
    ): Int {
        require(dst.size >= count) { "输出数组容量不足：${dst.size} < $count" }
        if (count <= 0) return 0

        if (count < MIN_TRANSFORM_LENGTH || sampleRateHz <= 0f || highHz <= lowHz) {
            java.util.Arrays.fill(dst, 0, count, 0f)
            return count
        }

        // ① 去均值：消掉直流分量。不去的话低频段会有一条巨大的 0 Hz 尖峰，
        //    逆变换回来就是一个整体抬高的基线，正是 Python 里 `seg - seg.mean()` 的作用。
        var mean = 0.0
        for (i in 0 until count) mean += src[i]
        val meanF = (mean / count).toFloat()

        val n = nextPowerOfTwo(count)
        ensureCapacity(n)
        val p = plan!!
        val re = this.re
        val im = this.im

        for (i in 0 until count) {
            re[i] = src[i] - meanF
            im[i] = 0f
        }
        // 补零区必须清零：本数组跨调用复用，不清理会把上一次的尾巴算进这次频谱
        for (i in count until n) {
            re[i] = 0f
            im[i] = 0f
        }

        // ② 正变换
        transform(re, im, p, inverse = false)

        // ③ 通带外置零。只遍历 0..n/2 就够了，负频率是共轭对称的。
        val nyquist = sampleRateHz / 2f
        val hi = minOf(highHz, nyquist)
        val binHz = sampleRateHz / n
        for (k in 0..n / 2) {
            val f = k * binHz
            if (f < lowHz || f >= hi) {
                re[k] = 0f
                im[k] = 0f
                val mirror = (n - k) and (n - 1)
                if (mirror != k) {
                    re[mirror] = 0f
                    im[mirror] = 0f
                }
            }
        }

        // ④ 逆变换 + 归一化（numpy 的 irfft 内部已除 n，这里需自己除）
        transform(re, im, p, inverse = true)
        val inv = 1f / n
        for (i in 0 until count) dst[i] = re[i] * inv
        return count
    }

    /** 释放工作区（视图销毁时可选调用；不调用也不会泄漏，只是常驻 128 KB）。 */
    fun release() {
        plan = null
        re = FloatArray(0)
        im = FloatArray(0)
    }

    private fun ensureCapacity(n: Int) {
        val current = plan
        if (current != null && current.n == n && re.size == n) return
        plan = Plan(n)
        re = FloatArray(n)
        im = FloatArray(n)
    }

    private fun nextPowerOfTwo(value: Int): Int {
        var n = 1
        while (n < value) n = n shl 1
        return n
    }

    /**
     * 就地基-2 Cooley–Tukey FFT。
     *
     * 逆变换不在这里除 n，由调用方统一乘 `1/n`——正变换不需要缩放，
     * 逆变换的缩放放到最后一步只做一遍。
     */
    private fun transform(re: FloatArray, im: FloatArray, p: Plan, inverse: Boolean) {
        val n = p.n
        val rev = p.rev

        // 位反转置换
        for (i in 0 until n) {
            val j = rev[i]
            if (j > i) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }

        var len = 2
        while (len <= n) {
            val half = len / 2
            val step = n / len
            var start = 0
            while (start < n) {
                var k = 0
                while (k < half) {
                    val t = k * step
                    val wr = p.cos[t]
                    val wi = if (inverse) p.sin[t] else -p.sin[t]
                    val a = start + k
                    val b = a + half
                    val xr = re[b] * wr - im[b] * wi
                    val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                    k++
                }
                start += len
            }
            len = len shl 1
        }
    }

    /** 某个 FFT 长度的查表（位反转表 + 旋转因子），同长度复用同一份。 */
    private class Plan(val n: Int) {
        val rev = IntArray(n)
        val cos = FloatArray(n / 2)
        val sin = FloatArray(n / 2)

        init {
            var bits = 0
            while ((1 shl bits) < n) bits++
            for (i in 0 until n) {
                rev[i] = Integer.reverse(i) ushr (32 - bits)
            }
            for (i in 0 until n / 2) {
                val angle = 2.0 * Math.PI * i / n
                cos[i] = Math.cos(angle).toFloat()
                sin[i] = Math.sin(angle).toFloat()
            }
        }
    }

    companion object {
        /** 低于这个点数不做变换：窗口还没铺满，频域没有意义，直接平线。 */
        private const val MIN_TRANSFORM_LENGTH = 4

        // ---------------- 脑电标准带宽 ----------------

        /** 通带下限（Hz）。0.1 Hz ≈ 10 秒一个周期，再低就是电极漂移。 */
        const val EEG_BAND_LOW_HZ = 0.1f

        /** 通带上限（Hz）。45 Hz 天然避开工频 50 Hz，符合临床脑电习惯。 */
        const val EEG_BAND_HIGH_HZ = 45f
    }
}
