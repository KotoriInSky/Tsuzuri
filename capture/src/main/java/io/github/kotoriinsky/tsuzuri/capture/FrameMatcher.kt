package io.github.kotoriinsky.tsuzuri.capture

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import io.github.kotoriinsky.tsuzuri.capture.engine.FrameThumb
import io.github.kotoriinsky.tsuzuri.capture.engine.GifFrames
import io.github.kotoriinsky.tsuzuri.capture.engine.WebpFrames

/** 判断一个动图文件里有没有屏幕上的画面（[wanted]）。[stopped] 返回 true 时尽快收手。 */
internal class FrameMatcher(private val wanted: List<FrameThumb>, private val stopped: () -> Boolean) {

    /** 应用没缩放过图时，先按调色板排除：表情常见尺寸就那几种，同尺寸的能有几百个，逐帧比对排不过来。 */
    fun paletteFits(gif: ByteArray): Boolean {
        val palette = GifFrames.colors(gif)
        return wanted.any { it.drawnFrom(palette) }
    }

    /** 与任一参考画面最像的那一帧的误差；只有一帧的不是动图，算 1。 */
    fun error(bytes: ByteArray, webp: Boolean): Float = if (webp) webpError(bytes) else gifError(bytes)

    private fun gifError(bytes: ByteArray): Float {
        var least = 1f
        var seen = 0
        val count = GifFrames.forEach(bytes, MAX_FRAMES) { pixels, w, h ->
            val thumb = FrameThumb.of(w, h) { x, y -> pixels[y * w + x] }
            least = minOf(least, wanted.minOf { it.errorTo(thumb) })
            seen++
            !stopped() && (least > SURE || seen < 2)
        }
        return if (count >= 2) least else 1f
    }

    private fun webpError(bytes: ByteArray): Float {
        val webp = WebpFrames.parse(bytes, MAX_FRAMES)?.takeIf { it.frames.size >= 2 } ?: return 1f
        val scale = minOf(1f, 384f / maxOf(webp.width, webp.height))
        val bmp = Bitmap.createBitmap((webp.width * scale).toInt().coerceAtLeast(1), (webp.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp).apply { scale(bmp.width.toFloat() / webp.width, bmp.height.toFloat() / webp.height) }
        val filter = Paint(Paint.FILTER_BITMAP_FLAG)
        val replace = Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC) }
        val erase = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
        val options = BitmapFactory.Options().apply { inSampleSize = Integer.highestOneBit((1f / scale).toInt().coerceAtLeast(1)) }
        var least = 1f
        try {
            for (f in webp.frames) {
                if (stopped() || least <= SURE) break
                val part = BitmapFactory.decodeByteArray(f.file, 0, f.file.size, options) ?: return 1f
                val area = RectF(f.x.toFloat(), f.y.toFloat(), (f.x + f.width).toFloat(), (f.y + f.height).toFloat())
                canvas.drawBitmap(part, null, area, if (f.blend) filter else replace)
                part.recycle()
                val thumb = AnimatedSource.thumbOf(bmp)
                least = minOf(least, wanted.minOf { it.errorTo(thumb) })
                if (f.clear) canvas.drawRect(area, erase)
            }
        } finally {
            bmp.recycle()
        }
        return least
    }

    companion object {
        /** 误差低于 [SURE] 立刻认定；低于 [CLOSE] 先留着，没有更像的再用（应用显示的是缩小版时会差一点）。 */
        const val SURE = 0.06f
        const val CLOSE = 0.2f
        private const val MAX_FRAMES = 300
    }
}
