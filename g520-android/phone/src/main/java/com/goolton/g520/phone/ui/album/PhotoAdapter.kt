package com.goolton.g520.phone.ui.album

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.goolton.g520.core.media.DateGrouping
import com.goolton.g520.core.model.PhotoItem
import com.goolton.g520.phone.R
import com.goolton.g520.phone.ui.common.SquareImageView
import com.goolton.g520.phone.ui.common.ThumbnailLoader

/**
 * 相册/高光结果共用的分组网格：
 * 3 列、按拍摄日期分组、日期头占满 3 列（§6.3）。
 */
class PhotoAdapter(
    private val onPhotoClick: (photos: List<PhotoItem>, index: Int) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private sealed interface Row {
        data class Header(val label: String, val count: Int) : Row
        data class Photo(val item: PhotoItem, val index: Int, val column: Int) : Row
        data class Note(val analyzed: Int, val hit: Int) : Row
    }

    private var rows: List<Row> = emptyList()
    private var photos: List<PhotoItem> = emptyList()
    private var rowTypes: List<Int> = emptyList()
    private var note: Pair<Int, Int>? = null

    fun submit(items: List<PhotoItem>, noteStats: Pair<Int, Int>? = null) {
        photos = items.sortedByDescending { it.takenAtMs }
        note = noteStats
        val built = ArrayList<Row>()
        var photoIndex = 0
        DateGrouping.groups(photos).forEach { group ->
            built += Row.Header(group.label, group.photos.size)
            group.photos.forEach { photo ->
                built += Row.Photo(photo, photoIndex, photoIndex % SPAN)
                photoIndex++
            }
        }
        noteStats?.let { built += Row.Note(it.first, it.second) }
        rows = built
        rowTypes = rows.map { typeOf(it) }
        notifyDataSetChanged()
    }

    fun clear() {
        rows = emptyList()
        rowTypes = emptyList()
        photos = emptyList()
        notifyDataSetChanged()
    }

    fun isFullSpan(position: Int): Boolean =
        position in rows.indices && rows[position] !is Row.Photo

    override fun getItemCount(): Int = rows.size

    override fun getItemViewType(position: Int): Int = rowTypes.getOrElse(position) { TYPE_HEADER }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_PHOTO -> PhotoHolder(inflater.inflate(R.layout.item_photo, parent, false))
            TYPE_NOTE -> NoteHolder(inflater.inflate(R.layout.item_note, parent, false))
            else -> HeaderHolder(inflater.inflate(R.layout.item_date_header, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is Row.Header -> (holder as HeaderHolder).bind(row)
            is Row.Photo -> (holder as PhotoHolder).bind(row)
            is Row.Note -> (holder as NoteHolder).bind(row)
        }
    }

    private fun typeOf(row: Row): Int = when (row) {
        is Row.Header -> TYPE_HEADER
        is Row.Photo -> TYPE_PHOTO
        is Row.Note -> TYPE_NOTE
    }

    private inner class HeaderHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val label: TextView = view.findViewById(R.id.date_label)
        private val count: TextView = view.findViewById(R.id.date_count)

        fun bind(row: Row.Header) {
            label.text = row.label
            count.text = "${row.count} 张"
        }
    }

    private inner class PhotoHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val thumb: SquareImageView = view.findViewById(R.id.thumb)
        private val click: View = view.findViewById(R.id.thumb_click)

        fun bind(row: Row.Photo) {
            val params = thumb.layoutParams as ViewGroup.MarginLayoutParams
            params.setMargins(0, 0, if (row.column < SPAN - 1) THUMB_GAP else 0, THUMB_GAP)
            thumb.layoutParams = params

            val target = (thumb.resources.displayMetrics.widthPixels / SPAN)
            ThumbnailLoader.load(thumb, row.item.localPath, target)
            click.setOnClickListener {
                onPhotoClick(photos, row.index)
            }
        }
    }

    private inner class NoteHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val stats: TextView = view.findViewById(R.id.note_stats)

        fun bind(row: Row.Note) {
            val rate = if (row.analyzed > 0) (row.hit * 100 / row.analyzed) else 0
            stats.text = itemView.context.getString(
                R.string.highlight_note_stats,
                row.analyzed,
                row.hit,
                rate
            )
        }
    }

    companion object {
        private const val SPAN = 3
        private const val THUMB_GAP = 12
        private const val TYPE_HEADER = 0
        private const val TYPE_PHOTO = 1
        private const val TYPE_NOTE = 2
    }
}
