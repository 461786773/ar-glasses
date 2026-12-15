package com.goolton.g520.core.highlight

import com.goolton.g520.core.model.PhotoItem
import com.goolton.g520.qc.EventGroup
import com.goolton.g520.qc.PhotoQc
import com.goolton.g520.qc.QcVerdict

/**
 * 高光列表的“组内选优”。
 *
 * 输入是 [com.goolton.g520.qc.QcPipeline] 的事件分组（只含 keep/review），
 * 输出是每个事件选出的代表照片。
 *
 * ## 排序键（字典序，不做加权求和）
 *
 * ```
 * 1. emotion 降序（缺失视为 Int.MIN_VALUE，必定排在后面）
 * 2. p_sharp 降序
 * 3. takenAtMs 升序（并列时更早拍摄的胜出）
 * 4. fileName 升序（终极确定性，结果与输入顺序无关）
 * ```
 *
 * 为什么不做加权求和：emotion（几十到一百的整数）与 p_sharp（0~1 的概率）量纲不可比，
 * 首版没有任何权重依据；字典序在“连拍 emotion 相同”的真实场景下会自然退化到
 * 由 p_sharp 决定，符合直觉。
 *
 * ## perEventMax > 1 时的 10 秒折叠
 *
 * 事件分组只保证“同组外观相似”，不保证时间上分散。若一次保留多张，先在组内做
 * 10 秒单链接折叠、每个折叠簇只取最好的一张，避免同一秒的连拍占用多个名额。
 */
object Highlighter {

    data class Config(
        /** 每个事件最多保留几张。默认 1（与产品需求一致）。 */
        val perEventMax: Int = 1,
        /** 仅 `perEventMax > 1` 时生效：同组内相邻 <= 该间隔的照片折叠成一张。 */
        val collapseGapMs: Long = 10_000L,
        /** 最终输出上限，默认不截断。 */
        val maxResults: Int = Int.MAX_VALUE,
    ) {
        init {
            require(perEventMax >= 1) { "perEventMax 必须 >= 1：$perEventMax" }
            require(collapseGapMs > 0) { "collapseGapMs 必须为正：$collapseGapMs" }
            require(maxResults >= 1) { "maxResults 必须 >= 1：$maxResults" }
        }
    }

    data class Result(
        /** 最终结果，按 `takenAtMs` 倒序（最新在前）。 */
        val picked: List<PhotoItem>,
        /** 参与选优的事件组数。 */
        val events: Int,
        /** 进入选优的候选照片数（已排除 reject 与无 QC 记录的照片）。 */
        val candidates: Int,
        /** 因质检判废被排除的照片数。 */
        val filtered: Int,
    ) {
        val isEmpty: Boolean get() = picked.isEmpty()
    }

    /**
     * @param photos 候选照片（顺序任意）
     * @param qc 质检结果，key 为 `fileName`；不在 map 里的照片视为“未分析”，不参与选优
     * @param events 事件分组；为空时退化为「全部候选按 [Config.collapseGapMs] 折叠」
     */
    fun select(
        photos: List<PhotoItem>,
        qc: Map<String, PhotoQc>,
        events: List<EventGroup>,
        config: Config = Config(),
    ): Result {
        val byName = photos.associateBy { it.fileName }
        // 未分析（qc 里没有记录）的照片不参与选优：宁可少一张，也不要让未经质检的图混进高光
        val usable = photos.filter { photo ->
            val q = qc[photo.fileName]
            photo.takenAtMs > 0 && q != null && q.verdict != QcVerdict.REJECT
        }
        val filtered = photos.count { qc[it.fileName]?.verdict == QcVerdict.REJECT }
        val usableNames = usable.mapTo(HashSet()) { it.fileName }

        val comparator = comparatorFor(qc)

        // 事件 → 候选照片；事件里可能混入已判废/已删除的文件名，必须过滤
        val groups: List<List<PhotoItem>> = if (events.isEmpty()) {
            listOf(usable.filter { it.fileName in usableNames }.sortedBy { it.takenAtMs })
        } else {
            events.map { event ->
                event.files.distinct()
                    .mapNotNull { byName[it] }
                    .filter { it.fileName in usableNames }
                    .sortedBy { it.takenAtMs }
            }
        }

        val picked = ArrayList<PhotoItem>()
        for (group in groups) {
            if (group.isEmpty()) continue
            if (config.perEventMax == 1) {
                picked += group.minWith(comparator)
            } else {
                val collapsed = collapseByTime(group, config.collapseGapMs)
                val bestPerCluster = collapsed.map { it.minWith(comparator) }
                picked += bestPerCluster.sortedWith(comparator).take(config.perEventMax)
            }
        }

        val result = picked
            .distinctBy { it.fileName }
            .sortedWith(compareByDescending<PhotoItem> { it.takenAtMs }.thenBy { it.fileName })
            .take(config.maxResults)

        return Result(
            picked = result,
            events = groups.size,
            candidates = usable.size,
            filtered = filtered,
        )
    }

    /** 组内按时间做单链接折叠：相邻间隔 <= [gapMs] 归为一簇。 */
    private fun collapseByTime(sorted: List<PhotoItem>, gapMs: Long): List<List<PhotoItem>> {
        if (sorted.isEmpty()) return emptyList()
        val out = ArrayList<List<PhotoItem>>()
        var cur = ArrayList<PhotoItem>()
        cur.add(sorted[0])
        for (i in 1 until sorted.size) {
            val photo = sorted[i]
            if (photo.takenAtMs - cur[cur.size - 1].takenAtMs <= gapMs) {
                cur.add(photo)
            } else {
                out.add(cur)
                cur = ArrayList()
                cur.add(photo)
            }
        }
        out.add(cur)
        return out
    }

    private fun comparatorFor(qc: Map<String, PhotoQc>): Comparator<PhotoItem> =
        compareByDescending<PhotoItem> { it.emotion ?: Int.MIN_VALUE }
            .thenByDescending { qc[it.fileName]?.pSharp ?: -1f }
            .thenBy { it.takenAtMs }
            .thenBy { it.fileName }
}
