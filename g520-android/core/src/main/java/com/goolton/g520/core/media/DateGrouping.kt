package com.goolton.g520.core.media

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** 相册按拍摄日期分组：本地日期倒序，组内按时间倒序（§6.3）。 */
object DateGrouping {

    data class Group(val label: String, val photos: List<com.goolton.g520.core.model.PhotoItem>)

    private val weekNames = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")

    fun groups(photos: List<com.goolton.g520.core.model.PhotoItem>): List<Group> {
        val formatter = SimpleDateFormat("M月d日", Locale.CHINA)
        val today = startOfDay(System.currentTimeMillis())
        val yesterday = today - DAY_MS
        return photos
            .sortedByDescending { it.takenAtMs }
            .groupBy { startOfDay(it.takenAtMs) }
            .toSortedMap(compareByDescending { it })
            .map { (day, items) ->
                val label = when (day) {
                    today -> "今天"
                    yesterday -> "昨天"
                    else -> formatter.format(Date(day))
                }
                val week = weekNames[weekday(day)]
                Group("$label $week", items.sortedByDescending { it.takenAtMs })
            }
    }

    fun formatTakenAt(ms: Long): String {
        val cal = Calendar.getInstance().apply { timeInMillis = ms }
        val week = weekNames[cal.get(Calendar.DAY_OF_WEEK) - 1]
        val date = SimpleDateFormat("M月d日", Locale.CHINA).format(Date(ms))
        val time = SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(ms))
        return "$date $week $time"
    }

    private fun startOfDay(ms: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = ms
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun weekday(ms: Long): Int {
        val cal = Calendar.getInstance()
        cal.timeInMillis = ms
        return cal.get(Calendar.DAY_OF_WEEK) - 1
    }

    private const val DAY_MS = 24L * 60 * 60 * 1000
}
