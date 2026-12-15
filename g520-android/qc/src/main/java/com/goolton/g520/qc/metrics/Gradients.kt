package com.goolton.g520.qc.metrics

import com.goolton.g520.qc.GrayImage

/**
 * 3x3 梯度算子，按 OpenCV 的定义实现。
 *
 * - `cv2.Sobel(gray, CV_32F, 1, 0)` 默认 `ksize=3`、`borderType=BORDER_DEFAULT`（= REFLECT_101）
 * - `cv2.Laplacian(gray, CV_32F)` 默认 `ksize=1`，核为 `[0,1,0; 1,-4,1; 0,1,0]`
 *
 * 边界下标只与 `x` / `y` 有关，因此在进入像素循环前先展开成 `IntArray`，
 * 避免每个像素都做一次函数调用 + `while` 反射（原实现每像素 3 次，占 Sobel 一半开销）。
 */
internal object Gradients {

    fun sobelX(gray: GrayImage, border: (Int, Int) -> Int = Stats::reflect101): FloatArray {
        val w = gray.width
        val h = gray.height
        val px = gray.pixels
        val xm = IntArray(w) { border(it - 1, w) }
        val xp = IntArray(w) { border(it + 1, w) }
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val rowUp = border(y - 1, h) * w
            val row = y * w
            val rowDown = border(y + 1, h) * w
            for (x in 0 until w) {
                val l = xm[x]
                val r = xp[x]
                val a = px[rowUp + r].toInt() and 0xFF
                val b = px[rowUp + l].toInt() and 0xFF
                val c = px[row + r].toInt() and 0xFF
                val d = px[row + l].toInt() and 0xFF
                val e = px[rowDown + r].toInt() and 0xFF
                val f = px[rowDown + l].toInt() and 0xFF
                out[row + x] = ((a + 2 * c + e) - (b + 2 * d + f)).toFloat()
            }
        }
        return out
    }

    fun sobelY(gray: GrayImage, border: (Int, Int) -> Int = Stats::reflect101): FloatArray {
        val w = gray.width
        val h = gray.height
        val px = gray.pixels
        val xm = IntArray(w) { border(it - 1, w) }
        val xp = IntArray(w) { border(it + 1, w) }
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val rowUp = border(y - 1, h) * w
            val row = y * w
            val rowDown = border(y + 1, h) * w
            for (x in 0 until w) {
                val v1 = px[rowUp + xp[x]].toInt() and 0xFF
                val v2 = px[rowUp + x].toInt() and 0xFF
                val v3 = px[rowUp + xm[x]].toInt() and 0xFF
                val v6 = px[rowDown + xp[x]].toInt() and 0xFF
                val v7 = px[rowDown + x].toInt() and 0xFF
                val v8 = px[rowDown + xm[x]].toInt() and 0xFF
                out[row + x] = ((v8 + 2 * v7 + v6) - (v3 + 2 * v2 + v1)).toFloat()
            }
        }
        return out
    }

    fun laplacian(gray: GrayImage, border: (Int, Int) -> Int = Stats::reflect101): FloatArray {
        val w = gray.width
        val h = gray.height
        val px = gray.pixels
        val xm = IntArray(w) { border(it - 1, w) }
        val xp = IntArray(w) { border(it + 1, w) }
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val rowUp = border(y - 1, h) * w
            val row = y * w
            val rowDown = border(y + 1, h) * w
            for (x in 0 until w) {
                val center = px[row + x].toInt() and 0xFF
                val up = px[rowUp + x].toInt() and 0xFF
                val down = px[rowDown + x].toInt() and 0xFF
                val left = px[row + xm[x]].toInt() and 0xFF
                val right = px[row + xp[x]].toInt() and 0xFF
                out[row + x] = (up + down + left + right - 4 * center).toFloat()
            }
        }
        return out
    }
}
