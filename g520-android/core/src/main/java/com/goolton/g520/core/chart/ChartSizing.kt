package com.goolton.g520.core.chart

/**
 * 图表高度的自适应计算（**纯函数，无 Android 依赖，便于单测**）。
 *
 * 设计思路见 [ChartFrame]：高度按「应用可用高度」的固定比例给出，并钳在上下限内，
 * 避免极小屏把图表压扁、极大屏把图表拉长。
 */
object ChartSizing {

    /** 竖屏：应用可用高度的 1/6。本机 2159 px ÷ 6 = 360 px = 120 dp，与设计稿一致。 */
    const val PORTRAIT_RATIO = 1f / 6f

    /** 竖屏上下限：极小屏不至于压扁，大屏不至于吃掉滚动空间。 */
    const val PORTRAIT_MIN_DP = 100
    const val PORTRAIT_MAX_DP = 190

    /** 横屏：两图并排，竖向空间更充裕。 */
    const val LANDSCAPE_RATIO = 0.42f
    const val LANDSCAPE_MIN_DP = 140
    const val LANDSCAPE_MAX_DP = 260

    /**
     * 计算图表高度（px）。
     *
     * @param appHeightPx 应用可用高度，通常取 `displayMetrics.heightPixels`
     *                    （已扣掉导航栏，比物理屏高更贴近实际排版空间）
     * @param density     屏幕密度，用于把 dp 上下限换算成 px
     * @param landscape   是否横屏
     */
    fun chartHeightPx(appHeightPx: Int, density: Float, landscape: Boolean): Int {
        if (appHeightPx <= 0 || density <= 0f) return 0
        val ratio = if (landscape) LANDSCAPE_RATIO else PORTRAIT_RATIO
        val minDp = if (landscape) LANDSCAPE_MIN_DP else PORTRAIT_MIN_DP
        val maxDp = if (landscape) LANDSCAPE_MAX_DP else PORTRAIT_MAX_DP
        val raw = appHeightPx * ratio
        return raw.coerceIn(minDp * density, maxDp * density).toInt()
    }

    /** 同上，但直接返回 dp，便于与设计稿对照。 */
    fun chartHeightDp(appHeightPx: Int, density: Float, landscape: Boolean): Float {
        if (density <= 0f) return 0f
        return chartHeightPx(appHeightPx, density, landscape) / density
    }
}
