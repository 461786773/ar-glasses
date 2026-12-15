package com.biai.glasses.dedup

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.sqrt

/**
 * CLIP 图像特征编码器。
 */
interface ClipEmbedder {
    /** 输入 RGB Mat，输出 L2-normalized 特征向量。 */
    fun embed(rgb: Mat): DoubleArray
}

/**
 * Fallback 编码器：颜色均值 + Sobel 方向梯度直方图（15 维）。
 * 无 ONNX 依赖，纯 OpenCV 实现。
 */
class FallbackClipEmbedder : ClipEmbedder {
    override fun embed(rgb: Mat): DoubleArray {
        val gray = Mat()
        Imgproc.cvtColor(rgb, gray, Imgproc.COLOR_RGB2GRAY)

        val meanScalar = Core.mean(rgb)
        val meanRgb = doubleArrayOf(
            meanScalar.`val`[0] / 255.0,
            meanScalar.`val`[1] / 255.0,
            meanScalar.`val`[2] / 255.0,
        )

        val gx = Mat(); val gy = Mat()
        Imgproc.Sobel(gray, gx, CvType.CV_32F, 1, 0, 3)
        Imgproc.Sobel(gray, gy, CvType.CV_32F, 0, 1, 3)

        val h = gx.rows(); val w = gx.cols()
        val gxData = FloatArray(h * w); val gyData = FloatArray(h * w)
        gx.get(0, 0, gxData); gy.get(0, 0, gyData)

        val bins = 12
        val hist = DoubleArray(bins)
        for (i in gxData.indices) {
            val dx = gxData[i].toDouble(); val dy = gyData[i].toDouble()
            val mag = sqrt(dx * dx + dy * dy)
            if (mag < 1e-6) continue
            val ang = kotlin.math.atan2(dy, dx)
            val binIdx = ((ang + Math.PI) / (2.0 * Math.PI) * bins).toInt().coerceIn(0, bins - 1)
            hist[binIdx] += mag
        }
        val histSum = hist.sum() + 1e-6

        val v = DoubleArray(meanRgb.size + hist.size)
        meanRgb.copyInto(v, endIndex = 3)
        for (i in hist.indices) v[3 + i] = hist[i] / histSum

        val norm = sqrt(v.map { it * it }.sum() + 1e-6)
        for (i in v.indices) v[i] /= norm

        gx.release(); gy.release(); gray.release()
        return v
    }
}

/**
 * 真实 CLIP ViT-B/32 ONNX 编码器。
 * 通过 ONNX Runtime Android 推理，支持 NNAPI delegate。
 *
 * @param onnxAssetPath assets 目录下 ONNX 文件路径
 * @param useNnapi 是否启用 NNAPI delegate
 */
class OnnxClipEmbedder(
    private val onnxAssetPath: String = "clip_vit_b32_laion2b.onnx",
    private val useNnapi: Boolean = true,
) : ClipEmbedder {

    private var session: Any? = null
    private var inputName: String? = null
    private var useFallback = false
    private val fallback = FallbackClipEmbedder()

    private fun ensureSession() {
        if (session != null || useFallback) return

        try {
            val envClass = Class.forName("ai.onnxruntime.OrtEnvironment")
            val sessionClass = Class.forName("ai.onnxruntime.OrtSession")
            val optsClass = Class.forName("ai.onnxruntime.OrtSession\$SessionOptions")

            val env = envClass.getMethod("getEnvironment").invoke(null)
            val opts = optsClass.getConstructor().newInstance()

            val optLevelField = optsClass.getField("OptLevel")
            val optLevelType = optLevelField.type as Class<*>
            val allOpt = optLevelType.enumConstants.find { (it as Any).toString() == "ALL_OPT" }
            if (allOpt != null) {
                optsClass.getMethod("setOptimizationLevel", allOpt.javaClass).invoke(opts, allOpt)
            }

            if (useNnapi) {
                try { optsClass.getMethod("addNnapi").invoke(opts) } catch (_: Exception) {}
            }

            val context = getAndroidContext()
            val assetStream = context?.assets?.open(onnxAssetPath)
            val bytes = assetStream?.readBytes()
            assetStream?.close()

            if (bytes != null) {
                val sessionMethod = envClass.getMethod("createSession", ByteArray::class.java, optsClass)
                session = sessionMethod.invoke(env, bytes, opts)

                val inputInfoMap = sessionClass.getMethod("getInputInfo").invoke(session) as Map<*, *>
                inputName = inputInfoMap.keys.firstOrNull() as? String
                return
            }
        } catch (_: Throwable) {}

        useFallback = true
    }

    private fun getAndroidContext(): android.content.Context? {
        return try {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val currentActivityThread = activityThreadClass.getMethod("currentActivityThread").invoke(null)
            val getApplication = activityThreadClass.getMethod("getApplication")
            getApplication.invoke(currentActivityThread) as? android.content.Context
        } catch (_: Throwable) { null }
    }

    override fun embed(rgb: Mat): DoubleArray {
        ensureSession()
        if (useFallback || session == null) return fallback.embed(rgb)

        try {
            val resized = Mat()
            Imgproc.resize(rgb, resized, org.opencv.core.Size(224.0, 224.0), 0.0, 0.0, Imgproc.INTER_LINEAR)

            val floatMat = Mat()
            resized.convertTo(floatMat, CvType.CV_32F, 1.0 / 127.5, -1.0)
            resized.release()

            val inputArray = FloatArray(1 * 3 * 224 * 224)
            floatMat.get(0, 0, inputArray)
            floatMat.release()

            val sessionClass = Class.forName("ai.onnxruntime.OrtSession")
            val tensorClass = Class.forName("ai.onnxruntime.OnnxTensor")
            val envClass = Class.forName("ai.onnxruntime.OrtEnvironment")

            val env = envClass.getMethod("getEnvironment").invoke(null)
            val tensorCtor = tensorClass.getConstructor(envClass, Any::class.java, Array::class.java)
            val shape = longArrayOf(1L, 3L, 224L, 224L)
            val tensor = tensorCtor.newInstance(env, inputArray, shape)

            val runMethod = sessionClass.getMethod("run", Map::class.java, Array::class.java)
            val inputs = mapOf(inputName!! to tensor)
            val outputs = runMethod.invoke(session, inputs, arrayOf<Any>()) as List<*>

            val featureTensor = outputs.firstOrNull() ?: return fallback.embed(rgb)
            val featureValue = featureTensor.javaClass.getMethod("getValue").invoke(featureTensor)
            val flatArray = (featureValue as? Any)?.let { extractFloatArray(it) }
            if (flatArray == null || flatArray.size < 100) return fallback.embed(rgb)

            val norm = sqrt(flatArray.map { it * it }.sum() + 1e-6)
            return flatArray.map { it / norm }.toDoubleArray()
        } catch (_: Throwable) {
            return fallback.embed(rgb)
        }
    }

    private fun extractFloatArray(value: Any): FloatArray? {
        return when (value) {
            is FloatArray -> value
            is Array<*> -> {
                val first = value.firstOrNull() ?: return null
                extractFloatArray(first)
            }
            else -> null
        }
    }
}

/** 两个向量的余弦相似度。 */
fun cosineSimilarity(a: DoubleArray, b: DoubleArray): Double {
    val n = minOf(a.size, b.size)
    if (n == 0) return 0.0
    var dot = 0.0; var na = 0.0; var nb = 0.0
    for (i in 0 until n) {
        dot += a[i] * b[i]
        na += a[i] * a[i]
        nb += b[i] * b[i]
    }
    return dot / (sqrt(na) * sqrt(nb) + 1e-9)
}
