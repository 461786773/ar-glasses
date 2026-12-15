package com.goolton.g520.core.eeg

/**
 * 脑电原始值 → 电压的换算（**本文件是唯一换算入口，不要在别处重复实现**）。
 *
 * ## 参数（2026-12-03 确认）
 *
 * | 项 | 值 | 依据 |
 * | --- | --- | --- |
 * | ADC 分辨率 | **12 位** | 实测 `samples` 严格落在 `-2048 ~ 2047` |
 * | 满刻度计数 | **4096**（= 2¹²） | 12 位有符号整数的**总格数** |
 * | ADC 总跨度 | **1.8 V** | 硬件方确认 |
 * | 芯片输出增益 | **2000** | 硬件方确认：芯片输出前把信号放大了 2000 倍 |
 *
 * ## 换算链
 *
 * ```
 * ADC 引脚总跨度  = 1.8 V           = 1,800,000 μV
 * 电极侧总跨度    = 1.8V ÷ 2000     =       900 μV
 * 每格电压        = 900 ÷ 4096      = 0.2197265625 μV
 *
 * 电压(μV) = raw × 0.2197265625
 * ```
 *
 * `0.2197265625 == 900 / 4096`，可被二进制精确表示，无浮点误差。
 *
 * 端点校验：
 *
 * | raw | 电压 |
 * | ---: | ---: |
 * | -2048 | **-450.00 μV**（负满量程） |
 * | 0 | 0 μV |
 * | +2047 | **+449.78 μV** |
 * | 177（实测中位数） | +38.9 μV（符合脑电几十 μV 的量级） |
 *
 * ## 与文档的差异
 *
 * 《BT11 说明》写的是 `uV = sample × 500`，即等效系数 `1.8/4096×500 ≈ 0.2197`，
 * 与本文推导结果**数值一致**——本次确认的增益 2000 正好解释了那个 500
 * （`10⁶ ÷ 2000 = 500`）。因此现在可以正式按 μV 显示。
 */
object EegVoltage {

    /** ADC 位数。实测数据为 12 位。 */
    const val ADC_BITS = 12

    /** 满刻度计数 = 2^12 = 4096。12 位有符号整数的总格数。 */
    const val FULL_SCALE_COUNTS = 4096

    /** ADC 总跨度（peak-to-peak），单位 V。 */
    const val FULL_SCALE_SPAN_V = 1.8

    /** 芯片输出前的前置放大倍数。已确认。 */
    const val CHIP_GAIN = 2000.0

    /**
     * 电极侧总跨度，单位 μV。
     *
     * `1.8V × 10⁶ ÷ 2000 = 900 μV`
     */
    const val FULL_SCALE_SPAN_UV: Double = FULL_SCALE_SPAN_V * 1_000_000.0 / CHIP_GAIN

    /**
     * 每格电压，单位 μV。
     *
     * `900 / 4096 = 0.2197265625`，二进制精确可表示。
     */
    const val MICROVOLTS_PER_COUNT: Double = FULL_SCALE_SPAN_UV / FULL_SCALE_COUNTS

    /** 每格电压，单位 mV。 */
    const val MILLIVOLTS_PER_COUNT: Double = MICROVOLTS_PER_COUNT / 1000.0

    /** 每格电压，单位 V。 */
    const val VOLTS_PER_COUNT: Double = MILLIVOLTS_PER_COUNT / 1000.0

    /** 展示单位。增益已确认，可以正式用 μV。 */
    const val DISPLAY_UNIT: String = "μV"

    /**
     * 原始值 → 微伏。**界面默认用这个**。
     *
     * 例：`raw = 177` → `38.9 μV`
     */
    fun toMicrovolts(raw: Float): Double = raw * MICROVOLTS_PER_COUNT

    /**
     * 原始值 → 毫伏。
     *
     * 例：`raw = 177` → `0.0389 mV`
     */
    fun toMillivolts(raw: Float): Double = raw * MILLIVOLTS_PER_COUNT

    /**
     * 原始值 → 伏特。
     *
     * 例：`raw = 177` → `0.0000389 V`
     */
    fun toVolts(raw: Float): Double = raw * VOLTS_PER_COUNT

    /**
     * 界面展示用文本，带单位。例：`38.9 μV`、`-450.0 μV`、`—`。
     *
     * 保留 1 位小数：每格 0.22 μV，1 位小数已能体现变化。
     */
    fun format(raw: Float?): String {
        if (raw == null || !raw.isFinite()) return "—"
        val uv = toMicrovolts(raw)
        // 避免出现 "-0.0 μV"
        val rounded = Math.round(uv * 10.0) / 10.0
        return String.format(java.util.Locale.US, "%.1f %s", rounded, DISPLAY_UNIT)
    }

    /**
     * 图表纵轴刻度用：把窗口内的最小/最大原始值换算成 μV，并留 10% 余量。
     *
     * 返回 `null` 表示数据不足，交由图表自适应。
     */
    fun axisRangeUv(minRaw: Float, maxRaw: Float): Pair<Float, Float>? {
        if (!minRaw.isFinite() || !maxRaw.isFinite() || minRaw > maxRaw) return null
        val lo = toMicrovolts(minRaw).toFloat()
        val hi = toMicrovolts(maxRaw).toFloat()
        val pad = ((hi - lo) * 0.1f).takeIf { it > 0f } ?: 1f
        return (lo - pad) to (hi + pad)
    }
}
