package com.goolton.g520.qc

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 8 位灰度图，行优先，`pixels.size == width * height`。 */
class GrayImage(val width: Int, val height: Int, val pixels: ByteArray) {
    init {
        require(width > 0 && height > 0) { "尺寸必须为正：${width}x$height" }
        require(pixels.size == width * height) {
            "像素数与尺寸不符：${pixels.size} != ${width}x$height"
        }
    }

    /** 无符号取值（Kotlin Byte 有符号，必须 and 0xFF）。 */
    fun at(x: Int, y: Int): Int = pixels[y * width + x].toInt() and 0xFF

    fun copy(): GrayImage = GrayImage(width, height, pixels.copyOf())

    companion object {
        fun uniform(width: Int, height: Int, value: Int): GrayImage {
            val v = value.coerceIn(0, 255).toByte()
            return GrayImage(width, height, ByteArray(width * height) { v })
        }
    }
}

/** 8 位 RGB 图，像素按 R、G、B 交错存放。 */
class RgbImage(val width: Int, val height: Int, val pixels: ByteArray) {
    init {
        require(width > 0 && height > 0) { "尺寸必须为正：${width}x$height" }
        require(pixels.size == width * height * 3) {
            "像素数与尺寸不符：${pixels.size} != ${width}x${height}x3"
        }
    }

    fun r(x: Int, y: Int): Int = pixels[(y * width + x) * 3].toInt() and 0xFF
    fun g(x: Int, y: Int): Int = pixels[(y * width + x) * 3 + 1].toInt() and 0xFF
    fun b(x: Int, y: Int): Int = pixels[(y * width + x) * 3 + 2].toInt() and 0xFF

    fun copy(): RgbImage = RgbImage(width, height, pixels.copyOf())

    companion object {
        /** 从 ARGB_8888 的 `IntArray` 构造（Android `Bitmap.getPixels` 的输出）。 */
        fun fromArgb(width: Int, height: Int, argb: IntArray): RgbImage {
            require(argb.size >= width * height) { "argb 长度不足" }
            val out = ByteArray(width * height * 3)
            for (i in 0 until width * height) {
                val p = argb[i]
                out[i * 3] = ((p ushr 16) and 0xFF).toByte()
                out[i * 3 + 1] = ((p ushr 8) and 0xFF).toByte()
                out[i * 3 + 2] = (p and 0xFF).toByte()
            }
            return RgbImage(width, height, out)
        }

        fun uniform(width: Int, height: Int, r: Int, g: Int, b: Int): RgbImage {
            val px = ByteArray(width * height * 3)
            for (i in 0 until width * height) {
                px[i * 3] = r.coerceIn(0, 255).toByte()
                px[i * 3 + 1] = g.coerceIn(0, 255).toByte()
                px[i * 3 + 2] = b.coerceIn(0, 255).toByte()
            }
            return RgbImage(width, height, px)
        }
    }
}

/**
 * 与 OpenCV 对齐的图像基础运算。
 *
 * 之所以不直接调 OpenCV：
 * 1. 端侧 JVM 单测无法加载 OpenCV 的 Android `.so`；
 * 2. D 模型的指标分支对分布敏感，缩放算法必须和训练时（`INTER_AREA`）一致，
 *    不能让宿主的 `Bitmap.createScaledBitmap`（双线性）悄悄改变指标。
 */
object ImageOps {

    /**
     * RGB → 灰度，复刻 OpenCV `COLOR_RGB2GRAY` 的定点系数
     * （`Y = (R*4899 + G*9617 + B*1868 + 8192) >> 14`）。
     */
    fun rgbToGray(src: RgbImage): GrayImage {
        val n = src.width * src.height
        val out = ByteArray(n)
        val px = src.pixels
        for (i in 0 until n) {
            val r = px[i * 3].toInt() and 0xFF
            val g = px[i * 3 + 1].toInt() and 0xFF
            val b = px[i * 3 + 2].toInt() and 0xFF
            val y = (r * 4899 + g * 9617 + b * 1868 + 8192) shr 14
            out[i] = y.coerceIn(0, 255).toByte()
        }
        return GrayImage(src.width, src.height, out)
    }

    /**
     * 长边缩放到 [longEdge]，与 Python 的
     * `s = longEdge / max(h, w); cv2.resize(int(w*s), int(h*s))` 一致（**截断**取整）。
     */
    fun resizeLongEdge(src: RgbImage, longEdge: Int): RgbImage {
        val long = max(src.width, src.height)
        if (long <= longEdge) return src
        val s = longEdge.toDouble() / long
        val dw = (src.width * s).toInt().coerceAtLeast(1)
        val dh = (src.height * s).toInt().coerceAtLeast(1)
        return resizeRgb(src, dw, dh)
    }

