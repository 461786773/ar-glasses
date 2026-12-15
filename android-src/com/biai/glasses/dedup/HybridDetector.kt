package com.biai.glasses.dedup

import kotlin.math.abs
import kotlin.math.min

private fun sortedOf(a: String, b: String): Pair<String, String> =
    if (a <= b) a to b else b to a

/**
 * 混合三路召回去重检测器。
 *
 * 三路：
 *   1. ORB/RANSAC：时间窗口 + 感知哈希召回 → 几何验证
 *   2. CLIP + HDBSCAN：余弦相似度 + 同簇召回
 *   3. hybrid merge：ORB hard_excluded 优先，CLIP 补充
 *
 * @param timeWindowS ORB 路时间窗口（秒）
 * @param narrativeWindowS CLIP 路时间窗口（秒）
 * @param maxSide 图像最长边统一缩放上限
 * @param minInliers ORB/RANSAC 最少内点数阈值
 * @param embedder CLIP 特征编码器
 * @param hdbscanMinClusterSize HDBSCAN 核心点邻居阈值
 * @param hdbscanMinSamples HDBSCAN core distance 邻居数
 */
class HybridDetector(
    private val timeWindowS: Double = 120.0,
    private val narrativeWindowS: Double = 1800.0,
    private val maxSide: Int = 1280,
    private val minInliers: Int = 15,
    private val embedder: ClipEmbedder = OnnxClipEmbedder(),
    private val hdbscanMinClusterSize: Int = 4,
    private val hdbscanMinSamples: Int = 2,
    private val useTimeBucket: Boolean = true,
    private val stableInliersSkipSsim: Int = 25,
    private val stableMinCoverage: Double = 0.25,
    private val stableMinOverlap: Double = 0.5,
    private val orbNfeaturesBudget: Int = 500,
    private val orbNfeaturesFull: Int = 1000,
    private val orbMinKeypointsFallback: Int = 50,
) {
    private val orbComparator = OrbRansacComparator(
        minInliers = minInliers,
        maxSide = maxSide,
        orbNfeaturesBudget = orbNfeaturesBudget,
        orbNfeaturesFull = orbNfeaturesFull,
        orbMinKeypointsFallback = orbMinKeypointsFallback,
    )
    private val hdbscan = SimpleHdbscan(hdbscanMinClusterSize, hdbscanMinSamples)

    /** 对一组图像跑混合去重，返回两两判定结果。 */
    fun detect(items: List<ImageItem>): List<PairResult> {
        if (items.size < 2) return emptyList()

        val resizeScale = orbComparator.preprocess(items)
        val orbCache = orbComparator.computeOrbCache(items)

        val hashes = mutableMapOf<String, BooleanArray>()
        val embeddings = mutableMapOf<String, DoubleArray>()
        val embeddingList = mutableListOf<DoubleArray>()

        for (item in items) {
            val (hash, _) = HashComputer.compute(item.rgb)
            hashes[item.id] = hash
            val emb = embedder.embed(item.rgb)
            embeddings[item.id] = emb
            embeddingList.add(emb)
        }

        val clusterLabels: IntArray = if (items.size >= 4) {
            hdbscan.fit(embeddingList)
        } else {
            IntArray(items.size) { -1 }
        }
        val itemToCluster = items.mapIndexed { idx, item -> item.id to clusterLabels[idx] }.toMap()

        val pairsToCompare = buildPairList(items, useTimeBucket)

        val merged = mutableListOf<PairResult>()
        for ((a, b) in pairsToCompare) {
            val dt = abs(a.timeSeconds - b.timeSeconds)

            val orbPr = runOrbPath(a, b, dt, hashes[a.id]!!, hashes[b.id]!!, resizeScale, orbCache)
            val clipPr = runClipPath(a, b, dt, embeddings[a.id]!!, embeddings[b.id]!!,
                itemToCluster[a.id] ?: -2, itemToCluster[b.id] ?: -2)

            merged.add(mergePair(orbPr, clipPr))
        }
        return merged
    }

    private fun buildPairList(items: List<ImageItem>, useBucket: Boolean): List<Pair<ImageItem, ImageItem>> {
        if (!useBucket || items.size < 10) {
            val result = mutableListOf<Pair<ImageItem, ImageItem>>()
            for (i in items.indices) {
                for (j in i + 1 until items.size) {
                    result.add(items[i] to items[j])
                }
            }
            return result
        }

        val buckets = mutableMapOf<Int, MutableList<ImageItem>>()
        for (item in items) {
            val bucketIdx = (item.timeSeconds / timeWindowS).toInt()
            buckets.getOrPut(bucketIdx) { mutableListOf() }.add(item)
        }

        val result = mutableListOf<Pair<ImageItem, ImageItem>>()
        val seen = mutableSetOf<Pair<String, String>>()

        for ((bucketIdx, bucketItems) in buckets) {
            for (i in bucketItems.indices) {
                for (j in i + 1 until bucketItems.size) {
                    val pair = sortedOf(bucketItems[i].id, bucketItems[j].id)
                    if (seen.add(pair.first to pair.second)) {
                        result.add(bucketItems[i] to bucketItems[j])
                    }
                }
            }

            for (adjIdx in intArrayOf(bucketIdx - 1, bucketIdx + 1)) {
                val adjItems = buckets[adjIdx] ?: continue
                for (a in bucketItems) {
                    for (b in adjItems) {
                        val pair = sortedOf(a.id, b.id)
                        if (!seen.add(pair.first to pair.second)) continue
                        val dt = abs(a.timeSeconds - b.timeSeconds)
                        if (dt <= timeWindowS * 2) {
                            result.add(a to b)
                        }
                    }
                }
            }
        }
        return result
    }

    // ORB 路：时间 + 感知哈希召回 → 几何验证
    private fun runOrbPath(
        a: ImageItem, b: ImageItem,
        dt: Double, hashA: BooleanArray, hashB: BooleanArray,
        resizeScale: Double,
        orbCache: Map<String, OrbRansacComparator.OrbCache>,
    ): PairResult {
        val pdqRecall = HashComputer.normalizedHamming(hashA, hashB) <= 31.0 / 256.0
        val timeRecall = dt <= timeWindowS
        val sources = mutableListOf<String>()
        if (timeRecall) sources.add("time")
        if (pdqRecall) sources.add("pdq")

        val pr = PairResult(
            idA = a.id, idB = b.id,
            timeDeltaS = dt,
            pdqHamming = HashComputer.hamming(hashA, hashB),
            recallSources = sources,
        )

        if (sources.isEmpty()) {
            return pr.copy(status = "distinct", dMmr = 0.0)
        }

        val geo = orbComparator.compare(
            a, b,
            cacheA = orbCache[a.id],
            cacheB = orbCache[b.id],
            resizeScale = resizeScale,
            stableInliersSkipSsim = stableInliersSkipSsim,
            stableMinCoverage = stableMinCoverage,
            stableMinOverlap = stableMinOverlap,
        )

        val inlierRatio = if (geo.mutualMatches > 0) geo.inliers.toDouble() / geo.mutualMatches else 0.0

        if (geo.skipSsimDueToStable) {
            return pr.copy(
                orbInliers = geo.inliers,
                orbCoverage = geo.coverage,
                hardExcluded = true, status = "hard_excluded",
                dMmr = 0.95,
            )
        }

        val updated = pr.copy(
            orbInliers = geo.inliers,
            orbCoverage = geo.coverage,
            globalSsim = geo.globalSsim,
        )

        return when {
            geo.inliers >= 25 && inlierRatio >= geo.ratioThr && geo.coverage >= geo.minCov -> {
                updated.copy(
                    hardExcluded = true, status = "hard_excluded",
                    dMmr = min(1.0, geo.globalSsim ?: 0.7),
                )
            }
            geo.globalSsim != null && geo.globalSsim >= 0.97 && geo.coverage >= geo.minCov -> {
                updated.copy(
                    hardExcluded = true, status = "hard_excluded",
                    dMmr = min(1.0, geo.globalSsim),
                )
            }
            geo.globalSsim != null -> {
                if (geo.globalSsim >= 0.80) {
                    updated.copy(status = "soft_similar", dMmr = 0.2 + 0.8 * geo.globalSsim)
                } else {
                    updated.copy(status = "distinct", dMmr = 0.0)
                }
            }
            else -> {
                updated.copy(status = "unknown_low_confidence", dMmr = 0.3)
            }
        }
    }

    // CLIP 路：余弦相似度 + HDBSCAN 同簇
    private fun runClipPath(
        a: ImageItem, b: ImageItem,
        dt: Double,
        embA: DoubleArray, embB: DoubleArray,
        clusterA: Int, clusterB: Int,
    ): PairResult {
        val pr = PairResult(idA = a.id, idB = b.id, timeDeltaS = dt)
        if (dt > narrativeWindowS) {
            return pr.copy(status = "distinct", dMmr = 0.0)
        }
        val cos = cosineSimilarity(embA, embB)
        val sameCluster = clusterA != -1 && clusterB != -1 && clusterA == clusterB
        val sources = mutableListOf<String>()
        if (sameCluster) sources.add("clip_cluster")
        else if (cos >= 0.90) sources.add("clip_cosine_high")
        else if (cos >= 0.82) sources.add("clip_cosine_low")

        return pr.copy(
            clipCosine = cos,
            hdbscanSameCluster = sameCluster,
            recallSources = sources,
            similarScene = sameCluster || cos >= 0.82,
        ).let {
            when {
                sameCluster -> it.copy(
                    status = "soft_similar", dMmr = 0.5 + 0.5 * min(1.0, cos),
                )
                cos >= 0.90 -> it.copy(
                    status = "soft_similar", dMmr = 0.4 + 0.6 * cos,
                )
                cos >= 0.82 -> it.copy(
                    status = "soft_similar_low", dMmr = 0.25,
                )
                else -> it.copy(status = "distinct", dMmr = 0.0)
            }
        }
    }

    // 融合：hard_excluded 优先 → similar_scene 补充 → distinct 兜底
    private fun mergePair(orbPr: PairResult, clipPr: PairResult): PairResult {
        val sources = (orbPr.recallSources + clipPr.recallSources).distinct()
        val maxD = maxOf(orbPr.dMmr, clipPr.dMmr)

        val base = PairResult(
            idA = orbPr.idA, idB = orbPr.idB,
            timeDeltaS = orbPr.timeDeltaS,
            pdqHamming = orbPr.pdqHamming,
            orbInliers = orbPr.orbInliers,
            orbCoverage = orbPr.orbCoverage,
            globalSsim = orbPr.globalSsim,
            clipCosine = clipPr.clipCosine,
            hdbscanSameCluster = clipPr.similarScene,
            recallSources = sources,
        )

        return when {
            orbPr.hardExcluded -> base.copy(
                hardExcluded = true, status = "hard_excluded", dMmr = maxD,
            )
            orbPr.status == "unknown_low_confidence" && clipPr.similarScene -> base.copy(
                similarScene = true, status = "similar_scene", dMmr = maxD,
            )
            orbPr.status == "unknown_low_confidence" -> base.copy(
                status = "unknown_low_confidence", dMmr = orbPr.dMmr,
            )
            clipPr.similarScene -> base.copy(
                similarScene = true, status = "similar_scene", dMmr = maxD,
            )
            else -> base.copy(
                status = if (orbPr.status != "distinct") orbPr.status else clipPr.status,
                dMmr = maxD,
            )
        }
    }
}
