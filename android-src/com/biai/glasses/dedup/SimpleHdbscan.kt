package com.biai.glasses.dedup

import kotlin.math.max

/**
 * 基于 cosine 距离的密度聚类，输出 N 个 cluster 标签（-1 为噪声）。
 *
 * 流程：计算两两余弦距离 → 每个点求 core distance → 互达距离 →
 * DBSCAN 式扩展。
 *
 * @param minClusterSize 核心点邻居阈值
 * @param minSamples 计算 core distance 的邻居数量
 */
class SimpleHdbscan(
    private val minClusterSize: Int = 4,
    private val minSamples: Int = 2,
) {
    fun fit(embeddings: List<DoubleArray>): IntArray {
        val n = embeddings.size
        if (n < 4) return IntArray(n) { -1 }

        val dist = Array(n) { DoubleArray(n) }
        for (i in 0 until n) {
            dist[i][i] = 0.0
            for (j in i + 1 until n) {
                val d = 1.0 - cosineSimilarity(embeddings[i], embeddings[j])
                dist[i][j] = d
                dist[j][i] = d
            }
        }

        val coreDist = DoubleArray(n) { i ->
            val row = dist[i].copyOf()
            row.sort()
            row[(minSamples - 1).coerceAtMost(n - 1)]
        }

        val reachDist = Array(n) { a ->
            DoubleArray(n) { b ->
                maxOf(coreDist[a], coreDist[b], dist[a][b])
            }
        }

        val labels = IntArray(n) { -1 }
        var clusterId = 0
        val visited = BooleanArray(n)
        val noise = BooleanArray(n)

        for (p in 0 until n) {
            if (visited[p]) continue
            visited[p] = true
            val neighbors = ArrayList<Int>()
            for (j in 0 until n) if (reachDist[p][j] <= coreDist[p]) neighbors.add(j)
            if (neighbors.size < minClusterSize) {
                noise[p] = true
                continue
            }
            clusterId++
            labels[p] = clusterId
            val queue = ArrayDeque(neighbors)
            while (queue.isNotEmpty()) {
                val q = queue.removeFirst()
                if (labels[q] == -1) labels[q] = clusterId
                if (visited[q]) continue
                visited[q] = true
                val qNeighbors = ArrayList<Int>()
                for (j in 0 until n) if (reachDist[q][j] <= coreDist[q]) qNeighbors.add(j)
                if (qNeighbors.size >= minClusterSize) {
                    for (nb in qNeighbors) if (labels[nb] == -1) queue.add(nb)
                }
            }
        }
        for (i in labels.indices) if (noise[i]) labels[i] = -1
        return labels
    }
}
