package com.goolton.g520.phone.ui.home

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.goolton.g520.core.chart.ChartSpec
import com.goolton.g520.core.chart.WaveChartView
import com.goolton.g520.core.eeg.EegBandpassFilter
import com.goolton.g520.core.eeg.EegControls
import com.goolton.g520.core.eeg.EegToggleAction
import com.goolton.g520.core.eeg.EegVoltage
import com.goolton.g520.core.model.EegState
import com.goolton.g520.core.model.FailReason
import com.goolton.g520.core.model.LinkState
import com.goolton.g520.phone.R
import com.goolton.g520.phone.ui.cast.CastActivity
import com.goolton.g520.phone.ui.common.PermissionDialog
import com.goolton.g520.phone.ui.common.ReplayPickerDialog
import com.goolton.g520.phone.ui.common.ScanDeviceDialog
import com.goolton.g520.phone.ui.highlight.HighlightActivity
import kotlinx.coroutines.launch
import java.util.Locale

class HomeActivity : AppCompatActivity() {

    private lateinit var vm: HomeViewModel
    private lateinit var pill: LinearLayout
    private lateinit var pillDot: View
    private lateinit var pillText: TextView
    private lateinit var connectionCard: LinearLayout
    private lateinit var connCircle: View
    private lateinit var connIcon: ImageView
    private lateinit var connTitle: TextView
    private lateinit var connSub: TextView
    private lateinit var connAction: TextView
    private lateinit var connButton: TextView
    private lateinit var eegChart: WaveChartView
    private lateinit var emotionChart: WaveChartView
    private lateinit var eegEmpty: View
    private lateinit var emotionEmpty: View
    private lateinit var eegSkeleton: View
    private lateinit var emotionSkeleton: View
    private lateinit var eegFooterLeft: TextView
    private lateinit var eegFooterRight: TextView
    private lateinit var emotionUnit: TextView
    private lateinit var emotionValue: TextView
    private lateinit var emotionDelta: TextView
    private lateinit var emotionFooterLeft: TextView
    private lateinit var emotionFooterRight: TextView
    private lateinit var demoButton: TextView
    private lateinit var castEntry: View
    private lateinit var castEntryText: TextView
    private lateinit var castEntryIcon: ImageView

    /** 采集控制条的副标题：说明这次采集覆盖哪两路数据。 */
    private lateinit var collectSub: TextView

    /** 回放选择弹窗；导入完成后要主动关掉它。 */
    private var replayDialog: android.app.Dialog? = null

