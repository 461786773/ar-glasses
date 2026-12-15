package com.goolton.g520.qc.model

import com.goolton.g520.qc.ImageOps
import com.goolton.g520.qc.RgbImage
import kotlin.math.exp

/**
 * 质量三分类模型的统一接口。
 *
 * 生产实现：[OrtQualityModel]（ONNX Runtime，反射加载）。
 * 单测实现：测试目录里的假模型，直接返回给定概率。
 */
interface QualityModel {
    /** 输出类别数，D 方案固定为 3。 */
    val classCount: Int

    /**
     * 是否真的需要像素张量。
     *
     * [ClassicalQualityModel] 只用 17 维指标算排序分，把 800×600 缩到 192×192 再归一化
     * 纯属浪费（114 张实测约 0.6 s）；置 false 后管线不再构造 `chw`。
     */
    val needsPixels: Boolean get() = true

    /** 用于缓存指纹的模型描述，例如 `"D:quality_d.onnx:int8"`。 */
    val description: String

    /** 批量推理，返回每张图的 `[p_sharp, p_mid, p_blur]`。 */
    fun predict(inputs: List<ModelInput>): List<FloatArray>

    fun close() {}
}

/** 一张图的模型输入：192x192 归一化后的 CHW + 原始 17 维指标。 */
data class ModelInput(
    val chw: FloatArray,
    val metrics: FloatArray,
)

object Softmax {
    fun apply(logits: FloatArray): FloatArray {
        if (logits.isEmpty()) return logits
        var max = logits[0]
        for (v in logits) if (v > max) max = v
        val out = FloatArray(logits.size)
        var sum = 0.0
        for (i in logits.indices) {
            val e = exp((logits[i] - max).toDouble())
            out[i] = e.toFloat()
            sum += e
        }
        if (sum <= 0.0) {
            out.fill(1f / logits.size)
        } else {
            for (i in out.indices) out[i] = (out[i] / sum).toFloat()
        }
        return out
    }
}

/**
 * 模型输入张量构造，逐行对齐 `classify.py::predict`：
 * 解码 → 长边 800 → `resize(192,192, INTER_AREA)` → RGB/255 → ImageNet 归一化 → CHW。
 */
object TensorPrep {    val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
    val STD = floatArrayOf(0.229f, 0.224f, 0.225f)

    fun toChw(img: RgbImage, size: Int): FloatArray {
        val resized = if (img.width == size && img.height == size) img else ImageOps.resizeRgb(img, size, size)
        val out = FloatArray(3 * size * size)
        val px = resized.pixels
        val plane = size * size
        for (i in 0 until plane) {
            for (c in 0 until 3) {
                val v = (px[i * 3 + c].toInt() and 0xFF) / 255f
                out[c * plane + i] = (v - MEAN[c]) / STD[c]
            }
        }
        return out
    }

    fun buildInput(
        img: RgbImage,
        metrics: FloatArray,
        size: Int,
        withPixels: Boolean = true,
    ): ModelInput = ModelInput(if (withPixels) toChw(img, size) else EMPTY, metrics)

    private val EMPTY = FloatArray(0)
}
