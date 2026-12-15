package com.goolton.g520.core.highlight

import com.goolton.g520.core.model.PhotoItem
import java.time.LocalDate
import java.time.ZoneId

/**
 * 按拍摄日裁剪照片，并在 10 秒邻域里只留情绪最高的一张。
 *
 * 高光页当前的选片走 [Highlighter]（质检之后按事件选代表作）。
 * 相册清理和高光页用 [DayRange] 裁日期。[pick] 是同一套 10 秒聚类，
 * 界面不再调用，单测仍用它核对规则。
 *
 * ## 算法
 *
 * ```
 * 1. 按本地日界裁剪出 [start 00:00:00.000, end+1 00:00:00.000) 的照片
 * 2. 按 takenAtMs 升序、同刻按 fileName 升序排序（结果与输入顺序无关）
 * 3. 单链接聚类：相邻间隔 <= 10 s 归为同一簇，> 10 s 另起一簇
 *    —— **无 emotion 的照片也参与分组**，它们同样占住时间轴上的位置
 * 4. 每簇取一张：
 *    - 簇内有 emotion 的 → 取 emotion 最大的一张；并列取更早拍摄的那张
 *    - 簇内全都没有 emotion → 取最早拍摄的那张（不丢用户的照片）
 * 5. 按 takenAtMs 倒序输出，最多 maxResults 张
 * ```
 *
 * ## 无 emotion 的照片为什么要参与分组
 *
 * 若在聚类前就剔除它们，一张「孤零零没有情绪值」的照片会被彻底丢弃；
 * 若让它们参与分组，它又能成为桥接点把两簇合成一簇。
 *
 * 这里选择**参与分组**，理由是：
 * - 需求「相邻 10 秒内的仅保留一张」约束的是**时间**，与 emotion 是否存在无关
 * - 保留集合内任意两张间隔仍必然 > 10 s；若把无情绪照片排除在分组之外，
 *   它们会以「漏网」的形式贴着其他保留照片，破坏这条不变量
 * - 孤立就是「独占一簇」，因此孤立照片会自动被保留，符合「不要丢用户的照片」
 *
 * ## 为什么用「单链接聚类」而不是「与上一张保留的比较」
 *
 * 后者是本需求最容易被写成的写法：
 *
 * ```kotlin
 * // 反面示例：与「上一张保留的」比较
 * if (p.takenAtMs - lastKept.takenAtMs <= 10_000) { 比情绪、可能替换 }
 * else { 保留 }
 * ```
 *
 * 它在 `t=0s(e=100) / t=9s(e=50) / t=18s(e=60)` 上会留下 `0s` 和 `18s` 两张——
 * 但 `9s` 与 `18s` 也是 10 秒内相邻的，按「相邻」的定义三张属于同一组，
 * 只应留下 `0s` 一张。单链接聚类能正确处理这种链式相邻。
 *
 * 单链接聚类的三个性质：
 * - **分组只由时间决定**，与 emotion 取值无关 → 同样的照片集合永远得到同样的簇
 * - **与遍历顺序无关**（先排序），不会因为输入列表顺序不同而得到不同结果
 * - **保留集合内任意两张的间隔必然 > 10 s**：可证（下一簇的首张 > 上一簇末张 + 10 s，
 *   而保留的是簇内某张，必然 <= 簇末张）
 *
 * ## 边界语义
 *
 * - 间隔**恰好** `10_000 ms` 视为「10 秒内」→ 同簇；`10_001 ms` 才拆簇
 * - 日期区间**闭区间**：`2026-12-11 00:00:00.000` 与 `2026-12-30 23:59:59.999` 都算在内
 * - 日界按**本地时区**切分，用 `LocalDate.atStartOfDay(zone)`，不写死 86 400 000 ms
 * - 簇可以跨午夜（23:59:58 与 00:00:04），日界只用来裁剪输入，不参与分组
 *
 * ## 复杂度
 *
 * 排序 `O(n log n)`，聚类 `O(n)`，内存 `O(n)`。20 天两万张也是毫秒级。
 */
object HighlightPicker {

    /** 默认去重窗口：需求给定的 10 秒。 */
    const val DEFAULT_CLUSTER_GAP_MS = 10_000L

    data class Config(
        /** 相邻间隔 <= 该值归为同一簇。 */
        val clusterGapMs: Long = DEFAULT_CLUSTER_GAP_MS,
        /**
         * 输出上限。
         *
         * 默认**不截断**：本算法已在时间维度做过合并，再按「时间倒序取前 N 张」
         * 会静默丢掉更早的整段高光——丢掉的不是低分照片，只是更早的照片，
         * 没有产品依据。需要限制时由调用方显式给值。
         */
        val maxResults: Int = Int.MAX_VALUE,
        /**
         * 可选的绝对下限：低于它的簇内最大值也丢弃。
         *
         * 在**聚类之后**生效——先选出每簇最强的一张，再判断它够不够格。
         * 若放在聚类之前，会改变簇的边界，导致同一批照片在不同阈值下分组不同。
         */
        val minEmotion: Int? = null
    )

    data class Result(
        /** 最终结果，按 `takenAtMs` 倒序（最新在前）。 */
        val picked: List<PhotoItem>,
        /** 区间内的照片总数（已按日期裁剪）。 */
        val inRange: Int,
        /** 其中带 emotion、可以比较大小的张数。 */
        val judged: Int,
        /** 区间内没有 emotion 的张数（孤立成簇的会保留，其余被合并）。 */
        val noEmotion: Int,
        /** 聚类得到的簇数，等于「未截断、未过滤时应保留的张数」。 */
        val clusters: Int,
        /** 因 [Config.minEmotion] 被丢弃的簇数。 */
        val belowThreshold: Int
    ) {
        /** 因为 10 秒邻近去重而被合并掉的张数（不含阈值过滤与截断）。 */
        val collapsed: Int get() = inRange - clusters

        val isEmpty: Boolean get() = picked.isEmpty()
    }

