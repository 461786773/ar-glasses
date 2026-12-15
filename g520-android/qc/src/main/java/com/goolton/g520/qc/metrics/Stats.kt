package com.goolton.g520.qc.metrics

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/** 与 numpy 对齐的基础统计量。 */
internal object Stats {

    /**
     * numpy `percentile(a, q)` 的线性插值定义：
     * `pos = q/100 * (n-1)`，在 `floor(pos)` 与 `ceil(pos)` 之间按小数部分插值。
     *
     * 入参必须是**已升序**的数组。
     */
    fun percentileSorted(sortedAsc: FloatArray, q: Double): Float {
        if (sortedAsc.isEmpty()) return 0f
        if (sortedAsc.size == 1) return sortedAsc[0]
        val pos = q / 100.0 * (sortedAsc.size - 1)
        val lo = floor(pos).toInt().coerceIn(0, sortedAsc.lastIndex)
        val hi = ceil(pos).toInt().coerceIn(0, sortedAsc.lastIndex)
        if (lo == hi) return sortedAsc[lo]
        val frac = (pos - lo).toFloat()
        return sortedAsc[lo] * (1f - frac) + sortedAsc[hi] * frac
    }

    /**
     * 精确 percentile（与 numpy 插值定义一致），但**不做全量排序**：
     * 用「两趟直方图 + 小规模排序」定位第 k 小，结果与 `percentileSorted(sort(), q)` 逐位相同。
     *
     * 重尾、取值稀疏的指标（`grad95` 等）用排序要 O(n log n) 并复制 n 个 float，
     * 是单图指标计算里最贵的两步之一；直方图版本是 O(n) 且只分配定长小数组。
     */
    fun percentile(values: FloatArray, q: Double): Float {
        val n = values.size
        if (n == 0) return 0f
        if (n == 1) return values[0]
        val pos = q / 100.0 * (n - 1)
        val lo = floor(pos).toInt().coerceIn(0, n - 1)
        val hi = ceil(pos).toInt().coerceIn(0, n - 1)
        if (lo == hi) return kth(values, n, 0, 0, n, 1, lo)
        val frac = (pos - lo).toFloat()
        val a = kth(values, n, 0, 0, n, 1, lo)
        val b = if (hi == lo) a else kth(values, n, 0, 0, n, 1, hi)
        return a * (1f - frac) + b * frac
    }

    /** 矩形区域内取 percentile95（分块清晰度用），避免为每块复制一份子数组。 */
    fun percentileRanged(
        values: FloatArray,
        stride: Int,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        q: Double,
    ): Float {
        val count = (x1 - x0) * (y1 - y0)
        if (count <= 0) return 0f
        if (count == 1) return values[y0 * stride + x0]
        val pos = q / 100.0 * (count - 1)
        val lo = floor(pos).toInt().coerceIn(0, count - 1)
        val hi = ceil(pos).toInt().coerceIn(0, count - 1)
        if (lo == hi) return kth(values, stride, x0, y0, x1, y1, lo)
        val frac = (pos - lo).toFloat()
        val a = kth(values, stride, x0, y0, x1, y1, lo)
        val b = if (hi == lo) a else kth(values, stride, x0, y0, x1, y1, hi)
        return a * (1f - frac) + b * frac
    }

