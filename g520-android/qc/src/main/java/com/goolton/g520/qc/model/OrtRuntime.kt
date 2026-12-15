package com.goolton.g520.qc.model

import com.goolton.g520.qc.EncodeInput
import com.goolton.g520.qc.EventEncoder
import com.goolton.g520.qc.ImageOps
import com.goolton.g520.qc.QcMetricRow
import java.lang.reflect.Method
import java.nio.FloatBuffer

/**
 * ONNX Runtime 的反射封装。
 *
 * 为什么用反射而不是编译期依赖：与 `android-src` 的 `ClipEmbedder` 保持一致，
 * 宿主未引入 ORT 时本模块也能编译、能跑单测；只有真正调用模型时才要求运行时存在
 * `ai.onnxruntime:onnxruntime-android`。
 */
internal class OrtSessionRunner private constructor(
    private val env: Any,
    private val session: Any,
    private val tensorClass: Class<*>,
    private val makeTensor: Method,
    private val runMethod: Method,
    private val resultGet: Method,
    private val onnxGetValue: Method,
    private val description: String,
) {

    /** 单输入单输出推理，返回展平后的 float 数组。 */
    fun runSingle(
        inputName: String,
        shape: LongArray,
        data: FloatArray,
    ): FloatArray {
        val tensor = makeTensor.invoke(null, env, FloatBuffer.wrap(data), shape)
            ?: error("创建输入张量失败：$description")
        var result: Any? = null
        try {
            val inputs = HashMap<String, Any>(2)
            inputs[inputName] = tensor
            result = invokeRun(inputs)
            return readOutput(result)
        } finally {
            closeQuietly(tensor)
            closeQuietly(result)
        }
    }

    /** 双输入单输出推理（D 方案：图像 + 17 维指标）。 */
    fun runPair(
        nameA: String,
        shapeA: LongArray,
        dataA: FloatArray,
        nameB: String,
        shapeB: LongArray,
        dataB: FloatArray,
    ): FloatArray {
        val ta = makeTensor.invoke(null, env, FloatBuffer.wrap(dataA), shapeA)
        val tb = makeTensor.invoke(null, env, FloatBuffer.wrap(dataB), shapeB)
        var result: Any? = null
        try {
            val inputs = HashMap<String, Any>(4)
            inputs[nameA] = ta!!
            inputs[nameB] = tb!!
            result = invokeRun(inputs)
            return readOutput(result)
        } finally {
            closeQuietly(ta)
            closeQuietly(tb)
            closeQuietly(result)
        }
    }

    fun close() {
        closeQuietly(session)
    }

    private fun invokeRun(inputs: Map<String, Any>): Any {
        return runMethod.invoke(session, inputs)
            ?: error("ONNX 推理返回 null：$description")
    }

    private fun readOutput(result: Any): FloatArray {
        val value = resultGet.invoke(result, 0)
            ?: error("ONNX 输出为空：$description")
        val raw = onnxGetValue.invoke(value)
            ?: error("ONNX 输出无法读取：$description")
        val out = ArrayList<Float>(16)
        flatten(raw, out)
        return out.toFloatArray()
    }

    private fun flatten(value: Any?, out: MutableList<Float>) {
        when (value) {
            is FloatArray -> for (v in value) out.add(v)
            is DoubleArray -> for (v in value) out.add(v.toFloat())
            is Array<*> -> for (v in value) flatten(v, out)
            is Float -> out.add(value)
            else -> error("不支持的 ONNX 输出类型：${value?.javaClass?.name ?: "null"}（$description）")
        }
    }

    private fun closeQuietly(target: Any?) {
        if (target == null) return
        runCatching { target.javaClass.getMethod("close").invoke(target) }
    }

    companion object {
        /**
         * @throws IllegalStateException 未引入 ORT 或模型加载失败
         */
        fun load(modelBytes: ByteArray, threads: Int, description: String): OrtSessionRunner {
            val envClass = try {
                Class.forName("ai.onnxruntime.OrtEnvironment")
            } catch (e: ClassNotFoundException) {
                throw IllegalStateException(
                    "未引入 ONNX Runtime，请在宿主模块添加 " +
                        "`implementation(\"com.microsoft.onnxruntime:onnxruntime-android:1.17.0\")`",
                    e,
                )
            }
            val tensorClass = Class.forName("ai.onnxruntime.OnnxTensor")
            val sessionClass = Class.forName("ai.onnxruntime.OrtSession")
            val optionsClass = Class.forName("ai.onnxruntime.OrtSession\$SessionOptions")
            val onnxValueClass = Class.forName("ai.onnxruntime.OnnxValue")

            val env = envClass.getMethod("getEnvironment").invoke(null)
            val options = optionsClass.getConstructor().newInstance()
            runCatching {
                optionsClass.getMethod("setIntraOpNumThreads", Int::class.javaPrimitiveType!!)
                    .invoke(options, threads)
            }
            // 1.10 起 OrtSession 的构造器是包内可见的，唯一公开入口是
            // `OrtEnvironment.createSession(byte[], SessionOptions)`。
            // 早期版本可以直接 new，但那需要 OrtAllocator（同样是包内可见），
            // 反射拿不到，所以这里只走 createSession。
            val createSession = envClass.getMethod(
                "createSession",
                ByteArray::class.java,
                optionsClass,
            )
            val session = createSession.invoke(env, modelBytes, options)
                ?: error("创建 ONNX 会话失败：$description")

            val makeTensor = tensorClass.getMethod(
                "createTensor",
                envClass,
                FloatBuffer::class.java,
                LongArray::class.java,
            )
            val runMethod = sessionClass.getMethod("run", Map::class.java)
            val resultGet = Class.forName("ai.onnxruntime.OrtSession\$Result")
                .getMethod("get", Int::class.javaPrimitiveType!!)
            val onnxGetValue = onnxValueClass.getMethod("getValue")

            return OrtSessionRunner(
                env = env!!,
                session = session,
                tensorClass = tensorClass,
                makeTensor = makeTensor,
                runMethod = runMethod,
                resultGet = resultGet,
                onnxGetValue = onnxGetValue,
                description = description,
            )
        }
    }
}

