package com.goolton.g520.phone.ui.album

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.goolton.g520.core.highlight.HighlightPicker
import com.goolton.g520.core.model.LinkState
import com.goolton.g520.core.model.PhotoItem
import com.goolton.g520.core.model.SyncState
import com.goolton.g520.phone.R
import com.goolton.g520.phone.ui.highlight.HighlightActivity
import com.goolton.g520.phone.ui.viewer.PhotoViewActivity
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId

class AlbumActivity : AppCompatActivity() {

    private lateinit var adapter: PhotoAdapter
    private lateinit var vm: AlbumViewModel

    private lateinit var count: TextView
    private lateinit var list: RecyclerView
    private lateinit var emptyView: View
    private lateinit var emptyTitle: TextView
    private lateinit var emptySub: TextView
    private lateinit var emptyHint: TextView
    private lateinit var emptyAction: TextView
    private lateinit var bannerContainer: View
    private lateinit var syncBanner: View
    private lateinit var syncTitle: TextView
    private lateinit var syncSub: TextView
    private lateinit var errorBanner: View
    private lateinit var errorText: TextView
    private lateinit var cacheHint: View
    private lateinit var cacheHintTitle: TextView
    private lateinit var chip: View

    private var firstResume = true
    private var lastPhotos: List<PhotoItem> = emptyList()
    private var pruning = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_album)
        vm = ViewModelProvider(this)[AlbumViewModel::class.java]

        count = findViewById(R.id.album_count)
        list = findViewById(R.id.photo_list)
        emptyView = findViewById(R.id.empty_view)
        emptyTitle = findViewById(R.id.empty_title)
        emptySub = findViewById(R.id.empty_sub)
        emptyHint = findViewById(R.id.empty_hint)
        emptyAction = findViewById(R.id.empty_refresh)
        bannerContainer = findViewById(R.id.banner_container)
        syncBanner = findViewById(R.id.sync_banner)
        syncTitle = findViewById(R.id.sync_title)
        syncSub = findViewById(R.id.sync_sub)
        errorBanner = findViewById(R.id.error_banner)
        errorText = findViewById(R.id.error_text)
        cacheHint = findViewById(R.id.cache_hint)
        cacheHintTitle = findViewById(R.id.cache_hint_title)
        chip = findViewById(R.id.highlight_chip)
        listOf(3 to R.id.filter_3d, 7 to R.id.filter_7d, 30 to R.id.filter_30d).forEach { (days, id) ->
            findViewById<View>(id).setOnClickListener { confirmPrune(days) }
        }
        val restore = findViewById<View>(R.id.filter_restore)
        restore.setOnClickListener { restoreHidden() }

        findViewById<ImageButton>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.btn_refresh).setOnClickListener { refresh() }
        findViewById<View>(R.id.error_retry).setOnClickListener { refresh() }
        emptyAction.setOnClickListener { refresh() }
        chip.setOnClickListener { openHighlight() }

        adapter = PhotoAdapter { photos, index -> openViewer(photos, index) }
        // D18：列数走资源限定（竖屏 3 / 横屏 4 / 横屏宽屏 6）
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
                launch { vm.photos.collect { onPhotos(it) } }
                launch { vm.syncState.collect { onSync(it) } }
                launch { vm.linkState.collect { onLink(it) } }
                launch {
                    vm.hiddenCount.collect { hidden ->
                        findViewById<View>(R.id.filter_restore).visibility =
                            if (hidden > 0) View.VISIBLE else View.GONE
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        vm.reload()
        // D15：只在「首次进入相册」时同步，不在连接成功时自动同步
        if (firstResume) {
            firstResume = false
            if (vm.linkState.value.isReady()) {
                vm.refresh()
            }
        }
    }

    private fun refresh() {
        if (!vm.linkState.value.isReady()) {
            toast(getString(R.string.need_connect))
            return
        }
        vm.refresh()
    }

    /**
     * 打开高光时刻。
     *
     * 高光筛选只依赖**本地已落盘的照片**（EXIF/JSON 里的 emotion），
     * 不需要眼镜在线，所以**不看连接状态**，只看有没有照片。
     *
     * 与 [HighlightActivity.openAlbum] 对称：跳转后关掉自己，两个页面
     * 互为「上一站」而不堆栈，返回键始终朝「首页」方向走。
     *
     * 空相册时的提示必须说清「缺的是照片」而不是「缺的是连接」：
     * 以前这里复用「请先连接眼镜」，与同步失败等场景文案完全一样，
     * 用户无法判断到底该做什么。
     */
    private fun openHighlight() {
        if (lastPhotos.isEmpty()) {
            toast(getString(R.string.highlight_need_photos))
            return
        }
        startActivity(Intent(this, HighlightActivity::class.java))
        finish()
    }

    private fun onPhotos(photos: List<PhotoItem>) {
        lastPhotos = photos
        adapter.submit(photos)
        val isEmpty = photos.isEmpty()
        list.visibility = if (isEmpty) View.GONE else View.VISIBLE
        emptyView.visibility = if (isEmpty) View.VISIBLE else View.GONE
        if (isEmpty) {
            showEmpty(
                getString(R.string.empty_album),
                getString(R.string.empty_album_sub),
                null,
                getString(R.string.refresh)
            ) { refresh() }
        }
        renderCount(photos.size)
    }

    /**
     * 保留含今天在内的最近 [days] 天，其余从相册里移除。
     *
     * 对用户这是删除：确认框和结果都用「删除」。文件并不抹掉，
     * 记在隐藏名单里，点「恢复」可以全部找回。范围放宽时，重新落进
     * 范围内的照片会自动回来。
     */
    private fun confirmPrune(days: Int) {
        if (pruning) return
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val bounds = HighlightPicker.DayRange(today.minusDays((days - 1).toLong()), today)
            .bounds(zone)
        val removing = lastPhotos.count { it.takenAtMs !in bounds }
        if (removing == 0) {
            toast(getString(R.string.album_prune_none, days))
            return
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.album_prune_confirm_title))
            .setMessage(getString(R.string.album_prune_confirm_body, days, removing))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(getString(R.string.album_prune_confirm)) { _, _ ->
                pruning = true
                vm.pruneKeepingRecentDays(days) { hidden, restored ->
                    pruning = false
                    if (isFinishing) return@pruneKeepingRecentDays
                    toast(
                        when {
                            hidden < 0 -> getString(R.string.album_prune_busy)
                            hidden == 0 && restored > 0 ->
                                getString(R.string.album_prune_widened, days, restored)
                            else -> getString(R.string.album_prune_done, hidden)
                        }
                    )
                }
            }
            .show()
    }

    private fun restoreHidden() {
        if (pruning) return
        pruning = true
        vm.restoreHidden { restored ->
            pruning = false
            if (isFinishing) return@restoreHidden
            toast(getString(R.string.album_restore_done, restored))
        }
    }

    private fun onSync(state: SyncState) {
        when (state) {
            is SyncState.Listing -> {
                showSyncBanner(getString(R.string.listing), getString(R.string.downloading_sub))
            }
            is SyncState.Downloading -> {
                showSyncBanner(
                    getString(R.string.downloading, state.done, state.total),
                    getString(R.string.downloading_sub)
                )
            }
            is SyncState.Timeout -> {
                showErrorBanner(getString(R.string.sync_timeout))
                cacheHint.visibility = View.VISIBLE
                cacheHintTitle.text = getString(R.string.sync_timeout_cached, state.cached)
            }
            is SyncState.Done -> {
                hideBanners()
                cacheHint.visibility = View.GONE
            }
            is SyncState.Failed -> showErrorBanner(state.reason)
            SyncState.Idle -> hideBanners()
        }
        renderCount(lastPhotos.size)
    }

    private fun onLink(@Suppress("UNUSED_PARAMETER") state: LinkState) {
        // 注意：这里**不再**按连接状态调 chip 的透明度。
        //
        // 「高光时刻」只读本地已落盘照片（EXIF/JSON 里的 emotion），
        // 筛选全程不需要眼镜在线；连接与否只影响「能否同步新照片」，
        // 不影响「能否对本机已有照片做高光筛选」。
        // 原先按 `isReady()` 置灰，会让人误以为这个功能必须连眼镜才能用。
        //
        // 参数保留是为了继续订阅 `linkState`：连接变化时仍要刷新右上角张数
        // （同步进度依赖连接状态）。
        renderCount(lastPhotos.size)
    }

    private fun renderCount(visible: Int) {
        count.text = when (val s = vm.syncState.value) {
            is SyncState.Downloading -> getString(
                R.string.photos_count_arrived,
                maxOf(s.total, lastPhotos.size),
                s.done
            )
            else -> getString(R.string.photos_count, visible)
        }
    }

    private fun showSyncBanner(titleText: String, subText: String) {
        bannerContainer.visibility = View.VISIBLE
        syncBanner.visibility = View.VISIBLE
        errorBanner.visibility = View.GONE
        syncTitle.text = titleText
        syncSub.text = subText
        cacheHint.visibility = View.GONE
    }

    private fun showErrorBanner(message: String) {
        bannerContainer.visibility = View.VISIBLE
        syncBanner.visibility = View.GONE
        errorBanner.visibility = View.VISIBLE
        errorText.text = message
    }

    private fun hideBanners() {
        bannerContainer.visibility = View.GONE
        syncBanner.visibility = View.GONE
        errorBanner.visibility = View.GONE
    }

    private fun showEmpty(
        titleText: String,
        subText: String,
        hint: String?,
        action: String,
        onAction: () -> Unit
    ) {
        emptyTitle.text = titleText
        emptySub.text = subText
        emptyHint.text = hint.orEmpty()
        emptyHint.visibility = if (hint == null) View.GONE else View.VISIBLE
        emptyAction.text = action
        emptyAction.setOnClickListener { onAction() }
        emptyView.visibility = View.VISIBLE
    }

    private fun openViewer(photos: List<PhotoItem>, index: Int) {
        if (photos.isEmpty()) return
        val intent = Intent(this, PhotoViewActivity::class.java)
        intent.putStringArrayListExtra(
            PhotoViewActivity.EXTRA_PATHS,
            ArrayList(photos.map { it.localPath })
        )
        intent.putExtra(PhotoViewActivity.EXTRA_TIMES, photos.map { it.takenAtMs }.toLongArray())
        intent.putExtra(PhotoViewActivity.EXTRA_INDEX, index)
        startActivity(intent)
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private fun LinkState.isReady(): Boolean =
        this is LinkState.MediaReady || this is LinkState.Connected
}
