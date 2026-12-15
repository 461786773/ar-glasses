package com.biai.glasses.dedup

import org.opencv.calib3d.Calib3d
import org.opencv.core.*
import org.opencv.features2d.DescriptorMatcher
import org.opencv.features2d.ORB
import org.opencv.imgproc.Imgproc
import kotlin.math.max
import kotlin.math.min

/**
 * ORB + RANSAC + aligned SSIM 几何验证比较器。
 *
 * 自适应 ORB：先用 budget 提特征，弱纹理场景自动回退 full。
 * stable geometry 快速跳过：内点数足够多时直接判定 hard_excluded，跳过 SSIM。
 *
 * @param minInliers RANSAC 最少内点数
 * @param maxSide 图像最长边缩放上限
 * @param orbNfeaturesBudget ORB nfeatures 预算值
 * @param orbNfeaturesFull ORB nfeatures 完整值
 * @param orbMinKeypointsFallback 预算值下关键点少于此数回退 full
 */
class OrbRansacComparator(
    private val minInliers: Int = 15,
    private val maxSide: Int = 1280,
    private val orbNfeaturesBudget: Int = 500,
    private val orbNfeaturesFull: Int = 1000,
    private val orbMinKeypointsFallback: Int = 50,
) {
    data class OrbCache(val keypoints: MatOfKeyPoint, val descriptors: Mat?)

    private fun createOrb(nfeatures: Int): ORB = ORB.create(nfeatures)

    /** 统一降采样，返回全局缩放比例。 */
    fun preprocess(items: List<ImageItem>): Double {
        var resizeScale = 1.0
        for (item in items) {
            val h = item.rgb.rows(); val w = item.rgb.cols()
            val origLong = maxOf(h, w)
            if (resizeScale == 1.0 && origLong > maxSide) {
                resizeScale = maxSide.toDouble() / origLong.toDouble()
            }
            val newLong = origLong.coerceAtMost(maxSide)
            val scale = newLong.toDouble() / origLong.toDouble()
            if (scale < 1.0) {
                val resized = Mat()
                Imgproc.resize(item.rgb, resized,
                    Size((w * scale).toDouble(), (h * scale).toDouble()),
                    0.0, 0.0, Imgproc.INTER_AREA)
                item.rgb.release()
                item.rgb = resized
            }
        }
        return resizeScale
    }

    /** 预计算所有图像的 ORB 特征缓存。 */
    fun computeOrbCache(items: List<ImageItem>): Map<String, OrbCache> {
        val cache = mutableMapOf<String, OrbCache>()
        for (item in items) {
            val gray = Mat()
            Imgproc.cvtColor(item.rgb, gray, Imgproc.COLOR_RGB2GRAY)
            var kp = MatOfKeyPoint()
            var desc = Mat()

            val orbBudget = createOrb(orbNfeaturesBudget)
            orbBudget.detectAndCompute(gray, Mat(), kp, desc)
            var keypointCount = kp.toList().size

            if (keypointCount < orbMinKeypointsFallback && orbNfeaturesBudget < orbNfeaturesFull) {
                kp.release(); desc.release()
                kp = MatOfKeyPoint(); desc = Mat()
                val orbFull = createOrb(orbNfeaturesFull)
                orbFull.detectAndCompute(gray, Mat(), kp, desc)
            }

            gray.release()
            cache[item.id] = OrbCache(kp, if (desc.empty()) null else desc)
        }
        return cache
    }

    /**
     * 比较两张图的几何一致性。
     *
     * @param stableInliersSkipSsim 内点数 ≥ 此值时跳过 SSIM
     * @param stableMinCoverage 配合快速跳过的 coverage 阈值
     * @param stableMinOverlap 配合快速跳过的 overlap 阈值
     */
    fun compare(
        a: ImageItem,
        b: ImageItem,
        cacheA: OrbCache? = null,
        cacheB: OrbCache? = null,
        resizeScale: Double = 1.0,
        stableInliersSkipSsim: Int = 25,
        stableMinCoverage: Double = 0.25,
        stableMinOverlap: Double = 0.5,
    ): GeoResult {
        val kpA = cacheA?.keypoints ?: MatOfKeyPoint()
        val desA = cacheA?.descriptors
        val kpB = cacheB?.keypoints ?: MatOfKeyPoint()
        val desB = cacheB?.descriptors

        if (desA == null || desA.empty() || desB == null || desB.empty()) {
            return GeoResult(reason = "no_features")
        }

        val matcher = DescriptorMatcher.create(DescriptorMatcher.BRUTEFORCE_HAMMING)
        val abOut = mutableListOf<MatOfDMatch>()
        matcher.knnMatch(desA, desB, abOut, 2)
        val ab = abOut.toList()
        val baOut = mutableListOf<MatOfDMatch>()
        matcher.knnMatch(desB, desA, baOut, 2)
        val ba = baOut.toList()

        val keepAb = mutableMapOf<Int, Int>()
        for (pairMat in ab) {
            val pair = pairMat.toList()
            if (pair.size < 2) continue
            val m = pair[0]; val n = pair[1]
            if (m.distance < 0.75 * n.distance) keepAb[m.queryIdx] = m.trainIdx
        }
        val keepBa = mutableMapOf<Int, Int>()
        for (pairMat in ba) {
            val pair = pairMat.toList()
            if (pair.size < 2) continue
            val m = pair[0]; val n = pair[1]
            if (m.distance < 0.75 * n.distance) keepBa[m.queryIdx] = m.trainIdx
        }

        val mutual = keepAb.entries.mapNotNull { (qa, tb) ->
            if (keepBa[tb] == qa) qa to tb else null
        }
        if (mutual.size < 8) return GeoResult(reason = "insufficient_matches", mutualMatches = mutual.size)

        val kpAKps = kpA.toList()
        val kpBKps = kpB.toList()

        val ptsA = MatOfPoint2f(
            *mutual.map { (qa, _) -> kpAKps[qa].pt }.toTypedArray()
        )
        val ptsB = MatOfPoint2f(
            *mutual.map { (_, tb) -> kpBKps[tb].pt }.toTypedArray()
        )

        val mask = Mat()
        val H = Calib3d.findHomography(ptsA, ptsB, Calib3d.RANSAC, 3.0, mask)
        if (H.empty()) return GeoResult(reason = "ransac_failed", mutualMatches = mutual.size)

        val inlierCount = Core.countNonZero(mask)
        if (inlierCount < minInliers) return GeoResult(reason = "insufficient_inliers", inliers = inlierCount)

        val maskBytes = ByteArray(mutual.size)
        mask.get(0, 0, maskBytes)

        val inlierPtsA = mutableListOf<Point>()
        val inlierPtsB = mutableListOf<Point>()
        for (i in mutual.indices) {
            if (maskBytes[i].toInt() != 0) {
                val (qa, tb) = mutual[i]
                inlierPtsA.add(kpAKps[qa].pt)
                inlierPtsB.add(kpBKps[tb].pt)
            }
        }
        val covA = computeCoverage(inlierPtsA, a.rgb.rows(), a.rgb.cols())
        val covB = computeCoverage(inlierPtsB, b.rgb.rows(), b.rgb.cols())
        val coverage = min(covA, covB)

        val hA = a.rgb.rows(); val wA = a.rgb.cols()
        val hB = b.rgb.rows(); val wB = b.rgb.cols()
        val maskA = Mat.ones(hA, wA, CvType.CV_8UC1)
        val warpedA = Mat()
        Imgproc.warpPerspective(maskA, warpedA, H, Size(wB.toDouble(), hB.toDouble()),
            Imgproc.INTER_NEAREST, Core.BORDER_CONSTANT, Scalar(0.0))
        val overlapA = Core.countNonZero(warpedA).toDouble() / (hB * wB)
        val Hinv = Mat()
        Core.invert(H, Hinv)
        val maskB = Mat.ones(hB, wB, CvType.CV_8UC1)
        val warpedB = Mat()
        Imgproc.warpPerspective(maskB, warpedB, Hinv, Size(wA.toDouble(), hA.toDouble()),
            Imgproc.INTER_NEAREST, Core.BORDER_CONSTANT, Scalar(0.0))
        val overlapB = Core.countNonZero(warpedB).toDouble() / (hA * wA)
        val overlap = minOf(overlapA, overlapB)
        warpedA.release(); warpedB.release(); Hinv.release()

        val stable = inlierCount >= 25
        val minCov = if (stable) {
            maxOf(0.25 * Math.pow(resizeScale, 6.0), 0.0001)
        } else 0.40
        val ratioThr = if (stable) {
            maxOf(0.30, 0.45 * Math.pow(resizeScale, 0.5))
        } else 0.45
        val inlierRatio = inlierCount.toDouble() / maxOf(1, mutual.size)

        if (inlierCount >= stableInliersSkipSsim
            && coverage >= stableMinCoverage
            && overlap >= stableMinOverlap
            && inlierRatio >= 0.5) {
            return GeoResult(
                orbA = kpAKps.size,
                orbB = kpBKps.size,
                mutualMatches = mutual.size,
                inliers = inlierCount,
                coverage = coverage,
                minCov = minCov,
                overlap = overlap,
                inlierRatio = inlierRatio,
                ratioThr = ratioThr,
                stable = true,
                skipSsimDueToStable = true,
                reason = "stable_geometry_skip_ssim",
            )
        }

        val result = GeoResult(
            orbA = kpAKps.size,
            orbB = kpBKps.size,
            mutualMatches = mutual.size,
            inliers = inlierCount,
            coverage = coverage,
            overlap = overlap,
            minCov = minCov,
            inlierRatio = inlierRatio,
            ratioThr = ratioThr,
            stable = stable,
        )

        if (coverage < minCov) return result.copy(reason = "low_coverage")
        if (stable) return result.copy(reason = "stable_skip_ssim")

        val grayA = Mat()
        val grayB = Mat()
        Imgproc.cvtColor(a.rgb, grayA, Imgproc.COLOR_RGB2GRAY)
        Imgproc.cvtColor(b.rgb, grayB, Imgproc.COLOR_RGB2GRAY)
        val (ssim, validPx) = alignedGlobalSsim(grayA, grayB, H)
        grayA.release(); grayB.release()
        return result.copy(globalSsim = ssim, validPixels = validPx)
    }

    private fun computeCoverage(points: List<Point>, h: Int, w: Int): Double {
        if (points.size < 3) return 0.0
        val contour = MatOfPoint(*points.toTypedArray())
        val hullIdx = MatOfInt()
        Imgproc.convexHull(contour, hullIdx)
        val hullPts = MatOfPoint(*hullIdx.toArray().map { points[it] }.toTypedArray())
        val area = Imgproc.contourArea(hullPts)
        return area / (h.toDouble() * w.toDouble())
    }

    private fun alignedGlobalSsim(grayA: Mat, grayB: Mat, H: Mat): Pair<Double?, Int> {
        val hB = grayB.rows(); val wB = grayB.cols()
        val warped = Mat()
        Imgproc.warpPerspective(grayA, warped, H, Size(wB.toDouble(), hB.toDouble()),
            Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT, Scalar(0.0))

        val ones = Mat.ones(grayA.size(), CvType.CV_8U)
        val mask = Mat()
        Imgproc.warpPerspective(ones, mask, H, Size(wB.toDouble(), hB.toDouble()),
            Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT, Scalar(0.0))
        ones.release()

        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(13.0, 13.0))
        val valid = Mat()
        Imgproc.erode(mask, valid, kernel)
        mask.release()

        val validCount = Core.countNonZero(valid)
        if (validCount < 400) {
            warped.release(); valid.release()
            return null to validCount
        }

        val ssimMap = ssimMap(warped, grayB, valid)
        val validF = Mat()
        valid.convertTo(validF, CvType.CV_32F)
        val masked = Mat()
        Core.multiply(ssimMap, validF, masked)
        val sumVal = Core.sumElems(masked).`val`[0]
        val validTotal = Core.sumElems(validF).`val`[0]
        val ssim = if (validTotal > 0) sumVal / validTotal else 0.0

        warped.release(); valid.release(); validF.release()
        ssimMap.release(); masked.release()
        return ssim to validCount
    }

    private fun ssimMap(a: Mat, b: Mat, valid: Mat): Mat {
        val ksize = 11; val sigma = 1.5
        val x = Mat(); val y = Mat()
        a.convertTo(x, CvType.CV_32F)
        b.convertTo(y, CvType.CV_32F)
        val c1 = Math.pow(0.01 * 255.0, 2.0)
        val c2 = Math.pow(0.03 * 255.0, 2.0)

        val muX = Mat(); val muY = Mat()
        Imgproc.GaussianBlur(x, muX, Size(ksize.toDouble(), ksize.toDouble()), sigma)
        Imgproc.GaussianBlur(y, muY, Size(ksize.toDouble(), ksize.toDouble()), sigma)

        val muX2 = Mat(); val muY2 = Mat(); val muXY = Mat()
        Core.multiply(muX, muX, muX2)
        Core.multiply(muY, muY, muY2)
        Core.multiply(muX, muY, muXY)

        val x2 = Mat(); val y2 = Mat(); val xy = Mat()
        Core.multiply(x, x, x2); Core.multiply(y, y, y2); Core.multiply(x, y, xy)

        val varX = Mat(); val varY = Mat(); val covXY = Mat()
        Imgproc.GaussianBlur(x2, varX, Size(ksize.toDouble(), ksize.toDouble()), sigma)
        Core.subtract(varX, muX2, varX)
        Imgproc.GaussianBlur(y2, varY, Size(ksize.toDouble(), ksize.toDouble()), sigma)
        Core.subtract(varY, muY2, varY)
        Imgproc.GaussianBlur(xy, covXY, Size(ksize.toDouble(), ksize.toDouble()), sigma)
        Core.subtract(covXY, muXY, covXY)

        val numMat1 = Mat(); val numMat2 = Mat(); val num = Mat()
        Core.multiply(muXY, Scalar(2.0), numMat1)
        Core.add(numMat1, Scalar(c1), numMat1)
        Core.multiply(covXY, Scalar(2.0), numMat2)
        Core.add(numMat2, Scalar(c2), numMat2)
        Core.multiply(numMat1, numMat2, num)

        val denMat1 = Mat(); val denMat2 = Mat(); val den = Mat()
        Core.add(muX2, muY2, denMat1)
        Core.add(denMat1, Scalar(c1), denMat1)
        Core.add(varX, varY, denMat2)
        Core.add(denMat2, Scalar(c2), denMat2)
        Core.multiply(denMat1, denMat2, den)

        val ssim = Mat()
        Core.divide(num, den, ssim)

        x.release(); y.release(); muX.release(); muY.release()
        muX2.release(); muY2.release(); muXY.release()
        x2.release(); y2.release(); xy.release()
        varX.release(); varY.release(); covXY.release()
        numMat1.release(); numMat2.release(); num.release()
        denMat1.release(); denMat2.release(); den.release()

        return ssim
    }
}

/** ORB/RANSAC 几何验证结果。 */
data class GeoResult(
    val orbA: Int = 0,
    val orbB: Int = 0,
    val mutualMatches: Int = 0,
    val inliers: Int = 0,
    val inlierRatio: Double = 0.0,
    val ratioThr: Double = 0.45,
    val coverage: Double = 0.0,
    val minCov: Double = 0.25,
    val overlap: Double = 0.0,
    val stable: Boolean = false,
    val skipSsimDueToStable: Boolean = false,
    val globalSsim: Double? = null,
    val validPixels: Int = 0,
    val reason: String? = null,
)
