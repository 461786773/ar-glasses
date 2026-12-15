package com.goolton.g520.phone.ui.highlight

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.recyclerview.widget.RecyclerView
import com.goolton.g520.core.model.PhotoItem
import com.goolton.g520.phone.R
import com.goolton.g520.phone.ui.common.ThumbnailLoader

/**
 * 幻灯片底部的缩略图条。
 *
 * 只负责「画哪几张、哪张是当前」；点按后的跳帧由 Activity 处理，
 * 因为跳帧要同时动 [com.goolton.g520.core.highlight.HighlightSettings] 里的计划、
 * 计时器和音乐，放在适配器里会把三层状态搅在一起。
 *
 * 顺序**必须与播放顺序一致**（早→晚），这样条上的位置和右下角 `3 / 12` 是同一个数，
 * 用户不会看到「序号 3 但第三张缩略图不是正在放的那张」。
 */
class HighlightThumbAdapter(
    private val onThumbClick: (index: Int) -> Unit,
) : RecyclerView.Adapter<HighlightThumbAdapter.Holder>() {

    private var items: List<PhotoItem> = emptyList()
    private var selected: Int = -1

    /** 缩略图目标像素：68dp 见方，乘 2 留点余量，避免在高分屏上糊。 */
    private var targetPx: Int = 136

    fun submit(photos: List<PhotoItem>, selectedIndex: Int) {
        items = photos
        selected = selectedIndex
        notifyDataSetChanged()
    }

    /** 只切换高亮，不重建列表——每 4.2 秒重建一次会明显掉帧。 */
    fun select(index: Int) {
        if (index == selected) return
        val old = selected
        selected = index
        if (old in items.indices) notifyItemChanged(old)
        if (index in items.indices) notifyItemChanged(index)
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val ctx = parent.context
        targetPx = (THUMB_DP * ctx.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        val view = LayoutInflater.from(ctx).inflate(R.layout.item_highlight_thumb, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val photo = items[position]
        val isCurrent = position == selected
        holder.root.setBackgroundResource(
            if (isCurrent) R.drawable.bg_thumb_on else R.drawable.bg_thumb_off
        )
        // 未选中的压暗，当前项保持原亮度：即使图片很花，也能一眼定位
        holder.image.alpha = if (isCurrent) 1f else 0.62f
        ThumbnailLoader.load(holder.image, photo.localPath, targetPx)
        holder.root.setOnClickListener { onThumbClick(position) }
        holder.root.contentDescription = photo.fileName
    }

    override fun onViewRecycled(holder: Holder) {
        super.onViewRecycled(holder)
        // 清掉 tag，避免复用到别的格子时被上一张的异步回调覆盖
        holder.image.tag = null
        holder.image.setImageDrawable(null)
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val root: View = view.findViewById(R.id.thumb_root)
        val image: ImageView = view.findViewById(R.id.thumb_image)
    }

    private companion object {
        /** 与 item_highlight_thumb.xml 的 68dp 保持一致。 */
        const val THUMB_DP = 68

        /** 与布局里的 layout_marginEnd 保持一致，用于计算居中滚动偏移。 */
        const val THUMB_GAP_DP = 8
    }

    /** 供宿主计算「把第 index 项滚到正中」所需的偏移。 */
    fun centerOffsetPx(context: android.content.Context, containerWidthPx: Int): Int {
        val density = context.resources.displayMetrics.density
        val itemPx = (THUMB_DP * density).toInt()
        return ((containerWidthPx - itemPx) / 2).coerceAtLeast(0)
    }
}
