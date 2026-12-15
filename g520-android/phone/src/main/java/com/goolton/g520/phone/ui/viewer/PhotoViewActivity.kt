package com.goolton.g520.phone.ui.viewer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.goolton.g520.core.media.DateGrouping
import com.goolton.g520.phone.R
import java.io.File

/** 全屏大图（M14/M15）：文件名、拍摄时间、页码、缩放、滑动切换。 */
class PhotoViewActivity : AppCompatActivity() {

    private lateinit var image: ZoomableImageView
    private lateinit var pageIndicator: TextView
    private lateinit var fileName: TextView
    private lateinit var takenAt: TextView
    private lateinit var topBar: View
    private lateinit var zoomHint: TextView

    private var paths: ArrayList<String> = arrayListOf()
    private var times: LongArray = longArrayOf()
    private var index = 0
    private var bitmap: Bitmap? = null
    private var chromeVisible = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_photo_view)

        image = findViewById(R.id.photo)
        pageIndicator = findViewById(R.id.page_indicator)
        fileName = findViewById(R.id.file_name)
        takenAt = findViewById(R.id.taken_at)
        topBar = findViewById(R.id.viewer_top)
        zoomHint = findViewById(R.id.zoom_hint)

        paths = intent.getStringArrayListExtra(EXTRA_PATHS) ?: arrayListOf()
        if (paths.isEmpty()) {
            finish()
            return
        }
        times = intent.getLongArrayExtra(EXTRA_TIMES) ?: longArrayOf()
        index = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, paths.size - 1)

        findViewById<ImageButton>(R.id.btn_back).setOnClickListener { finish() }

        image.onTap = { toggleChrome() }
        image.onSwipe = { direction ->
            val next = index + direction
            if (next in paths.indices) show(next)
        }
        image.onZoomChanged = { percent ->
            if (percent > 100) {
                zoomHint.text = getString(R.string.zoom_hint, percent)
                zoomHint.visibility = View.VISIBLE
            } else {
                zoomHint.visibility = View.GONE
            }
        }

        applyInsets()
        show(index)
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.viewer_root)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.setPadding(
                topBar.paddingLeft,
                bars.top + dp(12),
                topBar.paddingRight,
                topBar.paddingBottom
            )
            zoomHint.setPadding(
                zoomHint.paddingLeft,
                zoomHint.paddingTop,
                zoomHint.paddingRight,
                zoomHint.paddingBottom
            )
            val params = zoomHint.layoutParams as android.widget.FrameLayout.LayoutParams
            params.bottomMargin = bars.bottom + dp(24)
            zoomHint.layoutParams = params
            insets
        }
    }

    private fun show(newIndex: Int) {
        if (newIndex !in paths.indices) return
        index = newIndex
        recycleBitmap()
        val path = paths[index]
        bitmap = decodeSampled(path)
        val bmp = bitmap
        if (bmp != null) {
            image.show(bmp)
        } else {
            image.setImageDrawable(null)
        }
        pageIndicator.text = getString(R.string.photo_page, index + 1, paths.size)
        fileName.text = File(path).name
        takenAt.text = DateGrouping.formatTakenAt(times.getOrElse(index) { File(path).lastModified() })
    }

    private fun toggleChrome() {
        chromeVisible = !chromeVisible
        topBar.visibility = if (chromeVisible) View.VISIBLE else View.GONE
    }

    private fun decodeSampled(path: String): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val reqW = resources.displayMetrics.widthPixels
        val reqH = resources.displayMetrics.heightPixels
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= reqW && bounds.outHeight / (sample * 2) >= reqH) {
            sample *= 2
        }
        return runCatching {
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply {
                inSampleSize = sample
            })
        }.getOrNull()
    }

    private fun recycleBitmap() {
        bitmap?.recycle()
        bitmap = null
    }

    override fun onDestroy() {
        recycleBitmap()
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_PATHS = "paths"
        const val EXTRA_TIMES = "taken_times"
        const val EXTRA_INDEX = "index"
    }
}
