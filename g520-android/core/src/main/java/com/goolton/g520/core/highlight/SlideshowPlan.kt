package com.goolton.g520.core.highlight

import com.goolton.g520.core.model.PhotoItem

/**
 * 高光幻灯片（自动切换）的播放计划。
 *
 * 只负责「下一张是谁、到末尾怎么办、进来时从哪开始」，不碰任何 Android API，
 * 因此可以在 JVM 上把边界情况全测掉（单张、空、不循环、循环、越界）。
 *
 * ## 为什么用「帧序」而不是直接持有 PhotoItem
 *
 * 选优结果（[Highlighter]）是按时间倒序返回的，而幻灯片希望**从早到晚**播放
 * （像回放一段回忆），两者顺序相反。这里把「取哪些照片」和「按什么顺序播」拆开：
 * 上层按 [SlideshowPlan.chronological] 建计划，UI 只按 [currentFrame] 取下标。
 */
class SlideshowPlan private constructor(
    private val order: List<Int>,
    val config: Config,
) {

    /**
     * @param intervalMs 每张停留多久（含转场时间）
     * @param transitionMs 交叉淡入时长，必须短于 [intervalMs]，否则首尾动画会打架
     * @param loop 播完是否从头再来
     */
    data class Config(
        val intervalMs: Long = 4_200L,
        val transitionMs: Long = 800L,
        val loop: Boolean = true,
    ) {
        init {
            require(intervalMs > 0) { "intervalMs 必须为正：$intervalMs" }
            require(transitionMs >= 0) { "transitionMs 不能为负：$transitionMs" }
            require(intervalMs > transitionMs) {
                "停留时间($intervalMs)必须长于转场时间($transitionMs)，否则照片还没看清就切了"
            }
        }
    }

    /** [advance] 的结果，决定 UI 要不要重启动画、要不要让音乐再响一次。 */
    enum class Step {
        /** 没有下一张（只有 0 或 1 张照片）：不要切图、不要重放音乐。 */
        NONE,

        /** 切到了下一张。 */
        MOVED,

        /** 已经到最后一张且不循环：停在原地。 */
        ENDED,
    }

    /** 当前帧在 [order] 里的位置（0 基）。 */
    var position: Int = 0
        private set

    /** 照片总数（等于帧数，一帧一张）。 */
    val size: Int get() = order.size

    /** 当前帧对应调用方传入列表的下标；空列表返回 -1。 */
    val currentFrame: Int get() = order.getOrElse(position) { -1 }

    /** 给 UI 显示的序号（1 基）。 */
    val currentOrdinal: Int get() = if (size == 0) 0 else position + 1

    /** 是否还能切：单张照片永远返回 false。 */
    val hasNext: Boolean get() = size > 1 && (config.loop || position < size - 1)

    /**
     * 前进一帧。
     *
     * 单张照片返回 [Step.NONE] 而不是 `MOVED`——这是有意的：转场动画和「音乐响起」
     * 都由切换触发，如果单张也返回 MOVED，就会每秒重复响一次音乐。
     */
    fun advance(): Step {
        if (size <= 1) return Step.NONE
        if (position < size - 1) {
            position++
            return Step.MOVED
        }
        if (!config.loop) return Step.ENDED
        position = 0
        return Step.MOVED
    }

    /** 回到第一张：每次进入页面都要调用，保证「进来就看到第一张」。 */
    fun reset() {
        position = 0
    }

    fun jumpTo(index: Int) {
        if (size == 0) return
        position = index.coerceIn(0, size - 1)
    }

    /** 按播放顺序返回调用方列表的下标，便于 UI 预加载下一张。 */
    fun order(): List<Int> = order

    companion object {
        /**
         * 按拍摄时间**升序**建立计划（早 → 晚），时间相同时用文件名兜底，
         * 保证同一批照片每次进来顺序都一样。
         */
        fun chronological(
            photos: List<PhotoItem>,
            config: Config = Config(),
        ): SlideshowPlan = of(photos, ascending = true, config = config)

        /** 按拍摄时间**降序**（晚 → 早），与高光列表的默认展示顺序一致。 */
        fun reverseChronological(
            photos: List<PhotoItem>,
            config: Config = Config(),
        ): SlideshowPlan = of(photos, ascending = false, config = config)

        private fun of(
            photos: List<PhotoItem>,
            ascending: Boolean,
            config: Config,
        ): SlideshowPlan {
            val base = photos.indices.sortedWith(
                compareBy({ photos[it].takenAtMs }, { photos[it].fileName })
            )
            return SlideshowPlan(if (ascending) base else base.asReversed(), config)
        }
    }
}
