package com.biai.glasses.dedup

/**
 * 单张输入图像。
 *
 * @property id 唯一标识
 * @property rgb RGB 格式 OpenCV Mat
 * @property timeSeconds 拍照时间戳（秒）
 */
data class ImageItem(
    val id: String,
    var rgb: org.opencv.core.Mat,
    val timeSeconds: Double,
)

/**
 * 两图去重/相似判定结果。
 *
 * 状态：
 *   hard_excluded      硬去重（几何稳定 ORB+高 coverage，或 aligned SSIM 极高）
 *   similar_scene      相似场景（CLIP 同簇或 cosine 高）
 *   soft_similar       软相似（ORB 部分召回，aligned SSIM 中等）
 *   unknown_low_conf   低置信度召回
 *   distinct           完全独立
 *
 * dMmr 用于 MMR 选择：越大表示越值得保留。
 */
data class PairResult(
    val idA: String,
    val idB: String,
    val timeDeltaS: Double = 0.0,
    val pdqHamming: Int? = null,
    val orbInliers: Int = 0,
    val orbCoverage: Double = 0.0,
    val globalSsim: Double? = null,
    val clipCosine: Double? = null,
    val hdbscanSameCluster: Boolean = false,
    val hardExcluded: Boolean = false,
    val similarScene: Boolean = false,
    val dMmr: Double = 0.0,
    val recallSources: List<String> = emptyList(),
    val status: String = "distinct",
)
