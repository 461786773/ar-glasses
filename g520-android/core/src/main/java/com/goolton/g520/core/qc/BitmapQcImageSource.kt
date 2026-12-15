package com.goolton.g520.core.qc

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import com.goolton.g520.qc.DecodedImage
import com.goolton.g520.qc.ImageOps
import com.goolton.g520.qc.QcImageSource
import com.goolton.g520.qc.QcInput
import com.goolton.g520.qc.RgbImage
import java.io.File

/**
 * Android 侧的 [QcImageSource] 实现。
 *
 * 解码策略（**影响 17 维指标的分布，改之前必须先做一致性实验**）：
 * 1. 用 2 的幂次 `inSampleSize` 做 DCT 域降采样，保证降采样后的长边 >= [longEdge]，
 *    即「不放大」；4608 宽的照片得到 1152（等价于 Python 的 `IMREAD_REDUCED_COLOR_4`）。
 * 2. 按 EXIF Orientation 转正（质量模型和嵌入都直接看像素，竖拍不转正会偏）。
 * 3. 用 [ImageOps.resizeLongEdge] 缩到长边 [longEdge]，与 Python 的 `INTER_AREA` 对齐。
 * 4. `sourceWidth/sourceHeight` 取**降采样后**的尺寸，对应 Python 里 `bpp` 的分母。
 *
 * 背景：photo_qc_D 的阈值按 1/4 DCT 解码校准；小于 4×longEdge 的照片无法用 1/4 解码
 * 而不放大，因此这里选「最大不放大」的 2 的幂次。PC 侧做 S1 对比时要复现同一规则。
 */
class BitmapQcImageSource(
    private val longEdge: Int = 800,
) : QcImageSource {

    override fun load(input: QcInput): DecodedImage? {
        val file = File(input.path)
        if (!file.isFile) return null
        val sizeBytes = file.length().takeIf { it > 0 } ?: input.sizeBytes

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val srcLong = maxOf(bounds.outWidth, bounds.outHeight)
        if (srcLong <= 0) return null

        var sample = 1
        while (srcLong / (sample * 2) >= longEdge) sample *= 2

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        val upright = applyOrientation(file, decoded)
        if (upright !== decoded) decoded.recycle()

        val w = upright.width
        val h = upright.height
        val argb = IntArray(w * h)
        upright.getPixels(argb, 0, w, 0, 0, w, h)
        val sourceWidth = w
        val sourceHeight = h
        upright.recycle()

        val rgb = RgbImage.fromArgb(w, h, argb)
        val resized = ImageOps.resizeLongEdge(rgb, longEdge)
        return DecodedImage(
            rgb = resized,
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            fileSizeBytes = sizeBytes,
        )
    }

    private fun applyOrientation(file: File, bitmap: Bitmap): Bitmap {
        val degrees = runCatching {
            when (
                ExifInterface(file.absolutePath)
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
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }
}
