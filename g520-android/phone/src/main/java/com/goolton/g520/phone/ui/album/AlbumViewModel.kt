package com.goolton.g520.phone.ui.album

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.goolton.g520.phone.G520App

class AlbumViewModel(app: Application) : AndroidViewModel(app) {

    private val container = (app as G520App).container

    val photos = container.photos.photos
    val syncState = container.photos.syncState
    val linkState = container.link.state

    fun refresh() = container.photos.refresh()

    fun reload() = container.photos.reload()

    /** 当前从相册里移除、尚未恢复的张数。大于 0 时界面显示「恢复」。 */
    val hiddenCount = container.photos.hiddenCount

    /**
     * 按最近 [days] 天清理相册（含今天）。
     *
     * [onDone] 的第一个数是这次新移除的张数，-1 表示正在同步、没有改动；
     * 第二个数是因放宽范围而自动回来的张数。
     */
    fun pruneKeepingRecentDays(days: Int, onDone: (Int, Int) -> Unit) =
        container.photos.pruneKeepingRecentDays(days, onDone)

    /** 把此前移除的照片全部加回相册。回调为恢复张数。 */
    fun restoreHidden(onDone: (Int) -> Unit) = container.photos.restoreHidden(onDone)
}