    /** 精确到日的闭区间，例如 `2026-12-11` ～ `2026-12-30`。 */
    data class DayRange(val start: LocalDate, val endInclusive: LocalDate) {

        init {
            require(!endInclusive.isBefore(start)) {
                "结束日期 $endInclusive 早于开始日期 $start"
            }
        }

        /** 含首尾的天数；12-11 ～ 12-30 为 20 天。 */
        val days: Int get() = (endInclusive.toEpochDay() - start.toEpochDay() + 1).toInt()

        /** 半开区间 `[fromMs, toExclusiveMs)`，按给定时区的本地日界换算。 */
        fun bounds(zone: ZoneId = ZoneId.systemDefault()): Bounds {
            val from = start.atStartOfDay(zone).toInstant().toEpochMilli()
            val to = endInclusive.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            return Bounds(from, to)
        }

        companion object {
            /** `DayRange.of(2026, 12, 11, 2026, 12, 30)`。 */
            fun of(
                startYear: Int, startMonth: Int, startDay: Int,
                endYear: Int, endMonth: Int, endDay: Int
            ): DayRange = DayRange(
                LocalDate.of(startYear, startMonth, startDay),
                LocalDate.of(endYear, endMonth, endDay)
            )

            /**
             * 由照片自身推导区间：覆盖最早与最晚拍摄日的闭区间。
             *
             * 用户没选区间、或照片里没有有效拍摄时间时，用照片自身的首尾日兜底，
             * 避免写死一段日期后页面永远是空的。
             *
             * @return 没有可用照片（`takenAtMs <= 0`）时返回 null。
             */
            fun covering(
                photos: List<PhotoItem>,
                zone: ZoneId = ZoneId.systemDefault()
            ): DayRange? {
                var min: LocalDate? = null
                var max: LocalDate? = null
                for (photo in photos) {
                    if (photo.takenAtMs <= 0) continue
                    val date = java.time.Instant.ofEpochMilli(photo.takenAtMs)
                        .atZone(zone)
                        .toLocalDate()
                    if (min == null || date.isBefore(min)) min = date
                    if (max == null || date.isAfter(max)) max = date
                }
                val start = min ?: return null
                val end = max ?: return null
                return DayRange(start, end)
            }
        }
    }

    /** 半开时间区间，`contains` 用毫秒比较，避免反复做时区换算。 */
    data class Bounds(val fromMs: Long, val toExclusiveMs: Long) {
        operator fun contains(ms: Long): Boolean = ms >= fromMs && ms < toExclusiveMs
    }

    /**
     * 执行筛选。
     *
     * @param photos 候选照片（顺序任意，内部会排序）。
     * @param range 拍摄日期闭区间。
     * @param zone 日界所用时区，默认系统时区。
     * @param onProgress 进度回调，供 M11 的筛选弹窗使用；`(done, total)`。
     */
    fun pick(
        photos: List<PhotoItem>,
        range: DayRange,
        zone: ZoneId = ZoneId.systemDefault(),
        config: Config = Config(),
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): Result {
        require(config.clusterGapMs > 0) { "clusterGapMs 必须为正数：${config.clusterGapMs}" }
        require(config.maxResults > 0) { "maxResults 必须为正数：${config.maxResults}" }

        val bounds = range.bounds(zone)
        val inRange = photos
            .filter { it.takenAtMs in bounds }
            .sortedWith(compareBy({ it.takenAtMs }, { it.fileName }))

        val judged = inRange.count { it.emotion != null }
        val noEmotion = inRange.size - judged
        onProgress(0, inRange.size)

        val winners = ArrayList<PhotoItem>(inRange.size)
        var best: PhotoItem? = null
        /** 当前簇胜者的情绪；null 表示簇内还没有带情绪的照片。 */
        var bestEmotion: Int? = null
        var lastTime = 0L

        for ((index, photo) in inRange.withIndex()) {
            val current = best
            if (current == null) {
                best = photo
                bestEmotion = photo.emotion
                lastTime = photo.takenAtMs
            } else if (photo.takenAtMs - lastTime <= config.clusterGapMs) {
                // 同簇。无 emotion 的照片永远赢不了「有情绪」的胜者；
                // 情绪并列时保留更早的那张（current），因此只在严格更大时替换。
                val emotion = photo.emotion
                if (emotion != null) {
                    val currentEmotion = bestEmotion
                    if (currentEmotion == null || emotion > currentEmotion) {
                        best = photo
                        bestEmotion = emotion
                    }
                }
                lastTime = photo.takenAtMs
            } else {
                winners += current
                best = photo
                bestEmotion = photo.emotion
                lastTime = photo.takenAtMs
            }
            onProgress(index + 1, inRange.size)
        }
        best?.let { winners += it }

        val min = config.minEmotion
        val kept = if (min == null) {
            winners
        } else {
            winners.filter { (it.emotion ?: Int.MIN_VALUE) >= min }
        }
        val belowThreshold = winners.size - kept.size

        val picked = kept
            .sortedWith(
                compareByDescending<PhotoItem> { it.takenAtMs }
                    .thenBy { it.fileName }
            )
            .take(config.maxResults)

        return Result(
            picked = picked,
            inRange = inRange.size,
            judged = judged,
            noEmotion = noEmotion,
            clusters = winners.size,
            belowThreshold = belowThreshold
        )
    }
}