    /**
     * 导入录制文件。
     *
     * 必须在构造期（字段初始化）注册：`registerForActivityResult` 只允许在
     * STARTED 之前调用，放到点击回调里会抛 IllegalStateException。
     * jsonl 没有标准 MIME，只能用通配类型，否则多数机型选不到该文件。
     */
    private val importRecording = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        importRecordingFrom(uri)
    }

    /** 脑电卡片上的「开始采集 / 停止采集」按钮。 */
    private lateinit var eegToggle: TextView

    private var lastState: HomeUiState? = null

    /** RMS 日志节流时间戳（10 秒一次，见 [updateEegRms]）。 */
    private var lastRmsLogAt = 0L

    /** 当前脑电窗口（秒）。点击脑电卡片标题可在 30 / 10 / 5 之间切换，便于真机对比观感。 */
    private var chartWindowSeconds = WINDOW_OPTIONS[DEFAULT_WINDOW_INDEX]

    /** 上次渲染的统一状态快照，避免每秒 ticker 触发整页重绘。 */
    private var renderedLink: LinkState? = null
    private var renderedEeg: EegState? = null

    /** 上次用于图表配置的采样率；变化时需要重建 spec。 */
    private var renderedSampleRate = -1

    private val enableBluetooth = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            vm.startScan()
        } else {
            toast(getString(R.string.conn_bt_off_title))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Pad 稿（P01–P15）全部是横屏版式，资源里也只有 layout-sw600dp-land。
        // 平板若以竖屏启动，会命中 layout/ 的手机竖屏稿（通栏单列），
        // 表现为「第一次打开像是手机版」。这里在 inflate 之前把平板方向固定为横屏，
        // 手机不受影响（仍按传感器自由旋转，用 layout/ 与 layout-land/）。
        if (isPad()) {
            val landscape =
                resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            if (!landscape) {
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
        }

        setContentView(R.layout.activity_home)
        vm = ViewModelProvider(this)[HomeViewModel::class.java]

        pill = findViewById(R.id.status_pill)
        pillDot = findViewById(R.id.status_dot)
        pillText = findViewById(R.id.status_text)
        connectionCard = findViewById(R.id.connection_card)
        connCircle = findViewById(R.id.conn_icon_circle)
        connIcon = findViewById(R.id.conn_icon)
        connTitle = findViewById(R.id.conn_title)
        connSub = findViewById(R.id.conn_sub)
        connAction = findViewById(R.id.conn_action)
        connButton = findViewById(R.id.conn_button)
        eegChart = findViewById(R.id.eeg_chart)
        emotionChart = findViewById(R.id.emotion_chart)
        eegEmpty = findViewById(R.id.eeg_empty)
        emotionEmpty = findViewById(R.id.emotion_empty)
        eegSkeleton = findViewById(R.id.eeg_skeleton)
        emotionSkeleton = findViewById(R.id.emotion_skeleton)
        eegFooterLeft = findViewById(R.id.eeg_footer_left)
        eegFooterRight = findViewById(R.id.eeg_footer_right)
        emotionUnit = findViewById(R.id.emotion_unit)
        emotionValue = findViewById(R.id.emotion_value)
        emotionDelta = findViewById(R.id.emotion_delta)
        emotionFooterLeft = findViewById(R.id.emotion_footer_left)
        emotionFooterRight = findViewById(R.id.emotion_footer_right)
        eegToggle = findViewById(R.id.btn_eeg_toggle)
        demoButton = findViewById(R.id.btn_demo)
        castEntry = findViewById(R.id.cast_entry)
        castEntryText = findViewById(R.id.cast_entry_text)
        castEntryIcon = findViewById(R.id.cast_entry_icon)
        collectSub = findViewById(R.id.collect_sub)

        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        // Pad（最短边 ≥ 600 dp）按 P03 设计稿固定 30 秒窗口；
        // 手机沿用 10 秒，便于在窄屏上看清波形细节。
        val pad = isPad()
        applyCharts(if (pad) 30 else WINDOW_OPTIONS[DEFAULT_WINDOW_INDEX])
        // 情绪图窗口与脑电共用同一档位，统一在 applyCharts 中设置
        // 横屏时图表更高，卡片本身也随之拉伸
        if (isLandscape && !pad) {
            // 只有手机横屏（layout-land，图表包在 ChartFrame 里按屏幕比例定高）才需要兜底最小高度。
            // Pad 的图表是 weight 撑满卡片剩余空间，再设 minimumHeight 反而会让视图撑出边界。
            eegChart.minimumHeight = dp(220)
            emotionChart.minimumHeight = dp(220)
        }
        eegChart.setBuffer(vm.container.eeg.eegBuffer)
        emotionChart.setBuffer(vm.container.eeg.emotionBuffer)

        // 脑电窗口切换：点标题在 30 / 10 / 5 秒间循环，用来在真机上对比观感
        findViewById<View>(R.id.eeg_card).setOnClickListener { cycleChartWindow() }
        findViewById<View>(R.id.emotion_card).setOnClickListener { cycleChartWindow() }
        eegToggle.setOnClickListener { onEegToggleClicked() }

        connButton.setOnClickListener { onConnectClicked() }
        connAction.setOnClickListener { onConnActionClicked() }
        // 数据回放：顶栏常驻按钮，真实连接 ↔ 历史录制随时切换。
        // 点「数据回放」先选录制（见 ReplayPickerDialog），回放中变成「退出回放」。
        demoButton.setOnClickListener { onDemoToggled() }
        connButton.setOnLongClickListener {
            onDemoToggled()
            true
        }
        // 名称只在长按时才进入修改，避免误触；常规修改入口在「未找到设备」的卡片上
        pill.setOnLongClickListener {
            showScanDialog()
            true
        }
        findViewById<ImageButton>(R.id.btn_home_refresh).setOnClickListener { onRefreshClicked() }
        findViewById<View>(R.id.album_entry).setOnClickListener {
            // 相册入口先进「高光时刻」：用户要的是挑出来的那几张，
            // 全量网格是它的下一站（高光页里退出即到相册）。
            startActivity(Intent(this, HighlightActivity::class.java))
        }
        castEntry.setOnClickListener { onCastClicked() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    vm.uiState.collect { state ->
                        lastState = state
                        // 采集完全由用户手动触发（脑电卡片的「开始采集」按钮），
                        // 连接成功后不再自动下发 eeg_start。
                        render(state)
                    }
                }
                // D21：秒级时钟只刷新「X 秒前更新」与 RMS 这两行文本
                launch {
                    vm.ticker.collect { now ->
                        renderRelativeTime(now)
                        updateEegRms()
                    }
                }
            }
        }

        // 演示入口：`am start -n <pkg>/.ui.home.HomeActivity --ez replay true`
        // 幂等：Activity 重建时 Intent 仍在，重复触发不能把已在跑的演示停掉
        if (intent?.getBooleanExtra(EXTRA_REPLAY, false) == true && !vm.isReplaying) {
            connButton.post { onDemoToggled() }
        }
    }

    override fun onStart() {
        super.onStart()
        eegChart.start()
        emotionChart.start()
        vm.reloadPhotos()
    }

    override fun onStop() {
        eegChart.stop()
        emotionChart.stop()
        super.onStop()
    }

    // ---------- 连接流程 ----------

    private fun onConnectClicked() {
        // 演示中不允许同时连真机：先退出演示，再走正常连接流程
        if (vm.isReplaying) {
            vm.exitDemo()
            lastState?.let { render(it) }
        }
        when (lastState?.link) {
            is LinkState.Offline, is LinkState.Failed, null -> beginConnectFlow()
            is LinkState.Scanning, is LinkState.Connecting -> vm.cancelScan()
            is LinkState.Connected, is LinkState.MediaReady -> vm.disconnect()
        }
    }

    private fun onRefreshClicked() {
        // 回放中下拉刷新＝从头再播一遍，比什么都不做更符合直觉
        if (vm.isReplaying) {
            val name = vm.currentRecording?.name
            val ok = vm.restartReplay()
            toast(
                getString(
                    when {
                        !ok -> R.string.demo_failed_toast
                        name != null -> R.string.demo_restart_toast
                        else -> R.string.demo_failed_toast
                    },
                    name ?: ""
                )
            )
            lastState?.let { render(it) }
            return
        }
        when (lastState?.link) {
            is LinkState.Connected, is LinkState.MediaReady -> vm.refresh()
            else -> beginConnectFlow()
        }
    }

    /**
     * 首页「眼镜模式」入口：看眼镜端实时画面。
     *
     * 入口在未连接时已置灰，这里保留兜底拦截：投屏指令必须经 BLE 下发，
     * 真正离线（眼镜都没连）时不进入页面。
     */
    private fun onCastClicked() {
        when (lastState?.link) {
            is LinkState.MediaReady, is LinkState.Connected ->
                startActivity(Intent(this, CastActivity::class.java))

            else -> toast(getString(R.string.cast_need_connect))
        }
    }

    /**
     * 手动开关 EEG 采集。
     *
     * 判定规则收敛在 [EegControls]：**在跑就停止，没跑才要求连接**。
     * 停止是纯本地动作（关 UDP、收尾落盘），断线时必须也能点——
     * 否则会出现「按钮显示停止采集，但点了没反应」。
     */
    private fun onEegToggleClicked() {
        // 回放中：这个按钮的语义变成「退出回放」，不要走 BLE 分支
        if (vm.isReplaying) {
            vm.exitDemo()
            toast(getString(R.string.demo_stopped_toast))
            lastState?.let { render(it) }
            return
        }
        // 以会话真实状态决定「开始」还是「停止」，不看 lastState。
        // 两者可能差一帧：界面显示「停止采集」时会话已回到 Idle 的话，
        // 按 lastState 判断会再启动一次，表现为「点了停止却还在采集」。
        val link = lastState?.link ?: LinkState.Offline
        val eeg = vm.container.eeg.state.value
        when (EegControls.action(eeg, link)) {
            EegToggleAction.STOP -> {
                vm.stopEeg()
                // 停止会把这一段录制落盘，提示文件名，用户才知道去回放里找哪一条。
                // Preparing 阶段取消时一个包都没收到，谈不上「停止」，用「取消」更准。
                val saved = vm.container.eeg.lastRecording
                toast(
                    when {
                        saved != null ->
                            getString(R.string.eeg_saved_toast, saved.name.removeSuffix(".jsonl"))
                        eeg is EegState.Preparing -> getString(R.string.eeg_cancelled_toast)
                        else -> getString(R.string.eeg_stopped_toast)
                    }
                )
            }
            // 只有「开始」需要蓝牙：要在 BLE 上发 eeg_start。
            // 停止是纯本地动作（关 UDP、收尾落盘），断线时也必须能点。
            EegToggleAction.START -> {
                vm.startEeg()
                toast(getString(R.string.eeg_started_toast))
            }
            EegToggleAction.NEED_CONNECTION -> toast(getString(R.string.eeg_need_connect))
        }
    }

    /**
     * 顶栏「数据回放 / 退出回放」。
     *
     * 未在回放：先弹出录制清单让用户选一段（[ReplayPickerDialog]），选中即开始；
     * 正在回放：直接退出。
     *
     * 回放与真实连接互斥：开始时由 ViewModel 断开眼镜并停掉 EEG 会话；
     * 退出后回到未连接状态，用户可重新连接真机。任何界面状态下都能点。
     */
    private fun onDemoToggled() {
        if (vm.isReplaying) {
            vm.exitDemo()
            toast(getString(R.string.demo_stopped_toast))
            lastState?.let { render(it) }
            return
        }
        replayDialog = ReplayPickerDialog.show(
            activity = this,
            store = vm.container.recordings,
            recordingsProvider = { vm.recordings() },
            activeId = vm.currentRecording?.id,
            onPicked = { startReplay(it) },
            onRequestImport = { importRecording.launch(arrayOf("*/*")) }
        )
    }

    /**
     * 把系统文件选择器选中的文件拷进录制目录并立即回放。
     *
     * 拷贝与统计都是 IO，放后台线程；失败只在界面上提示，不改变当前状态。
     */
    private fun importRecordingFrom(uri: android.net.Uri) {
        runCatching { replayDialog?.dismiss() }
        replayDialog = null
        lifecycleScope.launch {
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val name = runCatching {
                    contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                        val index = cursor.getColumnIndex(
                            android.provider.OpenableColumns.DISPLAY_NAME
                        )
                        if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
                    }
                }.getOrNull()
                val stream = contentResolver.openInputStream(uri)
                if (stream == null) {
                    Result.failure<com.goolton.g520.core.eeg.EegRecording>(
                        IllegalStateException("无法读取所选文件")
                    )
                } else {
                    vm.container.recordings.import(stream, name)
                }
            }
            result.onSuccess { recording ->
                toast(getString(R.string.replay_import_done, recording.name))
                startReplay(recording)
            }.onFailure { error ->
                toast(
                    getString(
                        R.string.replay_import_failed,
                        error.message ?: error.javaClass.simpleName
                    )
                )
            }
        }
    }

    /** 统一起播：记录「是否断开过真实连接」，用于给出更准确的提示。 */
    private fun startReplay(recording: com.goolton.g520.core.eeg.EegRecording) {
        val link = lastState?.link
        val wasConnected = link is LinkState.Connected || link is LinkState.MediaReady
        val started = vm.startReplay(recording)
        toast(
            getString(
                when {
                    !started -> R.string.demo_failed_toast
                    wasConnected -> R.string.demo_started_offline_toast
                    else -> R.string.demo_started_toast
                },
                recording.name
            )
        )
        // 状态推送有 1 秒节流，立即按最新快照重绘一次，点击才有即时反馈
        lastState?.let { render(it) }
    }

    /** 连接卡片右侧小按钮：按当前含义分派，不做隐式动作。 */
    private fun onConnActionClicked() {
        when (connActionKind) {
            ActionKind.CANCEL -> vm.cancelScan()
            ActionKind.DISCONNECT -> vm.disconnect()
            ActionKind.NONE -> Unit
        }
    }

    /** 连接卡片右侧小按钮当前的含义，渲染时设定，点击时分派。 */
    private enum class ActionKind { NONE, CANCEL, DISCONNECT }

    private var connActionKind = ActionKind.NONE

    /**
     * 连接前置条件：**每次都要求用户输入眼镜名称**，再要权限，最后扫描。
     *
     * 名称不持久化，也不预填历史值，符合「每次连接都由用户自己输入」的要求。
     */
    /**
     * 连接流程：先确保权限与蓝牙就绪，再弹出「扫描并选择设备」。
     *
     * 不再要求用户输入广播名称：现场同名设备多，让用户按名称与 RSSI 自行选择。
     */
    private fun beginConnectFlow() {
        ensurePermissionsThenScan()
    }

    /** 权限与蓝牙就绪后，打开扫描选择弹窗。 */
    private fun showScanDialog() {
        ScanDeviceDialog.show(this, vm.container.link) { device ->
            vm.container.link.connectTo(device)
        }
    }

    /** 显示用的设备名：已连接时用眼镜广播出来的真实名称，否则用产品名「脑机眼镜」。 */
    private fun deviceName(): String {
        val link = lastState?.link
        if (link is LinkState.Connected) return link.deviceName
        if (link is LinkState.MediaReady) return link.deviceName
        return getString(R.string.glasses_name)
    }

    private fun ensurePermissionsThenScan() {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            checkBluetoothAndScan()
        } else {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQUEST_BLE)
        }
    }

    private fun requiredPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun checkBluetoothAndScan() {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) {
            toast(getString(R.string.conn_bt_off_title))
            return
        }
        if (!adapter.isEnabled) {
            enableBluetooth.launch(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        // 扫描由弹窗内部触发；这里只打开选择界面
        showScanDialog()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_BLE) return
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            checkBluetoothAndScan()
        } else {
            PermissionDialog.show(this)
        }
    }

    /** 应用脑电窗口配置；窗口变化会重建 spec，图表随即可见。 */
    /**
     * 两张图共用同一档窗口（5 / 10 / 30 秒），切换时一起变。
     *
     * 两张图的**画法不同**（脑电 min-max 区间、情绪单值趋势），但**时间窗口一致**，
     * 便于对照「同一段时间里脑电波动与情绪变化的关系」。
     *
     * 情绪缓冲只有 1800 点（按秒落点 = 30 分钟），30 秒窗口仅用到 30 点，
     * 因此窗口上限受档位约束，不会拉出空白。
     */
    private fun applyCharts(seconds: Int) {
        chartWindowSeconds = seconds
        eegChart.setSpec(
            ChartSpec(
                windowSeconds = seconds.toFloat(),
                // 脑电按「每格微伏数」缩放后绘制；换算规则集中在 EegVoltage
                valueScale = EegVoltage.MICROVOLTS_PER_COUNT.toFloat(),
                // raw 约 2 包/秒（每包 256 点）。30 fps 会让每包重复重绘 15 次，
                // 10 fps 仍有 5 帧余量，视觉无差别。
                refreshFps = 10,
                lineColor = ContextCompat.getColor(this, R.color.primary),
                gridColor = ContextCompat.getColor(this, R.color.chart_grid),
                sameXInBucket = true,
                // 0.1–45 Hz 零相位带通：与 Python 验证图（bci_live_desktop.py 的
                // bandpass）同算法。原始数据含直流漂移与高频噪声，不滤的话画出来
                // 是一条上下乱窜的粗带，看不出脑电节律。
                bandLowHz = EegBandpassFilter.EEG_BAND_LOW_HZ,
                bandHighHz = EegBandpassFilter.EEG_BAND_HIGH_HZ,
                sampleRateHz = (lastState?.sampleRate ?: vm.container.eeg.sampleRate).toFloat()
            )
        )
        emotionChart.setSpec(
            ChartSpec(
                windowSeconds = seconds.toFloat(),
                // 情绪是慢变量，刷新率低即可
                refreshFps = 2,
                lineColor = ContextCompat.getColor(this, R.color.primary),
                gridColor = ContextCompat.getColor(this, R.color.chart_grid),
                // 纵轴固定 0–100：情绪是协议约定的 0–100 分值（见 emotion_range）。
                //
                // 不能用自适应：情绪包 valid=false 时按 0 落点（产品决定 2026-12-04），
                // 一段时间全 0 时自适应会把值域压成 -1..1，于是 0 被画在图高一半处，
                // 看起来像「曲线悬在中间 + 下方填了一块」；固定量程后 0 正确落在底部。
                fixedMinY = 0f,
                fixedMaxY = 100f,
                fill = true,
                fillStartColor = 0x406750A4,
                fillEndColor = 0x006750A4,
                sameXInBucket = false
            )
        )
        updateChartFooters()
    }

    /** 点任一张图表卡片：两张图一起切换到下一档窗口。 */
    private fun cycleChartWindow() {
        val index = (WINDOW_OPTIONS.indexOf(chartWindowSeconds) + 1) % WINDOW_OPTIONS.size
        applyCharts(WINDOW_OPTIONS[index])
        lastState?.let { render(it) }
        toast(getString(R.string.eeg_window_n, chartWindowSeconds))
    }

    /** 同步两张卡的底部说明；只改文本，不整页重绘。 */
    private fun updateChartFooters() {
        val rate = lastState?.sampleRate ?: vm.container.eeg.sampleRate
        eegFooterLeft.text = getString(R.string.eeg_window_source_band, chartWindowSeconds, rate)
        emotionFooterLeft.text = getString(R.string.emotion_source_window_n, chartWindowSeconds)
    }

    // ---------- 渲染 ----------

    private fun render(state: HomeUiState) {
        val link = state.link
        val demo = state.demo
        // 演示模式没有 BLE 连接，但数据在跑：把「有数据」这件事统一成 live，
        // 否则 link=Offline 会让界面错误地显示空态/骨架。
        val started = demo || link is LinkState.Connected || link is LinkState.MediaReady
        val streaming = demo || state.eeg is EegState.Streaming || state.eeg is EegState.Stalled
        // 演示刚点开时第一个包还没到（约 0.5 s），此时走骨架屏而不是空态，
        // 否则会出现「已点演示却显示没有数据」的闪烁。
        val hasEegData = vm.container.eeg.eegBuffer.size > 2
        val preparing = started && (!streaming || (demo && !hasEegData))

        // 采样率变了（固件配置差异）必须重建 spec：0.1–45 Hz 带通要靠它把 Hz 换算成频点
        if (state.sampleRate != renderedSampleRate) {
            renderedSampleRate = state.sampleRate
            applyCharts(chartWindowSeconds)
        }

        renderPill(link, demo)
        renderConnection(link, state.eeg, started, demo, state.replayName)
        renderDemoButton(demo)
        renderCastEntry(link is LinkState.Connected || link is LinkState.MediaReady)
        renderEegToggle(link, state.eeg)
        renderEeg(state.eeg, streaming, preparing, state)
        renderEmotion(streaming, preparing, state)

        renderedLink = link
        renderedEeg = state.eeg
    }

    /**
     * 顶栏演示按钮的两种形态，明确告诉用户「现在看的是哪一路数据」。
     *
     * - 未演示：浅紫底「数据演示」，点一下进入
     * - 演示中：实心主色「退出演示」，点一下回到真实连接
     */
    private fun renderDemoButton(demo: Boolean) {
        demoButton.text = getString(if (demo) R.string.demo_exit else R.string.demo_enter)
        demoButton.setBackgroundResource(
            if (demo) R.drawable.bg_demo_active else R.drawable.bg_tonal_chip
        )
        demoButton.setTextColor(
            ContextCompat.getColor(
                this,
                if (demo) R.color.on_primary else R.color.on_primary_container
            )
        )
    }

    /**
     * 眼镜模式入口的可用态。
     *
     * 投屏需要先有 BLE 连接才能下发 `cast_start`，因此未连接眼镜时入口置灰、
     * 不可点击；连上之后恢复青绿容器样式。
     */
    private fun renderCastEntry(connected: Boolean) {
        castEntry.isEnabled = connected
        castEntry.isClickable = connected
        castEntry.alpha = 1f
        castEntry.setBackgroundResource(
            if (connected) R.drawable.bg_cast_entry else R.drawable.bg_cast_entry_disabled
        )
        val color = ContextCompat.getColor(
            this,
            if (connected) R.color.on_cast_container else R.color.offline_dot
        )
        castEntryText.setTextColor(color)
        castEntryIcon.imageTintList = ColorStateList.valueOf(color)
    }

    /**
     * 脑电右脚数值：显示**窗口内带通信号的 RMS**，不是单点瞬时值。
     *
     * 512 Hz 下单点值每秒都在几十 μV 之间乱跳，没有可读性，也无法与
     * Python 验证图的 `RMS 83 μV` 对照；RMS 才代表这段时间的能量水平。
     */
    private fun updateEegRms() {
        val eeg = lastState?.eeg
        val live = eeg is EegState.Streaming || eeg is EegState.Stalled
        val rms = eegChart.windowRmsUv
        eegFooterRight.text = if (live && rms != null && rms.isFinite()) {
            getString(R.string.eeg_rms, String.format(Locale.US, "%.1f", rms))
        } else {
            getString(R.string.no_value)
        }
        // 现场核对用：图表持续重绘导致 uiautomator 拿不到 idle，无法用 UI 树读文本，
        // 这里每 10 秒把窗口 RMS 打一行日志，可与 Python 端 `rms()` 直接对照。
        if (live && rms != null && rms.isFinite()) {
            val now = System.currentTimeMillis()
            if (now - lastRmsLogAt >= 10_000L) {
                lastRmsLogAt = now
                android.util.Log.d(
                    "G520Rms",
                    "窗口 RMS = ${String.format(Locale.US, "%.2f", rms)} μV " +
                        "(窗口 ${chartWindowSeconds}s, ${chartWindowSeconds * vm.container.eeg.sampleRate} 点)"
                )
            }
        }
    }

    /** D21：只改一行文本，不碰背景、不碰图表。 */
    private fun renderRelativeTime(now: Long) {
        val state = lastState ?: return
        if (state.link !is LinkState.Connected && state.link !is LinkState.MediaReady) return
        val streaming = state.eeg as? EegState.Streaming ?: return
        connSub.text = getString(R.string.push_with_age, formatAge(now - streaming.lastAtMs))
    }

    private fun formatAge(ageMs: Long): String {
        val seconds = (ageMs.coerceAtLeast(0) / 1000f)
        return String.format(Locale.US, "%.1f", seconds)
    }

    /**
     * 采集控制条按钮的四种形态。
     *
     * 按钮原先在脑电卡片标题里，看起来像只控制脑电信号；实际上一次
     * `eeg_start` 会同时让眼镜下发 `raw`（波形）与 `result`（情绪），
     * 因此控制条放在两张卡片之外，副标题也明说覆盖两路数据。
     *
     * - 未连接：置灰，文案「开始采集」
     * - Preparing：可点，文案「取消」（等首包时唯一的出口）
     * - Streaming / Stalled：可点，文案「停止采集」
     * - Idle / Error：可点，文案「开始采集」（Error 时副标题写出失败原因）
     */
    private fun renderEegToggle(link: LinkState, eeg: EegState) {
        // 回放优先：数据不来自眼镜，按钮语义变成「退出回放」
        if (vm.isReplaying) {
            eegToggle.text = getString(R.string.demo_exit)
            eegToggle.isEnabled = true
            eegToggle.alpha = 1f
            eegToggle.setBackgroundResource(R.drawable.bg_demo_active)
            collectSub.text = getString(
                R.string.replay_title, vm.currentRecording?.name ?: ""
            )
            return
        }
        val connected = link is LinkState.Connected || link is LinkState.MediaReady
        when {
            eeg is EegState.Preparing -> {
                // 仍可点：点它就是取消本次采集。
                // 以前这里置灰，若眼镜一直不推包（Preparing 不会自行结束），
                // 按钮就成了死区——既停不掉也重试不了，只能杀进程。
                eegToggle.text = getString(R.string.eeg_cancel_manual)
                eegToggle.isEnabled = true
                eegToggle.alpha = 1f
                eegToggle.setBackgroundResource(R.drawable.bg_tonal_chip)
                collectSub.text = getString(R.string.collect_sub_starting)
            }
            eeg is EegState.Streaming || eeg is EegState.Stalled -> {
                eegToggle.text = getString(R.string.eeg_stop_manual)
                eegToggle.isEnabled = true
                eegToggle.alpha = 1f
                // 运行中用浅紫底，停止才是主色：避免整屏都是强调色
                eegToggle.setBackgroundResource(R.drawable.bg_tonal_chip)
                collectSub.text = getString(R.string.collect_sub_live)
            }
            else -> {
                eegToggle.text = getString(R.string.eeg_start_manual)
                eegToggle.isEnabled = connected
                eegToggle.alpha = if (connected) 1f else 0.4f
                eegToggle.setBackgroundResource(R.drawable.bg_demo_active)
                // 失败原因必须写出来：只说「可开始采集」等于让用户自己猜
                collectSub.text = when {
                    eeg is EegState.Error -> getString(R.string.collect_sub_failed, eeg.reason)
                    connected -> getString(R.string.collect_sub_idle)
                    else -> getString(R.string.collect_sub_offline)
                }
            }
        }
        // 运行中的按钮文字用深紫，配合浅紫底；其余用白字
        eegToggle.setTextColor(
            ContextCompat.getColor(
                this,
                if (eeg is EegState.Streaming || eeg is EegState.Stalled ||
                    eeg is EegState.Preparing
                ) {
                    R.color.on_primary_container
                } else {
                    R.color.on_primary
                }
            )
        )
    }

    private fun renderPill(link: LinkState, demo: Boolean) {
        val bg: Int
        val dot: Int
        val text: String
        val color: Int
        when {
            // 演示优先：此时 link 必然是 Offline，但屏幕上确实在跑数据
            demo -> {
                bg = R.drawable.bg_pill_scanning
                dot = R.drawable.bg_dot_primary
                text = getString(R.string.demo_pill)
                color = R.color.on_primary_container
            }
            link is LinkState.Scanning -> {
                bg = R.drawable.bg_pill_scanning
                dot = R.drawable.bg_dot_primary
                text = getString(R.string.pill_scanning, deviceName())
                color = R.color.on_primary_container
            }
            link is LinkState.Failed && link.reason == FailReason.NOT_FOUND -> {
                // 与连接卡片保持一致：没搜到眼镜时仍然在找这副眼镜，
                // 胶囊不能一边说「未连接」、卡片一边说「正在搜索」。
                bg = R.drawable.bg_pill_scanning
                dot = R.drawable.bg_dot_primary
                text = getString(R.string.pill_scanning, deviceName())
                color = R.color.on_primary_container
            }
            link is LinkState.Connecting -> {
                bg = R.drawable.bg_pill_scanning
                dot = R.drawable.bg_dot_primary
                text = getString(R.string.pill_connecting)
                color = R.color.on_primary_container
            }
            link is LinkState.Connected || link is LinkState.MediaReady -> {
                bg = R.drawable.bg_pill_online
                dot = R.drawable.bg_dot_online
                text = getString(R.string.pill_connected, deviceName())
                color = R.color.online_text
            }
            else -> {
                bg = R.drawable.bg_pill_offline
                dot = R.drawable.bg_dot_offline
                text = getString(R.string.pill_offline)
                color = R.color.offline_text
            }
        }
        pill.setBackgroundResource(bg)
        pillDot.setBackgroundResource(dot)
        pillText.text = text
        pillText.setTextColor(ContextCompat.getColor(this, color))
    }

    private fun renderConnection(
        link: LinkState,
        eeg: EegState,
        started: Boolean,
        demo: Boolean,
        replayName: String?
    ) {
        connectionCard.setBackgroundResource(R.drawable.bg_card)
        connCircle.setBackgroundResource(R.drawable.bg_circle_offline)
        connIcon.setImageResource(R.drawable.ic_bluetooth)
        connIcon.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, R.color.offline_dot)
        )
        connTitle.setTextColor(ContextCompat.getColor(this, R.color.on_surface))
        connAction.visibility = View.GONE
        connButton.visibility = View.GONE
        connActionKind = ActionKind.NONE

        when {
            // 演示模式：数据来自本地素材，卡片改说「在放什么」，不提供断开按钮
            demo -> {
                connCircle.setBackgroundResource(R.drawable.bg_circle_primary)
                connIcon.setImageResource(R.drawable.ic_wave)
                connIcon.imageTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.primary)
                )
                connTitle.text = getString(R.string.replay_title, replayName ?: "")
                connSub.text = getString(R.string.replay_sub)
            }
            link is LinkState.Scanning -> {
                connCircle.setBackgroundResource(R.drawable.bg_circle_primary)
                connIcon.setImageResource(R.drawable.ic_bluetooth)
                connIcon.imageTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.primary)
                )
                connTitle.text = getString(R.string.conn_scanning_title, deviceName())
                connSub.text = getString(R.string.conn_scanning_sub)
                connAction.text = getString(R.string.cancel)
                connActionKind = ActionKind.CANCEL
                connAction.visibility = View.VISIBLE
            }
            link is LinkState.Connecting -> {
                connCircle.setBackgroundResource(R.drawable.bg_circle_primary)
                connIcon.imageTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.primary)
                )
                connTitle.text = getString(R.string.conn_connecting_title, deviceName())
                connSub.text = getString(R.string.conn_scanning_sub)
                connAction.text = getString(R.string.cancel)
                connActionKind = ActionKind.CANCEL
                connAction.visibility = View.VISIBLE
            }
            started -> {
                connCircle.setBackgroundResource(R.drawable.bg_circle_online)
                connIcon.setImageResource(R.drawable.ic_check)
                connTitle.text = getString(R.string.conn_connected_title, deviceName())
                connSub.text = if (eeg is EegState.Streaming) {
                    getString(R.string.push_with_age, formatAge(System.currentTimeMillis() - eeg.lastAtMs))
                } else {
                    getString(R.string.conn_preparing_sub)
                }
                connAction.text = getString(R.string.disconnect)
                connActionKind = ActionKind.DISCONNECT
                connAction.visibility = View.VISIBLE
            }
            link is LinkState.Failed -> {
                // 「没搜到」不是故障，只是还没找着：文案与视觉都跟搜索中一致。
                // 蓝牙关闭 / 服务不通 / 协议错误 / 连接超时才是真正的失败，用红色错误态。
                val notFound = link.reason == FailReason.NOT_FOUND
                if (notFound) {
                    connCircle.setBackgroundResource(R.drawable.bg_circle_primary)
                    connIcon.setImageResource(R.drawable.ic_bluetooth)
                    connIcon.imageTintList = ColorStateList.valueOf(
                        ContextCompat.getColor(this, R.color.primary)
                    )
                } else {
                    connectionCard.setBackgroundResource(R.drawable.bg_card_error)
                    connTitle.setTextColor(ContextCompat.getColor(this, R.color.on_error_container))
                }
                connTitle.text = when (link.reason) {
                    FailReason.BLUETOOTH_OFF -> getString(R.string.conn_bt_off_title)
                    FailReason.SERVICE_UNREACHABLE -> getString(R.string.conn_service_fail_title)
                    FailReason.PROTOCOL -> getString(R.string.conn_protocol_fail_title)
                    FailReason.TIMEOUT -> getString(R.string.conn_timeout_title)
                    // 没搜到眼镜与「正在搜索」是同一件事：都是还没找到这副眼镜。
                    // 标题保持「正在搜索 脑机眼镜…」，不给用户看「未找到 高光时刻」
                    // 这类把应用名当设备名的文案；能否继续找由「重新搜索」按钮表达。
                    else -> getString(R.string.conn_scanning_title, deviceName())
                }
                connSub.text = when (link.reason) {
                    FailReason.BLUETOOTH_OFF -> getString(R.string.conn_bt_off_sub)
                    FailReason.SERVICE_UNREACHABLE -> getString(R.string.conn_service_fail_sub)
                    FailReason.TIMEOUT -> getString(R.string.conn_timeout_sub)
                    else -> getString(R.string.conn_scanning_sub)
                }
                // 失败态只留一个动作：重新搜索（点开设备列表）。
                // 扫描已改为「列出设备由用户选」，没有输入名称这一步，
                // 因此不再需要「修改名称」这类右侧小按钮。
                connButton.text = getString(R.string.rescan)
                connButton.visibility = View.VISIBLE
            }
            else -> {
                connTitle.text = getString(R.string.conn_offline_title)
                connSub.text = getString(R.string.conn_offline_sub)
                connButton.text = getString(R.string.connect)
                connButton.visibility = View.VISIBLE
            }
        }
    }

    private fun renderEeg(
        eeg: EegState,
        streaming: Boolean,
        preparing: Boolean,
        state: HomeUiState
    ) {
        val hasData = vm.container.eeg.eegBuffer.size > 2
        eegChart.showStalledMark = eeg is EegState.Stalled
        when {
            streaming && hasData -> {
                eegChart.visibility = View.VISIBLE
                eegEmpty.visibility = View.GONE
                eegSkeleton.visibility = View.GONE
                eegFooterLeft.text = getString(R.string.eeg_window_source_band, chartWindowSeconds, state.sampleRate)
                updateEegRms()
            }
            preparing -> {
                eegChart.visibility = View.GONE
                eegEmpty.visibility = View.GONE
                eegSkeleton.visibility = View.VISIBLE
                eegFooterLeft.text = getString(R.string.eeg_window_source_band, chartWindowSeconds, state.sampleRate)
                eegFooterRight.text = getString(R.string.no_value)
            }
            else -> {
                eegChart.visibility = View.GONE
                eegSkeleton.visibility = View.GONE
                eegEmpty.visibility = View.VISIBLE
                eegFooterLeft.text = getString(R.string.eeg_window_source_band, chartWindowSeconds, state.sampleRate)
                eegFooterRight.text = getString(R.string.no_value)
            }
        }
    }

    private fun renderEmotion(streaming: Boolean, preparing: Boolean, state: HomeUiState) {
        // 只有「仍然有效」才显示数值；valid=false 持续超过阈值后应回到空态，
        // 否则屏幕会一直挂着一个早已停止更新的旧值，看起来像实时数据。
        val emotion = if (streaming && state.emotionFresh) state.latestEmotion else null
        val hasData = vm.container.eeg.emotionBuffer.size > 0
        when {
            emotion != null -> {
                emotionUnit.visibility = View.GONE
                emotionValue.visibility = View.VISIBLE
                emotionValue.text = emotion.toString()
                val delta = state.emotionDelta
                if (delta != null && delta != 0) {
                    emotionDelta.visibility = View.VISIBLE
                    emotionDelta.text = (if (delta > 0) "+" else "") + delta
                } else {
                    emotionDelta.visibility = View.GONE
                }
                emotionChart.visibility = if (hasData) View.VISIBLE else View.GONE
                emotionEmpty.visibility = if (hasData) View.GONE else View.VISIBLE
                emotionSkeleton.visibility = View.GONE
                emotionFooterLeft.text = getString(R.string.emotion_source_window_n, chartWindowSeconds)
                // D8：不显示文字档位，只显示数值
                emotionFooterRight.text = getString(R.string.no_value)
            }
            hasData && streaming -> {
                // 有历史曲线但当前无有效值：曲线保持连续（无效点已按 0 落位），
                // 但数值区不能显示过期旧值，改为 — 并提示等待算法输出。
                emotionUnit.visibility = View.GONE
                emotionValue.visibility = View.VISIBLE
                emotionValue.text = getString(R.string.no_value)
                emotionDelta.visibility = View.GONE
                emotionChart.visibility = View.VISIBLE
                emotionEmpty.visibility = View.GONE
                emotionSkeleton.visibility = View.GONE
                emotionFooterLeft.text = getString(R.string.emotion_source_window_n, chartWindowSeconds)
                emotionFooterRight.text = getString(R.string.emotion_waiting)
            }
            preparing -> {
                emotionUnit.visibility = View.VISIBLE
                emotionValue.visibility = View.GONE
                emotionDelta.visibility = View.GONE
                emotionChart.visibility = View.GONE
                emotionEmpty.visibility = View.GONE
                emotionSkeleton.visibility = View.VISIBLE
                emotionFooterLeft.text = getString(R.string.emotion_source)
                emotionFooterRight.text = getString(R.string.no_value)
            }
            else -> {
                emotionUnit.visibility = View.VISIBLE
                emotionValue.visibility = View.GONE
                emotionDelta.visibility = View.GONE
                emotionChart.visibility = View.GONE
                emotionSkeleton.visibility = View.GONE
                emotionEmpty.visibility = View.VISIBLE
                emotionFooterLeft.text = getString(R.string.emotion_source)
                emotionFooterRight.text = getString(R.string.no_value)
            }
        }
    }

    /**
     * 脑电数值。`raw` 包是 16 位有符号原始值，物理单位待驱动确认（§8 待联调），
     * 所以这里只显示数值 + 不写死 µV，等 D2 定了再补单位。
     */
    /** 脑电数值展示，单位与换算统一由 [EegVoltage] 决定（当前为 μV）。 */
    private fun eegValue(value: Float?): String = EegVoltage.format(value)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** 是否运行在平板形态（最短边 ≥ 600 dp，标准 Android 平板门槛）。 */
    private fun isPad(): Boolean =
        resources.configuration.smallestScreenWidthDp >= 600

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val REQUEST_BLE = 41

        /**
         * 脑电窗口候选（秒）。512 Hz 下 10 秒 = 5120 点、约 1000 px 宽时每像素 5 点，
         * 比 30 秒（每像素 15 点）更能看出波形细节，同时仍能容纳完整的呼吸/慢波起伏。
         */
        val WINDOW_OPTIONS = intArrayOf(30, 10, 5)

        /** 默认 10 秒：用来评估「缩短窗口」的观感（D24 方向 B）。 */
        const val DEFAULT_WINDOW_INDEX = 1

        /** 演示入口：Intent 里带这个 extra 就自动开始回放。 */
        const val EXTRA_REPLAY = "replay"
    }
}
