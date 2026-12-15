package com.goolton.g520.core.chart

/**
 * 时间窗口的左边界（§7.3）。
 *
 * ## 规则
 *
 * 正常情况下左边界是 `右边缘 - 窗口长度`，曲线只画窗口内的数据。
 * 但**缓冲里的数据还不足一个窗口**时（刚开始采集、刚切换录制），
 * 按正常规则只能画出右侧一小截，左边一大片空着：
 *
 * | 已采集 | 30 s 窗口下的填充率 |
 * | ---: | ---: |
 * | 5 s | 17% |
 * | 15 s | 50% |
 * | 25 s | 83% |
 *
 * 实测（Pad 回放，2026-12-10）：6 s 时情绪图只占 13%、脑电图 19%，
 * 16 s 时分别 47% / 52%，看起来就像「卡片里一半是空的」。
 *
 * 因此这里把左边界**贴到最老的一点**：有多少数据就铺满多少宽度，
 * 数据够了以后自动回到「右边缘 - 窗口」的正常滑动。
 * 横轴没有刻度文字，压缩的只是前几十秒的时间比例，不会出现与标注不符的画面。
 *
 * ## 为什么不做成「把第一个点扩展到左边界」
 *
 * 那等于凭空延长一段恒定值（伪造数据）。贴左边界只是改变映射区间，
 * 原有的每个采样点仍在它真实的时间位置上。
 */
object ChartWindow {

    /**
     * 计算窗口左边缘（ns）。
     *
     * @param rightNs 右边缘，取最后一点的时间（断流时波形不动）
     * @param windowNs 窗口长度
     * @param oldestNs 待画数据里最老一点的时间
     * @return `max(右边缘 - 窗口, 最老一点)`：数据不足一个窗口时从第一点开始
     */
    fun leftEdgeNs(rightNs: Long, windowNs: Long, oldestNs: Long): Long {
        val natural = rightNs - windowNs
        return if (oldestNs > natural) oldestNs else natural
    }

    /**
     * 时间轴的实际跨度（ns），即横坐标映射的分母。
     *
     * 必须与 [leftEdgeNs] 配套使用：只把左边界贴到最老一点、分母仍用窗口长度的话，
     * 数据只会被压缩到左端（实测 5 秒数据只占 17% 宽度，比修复前更糟）。
     *
     * 数据不足一个窗口时跨度 = 实际数据跨度 → 有多少铺满多少；
     * 数据够了以后跨度回到窗口长度，滑窗行为与原来完全一致。
     */
    fun spanNs(rightNs: Long, windowNs: Long, oldestNs: Long): Long {
        val left = leftEdgeNs(rightNs, windowNs, oldestNs)
        return (rightNs - left).coerceAtLeast(1L)
    }
}
