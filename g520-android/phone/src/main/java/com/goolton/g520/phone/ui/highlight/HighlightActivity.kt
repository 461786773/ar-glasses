package com.goolton.g520.phone.ui.highlight

import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.util.Log
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.addCallback
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.goolton.g520.core.highlight.HighlightPicker
import com.goolton.g520.core.highlight.Highlighter
import com.goolton.g520.core.highlight.OdeToJoySynth
import com.goolton.g520.core.highlight.SlideshowPlan
import com.goolton.g520.core.media.DateGrouping
import com.goolton.g520.core.model.PhotoItem
import com.goolton.g520.phone.BuildConfig
import com.goolton.g520.phone.G520App
import com.goolton.g520.phone.R
import com.goolton.g520.phone.ui.album.AlbumActivity
import com.goolton.g520.phone.ui.album.AlbumViewModel
import com.goolton.g520.phone.ui.album.PhotoAdapter
import com.goolton.g520.phone.ui.common.ProgressRingView
import com.goolton.g520.phone.ui.common.RangePickerDialog
import com.goolton.g520.phone.ui.viewer.PhotoViewActivity
import com.goolton.g520.qc.PhotoQc
import com.goolton.g520.qc.QcInput
import com.goolton.g520.qc.QcResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.ArrayList
import java.util.Locale

class HighlightActivity : AppCompatActivity() {

    private lateinit var adapter: PhotoAdapter
    private lateinit var vm: AlbumViewModel
    private lateinit var container: com.goolton.g520.phone.data.AppContainer

    private lateinit var count: TextView
    private lateinit var list: RecyclerView
    private lateinit var emptyView: View
    private lateinit var emptyTitle: TextView
    private lateinit var emptySub: TextView
    private lateinit var emptyHint: TextView
    private lateinit var emptyAction: TextView
    private lateinit var chip: View
    private lateinit var chipText: TextView

    /** 幻灯片容器（盖在网格之上），只有出结果后才显示。 */
    private lateinit var stage: View
    private lateinit var slideshow: HighlightSlideshowView
    private lateinit var slideCaption: TextView
    private lateinit var slideCounter: TextView
    private lateinit var slideHint: TextView
    private lateinit var thumbs: RecyclerView
    private lateinit var thumbAdapter: HighlightThumbAdapter
    private lateinit var replay: TextView

    /** 配乐；第一次有结果时才创建，页面没结果就不占用音频焦点。 */
    private var music: MusicPlayer? = null

    /** 幻灯片当前批次（与 [SlideshowPlan] 的下标一一对应）。 */
    private var slidePhotos: List<PhotoItem> = emptyList()
    private var plan: SlideshowPlan? = null

    /** 自动切换的计时协程；离开前台时取消，回来时重建。 */
    private var ticker: Job? = null

    private var dialog: Dialog? = null
    private var ring: ProgressRingView? = null
    private var ringText: TextView? = null
    private var ringEta: TextView? = null
    private var ran = false
    private var photos: List<PhotoItem> = emptyList()

    /** 用户本次在本页选择的时间范围；null 表示还没选过。 */
    private var chosenRange: HighlightPicker.DayRange? = null

