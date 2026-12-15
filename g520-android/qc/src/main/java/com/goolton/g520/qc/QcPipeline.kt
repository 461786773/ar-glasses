package com.goolton.g520.qc

import com.goolton.g520.qc.cluster.EventGrouper
import com.goolton.g520.qc.metrics.QcMetrics
import com.goolton.g520.qc.model.ModelInput
import com.goolton.g520.qc.model.QualityModel
import com.goolton.g520.qc.model.TensorPrep
import com.goolton.g520.qc.rules.QcRules
import com.goolton.g520.qc.rules.RuleResult
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger

/**
 * 质检 + 事件分组编排：
 *
 * ```
 * 解码 → 17 维指标 → D 模型 → 融合判定 → 只留 keep/review → 嵌入 → 会话切分 → 平均链接聚类
 * ```
 *
 * 与 `photo_qc_D/pipeline.py` 的差异只有两处，且都是刻意的：
 * 1. **不做文件系统/CSV/HTML 输出**，只返回数据对象；
 * 2. **事件聚类前会复用缓存向量**，并带单会话张数与时间跨度护栏。
 *
 * 注意：本类**不认识 emotion**，也不做组内选优；选优在 `:core` 的 `Highlighter` 里，
 * 因为那是产品规则，不是图像算法。
 */
