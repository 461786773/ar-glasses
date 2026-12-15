package com.goolton.g520.phone.data

import android.content.Context
import android.util.Log
import com.goolton.g520.qc.EventEncoder
import com.goolton.g520.qc.QcConfig
import com.goolton.g520.qc.cluster.DctThumbnailEncoder
import com.goolton.g520.qc.model.ClassicalQualityModel
import com.goolton.g520.qc.model.OrtEventEncoder
import com.goolton.g520.qc.model.OrtQualityModel
import com.goolton.g520.qc.model.QualityModel
import org.json.JSONObject

/**
 * 质检模型的装配与降级。
 *
 * 两条路，按可用性自动选择：
 *
 * | | 质量模型 | 事件编码 | 适用 |
 * | --- | --- | --- | --- |
 * | 神经（首选）| `OrtQualityModel` + `quality_d.onnx` | `OrtEventEncoder` + `embed/event_head.onnx` | 正常安装包 |
 * | 经典（兜底）| `ClassicalQualityModel` | `DctThumbnailEncoder` | 模型缺失 / ORT 加载失败 |
 *
 * 为什么要有兜底：模型文件是 assets 里的 10MB 二进制，构建配置（`noCompress`）改错、
 * 某个 ABI 上 ORT 加载失败、或将来裁剪安装包时漏了文件，都会让「高光时刻」整页不可用。
 * 这类失败必须在运行时降级成「结果稍差但能用」，而不是崩溃或空白。
 *
 * 两条路的 [QcConfig] **不同**，尤其是 `cosThr`：0.54 是按 MobileNetV3 嵌入校准的，
 * 0.65 是按 DCT 描述子校准的。混用会让聚类组数明显偏离（详见 `QcConfig.classicalOnly`）。
 */
class HighlightQcModels(context: Context) {

    /**
     * @param model 质量三分类模型
     * @param encoder 事件编码器
     * @param config 与该模型匹配的阈值组合
     * @param source 实际生效的实现，仅用于日志和排查
     */
    data class Bundle(
        val model: QualityModel,
        val encoder: EventEncoder,
        val config: QcConfig,
        val source: String,
    )

    private val appContext = context.applicationContext

    /**
     * 惰性加载：ORT 建会话要读 10MB 并解析图结构，不能放在页面启动的构造里。
     * 调用方（`AppContainer.qcPipeline`）本身也是惰性的，首帧不会被拖慢。
     */
    val bundle: Bundle by lazy { load() }

    private fun load(): Bundle {
        val t0 = System.currentTimeMillis()
        val neural = runCatching { neural() }
        val cost = System.currentTimeMillis() - t0
        neural.exceptionOrNull()?.let {
            Log.w(TAG, "神经模型不可用（耗时 ${cost}ms），降级为纯 Kotlin 实现：${it.message}", it)
        }
        return neural.getOrNull()?.also {
            Log.i(TAG, "模型装配完成：${it.source}，耗时 ${cost}ms")
        } ?: classical()
    }

    private fun classical(): Bundle = Bundle(
        model = ClassicalQualityModel(),
        encoder = DctThumbnailEncoder(),
        config = QcConfig.classicalOnly(),
        source = "classical",
    )

    /**
     * 加载 ONNX 路径。
     *
     * 任何一个文件缺失都视为「模型未就位」整体降级，而不是只换一半：
     * 混用神经质量分和 DCT 聚类会让阈值语义错位，比直接降级更难排查。
     */
    private fun neural(): Bundle {
        val params = readParams()
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)

        val qualityBytes = readAsset(QUALITY)
        val embedBytes = readAsset(EMBED)
        // 事件头是可选的：导出脚本在 event_head.pth 缺失时会跳过，此时直接用 576 维嵌入聚类
        val headBytes = runCatching { readAsset(HEAD) }.getOrNull()

        val quality = OrtQualityModel.load(
            modelBytes = qualityBytes,
            threads = threads,
            inputSize = params.qualitySize,
            applySoftmax = false, // 导出图内部已做 softmax
            description = "D:$QUALITY",
        )

        val encoder = try {
            OrtEventEncoder(
                embedModelBytes = embedBytes,
                headModelBytes = headBytes,
                inputSize = params.embedSize,
                threads = threads,
                description = EMBED,
            )
        } catch (e: Throwable) {
            // 质量模型已建好会话，这里失败必须回收，否则空跑一次就漏一份 native 内存
            quality.close()
            throw e
        }

        Log.i(
            TAG,
            "已启用 ONNX 模型：quality=${params.qualitySize}px embed=${params.embedSize}px " +
                "head=${if (headBytes == null) "无" else "有"} cosThr=${params.cosThr}",
        )

        return Bundle(
            model = quality,
            encoder = encoder,
            config = QcConfig(cosThr = params.cosThr),
            source = "onnx",
        )
    }

    // ------------------------------------------------------------------ 资源

    private class Params(
        val qualitySize: Int,
        val embedSize: Int,
        val cosThr: Float,
    )

    /**
     * 读 `qc_params.json` 里的尺寸与聚类阈值。
     *
     * 阈值**不硬编码在代码里**：它和导出的权重是一起生成的（`export_onnx.py`），
     * 硬编码会让「换了模型忘了改阈值」变成静默错误——聚类组数变了，但没有任何报错。
     * 文件缺失或字段不全时退回默认值，保证仍能启动。
     */
    private fun readParams(): Params {
        val fallback = Params(
            qualitySize = QcConfig().modelInputSize,
            embedSize = EMBED_SIZE,
            cosThr = QcConfig().cosThr,
        )
        val text = runCatching { readAssetText(PARAMS) }.getOrNull() ?: return fallback
        return runCatching {
            val root = JSONObject(text)
            val sizes = root.optJSONObject("sizes")
            val cluster = root.optJSONObject("cluster")
            Params(
                qualitySize = sizes?.optInt("quality", fallback.qualitySize) ?: fallback.qualitySize,
                embedSize = sizes?.optInt("embed", fallback.embedSize) ?: fallback.embedSize,
                cosThr = cluster?.optDouble("cos_thr", fallback.cosThr.toDouble())
                    ?.toFloat() ?: fallback.cosThr,
            )
        }.getOrElse {
            Log.w(TAG, "qc_params.json 解析失败，使用默认参数：${it.message}")
            fallback
        }
    }

    private fun readAsset(name: String): ByteArray =
        appContext.assets.open("$DIR/$name").use { it.readBytes() }

    private fun readAssetText(name: String): String =
        appContext.assets.open("$DIR/$name").use { it.readBytes().decodeToString() }

    private companion object {
        const val TAG = "HighlightQc"
        const val DIR = "models"
        const val QUALITY = "quality_d.onnx"
        const val EMBED = "embed.onnx"
        const val HEAD = "event_head.onnx"
        const val PARAMS = "qc_params.json"

        /** 与 `cluster.py` / `export_onnx.py` 的 224 一致；json 缺失时的兜底。 */
        const val EMBED_SIZE = 224
    }
}
