package com.goolton.g520.qc.cluster

import com.goolton.g520.qc.QcConfig

/**
 * 事件分组：会话切分 + 会话内平均链接聚类。
 *
 * 对齐 `photo_qc_D/cluster.py::cluster`，并补上 Python 版没有的三个护栏：
 * - [QcConfig.maxSessionPhotos]：单会话上限，防止 O(N^2) 相似度矩阵爆内存；
 * - [QcConfig.maxEventSpanMs]：`sessionGapMs` 只约束「相邻两张」，不约束「总长」，
 *   连续拍摄可以让一个会话持续数小时，必须额外限制跨度；
 * - 结果按开始时间排序，保证事件编号稳定可复现（同一输入永远得到同一编号）。
 */
object EventGrouper {

    /** 参与聚类的条目：`index` 是调用方数组下标，`vector` 是 L2 归一化前的嵌入。 */
    data class Item(val index: Int, val takenAtMs: Long, val vector: FloatArray)

    data class Group(val memberIndices: List<Int>, val startMs: Long, val endMs: Long)

    fun group(items: List<Item>, config: QcConfig): List<Group> {
        if (items.isEmpty()) return emptyList()

        val sorted = items.sortedWith(compareBy({ it.takenAtMs }, { it.index }))
        val sessions = splitSessions(sorted, config)

        val groups = ArrayList<Group>(sessions.size)
        for (session in sessions) {
            if (session.size == 1) {
                val only = session[0]
                groups += Group(listOf(only.index), only.takenAtMs, only.takenAtMs)
                continue
            }
            val labels = Agglomerative.cluster(
                session.map { it.vector },
                1f - config.cosThr,
            )
            val byLabel = LinkedHashMap<Int, MutableList<Item>>()
            for (k in session.indices) {
                byLabel.getOrPut(labels[k]) { mutableListOf() }.add(session[k])
            }
            for (members in byLabel.values) {
                val ordered = members.sortedBy { it.takenAtMs }
                groups += Group(
                    memberIndices = ordered.map { it.index },
                    startMs = ordered.first().takenAtMs,
                    endMs = ordered.last().takenAtMs,
                )
            }
        }

        return groups.sortedWith(
            compareBy({ it.startMs }, { it.memberIndices.firstOrNull() ?: Int.MAX_VALUE }),
        )
    }

    /**
     * 单链接会话切分：相邻间隔 > [QcConfig.sessionGapMs] 即断开。
     *
     * 注意这里是**单链接**（与「上一张」比较），不是「与保留集合」比较；
     * 这正是 Python 版的行为，也是 `HighlightPicker` 注释里强调过的链式相邻语义。
     */
    fun splitSessions(sorted: List<Item>, config: QcConfig): List<List<Item>> {
        if (sorted.isEmpty()) return emptyList()
        val out = ArrayList<List<Item>>()
        var cur = ArrayList<Item>()
        cur.add(sorted[0])
        for (i in 1 until sorted.size) {
            val next = sorted[i]
            val prev = cur[cur.size - 1]
            val tooFar = next.takenAtMs - prev.takenAtMs > config.sessionGapMs
            val tooLong = next.takenAtMs - cur[0].takenAtMs > config.maxEventSpanMs
            val tooMany = cur.size >= config.maxSessionPhotos
            if (tooFar || tooLong || tooMany) {
                out.add(cur)
                cur = ArrayList()
            }
            cur.add(next)
        }
        out.add(cur)
        return out
    }
}