    /**
     * 通过 Intent 临时指定日期区间，便于按约定窗口验收：
     *
     * ```
     * adb shell am start -n com.goolton.g520.phone/.ui.highlight.HighlightActivity \
     *   --es start 2026-12-11 --es end 2026-12-30
     * ```
     *
     * 只作用于本次页面，不写回 [com.goolton.g520.core.highlight.HighlightSettings]。
     */
    private var rangeOverride: HighlightPicker.DayRange? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_album)
        vm = ViewModelProvider(this)[AlbumViewModel::class.java]
        container = (application as G520App).container
        rangeOverride = parseRangeOverride(intent)

        count = findViewById(R.id.album_count)
        list = findViewById(R.id.photo_list)
        emptyView = findViewById(R.id.empty_view)
        emptyTitle = findViewById(R.id.empty_title)
        emptySub = findViewById(R.id.empty_sub)
        emptyHint = findViewById(R.id.empty_hint)
        emptyAction = findViewById(R.id.empty_refresh)
        chip = findViewById(R.id.highlight_chip)
        chipText = findViewById(R.id.highlight_chip_text)

        stage = findViewById(R.id.highlight_stage)
        slideshow = findViewById(R.id.highlight_slideshow)
        slideCaption = findViewById(R.id.highlight_caption)
        slideCounter = findViewById(R.id.highlight_counter)
        slideHint = findViewById(R.id.highlight_hint)
        thumbs = findViewById(R.id.highlight_thumbs)
        replay = findViewById(R.id.highlight_replay)
        setupSlideshowControls()

        findViewById<TextView>(R.id.album_title).text = getString(R.string.highlight_title)
        findViewById<TextView>(R.id.album_subtitle).text = getString(R.string.highlight_sub)
        findViewById<ImageButton>(R.id.btn_refresh).visibility = View.GONE
        findViewById<View>(R.id.btn_back).setOnClickListener { openAlbum() }
        findViewById<View>(R.id.banner_container).visibility = View.GONE
        // 清理条只属于相册；高光页用自己的时间范围选择器
        findViewById<View>(R.id.album_filter_bar).visibility = View.GONE
        findViewById<View>(R.id.cache_hint).visibility = View.GONE
        chipText.text = getString(R.string.range_change)
        chip.setOnClickListener { askRange() }
        emptyAction.setOnClickListener { openAlbum() }
        // 系统返回键与左上角返回走同一条路：退出高光 → 相册
        onBackPressedDispatcher.addCallback(this) { openAlbum() }

        adapter = PhotoAdapter { items, index -> openViewer(items, index) }
        // 与相册一致：列数走资源限定（D18）
        val spanCount = resources.getInteger(R.integer.album_span_count).coerceAtLeast(1)
        list.layoutManager = GridLayoutManager(this, spanCount).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int =
                    if (adapter.isFullSpan(position)) spanCount else 1
            }
        }
        list.adapter = adapter

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    vm.photos.collect { items ->
                        photos = items
                        if (!ran && items.isNotEmpty()) {
                            ran = true
                            // 选时间范围时背景保持空白，不把照片列表铺在弹窗后面
                            clearForRangePicker()
                            // 进页面先让用户选时间范围，选完才跑筛选
                            askRange()
                        }
                    }
                }
                launch {
                    // 空相册时没有范围可选，直接落到 M13，不要一直停在筛选态
                    delay(900)
                    if (!ran) {
                        ran = true
                        runFilter()
                    }
                }
            }
        }
    }

    /**
     * 弹时间范围选择器前清空内容区：弹窗背后保持空白，不显示照片列表或旧结果。
     */
    private fun clearForRangePicker() {
        stopSlideshow()
        adapter.clear()
        count.text = ""
        list.visibility = View.GONE
        emptyView.visibility = View.GONE
        stage.visibility = View.GONE
    }

    /**
     * 弹出时间范围选择器；用户确认后才真正开始筛选。
     *
     * 首次进入与点「更改时间范围」都走这里，前者回显空（默认全跨度），
     * 后者回显上次的选择。
     */
    private fun askRange() {
        if (photos.isEmpty()) {
            showEmptyNoPhotos()
            return
        }
        clearForRangePicker()
        val zone = container.highlightSettings.zone()
        val shown = RangePickerDialog.show(
            activity = this,
            photos = photos,
            initial = chosenRange ?: rangeOverride,
            zone = zone,
            // 取消/点弹窗外不能把页面留在空白态：按「全跨度」跑一次，
            // 用户至少能看到这次筛选的结果，再决定要不要改范围。
            onDismiss = { runFilter() }
        ) { picked ->
            chosenRange = picked
            runFilter()
        }
        // 照片全部缺少有效拍摄时间时无法给出可选范围：直接按兜底逻辑跑一次，
        // 让页面落到空态并说明原因，而不是点了按钮没有任何反应。
        if (!shown) runFilter()
    }

    private fun runFilter() {
        if (dialog?.isShowing == true) return
        // 重新筛选时先把上一轮的幻灯片收起来，避免旧图残留在新结果之上
        stopSlideshow()
        val source = photos
        if (source.isEmpty()) {
            showEmptyNoPhotos()
            return
        }

        val zone = container.highlightSettings.zone()
        // 区间优先级：页面上用户刚选的 > Intent 临时指定 > 由照片推导。
        // 最后一档是兜底，保证即使没走选择器（例如照片全无有效拍摄时间）也落到空态而不是卡住。
        val range = chosenRange
            ?: rangeOverride
            ?: HighlightPicker.DayRange.covering(source, zone)
        if (range == null) {
            showEmptyNoPhotos()
            return
        }

        count.text = getString(R.string.highlight_filtering, source.size)

        lifecycleScope.launch {
            // 解码 + 17 维指标是纯 CPU 的线性活，几十张照片几十毫秒到一两百毫秒；
            // 直接弹进度环只会闪一下、看起来像卡顿，因此延迟 300ms 再弹。
            var finished = false
            val timer = launch {
                delay(PROGRESS_DELAY_MS)
                if (!finished) showProgressDialog(source.size)
            }

            val bounds = range.bounds(zone)
            val inRange = source.filter { bounds.contains(it.takenAtMs) }
            if (inRange.isEmpty()) {
                finished = true
                timer.cancel()
                dismissDialog()
                showEmpty(inRange = 0)
                return@launch
            }

            val result = withContext(Dispatchers.Default) {
                val inputs = inRange.map {
                    QcInput(
                        fileName = it.fileName,
                        path = it.localPath,
                        sizeBytes = java.io.File(it.localPath).length(),
                        takenAtMs = it.takenAtMs,
                    )
                }
                // 三步串联：质检判废 → 事件聚类 → 每组取 emotion 最高
                val qc = container.qcPipeline.analyze(
                    inputs = inputs,
                    source = container.qcImageSource,
                ) { done, total ->
                    if (dialog != null) runOnUiThread { updateDialog(done, total) }
                }
                // 换模型 / 换阈值后第一眼要看的就是这里：判废数与耗时。
                Log.i(
                    "HighlightQc",
                    "质检完成 判废=${qc.rejected.size}/${qc.items.size} 事件=${qc.events.size} " +
                        "耗时 解码${qc.timings.decodeMs} 指标${qc.timings.metricsMs} " +
                        "模型${qc.timings.modelMs} 嵌入${qc.timings.embedMs} " +
                        "聚类${qc.timings.clusterMs} 合计${qc.timings.totalMs}ms",
                )
                // byFile() 会重建整张表，只算一次：select 和明细日志共用
                val byQc = qc.byFile()
                val hi = Highlighter.select(
                    photos = inRange,
                    qc = byQc,
                    events = qc.events,
                )
                dumpDetail(inRange, qc, byQc, hi)
                hi
            }

            finished = true
            timer.cancel()
            dismissDialog()
            renderResult(result, range, inRange.size)
        }
    }

    /**
     * 把本次筛选的明细打进 logcat，供导出核对（tag=[TAG_DUMP]）。
     *
     * 每张照片一行，字段用 `|` 分隔、顺序固定；时间同时给毫秒和可读串，
     * 便于在表格里排序与人工对照。**只在 DEBUG 打**——40 张 40 行还算轻，
     * 上千张时会把 logcat 冲掉。
     *
     * @param byQc 已按 fileName 建好的质检索引，调用方复用，避免重复构建
     */
    private fun dumpDetail(
        photos: List<PhotoItem>,
        qc: QcResult,
        byQc: Map<String, PhotoQc>,
        result: Highlighter.Result,
    ) {
        if (!BuildConfig.DEBUG) return
        val pickedNames = result.picked.mapTo(HashSet()) { it.fileName }
        val eventOf = HashMap<String, Int>()
        for ((i, group) in qc.events.withIndex()) {
            for (name in group.files) eventOf[name] = i + 1
        }

        Log.i(
            TAG_DUMP,
            "BEGIN photos=${photos.size} events=${qc.events.size} " +
                "picked=${result.picked.size} filtered=${result.filtered} " +
                "candidates=${result.candidates}",
        )
        // 按拍摄时间升序：与 Python 的会话切分顺序一致，便于和事件表对照
        photos.sortedBy { it.takenAtMs }.forEach { p ->
            val q = byQc[p.fileName]
            Log.i(
                TAG_DUMP,
                listOf(
                    "PHOTO",
                    p.fileName,
                    p.takenAtMs.toString(),
                    DateGrouping.formatTakenAt(p.takenAtMs),
                    p.emotion?.toString() ?: "",
                    q?.verdict?.name ?: "NONE",
                    q?.pSharp?.let { String.format(Locale.US, "%.4f", it) } ?: "",
                    q?.pBlur?.let { String.format(Locale.US, "%.4f", it) } ?: "",
                    eventOf[p.fileName]?.toString() ?: "",
                    if (p.fileName in pickedNames) "Y" else "",
                    q?.reasons?.joinToString("+").orEmpty(),
                ).joinToString("|"),
            )
        }
        qc.events.forEachIndexed { i, g ->
            Log.i(
                TAG_DUMP,
                "EVENT|${i + 1}|${g.count}|${g.startMs}|${g.endMs}|" +
                    g.files.joinToString(","),
            )
        }
        Log.i(TAG_DUMP, "END")
    }

    private fun renderResult(
        result: Highlighter.Result,
        range: HighlightPicker.DayRange,
        inRange: Int,
    ) {
        // 副标题交代「按哪段日期、什么规则」，否则用户无法判断结果是否符合预期
        findViewById<TextView>(R.id.album_subtitle).text = getString(
            R.string.highlight_sub_rule,
            range.days,
            result.filtered,
            result.events,
        )
        if (result.picked.isEmpty()) {
            showEmpty(inRange)
            return
        }
        // analyzed 传区间内总张数，命中数传最终保留张数：
        // 说明卡上的百分比即「判废 + 事件合并后剩下多少」，与用户直觉一致
        adapter.submit(result.picked, inRange to result.picked.size)
        count.text = getString(R.string.highlight_done_count, result.picked.size)
        // 展示形式是幻灯片（自动切换 + 转场音乐），不再直接铺网格；
        // 「查看全部」仍然回到网格视图（PhotoViewActivity 可左右滑）。
        startSlideshow(result.picked)
    }

    // ---------------------------------------------------------------- 幻灯片

    private fun setupSlideshowControls() {
        // 点画面 = 退出播放、回到列表。全屏播幻灯片时，用户想「看看都有哪些照片」
        // 的第一反应就是点一下，所以这个手势必须给「回去」，而不是暂停。
        slideshow.setOnClickListener { exitToGrid() }

        thumbAdapter = HighlightThumbAdapter { position -> jumpTo(position) }
        thumbs.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        thumbs.adapter = thumbAdapter

        // 列表态下的「播放」：重新从第一张开始，与首次进入的行为一致
        replay.setOnClickListener { startSlideshow(slidePhotos) }
    }

    /**
     * 进入幻灯片：每次调用都从第一张重来（需求：每次进入都自动切换）。
     *
     * 顺序是**按拍摄时间升序**（早→晚），和列表的倒序不同——像回放一段回忆，
     * 最后停在这一天最新的那张上。
     */
    private fun startSlideshow(picked: List<PhotoItem>) {
        if (picked.isEmpty()) {
            stopSlideshow()
            return
        }
        val config = container.highlightSettings.slideshowConfig()
        plan = SlideshowPlan.chronological(picked, config).also { it.reset() }
        slidePhotos = picked

        list.visibility = View.GONE
        emptyView.visibility = View.GONE
        stage.visibility = View.VISIBLE
        replay.visibility = View.GONE

        // 缩略图条必须与播放顺序同序，条上的位置才和 `3 / 12` 是同一个数
        thumbAdapter.submit(planOrderedPhotos(), 0)

        // 进场提示 2.5 秒后淡出，不要长期挡住画面
        slideHint.animate().cancel()
        slideHint.alpha = 1f
        slideHint.visibility = View.VISIBLE
        slideHint.animate().alpha(0f).setStartDelay(2_500L).setDuration(600L)
            .withEndAction { slideHint.visibility = View.GONE }
            .start()

        showCurrentFrame(animate = false)

        // 第一张就响一次，符合「一进来就有音乐」
        startMusic()
        scheduleNext()
    }

    /** 按 [SlideshowPlan.order] 重排，供缩略图条使用。 */
    private fun planOrderedPhotos(): List<PhotoItem> {
        val p = plan ?: return emptyList()
        return p.order().mapNotNull { slidePhotos.getOrNull(it) }
    }

    private fun showCurrentFrame(animate: Boolean) {
        val p = plan ?: return
        val index = p.currentFrame
        if (index !in slidePhotos.indices) return
        val photo = slidePhotos[index]
        val config = p.config

        slideshow.show(
            path = photo.localPath,
            animate = animate,
            transitionMs = config.transitionMs,
            holdMs = config.intervalMs,
        )
        slideCaption.text = DateGrouping.formatTakenAt(photo.takenAtMs)
        slideCounter.text = getString(
            R.string.highlight_slide_counter, p.currentOrdinal, p.size
        )
        thumbAdapter.select(p.position)
        centerThumb(p.position)

        // 预加载下一张，避免切换那一瞬间还在解码
        val order = p.order()
        if (order.size > 1) {
            val nextFrame = order[(p.position + 1) % order.size]
            slidePhotos.getOrNull(nextFrame)?.let { slideshow.preload(it.localPath) }
        }
    }

    /**
     * 把当前缩略图滚到正中。
     *
     * 用 [LinearLayoutManager.scrollToPositionWithOffset] 而不是 smoothScrollToPosition：
     * 后者只会把目标滚进可视区，靠边的项会停在边缘，看起来像「没跟上」。
     */
    private fun centerThumb(position: Int) {
        thumbs.post {
            val lm = thumbs.layoutManager as? LinearLayoutManager ?: return@post
            if (thumbs.width <= 0) return@post
            lm.scrollToPositionWithOffset(
                position,
                thumbAdapter.centerOffsetPx(this, thumbs.width),
            )
        }
    }

    /** 点缩略图：跳到那一张，并重新开始计时，避免刚跳过去就被下一次自动切换顶掉。 */
    private fun jumpTo(position: Int) {
        val p = plan ?: return
        p.jumpTo(position)
        showCurrentFrame(animate = true)
        music?.swell()
        scheduleNext()
    }

    /** 点照片退出播放、回到列表。保留 [plan]，这样「播放」还能接着用同一批照片。 */
    private fun exitToGrid() {
        if (plan == null) return
        ticker?.cancel()
        ticker = null
        slideshow.release()
        music?.pause()
        slideHint.visibility = View.GONE
        stage.visibility = View.GONE
        list.visibility = View.VISIBLE
        replay.visibility = View.VISIBLE
    }

    private fun scheduleNext() {
        ticker?.cancel()
        val config = plan?.config ?: return
        ticker = lifecycleScope.launch {
            while (true) {
                delay(config.intervalMs)
                val p = plan ?: break
                when (p.advance()) {
                    SlideshowPlan.Step.MOVED -> {
                        showCurrentFrame(animate = true)
                        // 切图即「音乐响起」：把背景音推到满再回落
                        music?.swell()
                    }
                    // 只有一张照片：没有可切的，停止空转（也不重复响音乐）
                    SlideshowPlan.Step.NONE -> break
                    // 不循环时停在最后一张
                    SlideshowPlan.Step.ENDED -> break
                }
            }
        }
    }

    /** 离开前台时暂停：停计时、停推近动画、音乐淡出。 */
    private fun pauseSlideshow() {
        ticker?.cancel()
        ticker = null
        slideshow.pause()
        music?.pause()
    }

    private fun resumeSlideshow() {
        if (plan == null) return
        slideshow.resume()
        music?.resume()
        music?.swell()
        scheduleNext()
    }

    /**
     * 创建配乐播放器。
     *
     * 速度由停留时间推导（8 拍 = 一张照片），所以音乐是跟着幻灯片走的，
     * 不需要手调 BPM。停留时间调到音乐站不住的程度时退回默认速度，
     * 而不是让页面崩掉。
     */
    private fun ensureMusic(): MusicPlayer =
        music ?: runCatching {
            OdeToJoySynth.beatMsForSlideInterval(container.highlightSettings.slideshowIntervalMs)
        }.getOrDefault(DEFAULT_BEAT_MS).let { beatMs ->
            MusicPlayer(this, beatMs).also { player ->
                music = player
            }
        }

    private fun startMusic() {
        val player = ensureMusic()
        player.start()
        player.swell()
    }

    private fun stopSlideshow() {
        ticker?.cancel()
        ticker = null
        plan = null
        slidePhotos = emptyList()
        stage.visibility = View.GONE
        replay.visibility = View.GONE
        slideshow.release()
        music?.pause()
        if (::thumbAdapter.isInitialized) thumbAdapter.submit(emptyList(), 0)
    }

    private fun showEmpty(inRange: Int) {
        stopSlideshow()
        adapter.clear()
        list.visibility = View.GONE
        emptyView.visibility = View.VISIBLE
        emptyTitle.text = getString(R.string.highlight_empty_title)
        emptySub.text = getString(R.string.highlight_empty_sub)
        emptyHint.visibility = View.VISIBLE
        count.text = getString(R.string.highlight_done_count, 0)

        // 空态只有两种原因，且**处理方式不同**：
        // - 区间内没有照片：用户选错了范围，主按钮应直接让他改范围
        // - 区间内有照片但都被判废/合并掉了：范围没问题，回相册即可
        if (inRange == 0) {
            emptyHint.text = getString(R.string.highlight_empty_no_photo)
            emptyAction.text = getString(R.string.range_change)
            emptyAction.setOnClickListener { askRange() }
        } else {
            emptyHint.text = getString(R.string.highlight_empty_hint)
            emptyAction.text = getString(R.string.back_to_album)
            emptyAction.setOnClickListener { openAlbum() }
        }
    }

    /**
     * 退出高光时刻、回到相册。
     *
     * 跳转后把自己关掉（[finish]），而不是留在返回栈里：
     * 高光页与相册页互为「上一站」，若两边都只 startActivity，
     * 系统返回键就会在两页之间来回弹。关掉自己后栈里只剩
     * 首页 → 相册，返回即回首页。
     */
    private fun openAlbum() {
        startActivity(android.content.Intent(this, AlbumActivity::class.java))
        finish()
    }

    /** 相册里一张照片都没有时，直接落到 M13，不弹进度环。 */
    private fun showEmptyNoPhotos() {
        stopSlideshow()
        adapter.clear()
        list.visibility = View.GONE
        emptyView.visibility = View.VISIBLE
        emptyTitle.text = getString(R.string.highlight_empty_title)
        emptySub.text = getString(R.string.highlight_empty_sub)
        emptyHint.text = getString(R.string.highlight_empty_no_photo)
        emptyHint.visibility = View.VISIBLE
        emptyAction.text = getString(R.string.back_to_album)
        count.text = getString(R.string.highlight_done_count, 0)
    }

    private fun openViewer(items: List<PhotoItem>, index: Int) {
        if (items.isEmpty()) return
        val intent = android.content.Intent(this, PhotoViewActivity::class.java)
        intent.putStringArrayListExtra(
            PhotoViewActivity.EXTRA_PATHS,
            ArrayList(items.map { it.localPath })
        )
        intent.putExtra(PhotoViewActivity.EXTRA_TIMES, items.map { it.takenAtMs }.toLongArray())
        intent.putExtra(PhotoViewActivity.EXTRA_INDEX, index)
        startActivity(intent)
    }

    private fun showProgressDialog(total: Int) {
        val view = layoutInflater.inflate(R.layout.dialog_highlight, null)
        ring = view.findViewById(R.id.ring)
        ringText = view.findViewById(R.id.ring_text)
        ringEta = view.findViewById(R.id.ring_eta)
        updateDialog(0, total)
        val d = Dialog(this)
        d.setContentView(view)
        d.setCancelable(false)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.45f)
        }
        d.show()
        dialog = d
    }

    private fun updateDialog(done: Int, total: Int) {
        val progress = if (total <= 0) 0f else done.toFloat() / total
        ring?.setProgress(progress)
        ringText?.text = "$done/$total"
        val remaining = (total - done).coerceAtLeast(1)
        val eta = (remaining / 8f).toInt().coerceAtLeast(1)
        ringEta?.text = getString(R.string.highlight_eta, eta)
    }

    private fun dismissDialog() {
        runCatching { dialog?.dismiss() }
        dialog = null
        ring = null
        ringText = null
        ringEta = null
    }

    override fun onDestroy() {
        dismissDialog()
        ticker?.cancel()
        ticker = null
        music?.release()
        music = null
        super.onDestroy()
    }

    /**
     * 回到前台自动继续。
     *
     * 只有「用户自己按过暂停」才不恢复：去查看大图再回来，幻灯片应该接着放，
     * 否则用户每次都要手动点一次继续。
     */
    override fun onStart() {
        super.onStart()
        // 只有「正在播幻灯片」才自动续播；停在列表态时不该凭空响音乐
        if (plan != null && stage.visibility == View.VISIBLE) {
            resumeSlideshow()
        }
    }

    /** 进后台就停：不要让音乐在别的页面继续响。 */
    override fun onStop() {
        if (plan != null) pauseSlideshow()
        super.onStop()
    }

    /** 解析 `--es start/end` 的 ISO 日期；任一侧缺失或非法则返回 null。 */
    private fun parseRangeOverride(intent: android.content.Intent?): HighlightPicker.DayRange? {
        if (intent == null) return null
        val start = intent.getStringExtra(EXTRA_START) ?: return null
        val end = intent.getStringExtra(EXTRA_END) ?: return null
        return runCatching {
            HighlightPicker.DayRange(
                java.time.LocalDate.parse(start),
                java.time.LocalDate.parse(end)
            )
        }.getOrNull()
    }

    private companion object {
        /** 明细导出用的 tag：`adb logcat -s HighlightDump` 即可单独抓。 */
        const val TAG_DUMP = "HighlightDump"

        /** 超过这个时长才弹进度环，避免毫秒级任务闪一下。 */
        const val PROGRESS_DELAY_MS = 300L

        /** 4.2 秒停留对应的拍长；停留时间被调到音乐站不住时用它兜底。 */
        const val DEFAULT_BEAT_MS = 525

        const val EXTRA_START = "start"
        const val EXTRA_END = "end"
    }
}
