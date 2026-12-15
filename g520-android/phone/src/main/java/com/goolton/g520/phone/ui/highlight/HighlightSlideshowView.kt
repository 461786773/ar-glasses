package com.goolton.g520.phone.ui.highlight

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView

/**
 * 高光幻灯片的主视觉：两层 ImageView 做交叉淡入，当前层同时做缓慢推近（Ken Burns）。
 *
 * ## 为什么用两层
 *
 * 单层 `setImageBitmap` 直接换图会「啪」地硬切，在全屏尺寸上非常刺眼；两层交替
 * 让旧图留在下层作为背景，新图从透明淡入，视觉上是一段连续的运动。
 *
 * ## Ken Burns 的幅度
 *
 * 1.0 → 1.07 且最大平移 10dp 以内。幅度再大就会看出「画面在漂」而不是「照片在呼吸」，
 * 而且 centerCrop 被裁掉的边缘会露出来。起始缩放必须是 1.0：小于 1 会在四周露出黑边。
 *
 * ## 生命周期
 *
 * [release] 会停掉动画并清空引用，但**不**回收 Bitmap（缓存可能还在用同一张）。
 */
class HighlightSlideshowView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    private val back: ImageView = newLayer()
    private val front: ImageView = newLayer()

    private var kenBurns: ValueAnimator? = null

    /** 防止快速连续切图时，慢的解码回调把新图覆盖回旧图。 */
    private var generation = 0

    /** 交替平移方向，避免每张都往同一边飘。 */
    private var driftSign = 1f

    init {
        setBackgroundColor(Color.BLACK)
        addView(back, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(front, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun newLayer(): ImageView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        // 缩放时不要让父容器裁掉推近后的边缘
        clipToOutline = false
    }

    /**
     * 显示一张照片。
     *
     * @param animate false 仅用于第一张：进场时不该有淡入（那时下层是黑的，淡入等于闪一下）
     * @param transitionMs 交叉淡入时长
     * @param holdMs 本张的停留时长，Ken Burns 用它做匀速推近
     */
    fun show(path: String, animate: Boolean, transitionMs: Long, holdMs: Long) {
        val token = ++generation
        val target = targetPx()
        SlideshowImageLoader.load(path, target) { bitmap ->
            post {
                // 期间又切了一张，这次结果作废
                if (token != generation) return@post
                // 解码失败（文件被删/损坏）时保持黑色背景，下一个节拍会自动切走，
                // 不做「立刻跳下一张」——那会在整批文件都损坏时变成死循环。
                if (bitmap == null) return@post
                apply(bitmap, animate, transitionMs, holdMs)
            }
        }
    }

    /**
     * 解码目标尺寸 = 视图长边。
     *
     * 首次 `show` 可能发生在布局之前（`width/height` 还是 0），此时退回屏幕尺寸；
     * 否则目标会变成 1px，`inSampleSize` 被一路放大到解不出图。
     */
    private fun targetPx(): Int {
        val w = width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val h = height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        return maxOf(w, h).coerceAtLeast(1)
    }

    private fun apply(bitmap: android.graphics.Bitmap, animate: Boolean, transitionMs: Long, holdMs: Long) {
        // 旧图沉到下层，并继承当前层的缩放/位移，避免交叉淡入时出现一次跳变
        back.setImageDrawable(front.drawable)
        back.alpha = 1f
        back.scaleX = front.scaleX
        back.scaleY = front.scaleY
        back.translationX = front.translationX
        back.translationY = front.translationY

        kenBurns?.cancel()
        front.setImageBitmap(bitmap)
        front.scaleX = 1f
        front.scaleY = 1f
        front.translationX = 0f
        front.translationY = 0f

        if (animate && transitionMs > 0) {
            front.alpha = 0f
            front.animate().alpha(1f).setDuration(transitionMs).setInterpolator(null).start()
        } else {
            front.alpha = 1f
        }

        val drift = 10f * resources.displayMetrics.density * driftSign
        driftSign = -driftSign
        kenBurns = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = holdMs.coerceAtLeast(transitionMs + 1)
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                val v = anim.animatedValue as Float
                front.scaleX = 1f + 0.07f * v
                front.scaleY = 1f + 0.07f * v
                front.translationX = drift * v
            }
            start()
        }
    }

    /** 暂停：用户轻点、或页面进入后台。 */
    fun pause() {
        kenBurns?.pause()
    }

    fun resume() {
        kenBurns?.resume()
    }

    /** 退出页面时调用。 */
    fun release() {
        generation++
        kenBurns?.cancel()
        kenBurns = null
        front.setImageDrawable(null)
        back.setImageDrawable(null)
        front.animate().cancel()
    }

    /** 预加载下一张，避免切换瞬间空白。 */
    fun preload(path: String) {
        val target = targetPx()
        SlideshowImageLoader.load(path, target) { /* 只填缓存 */ }
    }

    override fun onDetachedFromWindow() {
        release()
        super.onDetachedFromWindow()
    }

    /** 让 View 在被点击时也参与无障碍。 */
    override fun setOnClickListener(l: OnClickListener?) {
        super.setOnClickListener(l)
        isClickable = l != null
        isFocusable = l != null
    }
}