    /**
     * 第 k 小（0 起）的精确值。先在 [min,max] 上做直方图定位到桶，再在桶内递归细分，
     * 候选数降到 [CANDIDATE_LIMIT] 以下才排序取下标。
     */
    private fun kth(
        values: FloatArray,
        stride: Int,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        k: Int,
    ): Float {
        var lo = Float.POSITIVE_INFINITY
        var hi = Float.NEGATIVE_INFINITY
        for (y in y0 until y1) {
            val rowEnd = y * stride + x1
            var i = y * stride + x0
            while (i < rowEnd) {
                val v = values[i]
                if (v < lo) lo = v
                if (v > hi) hi = v
                i++
            }
        }
        if (!(hi > lo)) return lo

        var low = lo
        var high = hi
        val hist = IntArray(BUCKETS)
        // 循环不变量：low <= 第 k 小的值 <= high；below = 严格小于 low 的个数
        for (round in 0 until MAX_ROUNDS) {
            val bw = (high - low) / BUCKETS
            if (!(bw > 0f) || bw.isInfinite()) break
            hist.fill(0)
            var below = 0
            for (y in y0 until y1) {
                val rowEnd = y * stride + x1
                var i = y * stride + x0
                while (i < rowEnd) {
                    val v = values[i]
                    if (v < low) {
                        below++
                    } else {
                        val b = ((v - low) / bw).toInt()
                        hist[if (b >= BUCKETS) BUCKETS - 1 else b]++
                    }
                    i++
                }
            }
            var cum = 0
            var target = -1
            for (b in 0 until BUCKETS) {
                val next = cum + hist[b]
                if (k - below < next) {
                    target = b
                    break
                }
                cum = next
            }
            if (target < 0) return high
            val newLow = low + target * bw
            val newHigh = if (target == BUCKETS - 1) high else newLow + bw
            val countInBucket = hist[target]
            if (countInBucket <= CANDIDATE_LIMIT) {
                return nthInRange(values, stride, x0, y0, x1, y1, newLow, newHigh, k - below - cum)
            }
            low = newLow
            high = newHigh
        }
        // 兜底：候选区间过窄（浮点精度极限），直接取区间内排序
        return nthInRange(values, stride, x0, y0, x1, y1, low, high, k)
    }

    /** 在 [low,high] 内取第 rank 小（rank 相对该区间）。 */
    private fun nthInRange(
        values: FloatArray,
        stride: Int,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        low: Float,
        high: Float,
        rank: Int,
    ): Float {
        var count = 0
        for (y in y0 until y1) {
            val rowEnd = y * stride + x1
            var i = y * stride + x0
            while (i < rowEnd) {
                val v = values[i]
                if (v >= low && v <= high) count++
                i++
            }
        }
        if (count == 0) return low
        val buf = FloatArray(count)
        var p = 0
        for (y in y0 until y1) {
            val rowEnd = y * stride + x1
            var i = y * stride + x0
            while (i < rowEnd) {
                val v = values[i]
                if (v >= low && v <= high) buf[p++] = v
                i++
            }
        }
        buf.sort()
        return buf[rank.coerceIn(0, count - 1)]
    }

    private const val BUCKETS = 1024
    private const val MAX_ROUNDS = 8
    private const val CANDIDATE_LIMIT = 1024

    /** 总体方差（ddof=0，与 `np.var` 一致）。 */
    fun variance(values: FloatArray): Double {
        if (values.isEmpty()) return 0.0
        var sum = 0.0
        var sumSq = 0.0
        for (v in values) {
            val d = v.toDouble()
            sum += d
            sumSq += d * d
        }
        val n = values.size.toDouble()
        val mean = sum / n
        return (sumSq / n - mean * mean).coerceAtLeast(0.0)
    }

    fun mean(values: FloatArray): Double {
        if (values.isEmpty()) return 0.0
        var s = 0.0
        for (v in values) s += v
        return s / values.size
    }

    fun meanSq(values: FloatArray): Double {
        if (values.isEmpty()) return 0.0
        var s = 0.0
        for (v in values) {
            val d = v.toDouble()
            s += d * d
        }
        return s / values.size
    }

    fun median(values: DoubleArray): Double {
        if (values.isEmpty()) return 0.0
        val s = values.copyOf().also { it.sort() }
        val n = s.size
        return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2.0
    }

    /** OpenCV `BORDER_REFLECT_101`：`... 3 2 1 | 0 1 2 3 | 2 1 0 ...` */
    fun reflect101(i: Int, n: Int): Int {
        if (n <= 1) return 0
        var v = i
        while (v < 0 || v >= n) {
            if (v < 0) v = -v
            if (v >= n) v = 2 * n - v - 2
        }
        return v
    }

    /** OpenCV `BORDER_REPLICATE`：边缘像素复制。 */
    fun replicate(i: Int, n: Int): Int = i.coerceIn(0, n - 1)

    fun l2(v: FloatArray): Double {
        var s = 0.0
        for (x in v) {
            val d = x.toDouble()
            s += d * d
        }
        return sqrt(s)
    }

    fun approxEquals(a: Double, b: Double, eps: Double = 1e-9): Boolean = abs(a - b) <= eps
}
