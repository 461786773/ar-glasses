package com.goolton.g520.qc.cluster

import com.goolton.g520.qc.EncodeInput
import com.goolton.g520.qc.EventEncoder
import com.goolton.g520.qc.ImageOps
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * 无权重版本的「事件嵌入」：缩略图低频 DCT 描述子。
 *
 * ## 为什么可以替换 MobileNetV3
 *
 * `EventEncoder` 的契约只有一条：**外观相似的两张图，向量余弦距离要小**。
 * 事件聚类的目的本来是「同一次拍照动作里的连拍归为一组」，而连拍之间画面几乎相同，
 * 根本用不到语义特征。8×8 的低频 DCT 恰好描述「大块明暗结构」，对这种场景足够，
 * 而且比神经网络更适合这个任务：**对亮度整体变化、轻微抖动不敏感**。
 *
 * ## 描述子的构造
 *
 * ```
 * 长边 800 RGB → 灰度 → 32×32（INTER_AREA）→ 减均值
 *   → 2D DCT-II → 取左上 8×8 共 64 个系数 → 丢掉直流 (0,0) → 63 维 → L2 归一化
 * ```
 *
 * 丢掉直流有两点必要：直流量就是平均亮度，保留它会让「同一场景但曝光不同」的
 * 两图距离变大；而且归一化后余弦距离只与结构有关。
 *
 * ## 它的边界
 *
 * 描述子只认「结构」，不认语义。同一片天空下的两张**不同**照片可能被并到一组；
 * 反过来同一物体换了角度则可能分开。这与 MobileNet 嵌入的行为差异是**已知且刻意接受**
 * 的：本模块要的是「连拍去重」，不是「相似图检索」。
 */
class DctThumbnailEncoder(
    private val thumbSize: Int = 32,
    private val block: Int = 8,
) : EventEncoder {

    init {
        require(thumbSize >= block) { "缩略图($thumbSize)不能小于 DCT 块($block)" }
        require(block >= 2) { "block 至少为 2" }
    }

    /** 描述子维度：block × block − 1（去掉直流）。 */
    val dimension: Int = block * block - 1

    /** 预算好的 DCT 基：[block][thumbSize]。 */
    private val basis: Array<DoubleArray> = Array(block) { u ->
        val scale = if (u == 0) sqrt(1.0 / thumbSize) else sqrt(2.0 / thumbSize)
        DoubleArray(thumbSize) { x ->
            scale * cos(PI * u * (2 * x + 1) / (2.0 * thumbSize))
        }
    }

    override fun encodeBatch(items: List<EncodeInput>): List<FloatArray> = items.map { encode(it.image) }

    fun encode(image: com.goolton.g520.qc.RgbImage): FloatArray {
        val gray = ImageOps.resizeGray(
            ImageOps.rgbToGray(image),
            thumbSize,
            thumbSize,
        )
        val out = FloatArray(dimension)

        // 先按行做一维 DCT，只保留前 block 个 u，得到 tmp[y][u]
        val tmp = Array(thumbSize) { DoubleArray(block) }
        for (y in 0 until thumbSize) {
            var rowMean = 0.0
            for (x in 0 until thumbSize) rowMean += gray.at(x, y)
            rowMean /= thumbSize
            for (u in 0 until block) {
                val bu = basis[u]
                var acc = 0.0
                for (x in 0 until thumbSize) acc += (gray.at(x, y) - rowMean) * bu[x]
                tmp[y][u] = acc
            }
        }

        // 再按列做一维 DCT，取 v < block；跳过 (0,0)
        var norm = 0.0
        for (v in 0 until block) {
            val bv = basis[v]
            for (u in 0 until block) {
                if (u == 0 && v == 0) continue
                var acc = 0.0
                for (y in 0 until thumbSize) acc += tmp[y][u] * bv[y]
                val idx = (v * block + u) - 1
                out[idx] = acc.toFloat()
                norm += acc * acc
            }
        }

        // L2 归一化；纯色图的 AC 全为 0，此时返回零向量，
        // Agglomerative 的 normalize 会原样返回、余弦距离=1，自然独立成组。
        if (norm <= 1e-12) return out
        val inv = (1.0 / sqrt(norm)).toFloat()
        for (i in out.indices) out[i] *= inv
        return out
    }
}
