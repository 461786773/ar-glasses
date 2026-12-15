package com.goolton.g520.phone.data

import android.content.Context
import android.util.Log
import com.goolton.g520.core.eeg.EegSession
import com.goolton.g520.core.highlight.HighlightSettings
import com.goolton.g520.core.link.LinkRepository
import com.goolton.g520.core.media.PhotoRepository
import com.goolton.g520.core.qc.BitmapQcImageSource
import com.goolton.g520.phone.BuildConfig
import com.goolton.g520.phone.cast.CastRepository
import com.goolton.g520.qc.QcImageSource
import com.goolton.g520.qc.QcPipeline

/**
 * 进程级单例（§5.5）。Activity 只订阅这里的 StateFlow，不自己 new 仓库。
 */
class AppContainer(context: Context) {

    val link = LinkRepository(context)

    /**
     * 眼镜画面接收（首页「眼镜模式」入口）。
     *
     * 只有进入页面并拿到 Surface 才会下发 `cast_start`，不在 App 启动时建流；
     * 与 BLE 链路是两个独立连接，互不阻塞。
     */
    val cast = CastRepository(context, link)

    /** 录制清单与导入（数据回放），扫描有 IO，调用方需放到后台线程。 */
    val recordings = com.goolton.g520.core.eeg.EegRecordingStore(context)

    val eeg = EegSession(context, link).apply {
        // 采集落盘目录与回放清单目录一致：
        // 采完的记录会直接出现在「数据回放」的选择列表里，无需搬文件。
        recordingDir = recordings.dir()
    }

    val photos = PhotoRepository(
        context = context,
        link = link,
        // D5：生产只下 EEG_ 前缀，debug 全下
        onlyEegPrefix = !BuildConfig.DEBUG
    )

    /**
     * 高光页的算法设置（去重窗口、日界时区）。
     *
     * 日期区间由用户在页面上选择，不在这里配置。
     */
    val highlightSettings = HighlightSettings()

    /**
     * 高光页的质检流水线。
     *
     * 模型由 [HighlightQcModels] 决定：优先 ONNX（`assets/models` 下的模型文件），
     * 缺文件或 ORT 加载失败时自动退回纯 Kotlin 的
     * [com.goolton.g520.qc.model.ClassicalQualityModel] + [com.goolton.g520.qc.cluster.DctThumbnailEncoder]。
     * 两条路各自带匹配的阈值（尤其是 `cosThr`），流水线本身不感知差异。
     *
     * 惰性创建：ORT 建会话要读 10MB 并解析计算图，不能放在 Application 启动路径上。
     * 首次访问发生在 `HighlightActivity` 的后台协程里，不会卡主线程。
     */
    val qcPipeline: QcPipeline by lazy {
        val qcModels = HighlightQcModels(context).bundle
        QcPipeline(
            model = qcModels.model,
            encoder = qcModels.encoder,
            config = qcModels.config,
        )
    }

    /**
     * 提前把模型装配好（建 ORT 会话 + 跑一次空推理）。
     *
     * **不减少总工作量，只是把它挪出用户的关键路径**：
     * 装配发生在 App 启动后的后台线程，等用户真的点「开始筛选」时
     * 会话已经就绪，省掉「进高光页 → 点筛选 → 干等 1 秒」的停顿。
     *
     * 必须由调用方放到后台线程：读 10MB assets + 解析计算图是阻塞 IO/CPU。
     * 失败无所谓——`qcPipeline` 自己会降级，这里只记录原因。
     */
    fun warmUpQc() {
        val t0 = System.currentTimeMillis()
        runCatching { qcPipeline.warmUp() }
            .onSuccess {
                if (BuildConfig.DEBUG) {
                    Log.i(TAG_QC, "模型装配+预热完成，耗时 ${System.currentTimeMillis() - t0}ms")
                }
            }
            .onFailure {
                Log.w(TAG_QC, "模型预热失败（不影响使用）：${it.message}")
            }
    }

    /** 质检用的解码器：BitmapFactory 降采样 + EXIF 转正 + 缩到长边 800。 */
    val qcImageSource: QcImageSource = BitmapQcImageSource()

    private companion object {
        /** 与 `HighlightQcModels` 共用同一个 tag，方便一条 logcat 过滤到底。 */
        const val TAG_QC = "HighlightQc"
    }
}