    fun resizeLongEdgeGray(src: GrayImage, longEdge: Int): GrayImage {
        val long = max(src.width, src.height)
        if (long <= longEdge) return src
        val s = longEdge.toDouble() / long
        val dw = (src.width * s).toInt().coerceAtLeast(1)
        val dh = (src.height * s).toInt().coerceAtLeast(1)
        return resizeGray(src, dw, dh)
    }

    fun resizeRgb(src: RgbImage, dstWidth: Int, dstHeight: Int): RgbImage {
        require(dstWidth > 0 && dstHeight > 0)
        if (dstWidth == src.width && dstHeight == src.height) return src
        val out = resizeArea(src.pixels, src.width, src.height, 3, dstWidth, dstHeight)
        return RgbImage(dstWidth, dstHeight, out)
    }

    fun resizeGray(src: GrayImage, dstWidth: Int, dstHeight: Int): GrayImage {
        require(dstWidth > 0 && dstHeight > 0)
        if (dstWidth == src.width && dstHeight == src.height) return src
        val out = resizeArea(src.pixels, src.width, src.height, 1, dstWidth, dstHeight)
        return GrayImage(dstWidth, dstHeight, out)
    }

    /**
     * `INTER_AREA` 缩放（缩小时按面积加权，与 OpenCV 等价）。
     *
     * 放大时退化为最近邻：本模块所有调用都是缩小，放大分支只为防御。
     */
    private fun resizeArea(
        src: ByteArray,
        sw: Int,
        sh: Int,
        channels: Int,
        dw: Int,
        dh: Int,
    ): ByteArray {
        if (dw == sw && dh == sh) return src.copyOf()
        if (dw > sw || dh > sh) return resizeNearest(src, sw, sh, channels, dw, dh)

        val wx = Weights(sw, dw)
        val wy = Weights(sh, dh)

        // 水平方向：中间结果用 FloatArray，避免两次舍入叠加误差。
        val tmp = FloatArray(dw * sh * channels)
        for (y in 0 until sh) {
            val rowBase = y * sw * channels
            val tmpRowBase = y * dw * channels
            for (x in 0 until dw) {
                val f = wx.from[x]
                val w = wx.w[x]
                for (c in 0 until channels) {
                    var acc = 0f
                    for (k in w.indices) {
                        acc += w[k] * (src[rowBase + (f + k) * channels + c].toInt() and 0xFF)
                    }
                    tmp[tmpRowBase + x * channels + c] = acc
                }
            }
        }

        val out = ByteArray(dw * dh * channels)
        for (x in 0 until dw) {
            for (y in 0 until dh) {
                val f = wy.from[y]
                val w = wy.w[y]
                for (c in 0 until channels) {
                    var acc = 0f
                    for (k in w.indices) {
                        acc += w[k] * tmp[((f + k) * dw + x) * channels + c]
                    }
                    out[(y * dw + x) * channels + c] =
                        acc.roundToInt().coerceIn(0, 255).toByte()
                }
            }
        }
        return out
    }

    private fun resizeNearest(
        src: ByteArray,
        sw: Int,
        sh: Int,
        channels: Int,
        dw: Int,
        dh: Int,
    ): ByteArray {
        val out = ByteArray(dw * dh * channels)
        for (y in 0 until dh) {
            val sy = min(sh - 1, y * sh / dh)
            for (x in 0 until dw) {
                val sx = min(sw - 1, x * sw / dw)
                for (c in 0 until channels) {
                    out[(y * dw + x) * channels + c] = src[(sy * sw + sx) * channels + c]
                }
            }
        }
        return out
    }

    /** 一维面积权重：`weights[j]` 是源像素 `from + j` 对目标像素的贡献占比。 */
    private class Weights(srcLen: Int, dstLen: Int) {
        val from = IntArray(dstLen)
        val w = Array(dstLen) { FloatArray(1) }

        init {
            val scale = srcLen.toDouble() / dstLen
            for (i in 0 until dstLen) {
                val s = i * scale
                val e = (i + 1) * scale
                val f = floor(s).toInt().coerceIn(0, srcLen - 1)
                val t = ceil(e).toInt().coerceIn(f + 1, srcLen)
                val arr = FloatArray(t - f)
                var sum = 0.0
                for (j in f until t) {
                    val ov = min(e, (j + 1).toDouble()) - max(s, j.toDouble())
                    if (ov > 0) {
                        arr[j - f] = ov.toFloat()
                        sum += ov
                    }
                }
                if (sum > 0) {
                    for (k in arr.indices) arr[k] = (arr[k] / sum).toFloat()
                } else {
                    arr.fill(1f / arr.size)
                }
                from[i] = f
                w[i] = arr
            }
        }
    }
}
