package com.goolton.g520.core.highlight

import java.time.ZoneId

/**
 * 高光页不随单次选择变化的参数：幻灯片节奏和日界时区。
 *
 * 日期区间由用户在 `RangePickerDialog` 里选，不放在这里。
 * 放在 `:core` 是为了让幻灯片时长和时区成为可单测的显式输入。
 */
class HighlightSettings {

    /**
     * 幻灯片每张停留多久（含转场）。
     *
     * 4.2 秒是「一眼看清 + 不拖沓」的经验值：短于 3 秒来不及认出画面，
     * 长于 6 秒会让人以为卡住。
     */
    @Volatile
    var slideshowIntervalMs: Long = 4_200L

    fun slideshowConfig(): SlideshowPlan.Config = SlideshowPlan.Config(
        intervalMs = slideshowIntervalMs,
        transitionMs = SLIDESHOW_TRANSITION_MS,
        loop = true,
    )

    /**
     * 日界时区。
     *
     * 必须与选择器、算法用同一个值：选择器按它算「区间内有几张」，
     * 算法按它裁剪，两者不一致会出现「预览 812 张、结果 810 张」。
     */
    fun zone(): ZoneId = ZoneId.systemDefault()

    private companion object {
        /** 交叉淡入时长：0.8 秒足够看出「换了一张」，又不会让人瞥见两张叠影太久。 */
        const val SLIDESHOW_TRANSITION_MS = 800L
    }
}
