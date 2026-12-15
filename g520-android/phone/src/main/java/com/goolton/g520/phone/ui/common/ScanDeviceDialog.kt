package com.goolton.g520.phone.ui.common

import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.WindowManager
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import com.goolton.g520.core.link.LinkRepository
import com.goolton.g520.core.model.LinkState
import com.goolton.g520.core.model.ScannedDevice
import com.goolton.g520.phone.R
import kotlinx.coroutines.launch

/**
 * 扫描并选择眼镜的弹窗。
 *
 * 交互：打开即开始扫描 → 列表实时增长 → 用户点选某一台 → 关闭弹窗并开始连接。
 * 不再要求用户记住广播名称；现场多台同型号设备时由用户按名称与 RSSI 自行判断。
 */
object ScanDeviceDialog {

    fun show(
        activity: AppCompatActivity,
        link: LinkRepository,
        onPicked: (ScannedDevice) -> Unit
    ) {
        val view = activity.layoutInflater.inflate(R.layout.dialog_scan_devices, null)
        val status: TextView = view.findViewById(R.id.scan_status)
        val progress: ProgressBar = view.findViewById(R.id.scan_progress)
        val empty: TextView = view.findViewById(R.id.scan_empty)
        val list: RecyclerView = view.findViewById(R.id.device_list)

        val dialog = Dialog(activity)
        dialog.setContentView(view)
        dialog.setCancelable(true)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.4f)
        }

        val adapter = DeviceListAdapter { device ->
            dialog.dismiss()
            onPicked(device)
        }
        DeviceListAdapter.attach(list, adapter)

        // 扫描状态与结果都来自仓库，弹窗只做展示
        val job = activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    link.scanResults.collect { devices ->
                        adapter.submit(devices)
                        empty.visibility =
                            if (devices.isEmpty()) View.VISIBLE else View.GONE
                    }
                }
                launch {
                    link.state.collect { state ->
                        val scanning = state is LinkState.Scanning
                        progress.visibility = if (scanning) View.VISIBLE else View.INVISIBLE
                        status.text = when (state) {
                            is LinkState.Scanning -> activity.getString(R.string.scan_status_searching)
                            is LinkState.Failed -> activity.getString(R.string.scan_status_done)
                            else -> activity.getString(R.string.scan_status_done)
                        }
                    }
                }
            }
        }

        view.findViewById<View>(R.id.btn_rescan).setOnClickListener {
            link.startScan()
        }
        view.findViewById<View>(R.id.btn_close).setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            job.cancel()
            // 关闭弹窗时停止扫描，避免后台一直扫耗电
            if (link.state.value is LinkState.Scanning) link.cancelScan()
        }

        dialog.show()
        link.startScan()
    }
}
