package com.goolton.g520.core.chart

import android.content.Context
import android.util.AttributeSet
import android.widget.FrameLayout

/**
 * 图表容器：**高度按屏幕尺寸自适应**，不再固定 dp。
 *
 * ## 为什么不用固定比值
 *
 * 设计稿的画布是 393×852 dp，图表区 329×120 dp。但真实设备宽度从 320 dp 到 412 dp
 * 都有，固定 dp 会让图表在窄屏显得过高、在大屏显得过扁；固定「设计稿比值」又会
 * 在窄屏上把图表压得很矮。
 *
 * 这里改为**按屏幕高度的固定比例**给出图表高度：
 *
 * ```
 * 图表高 = 屏幕高 × ratio，再钳到 [minDp, maxDp]
 * ```
 *
 * ## 为什么按高度而不是宽度
 *
 * 宽度已经由 `match_parent` 自动跟随屏幕，高度若也按宽度算，两者就是同一个变量，
 * 等于固定比值。真正决定「一屏能放多少内容」的是**竖向空间**，所以高度必须随屏幕
 * 高度变化：高屏（如 20:9）多放一点，矮屏（如 16:9）少放一点。
 *
 * ## 实测对照（按「应用可用高度」计算，已扣掉导航栏）
 *
 * | 设备 | 应用区高 | ÷6 | 结果 |
 * | --- | ---: | ---: | ---: |
 * | HUAWEI EML-AL00（1080×2244 @3x） | 2159 px | 360 px | **120 dp**（与设计稿一致） |
 * | 常见 1080×1920 @3x | 约 1836 px | 306 px | 102 dp |
 * | 常见 1080×2400 @3x | 约 2316 px | 386 px | 129 dp |
 *
 * 具体比例与上下限见 [ChartSizing]（纯函数，可单测）。
 *
 * ## 使用方式
 *
 * 布局里把它当作原来的 `FrameLayout` 用，**不要设置 `layout_height`**（会被忽略，
 * 但建议写上 `wrap_content` 以免在其他容器里行为异常）：
 *
 * ```xml
 * <com.goolton.g520.core.chart.ChartFrame
 *     android:layout_width="match_parent"
 *     android:layout_height="wrap_content"
 *     android:layout_marginTop="12dp">
 *     <com.goolton.g520.core.chart.WaveChartView ... />
 * </com.goolton.g520.core.chart.ChartFrame>
 * ```
 */
class ChartFrame @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = resolveHeight()
        val childHeightSpec = MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
        val childWidthSpec = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY)
        super.onMeasure(childWidthSpec, childHeightSpec)
    }

    /** 当前应使用的高度（px）。计算逻辑见 [ChartSizing]。 */
    fun resolveHeight(): Int {
        val dm = resources.displayMetrics
        val landscape = resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        // heightPixels 是「应用可用高度」，已扣掉导航栏，比物理屏高更贴近实际排版空间
        return ChartSizing.chartHeightPx(dm.heightPixels, dm.density, landscape)
    }
}
