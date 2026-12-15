package com.goolton.g520.qc.cluster

import kotlin.math.sqrt

/**
 * 平均链接（average linkage）层次聚类，余弦距离。
 *
 * 与 `sklearn.cluster.AgglomerativeClustering(metric="cosine", linkage="average",
 * distance_threshold=1-cos_thr)` 等价，只是不依赖 sklearn。
 *
 * 为什么是平均链接而不是单链接：单链接会链式漂移——A≈B、B≈C 就并成一组，
 * 即使 A 和 C 完全不像。平均链接用簇间平均距离，能避免这种串联。
 *
 * 复杂度 O(n^3) 最坏情况；调用方需要先按会话切块（[com.goolton.g520.qc.QcConfig.maxSessionPhotos]）。
 */
object Agglomerative {

    /**
     * @param vectors 每行会被 L2 归一化，无需预先归一化
     * @param distanceThreshold 余弦距离阈值，`1 - cosThr`；距离 <= 阈值即合并
     * @return 每个输入向量的簇标签（0..k-1），标签按簇的最小下标排序分配
     */
    fun cluster(vectors: List<FloatArray>, distanceThreshold: Float): IntArray {
        val n = vectors.size
        if (n == 0) return IntArray(0)
        if (n == 1) return intArrayOf(0)
        require(distanceThreshold >= 0f) { "距离阈值必须非负：$distanceThreshold" }

        val unit = vectors.map { normalize(it) }

        // 距离矩阵（对称，只维护上三角的使用）
        val dist = Array(n) { FloatArray(n) }
        for (i in 0 until n) {
            for (j in i + 1 until n) {
                val d = (1.0 - dot(unit[i], unit[j])).coerceIn(0.0, 2.0).toFloat()
                dist[i][j] = d
                dist[j][i] = d
            }
        }

        val size = IntArray(n) { 1 }
        val active = BooleanArray(n) { true }
        val members = Array(n) { mutableListOf(it) }

        while (true) {
            var bestI = -1
            var bestJ = -1
            var best = Float.MAX_VALUE
            for (i in 0 until n) {
                if (!active[i]) continue
                for (j in i + 1 until n) {
                    if (!active[j]) continue
                    val d = dist[i][j]
                    if (d < best) {
                        best = d
                        bestI = i
                        bestJ = j
                    }
                }
            }
            if (bestI < 0 || best > distanceThreshold) break

            // Lance-Williams：平均链接的簇间距离更新
            val si = size[bestI]
            val sj = size[bestJ]
            val total = (si + sj).toFloat()
            for (k in 0 until n) {
                if (!active[k] || k == bestI || k == bestJ) continue
                val d = (dist[bestI][k] * si + dist[bestJ][k] * sj) / total
                dist[bestI][k] = d
                dist[k][bestI] = d
            }
            size[bestI] = si + sj
            members[bestI].addAll(members[bestJ])
            active[bestJ] = false
            members[bestJ].clear()
        }

        // 按簇内最小下标排序分配标签，保证结果与输入顺序无关
        val roots = (0 until n).filter { active[it] }
            .sortedBy { members[it].minOrNull() ?: it }
        val labels = IntArray(n)
        roots.forEachIndexed { label, root ->
            for (m in members[root]) labels[m] = label
        }
        return labels
    }

    fun distance(a: FloatArray, b: FloatArray): Float {
        val ua = normalize(a)
        val ub = normalize(b)
        return (1.0 - dot(ua, ub)).coerceIn(0.0, 2.0).toFloat()
    }

    private fun dot(a: FloatArray, b: FloatArray): Double {
        var s = 0.0
        for (i in a.indices) s += a[i].toDouble() * b[i]
        return s
    }

    private fun normalize(v: FloatArray): FloatArray {
        var sum = 0.0
        for (x in v) sum += x.toDouble() * x
        val norm = sqrt(sum)
        if (norm <= 1e-9) return v
        val out = FloatArray(v.size)
        for (i in v.indices) out[i] = (v[i] / norm).toFloat()
        return out
    }
}
