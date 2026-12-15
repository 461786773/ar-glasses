package com.goolton.g520.phone.ui.common

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.util.concurrent.Executors

/** 缩略图解码：LruCache + inSampleSize，滚动时用 path 作 tag 丢弃过期结果。 */
object ThumbnailLoader {

    private val cache: LruCache<String, Bitmap> by lazy {
        val max = (Runtime.getRuntime().maxMemory() / 8).toInt()
        object : LruCache<String, Bitmap>(max) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
        }
    }

    private val executor = Executors.newFixedThreadPool(4)
    private val main = Handler(Looper.getMainLooper())

    fun load(view: ImageView, path: String, targetPx: Int) {
        view.tag = path
        val cached = cache.get(path)
        if (cached != null) {
            view.setImageBitmap(cached)
            return
        }
        view.setImageDrawable(null)
        executor.execute {
            val bitmap = decodeSampled(path, targetPx)
            if (bitmap != null) {
                cache.put(path, bitmap)
                main.post {
                    if (view.tag == path) view.setImageBitmap(bitmap)
                }
            }
        }
    }

    fun evict(path: String) {
        cache.remove(path)
    }

    private fun decodeSampled(path: String, targetPx: Int): Bitmap? {
        val file = File(path)
        if (!file.isFile) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        val target = targetPx.coerceAtLeast(1)
        while (bounds.outWidth / (sample * 2) >= target && bounds.outHeight / (sample * 2) >= target) {
            sample *= 2
        }
        return runCatching {
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply {
                inSampleSize = sample
            })
        }.getOrNull()
    }
}