/**
 * D 方案质量模型（双分支残差：CNN logits + gate × MetricMLP(17)）。
 *
 * 输入名默认 `images` / `metrics`，与 `photo_qc_D/tools/export_onnx.py` 的导出脚本一致。
 * 指标预处理（log1p → z-score → clip[-8,8]）在导出图内部完成，此处只传**原始 17 维**。
 */
class OrtQualityModel private constructor(
    private val runner: OrtSessionRunner,
    private val imageInput: String,
    private val metricsInput: String,
    private val inputSize: Int,
    private val applySoftmax: Boolean,
    override val description: String,
) : QualityModel {

    override val classCount: Int = 3

    override fun predict(inputs: List<ModelInput>): List<FloatArray> = inputs.map { input ->
        val raw = runner.runPair(
            nameA = imageInput,
            shapeA = longArrayOf(1, 3, inputSize.toLong(), inputSize.toLong()),
            dataA = input.chw,
            nameB = metricsInput,
            shapeB = longArrayOf(1, QcMetricRow.METRIC_KEYS.size.toLong()),
            dataB = input.metrics,
        )
        val probs = if (applySoftmax) Softmax.apply(raw) else raw
        require(probs.size >= classCount) {
            "模型输出维度 ${probs.size} 小于 $classCount：$description"
        }
        probs.copyOf(classCount)
    }

    override fun close() = runner.close()

    companion object {
        /**
         * @param modelBytes `quality_d.onnx` 的字节内容
         * @param applySoftmax 导出图是否只输出 logits（推荐导出 softmax 后的概率，传 false）
         */
        fun load(
            modelBytes: ByteArray,
            threads: Int = 4,
            imageInput: String = "images",
            metricsInput: String = "metrics",
            inputSize: Int = 192,
            applySoftmax: Boolean = false,
            description: String = "D:quality_d.onnx",
        ): OrtQualityModel {
            val runner = OrtSessionRunner.load(modelBytes, threads, description)
            return OrtQualityModel(
                runner = runner,
                imageInput = imageInput,
                metricsInput = metricsInput,
                inputSize = inputSize,
                applySoftmax = applySoftmax,
                description = description,
            )
        }
    }
}

/**
 * 事件编码器：MobileNetV3-Small 576 维嵌入（+ 可选 event_head 投影到 128 维）。
 *
 * 与 `cluster.py` 一致：嵌入与投影结果都做 L2 归一化，聚类用余弦距离。
 * 输入 224x224 直接取自已解码的 800 长边图（Python 是从 1/4 解码图直接缩，
 * 两者只差一次重采样，对相对相似度影响可忽略）。
 */
class OrtEventEncoder(
    embedModelBytes: ByteArray,
    headModelBytes: ByteArray? = null,
    private val inputName: String = "images",
    private val headInputName: String = "embedding",
    threads: Int = 4,
    private val inputSize: Int = 224,
    private val description: String = "embed.onnx",
) : EventEncoder {

    private val embedRunner = OrtSessionRunner.load(embedModelBytes, threads, description)
    private val headRunner = headModelBytes?.let {
        OrtSessionRunner.load(it, threads, "event_head.onnx")
    }

    override fun encodeBatch(items: List<EncodeInput>): List<FloatArray> {
        return items.map { item ->
            val img = item.image
            val resized = if (img.width == inputSize && img.height == inputSize) {
                img
            } else {
                ImageOps.resizeRgb(img, inputSize, inputSize)
            }
            val chw = TensorPrep.toChw(resized, inputSize)
            var vec = normalize(
                embedRunner.runSingle(
                    inputName,
                    longArrayOf(1, 3, inputSize.toLong(), inputSize.toLong()),
                    chw,
                ),
            )
            headRunner?.let { head ->
                vec = normalize(
                    head.runSingle(
                        headInputName,
                        longArrayOf(1, vec.size.toLong()),
                        vec,
                    ),
                )
            }
            vec
        }
    }

    fun close() {
        embedRunner.close()
        headRunner?.close()
    }

    private fun normalize(v: FloatArray): FloatArray {
        var sum = 0.0
        for (x in v) sum += x.toDouble() * x
        val norm = kotlin.math.sqrt(sum)
        if (norm <= 1e-9) return v
        val out = FloatArray(v.size)
        for (i in v.indices) out[i] = (v[i] / norm).toFloat()
        return out
    }
}
