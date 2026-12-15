package com.goolton.g520.phone.ui.cast

import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.goolton.g520.phone.G520App
import com.goolton.g520.phone.R
import com.goolton.g520.phone.cast.CastFailure
import com.goolton.g520.phone.cast.CastRepository
import com.goolton.g520.phone.cast.CastState
import com.goolton.g520.phone.cast.CastTransport
import kotlinx.coroutines.launch

/**
 * 眼镜模式：全屏显示眼镜 HUD 的实时画面。
 *
 * 页面只负责“把 Surface 交给 [CastRepository]”和“按状态显示文案”，
 * 连接、握手、解码、丢帧策略全在仓库层，退出页面即收流。
 */
class CastActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var cast: CastRepository

    private lateinit var surfaceView: SurfaceView
    private lateinit var topBar: View
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var topSub: TextView
    private lateinit var overlay: View
    private lateinit var progress: ProgressBar
    private lateinit var overlayTitle: TextView
    private lateinit var overlaySub: TextView
    private lateinit var overlayAction: TextView

    private var surfaceReady = false
    private var lastHost: String = ""
    private var wasStreaming = false
    private var chromeVisible = true

    private val hideChrome = Runnable {
        if (wasStreaming) {
            chromeVisible = false
            topBar.visibility = View.GONE
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 看画面时不能锁屏；电源键仍可正常熄屏
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_cast)

        cast = (application as G520App).container.cast

        surfaceView = findViewById(R.id.cast_surface)
        topBar = findViewById(R.id.cast_top)
        statusDot = findViewById(R.id.cast_status_dot)
        statusText = findViewById(R.id.cast_status_text)
        topSub = findViewById(R.id.cast_top_sub)
        overlay = findViewById(R.id.cast_overlay)
        progress = findViewById(R.id.cast_progress)
        overlayTitle = findViewById(R.id.cast_overlay_title)
        overlaySub = findViewById(R.id.cast_overlay_sub)
        overlayAction = findViewById(R.id.cast_overlay_action)

        findViewById<ImageButton>(R.id.btn_cast_back).setOnClickListener { finish() }
        overlayAction.setOnClickListener { retry() }
        surfaceView.setOnClickListener { toggleChrome() }
        surfaceView.holder.addCallback(this)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                cast.state.collect(::render)
            }
        }
    }

    override fun onDestroy() {
        cast.stop()
        super.onDestroy()
    }

    // ---------- Surface ----------

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        // 调试直连：`am start ... --es cast_host 10.0.0.5`
        val debugHost = if (com.goolton.g520.phone.BuildConfig.DEBUG) {
            intent?.getStringExtra(EXTRA_DEBUG_HOST)
        } else {
            null
        }
        if (debugHost != null && cast.startDirect(holder.surface, debugHost)) {
            return
        }
        // 进入页面（或 Surface 重建）后立刻请求眼镜开始投屏
        cast.start(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        cast.stop()
    }

    private fun retry() {
        if (!surfaceReady) return
        android.util.Log.i("G520Cast", "[ui] 用户点击重试（surfaceReady=$surfaceReady）")
        // 先给即时反馈：重试往往很快以同一原因失败，若只依赖状态流，
        // 界面可能看不到任何变化（见 CastState.Failed.attempt 的说明）
        showOverlay(
            title = getString(R.string.cast_overlay_preparing_title),
            sub = getString(R.string.cast_overlay_preparing_sub),
            showProgress = true,
            showAction = false
        )
        setStatus(getString(R.string.cast_status_preparing), online = false)
        topSub.text = getString(R.string.cast_top_sub_preparing)
        lastHost = ""
        val debugHost = if (com.goolton.g520.phone.BuildConfig.DEBUG) {
            intent?.getStringExtra(EXTRA_DEBUG_HOST)
        } else {
            null
        }
        if (debugHost != null && cast.startDirect(surfaceView.holder.surface, debugHost)) return
        cast.start(surfaceView.holder.surface)
    }

    private fun toggleChrome() {
        if (overlay.visibility == View.VISIBLE) return
        chromeVisible = !chromeVisible
        topBar.visibility = if (chromeVisible) View.VISIBLE else View.GONE
        if (chromeVisible) scheduleHideChrome()
    }

    private fun scheduleHideChrome() {
        topBar.removeCallbacks(hideChrome)
        if (wasStreaming) topBar.postDelayed(hideChrome, CHROME_HIDE_DELAY_MS)
    }

    // ---------- 渲染 ----------

    private fun render(state: CastState) {
        when (state) {
            CastState.Idle -> {
                showOverlay(
                    title = getString(R.string.cast_overlay_idle_title),
                    sub = getString(R.string.cast_overlay_idle_sub),
                    showProgress = false,
                    showAction = false
                )
                setStatus(getString(R.string.cast_status_idle), online = false)
                topSub.text = getString(R.string.cast_top_sub_idle)
            }

            CastState.Preparing -> {
                showOverlay(
                    title = getString(R.string.cast_overlay_preparing_title),
                    sub = getString(R.string.cast_overlay_preparing_sub),
                    showProgress = true,
                    showAction = false
                )
                setStatus(getString(R.string.cast_status_preparing), online = false)
                topSub.text = getString(R.string.cast_top_sub_preparing)
            }

            is CastState.Connecting -> {
                lastHost = state.host
                showOverlay(
                    title = getString(R.string.cast_overlay_connecting_title),
                    sub = getString(R.string.cast_overlay_connecting_sub),
                    showProgress = true,
                    showAction = false
                )
                setStatus(getString(R.string.cast_status_connecting), online = false)
                topSub.text = "${transportLabel(state.transport)} · ${state.host}"
            }

            is CastState.Streaming -> {
                wasStreaming = true
                if (overlay.visibility != View.GONE) {
                    overlay.visibility = View.GONE
                    chromeVisible = true
                    topBar.visibility = View.VISIBLE
                    scheduleHideChrome()
                }
                setStatus(getString(R.string.cast_status_streaming), online = true)
                topSub.text = getString(
                    R.string.cast_top_sub_streaming,
                    transportLabel(state.transport),
                    state.width,
                    state.height,
                    state.fps
                )
            }

            is CastState.Failed -> {
                wasStreaming = false
                val (title, sub) = failureText(state.failure)
                showOverlay(
                    title = title,
                    sub = sub,
                    showProgress = false,
                    showAction = true
                )
                setStatus(getString(R.string.cast_status_failed), online = false)
                topSub.text = getString(R.string.cast_top_sub_failed)
            }
        }
    }

    private fun showOverlay(title: String, sub: String, showProgress: Boolean, showAction: Boolean) {
        wasStreaming = false
        overlay.visibility = View.VISIBLE
        progress.visibility = if (showProgress) View.VISIBLE else View.GONE
        overlayTitle.text = title
        overlaySub.text = sub
        overlayAction.visibility = if (showAction) View.VISIBLE else View.GONE
        chromeVisible = true
        topBar.visibility = View.VISIBLE
        topBar.removeCallbacks(hideChrome)
    }

    private fun setStatus(text: String, online: Boolean) {
        statusText.text = text
        statusDot.setBackgroundResource(
            if (online) R.drawable.bg_dot_online else R.drawable.bg_dot_offline
        )
    }

    private fun transportLabel(transport: CastTransport): String = getString(
        when (transport) {
            CastTransport.WIFI -> R.string.cast_transport_wifi
            CastTransport.USB -> R.string.cast_transport_usb
        }
    )

    private fun failureText(failure: CastFailure): Pair<String, String> = when (failure) {
        CastFailure.BLE_OFFLINE -> Pair(
            getString(R.string.cast_failed_ble_title),
            getString(R.string.cast_failed_ble_sub)
        )
        CastFailure.UNSUPPORTED -> Pair(
            getString(R.string.cast_failed_unsupported_title),
            getString(R.string.cast_failed_unsupported_sub)
        )
        CastFailure.NO_NETWORK -> Pair(
            getString(R.string.cast_failed_no_network_title),
            getString(R.string.cast_failed_no_network_sub)
        )
        CastFailure.TETHER_UNAVAILABLE -> Pair(
            getString(R.string.cast_failed_tether_title),
            getString(R.string.cast_failed_tether_sub)
        )
        CastFailure.TRANSPORT -> Pair(
            getString(R.string.cast_failed_transport_title),
            if (lastHost.isBlank()) {
                getString(R.string.cast_failed_transport_sub_generic)
            } else {
                getString(R.string.cast_failed_transport_sub, lastHost)
            }
        )
        CastFailure.PROTOCOL -> Pair(
            getString(R.string.cast_failed_protocol_title),
            getString(R.string.cast_failed_protocol_sub)
        )
        CastFailure.STOPPED_BY_GLASSES -> Pair(
            getString(R.string.cast_failed_stopped_title),
            getString(R.string.cast_failed_stopped_sub)
        )
        CastFailure.TIMEOUT -> Pair(
            getString(R.string.cast_failed_timeout_title),
            getString(R.string.cast_failed_timeout_sub)
        )
    }

    private companion object {
        /** 投屏中顶栏自动隐藏：画面优先，点一下屏幕再调出来。 */
        const val CHROME_HIDE_DELAY_MS = 3_000L

        /** 调试用：直连指定地址，跳过蓝牙与选路（仅 debug 包生效）。 */
        const val EXTRA_DEBUG_HOST = "cast_host"
    }
}