class QcPipeline(
    private val model: QualityModel,
    private val encoder: EventEncoder? = null,
    private val config: QcConfig = QcConfig(),
    private val thresholds: QcThresholds = QcThresholds.photoQcD(),
    private val metrics: QcMetrics = QcMetrics(),
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /**
     * 跑一次真实的空推理，把 ORT 的首次开销提前吃掉。
     *
     * 只建会话不够：ORT 的 kernel 选择、内存池、线程池都是**首次前向**才真正落地，
     * 不做这一下，第一次筛选仍会额外慢一点。输入全零无所谓——目的不是结果。
     *
     * 异常**不在这里吞**：预热是优化不是功能，但失败原因对排查有用
     * （模型与 assets 不匹配、ABI 缺 so 等）。由唯一的调用方
     * `AppContainer.warmUpQc()` 统一捕获并降级。
     *
     * @return 实际耗时毫秒
     */
    fun warmUp(): Long {
        val t0 = clock()
        val size = config.modelInputSize
        val chw = FloatArray(3 * size * size)
        val metricsVec = FloatArray(QcMetricRow.METRIC_KEYS.size)
        model.predict(listOf(ModelInput(chw, metricsVec)))
        encoder?.let {
            // 编码器内部会 resize 到自己的输入尺寸，这里的边长只是给个有效张量
            val side = WARMUP_SIDE
            val dummy = RgbImage(side, side, ByteArray(side * side * 3))
            it.encodeBatch(listOf(EncodeInput("warmup", dummy)))
        }
        return clock() - t0
    }

    fun analyze(
        inputs: List<QcInput>,
        source: QcImageSource,
        cache: QcCache? = null,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): QcResult {
        val paramsHash = QcFingerprint.of(config, model.description)
        var decodeMs = 0L
        var metricsMs = 0L
        var modelMs = 0L
        var embedMs = 0L
        var clusterMs = 0L

        onProgress(0, inputs.size)

        // ---------- 1. 缓存命中 / 待分析 ----------
        val cached = HashMap<String, QcCache.Entry>(inputs.size)
        val pending = ArrayList<QcInput>(inputs.size)
        for (input in inputs) {
            val entry = cache?.get(cache.keyOf(input, paramsHash))
            if (entry != null) {
                cached[input.fileName] = entry
            } else {
                pending += input
            }
        }

        // ---------- 2. 解码 + 指标 ----------
        // 两张图之间没有任何共享状态（QcMetrics 无可变字段、QcImageSource 各自解码），
        // 所以按图并行是安全的；解码与指标分成两段，各自记墙钟时间，
        // 否则并行后 sum(单项) 会大于实际耗时。
        val decodedArr = arrayOfNulls<DecodedImage>(pending.size)
        val rowsArr = arrayOfNulls<QcMetricRow>(pending.size)
        val threads = effectiveThreads(pending.size)
        val pool = if (threads > 1) newPool(threads) else null
        val done = AtomicInteger(0)
        val reportLock = Any()
        val reported = intArrayOf(cached.size)
        fun reportOne() {
            val v = cached.size + done.incrementAndGet()
            // 并行下回调可能乱序，取「已上报最大值」保证单调，最后一条必然是 inputs.size
            synchronized(reportLock) {
                if (v > reported[0]) {
                    reported[0] = v
                    onProgress(v, inputs.size)
                }
            }
        }
        try {
            // 2a. 解码
            val tDecode = System.nanoTime()
            if (pool == null) {
                for ((i, input) in pending.withIndex()) {
                    decodedArr[i] = source.load(input)
                    reportOne()
                }
            } else {
                chunked(pool, threads, pending.size) { i ->
                    decodedArr[i] = source.load(pending[i])
                    reportOne()
                }
            }
            decodeMs += elapsedMs(tDecode)

            // 2b. 17 维指标
            val tMetrics = System.nanoTime()
            if (pool == null) {
                for (i in pending.indices) {
                    val image = decodedArr[i] ?: continue
                    rowsArr[i] = metrics.compute(
                        img = image.rgb,
                        sourceWidth = image.sourceWidth,
                        sourceHeight = image.sourceHeight,
                        fileSizeBytes = image.fileSizeBytes,
                        name = pending[i].fileName,
                    )
                }
            } else {
                chunked(pool, threads, pending.size) { i ->
                    val image = decodedArr[i] ?: return@chunked
                    rowsArr[i] = metrics.compute(
                        img = image.rgb,
                        sourceWidth = image.sourceWidth,
                        sourceHeight = image.sourceHeight,
                        fileSizeBytes = image.fileSizeBytes,
                        name = pending[i].fileName,
                    )
                }
            }
            metricsMs += elapsedMs(tMetrics)
        } finally {
            pool?.shutdown()
        }

        // 压缩掉解码失败的项，保持输入顺序（模型批处理与事件编号依赖它）
        val decoded = ArrayList<DecodedImage>(pending.size)
        val rows = ArrayList<QcMetricRow>(pending.size)
        val keptInputs = ArrayList<QcInput>(pending.size)
        for (i in pending.indices) {
            val image = decodedArr[i] ?: continue
            val row = rowsArr[i] ?: continue
            decoded += image
            rows += row
            keptInputs += pending[i]
        }

        // ---------- 3. 模型推理（分批） ----------
        val probs = ArrayList<FloatArray>(rows.size)
        val tModel = System.nanoTime()
        val needPixels = model.needsPixels
        var start = 0
        while (start < rows.size) {
            val end = minOf(start + config.batchSize, rows.size)
            val batch = (start until end).map { k ->
                TensorPrep.buildInput(decoded[k].rgb, rows[k].vector(), config.modelInputSize, needPixels)
            }
            probs += model.predict(batch)
            start = end
        }
        modelMs += elapsedMs(tModel)

        // ---------- 4. 融合判定 ----------
        val fresh = ArrayList<PhotoQc>(keptInputs.size)
        for (k in keptInputs.indices) {
            val input = keptInputs[k]
            val row = rows[k]
            val classical = if (config.useClassicalRules) {
                QcRules.classical(row, thresholds)
            } else {
                RuleResult.KEEP
            }
            val forced = when (input.fileName) {
                in config.keepList -> QcVerdict.KEEP
                in config.badList -> QcVerdict.REJECT
                else -> null
            }
            val fused = QcRules.fuse(
                classical = classical,
                m = row,
                probs = probs[k],
                config = config,
                forced = forced,
            )
            val qc = PhotoQc(
                fileName = input.fileName,
                sizeBytes = input.sizeBytes,
                takenAtMs = input.takenAtMs,
                verdict = fused.verdict,
                pSharp = probs[k].getOrElse(0) { 0f },
                pMid = probs[k].getOrElse(1) { 0f },
                pBlur = probs[k].getOrElse(2) { 0f },
                reasons = fused.reasons,
                metrics = row,
                algo = model.description,
                paramsHash = paramsHash,
            )
            fresh += qc
            cache?.put(
                cache.keyOf(input, paramsHash),
                QcCache.Entry(qc = qc.copy(eventIndex = null), vector = null),
            )
        }

        // ---------- 5. 合并缓存 + 新结果 ----------
        val itemsByName = LinkedHashMap<String, PhotoQc>(inputs.size)
        val vectorsByName = HashMap<String, FloatArray?>(inputs.size)
        for ((name, entry) in cached) {
            itemsByName[name] = entry.qc.copy(eventIndex = null)
            vectorsByName[name] = entry.vector
        }
        for (qc in fresh) {
            itemsByName[qc.fileName] = qc
            vectorsByName[qc.fileName] = null
        }

        // ---------- 6. 事件聚类（仅存活图） ----------
        var events: List<EventGroup> = emptyList()
        if (encoder != null) {
            val survivors = inputs
                .mapNotNull { itemsByName[it.fileName] }
                .filter { it.verdict != QcVerdict.REJECT && it.takenAtMs > 0 }

            // 6.1 补齐缺失的向量：只对需要重新编码的图解码一次
            val needEncode = survivors.filter { vectorsByName[it.fileName] == null }
            if (needEncode.isNotEmpty()) {
                val t0 = System.nanoTime()
                val inputsByName = inputs.associateBy { it.fileName }
                val encodeInputs = ArrayList<EncodeInput>(needEncode.size)
                val owners = ArrayList<PhotoQc>(needEncode.size)
                for (qc in needEncode) {
                    val input = inputsByName[qc.fileName] ?: continue
                    val image = source.load(input) ?: continue
                    encodeInputs += EncodeInput(qc.fileName, image.rgb)
                    owners += qc
                }
                val vecs = encoder.encodeBatch(encodeInputs)
                embedMs += elapsedMs(t0)
                for (k in owners.indices) {
                    val v = vecs.getOrNull(k) ?: continue
                    vectorsByName[owners[k].fileName] = v
                    cache?.let { c ->
                        val input = inputsByName[owners[k].fileName] ?: return@let
                        c.put(
                            c.keyOf(input, paramsHash),
                            QcCache.Entry(owners[k].copy(eventIndex = null), v),
                        )
                    }
                }
            }

            // 6.2 聚类
            val t1 = System.nanoTime()
            val grouped = survivors.mapNotNull { qc ->
                val v = vectorsByName[qc.fileName] ?: return@mapNotNull null
                qc to v
            }
            val groupItems = grouped.mapIndexed { idx, pair ->
                EventGrouper.Item(idx, pair.first.takenAtMs, pair.second)
            }
            val groups = EventGrouper.group(groupItems, config)
            clusterMs += elapsedMs(t1)

            val eventByIndex = HashMap<Int, Int>(groups.size)
            groups.forEachIndexed { gi, g -> for (m in g.memberIndices) eventByIndex[m] = gi }
            events = groups.mapIndexed { gi, g ->
                EventGroup(
                    index = gi,
                    files = g.memberIndices.map { grouped[it].first.fileName },
                    startMs = g.startMs,
                    endMs = g.endMs,
                )
            }
            for ((idx, pair) in grouped.withIndex()) {
                val ei = eventByIndex[idx] ?: continue
                itemsByName[pair.first.fileName] = pair.first.copy(eventIndex = ei)
            }
        }

        val orderedItems = inputs.mapNotNull { itemsByName[it.fileName] }

        return QcResult(
            runId = "run-" + clock(),
            items = orderedItems,
            events = events,
            timings = QcTimings(
                decodeMs = decodeMs,
                metricsMs = metricsMs,
                modelMs = modelMs,
                embedMs = embedMs,
                clusterMs = clusterMs,
            ),
        )
    }

    private fun elapsedMs(startNanos: Long): Long =
        (System.nanoTime() - startNanos) / 1_000_000L

    /**
     * 实际并行度：`config.parallelism <= 0` 时取 `min(可用核数, 4)`，
     * 上限 4 是刻意的——解码出来的 RGB 图会一直留到聚类，线程越多峰值内存越高，
     * 平板上的收益也会被内存带宽和散热吃掉（实测 8 线程只比 4 线程快 27%）。
     */
    private fun effectiveThreads(items: Int): Int {
        if (items <= 1) return 1
        val want = if (config.parallelism > 0) config.parallelism else minOf(cores, 4)
        return want.coerceIn(1, items)
    }

    private fun newPool(threads: Int): ExecutorService =
        Executors.newFixedThreadPool(threads) { r ->
            Thread(r, "qc-worker").apply { isDaemon = true }
        }

    /** 把 `0 until count` 切成 `threads` 份提交，等待全部完成（异常会向上抛）。 */
    private fun chunked(pool: ExecutorService, threads: Int, count: Int, body: (Int) -> Unit) {
        if (count <= 0) return
        val n = minOf(threads, count)
        val step = (count + n - 1) / n
        val futures = ArrayList<Future<*>>(n)
        var start = 0
        while (start < count) {
            val end = minOf(start + step, count)
            // 必须拷成 val：Kotlin 的 `var start` 被捕获时是一个共享的 Ref，
            // 任务真正执行时 start 已经推进到 count，区间会变成空。
            val from = start
            val to = end
            futures += pool.submit {
                for (i in from until to) body(i)
            }
            start = end
        }
        for (f in futures) f.get()
    }

    private companion object {
        val cores: Int = Runtime.getRuntime().availableProcessors()

        /** 预热用的假图边长；编码器内部会 resize，取值不影响结果。 */
        const val WARMUP_SIDE = 224
    }
}
