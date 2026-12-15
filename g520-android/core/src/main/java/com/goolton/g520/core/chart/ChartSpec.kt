package com.goolton.g520.core.chart

/**
 * 图表配置。两张图**只实例化、不写两份绘制代码**（§7）。
 *
 * 但两者的**取值方式与连接方式本质不同**，所以保留 [sameXInBucket] 这一个开关，
 * 而不是把它们硬塞进同一套算法：
 *
 * | 项 | 脑电图 | 情绪图 |
 * | --- | --- | --- |
 * | 数据粒度 | 逐包（512 Hz 整包） | 按秒聚合 |
 * | 每列点数 | 约 5–15 个 | 约 1–2 个 |
 * | 每列取值 | **min 与 max 都要** | **只要顶部** |
 * | 桶内画法 | 竖向区间 + 跨桶斜线 | 单点连线 |
 * | 连接方式 | 直线 | 二次贝塞尔平滑 |
 *
 * 脑电必须画完整区间：512 Hz 下每像素列有多个点，只画单个值会丢掉棘波。
 * 情绪是慢变量，画区间反而会变成噪声带，只需趋势线。
 */
data class ChartSpec(
    val windowSeconds: Float = 30f,
    val refreshFps: Int = 30,
    /**
     * 绘制前的数值缩放系数：纵轴与曲线都按 `buffer值 × valueScale` 绘制。
     *
     * 脑电图传入「每格微伏数」即可以 μV 为单位绘制，图表本身不需要知道单位。
     * 默认 1f 表示按原始值绘制。
     */
    val valueScale: Float = 1f,
    val fixedMinY: Float? = null,
    val fixedMaxY: Float? = null,
    val lineWidthDp: Float = 1.5f,
    val lineColor: Int = 0xFF6750A4.toInt(),
    val gridColor: Int = 0x3879747E,
    /** 是否在曲线下方填充渐变（仅情绪图使用）。 */
    val fill: Boolean = false,
    val fillStartColor: Int = 0x406750A4,
    val fillEndColor: Int = 0x006750A4,
    /**
     * 每列的画法：
     * - `true`（脑电）：同一 x 画竖向区间，并在列之间补斜线连接；
     * - `false`（情绪）：沿列顶连接成平滑曲线。
     */
    val sameXInBucket: Boolean = true,
    /**
     * 相邻数据点的时间差超过此值就认为「不连续」，曲线在该处断开。
     *
     * 情绪图现在对 `valid=false` 的包**按 0 落点**（产品决定 2026-12-04），
     * 时间轴通常连续，本阈值只在真正丢包（UDP 丢帧）时生效。
     *
     * 默认 3000 ms —— 1–2 秒的抖动不该断开，长缺口才断。
     */
    val gapThresholdMs: Long = 3_000L,
    val autoScale: Boolean = true,
    /**
     * 带通下限（Hz）。`null` 表示**不滤波**，按缓冲里的原始值绘制。
     *
     * 脑电图固定传 0.1 Hz（[com.goolton.g520.core.eeg.EegBandpassFilter.EEG_BAND_LOW_HZ]）；
     * 情绪图不传（情绪已经是算法输出的慢变量，不需要再滤一次）。
     */
    val bandLowHz: Float? = null,
    /**
     * 带通上限（Hz）。与 [bandLowHz] 成对出现，为 `null` 时不滤波。
     *
     * 脑电图固定传 45 Hz（[com.goolton.g520.core.eeg.EegBandpassFilter.EEG_BAND_HIGH_HZ]）：
     * 覆盖 δ/θ/α/β/低 γ，且天然避开工频 50 Hz。
     */
    val bandHighHz: Float? = null,
    /**
     * 采样率（Hz），供带通滤波换算频点用。
     *
     * 当前固件固定 512 Hz（`raw` 包的 `rate`），与 `EegSession` 保持一致即可。
     * 只有 [bandLowHz] / [bandHighHz] 非空时才参与计算。
     */
    val sampleRateHz: Float = 512f
)
