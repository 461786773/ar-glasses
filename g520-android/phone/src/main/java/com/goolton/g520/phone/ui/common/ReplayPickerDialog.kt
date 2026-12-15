package com.goolton.g520.phone.ui.common

import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.goolton.g520.core.eeg.EegRecording
import com.goolton.g520.core.eeg.EegRecordingStore
import com.goolton.g520.phone.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 回放入口：列出历史采集的录制，由用户挑一段播放。
 *
 * ## 为什么是列表而不是「直接播最后一份」
 *
 * 用户要对比不同时间段的数据，就必须能选。列表同时给出时长、包数与有效情绪条数，
 * 因为「这段录制有没有情绪结果」直接决定回放时情绪图是曲线还是恒零直线
 * （12-05 那批 `result` 全为 valid=false，选择前就该看得出来）。
 *
 * ## 扫描在后台线程
 *
 * 列清单要读每个文件统计包数（约 1 MB/个），不能在 UI 线程做，
 * 否则弹窗打开瞬间会卡一下。
 */
object ReplayPickerDialog {

    /**
     * @param recordingsProvider 后台线程调用，返回可选清单。
     * @param activeId 正在回放的录制 id，用于在列表中标记「播放中」。
     * @param onPicked 用户点选某一段时回调。
     * @param onRequestImport 宿主发起系统文件选择器；导入与起播都由宿主完成。
     */
    fun show(
        activity: AppCompatActivity,
        store: EegRecordingStore,
        recordingsProvider: () -> List<EegRecording>,
        activeId: String?,
        onPicked: (EegRecording) -> Unit,
        onRequestImport: () -> Unit
    ): Dialog {
        val view = activity.layoutInflater.inflate(R.layout.dialog_replay_picker, null)
        val progress: View = view.findViewById(R.id.replay_scan_progress)
        val scroll: View = view.findViewById(R.id.replay_scroll)
        val listView: LinearLayout = view.findViewById(R.id.replay_list)
        val empty: TextView = view.findViewById(R.id.replay_empty)

        val dialog = Dialog(activity)
        dialog.setContentView(view)
        dialog.setCancelable(true)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.45f)
        }

        view.findViewById<View>(R.id.btn_replay_close).setOnClickListener { dialog.dismiss() }
        view.findViewById<View>(R.id.btn_replay_import).setOnClickListener {
            // 导入必须由宿主发起：registerForActivityResult 只能在 STARTED 之前注册，
            // 弹窗是在 RESUMED 之后才构建的，在这里注册会直接抛 IllegalStateException。
            onRequestImport()
        }

        val job = activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                val recordings = withContext(Dispatchers.IO) { recordingsProvider() }
                progress.visibility = View.GONE

                if (recordings.isEmpty()) {
                    empty.text = activity.getString(
                        R.string.replay_pick_empty
                    ) + "\n\n" + activity.getString(
                        R.string.replay_pick_empty_hint,
                        activity.packageName
                    )
                    empty.visibility = View.VISIBLE
                    return@repeatOnLifecycle
                }

                scroll.visibility = View.VISIBLE
                listView.removeAllViews()
                recordings.forEach { recording ->
                    listView.addView(
                        row(
                            activity = activity,
                            recording = recording,
                            playing = recording.id == activeId,
                            onClick = {
                                dialog.dismiss()
                                onPicked(recording)
                            },
                            onDelete = if (recording.kind == EegRecording.Kind.FILE) {
                                {
                                    AlertDialog.Builder(activity)
                                        .setMessage(
                                            activity.getString(
                                                R.string.replay_pick_confirm_delete,
                                                recording.name
                                            )
                                        )
                                        .setNegativeButton(R.string.cancel, null)
                                        .setPositiveButton(R.string.replay_pick_delete) { _, _ ->
                                            store.delete(recording.id)
                                            dialog.dismiss()
                                        }
                                        .show()
                                }
                            } else {
                                null
                            }
                        )
                    )
                }
            }
        }

        dialog.setOnDismissListener {
            job.cancel()
        }
        dialog.show()
        return dialog
    }

    /** 一行录制：标题 + 概要，右侧可选的删除。 */
    private fun row(
        activity: AppCompatActivity,
        recording: EegRecording,
        playing: Boolean,
        onClick: () -> Unit,
        onDelete: (() -> Unit)?
    ): View {
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 8), dp(activity, 12))
            setBackgroundResource(
                if (playing) R.drawable.bg_info_card else R.drawable.bg_input
            )
            isClickable = true
            isFocusable = true
            // 用 post 延后到本次触摸序列结束后再执行。
            //
            // 直接在 onClick 里 dismiss 会让弹窗在本帧就被移除，随后到达的 ACTION_UP
            // 会被派发到下层窗口——实测会点穿到脑电卡片，触发「点卡片切换窗口」，
            // 把 30 秒窗口切成 10 秒（情绪曲线随之只占 9/10 宽度）。
            setOnClickListener { post { onClick() } }
        }
        val layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(activity, 8) }
        container.layoutParams = layoutParams

        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        texts.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)

        val source = when (recording.kind) {
            EegRecording.Kind.ASSET -> activity.getString(R.string.replay_pick_clip)
            EegRecording.Kind.FILE -> activity.getString(R.string.replay_pick_file)
        }
        val title = TextView(activity).apply {
            text = if (playing) {
                "${recording.name} · ${activity.getString(R.string.replay_pick_playing)}"
            } else {
                recording.name
            }
            setTextColor(ContextCompat.getColor(activity, R.color.on_surface))
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
        }
        val meta = TextView(activity).apply {
            text = "$source · ${recording.durationLabel} · ${recording.sizeLabel}\n" +
                recording.framesLabel +
                if (recording.hasValidEmotion) "" else " · 无有效情绪"
            setTextColor(ContextCompat.getColor(activity, R.color.on_surface_variant))
            textSize = 12f
            setPadding(0, dp(activity, 3), 0, 0)
        }
        texts.addView(title)
        texts.addView(meta)
        container.addView(texts)

        if (onDelete != null) {
            val delete = TextView(activity).apply {
                text = activity.getString(R.string.replay_pick_delete)
                setTextColor(ContextCompat.getColor(activity, R.color.error))
                textSize = 13f
                setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), dp(activity, 8))
                isClickable = true
                isFocusable = true
                setOnClickListener { onDelete() }
            }
            container.addView(delete)
        }
        return container
    }

    private fun dp(activity: AppCompatActivity, value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    /** 从 content:// 里取一个可读的文件名，取不到就用时间戳兜底。 */
    private fun queryName(
        activity: AppCompatActivity,
        uri: android.net.Uri
    ): String? = runCatching {
        activity.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
        }
    }.getOrNull()
}
