package com.goolton.g520.phone.ui.common

import android.app.DatePickerDialog
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.goolton.g520.core.highlight.HighlightPicker
import com.goolton.g520.core.model.PhotoItem
import com.goolton.g520.phone.R
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 时间范围选择弹窗（精确到日）。
 *
 * 用户点「高光时刻」后先看到这个弹窗，选完范围才跑筛选。
 *
 * ## 可选范围怎么来的
 *
 * 上下界取**照片自身的日跨度**（[HighlightPicker.DayRange.covering]），不是「今天往前 N 天」：
 * 照片可能来自很久以前，用今天做锚点会让默认区间一个照片都没有。日期控件也锁定在
 * 这个跨度内，用户不会滑到一段必然为空的日期上。
 *
 * 快捷项同样以**最新一张照片**为锚点回推，而不是以今天为锚点：
 * 「最近 7 天」在素材是去年的时候，指的应该是数据里最近的那 7 天。
 *
 * ## 边界处理
 *
 * - 结束日期被调到早于开始日期 → 开始日期跟着前移（而不是弹错误）
 * - 开始日期被调到晚于结束日期 → 结束日期跟着后移
 * - 快捷项只改日期，不改变可选范围
 */
object RangePickerDialog {

    private val LABEL = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    /**
     * 展示弹窗。
     *
     * @param photos 当前相册，用来计算可选范围与张数预览。
     * @param initial 回显的初始区间，通常是上次用户选的那一段。
     * @param zone 日界时区，必须与筛选时用的一致，否则「张数预览」与实际结果会对不上。
     * @param onPicked 用户点「开始筛选」时回调。
     * @param onDismiss 用户取消（点「取消」或点弹窗外）时回调；
     *        不传则维持原行为——页面停在原地等下一次点击。
     * @return 是否真的弹出了选择器；照片全部没有有效拍摄时间时返回 false。
     */
    fun show(
        activity: AppCompatActivity,
        photos: List<PhotoItem>,
        initial: HighlightPicker.DayRange?,
        zone: ZoneId = ZoneId.systemDefault(),
        onDismiss: (() -> Unit)? = null,
        onPicked: (HighlightPicker.DayRange) -> Unit
    ): Boolean {
        val available = HighlightPicker.DayRange.covering(photos, zone) ?: return false

        val view = activity.layoutInflater.inflate(R.layout.dialog_range_picker, null)
        val availableText: TextView = view.findViewById(R.id.range_available)
        val dateStart: TextView = view.findViewById(R.id.date_start)
        val dateEnd: TextView = view.findViewById(R.id.date_end)
        val preview: TextView = view.findViewById(R.id.range_preview)
        val presetAll: TextView = view.findViewById(R.id.preset_all)
        val preset7d: TextView = view.findViewById(R.id.preset_7d)
        val preset30d: TextView = view.findViewById(R.id.preset_30d)

        // 初始区间：上次的选择夹到可选范围内，避免记忆值落在新相册之外
        var start = initial?.start?.coerceTo(available) ?: available.start
        var end = initial?.endInclusive?.coerceTo(available) ?: available.endInclusive
        if (end.isBefore(start)) {
            start = available.start
            end = available.endInclusive
        }

        val dialog = Dialog(activity)
        dialog.setContentView(view)
        dialog.setCancelable(true)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.45f)
        }

        // 张数预览复用算法自己的区间定义，保证「预览多少张」与「筛出多少张」口径一致
        fun countIn(from: LocalDate, to: LocalDate): Int {
            val bounds = HighlightPicker.DayRange(from, to).bounds(zone)
            return photos.count { it.takenAtMs in bounds }
        }

        fun presetDays(days: Int): Pair<LocalDate, LocalDate> {
            val to = available.endInclusive
            val from = to.minusDays((days - 1).toLong()).let {
                if (it.isBefore(available.start)) available.start else it
            }
            return from to to
        }

        fun render() {
            dateStart.text = LABEL.format(start)
            dateEnd.text = LABEL.format(end)
            val days = (end.toEpochDay() - start.toEpochDay() + 1).toInt()
            val count = countIn(start, end)
            preview.text = if (count == 0) {
                activity.getString(R.string.range_preview_empty, days)
            } else {
                activity.getString(R.string.range_preview, days, count)
            }
            // 与当前区间完全一致的快捷项高亮；自定义区间时三个都不亮
            val isAll = start == available.start && end == available.endInclusive
            val is7d = presetDays(7).let { start == it.first && end == it.second } && !isAll
            val is30d = presetDays(30).let { start == it.first && end == it.second } && !isAll
            styleChip(activity, presetAll, isAll)
            styleChip(activity, preset7d, is7d)
            styleChip(activity, preset30d, is30d)
        }

        availableText.text = activity.getString(
            R.string.range_available,
            LABEL.format(available.start),
            LABEL.format(available.endInclusive),
            available.days,
            photos.size
        )

        presetAll.setOnClickListener {
            start = available.start
            end = available.endInclusive
            render()
        }
        preset7d.setOnClickListener {
            presetDays(7).let { start = it.first; end = it.second }
            render()
        }
        preset30d.setOnClickListener {
            presetDays(30).let { start = it.first; end = it.second }
            render()
        }

        // 开始/结束各自打开系统日期选择器，范围锁定在照片跨度内
        dateStart.setOnClickListener {
            pickDate(activity, activity.getString(R.string.range_start), start, available, zone) { picked ->
                start = picked
                if (end.isBefore(start)) end = start
                render()
            }
        }
        dateEnd.setOnClickListener {
            pickDate(activity, activity.getString(R.string.range_end), end, available, zone) { picked ->
                end = picked
                if (end.isBefore(start)) start = end
                render()
            }
        }

        view.findViewById<View>(R.id.btn_range_cancel).setOnClickListener { dialog.dismiss() }
        // 点「开始筛选」会先 dismiss 再回调；用这里区分「确认」与「取消」，
        // 否则取消也会触发 onDismiss，导致刚选好的区间被一次兜底筛选覆盖。
        var picked = false
        dialog.setOnDismissListener { if (!picked) onDismiss?.invoke() }
        view.findViewById<View>(R.id.btn_range_ok).setOnClickListener {
            picked = true
            dialog.dismiss()
            onPicked(HighlightPicker.DayRange(start, end))
        }

        render()
        dialog.show()
        return true
    }

    /** 选中态：实心主色 + 白字；未选中：浅紫底 + 深紫字。 */
    private fun styleChip(activity: AppCompatActivity, chip: TextView, selected: Boolean) {
        chip.setBackgroundResource(
            if (selected) R.drawable.bg_demo_active else R.drawable.bg_tonal_chip
        )
        chip.setTextColor(
            ContextCompat.getColor(
                activity,
                if (selected) R.color.on_primary else R.color.on_primary_container
            )
        )
    }

    private fun pickDate(
        activity: AppCompatActivity,
        title: String,
        current: LocalDate,
        available: HighlightPicker.DayRange,
        zone: ZoneId,
        onPicked: (LocalDate) -> Unit
    ) {
        DatePickerDialog(
            activity,
            { _, year, month, day -> onPicked(LocalDate.of(year, month + 1, day)) },
            current.year,
            current.monthValue - 1,
            current.dayOfMonth
        ).apply {
            setTitle(title)
            // 锁定可选范围：不给用户滑到必然为空的日期。
            // 用与筛选同一个 zone 换算，否则跨时区校验时会偏一天。
            datePicker.minDate =
                available.start.atStartOfDay(zone).toInstant().toEpochMilli()
            datePicker.maxDate =
                available.endInclusive.atStartOfDay(zone).toInstant().toEpochMilli()
        }.show()
    }

    /** 把日期夹进 [available]，区间外的旧值直接归位到边界。 */
    private fun LocalDate.coerceTo(available: HighlightPicker.DayRange): LocalDate = when {
        isBefore(available.start) -> available.start
        isAfter(available.endInclusive) -> available.endInclusive
        else -> this
    }
}
