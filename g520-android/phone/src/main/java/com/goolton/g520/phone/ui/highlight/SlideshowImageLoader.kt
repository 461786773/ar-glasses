package com.goolton.g520.phone.ui.highlight

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.LruCache
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.util.concurrent.Executors

/**
 * 幻灯片全屏图的解码器。
 *
 * 与相册的 [com.goolton.g520.phone.ui.common.ThumbnailLoader] 有三处不同，都是为幻灯片服务的：
 *
 * 1. **按目标尺寸解码**：缩略图目标是格子边长，这里是整屏，所以不能共用缓存；
 * 2. **按 EXIF 转正**：眼镜竖拍的照片不转正会横躺，幻灯片是整屏显示，歪了非常明显；
 * 3. **缓存只留 3 张**：整屏图一张就有 3~5 MB，留多了会 OOM，留 3 张刚好够
 *    「当前 + 下一张预加载 + 上一张」。
 *
 * 解码失败返回 null，由 UI 落到纯色背景，不让页面崩。
 */
object SlideshowImageLoader {

    /** 3 张整屏图足够：当前、下一张、刚划过的上一张。 */
    private const val CACHE_SLOTS = 3

    private val cache: LruCache<String, Bitmap> by lazy {
        val slotBytes = (Runtime.getRuntime().maxMemory() / 24).toInt().coerceAtMost(10 * 1024 * 1024)
        object : LruCache<String, Bitmap>(slotBytes * CACHE_SLOTS) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
        }
    }

    private val executor = Executors.newFixedThreadPool(2)

    /** 同步读缓存；未命中返回 null，调用方决定要不要异步解码。 */
    fun cached(path: String, targetPx: Int): Bitmap? = cache.get(key(path, targetPx))

    /**
     * 异步解码并回调到 [onReady]。回调可能不在主线程，调用方自行 post。
     */
    fun load(path: String, targetPx: Int, onReady: (Bitmap?) -> Unit) {
        val key = key(path, targetPx)
        cache.get(key)?.let {
            onReady(it)
            return
        }
        executor.execute {
            val bitmap = runCatching { decode(path, targetPx) }.getOrNull()
            if (bitmap != null) cache.put(key, bitmap)
            onReady(bitmap)
        }
    }

    private fun key(path: String, targetPx: Int): String = "$targetPx|$path"

    private fun decode(path: String, targetPx: Int): Bitmap? {
        val file = File(path)
        if (!file.isFile) return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        // 目标是「长边够屏幕长边」：幻灯片用 centerCrop，按长边采样才不会因竖图被裁糊，
        // 也不会因为宽高都要求 >= 目标而退化成全尺寸解码（那样一张就是十几 MB）。
        var sample = 1
        val target = targetPx.coerceAtLeast(1)
        while (sample < 32 && maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= target) {
            sample *= 2
        }

        val decoded = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: return null

        return rotatePerExif(path, decoded)
    }

    private fun rotatePerExif(path: String, bitmap: Bitmap): Bitmap {
        val degrees = runCatching {
            when (
                ExifInterface(path)
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            ) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        }.getOrDefault(0f)
        if (degrees == 0f) return bitmap
        val matrix = Matrix().apply { postRotate(degrees) }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }

    /** 换批次或退出页面时调用，释放整屏图占用的内存。 */
    fun clear() {
        cache.evictAll()
    }
}
