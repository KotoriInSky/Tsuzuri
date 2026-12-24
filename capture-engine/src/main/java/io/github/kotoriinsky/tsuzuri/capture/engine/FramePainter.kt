package io.github.kotoriinsky.tsuzuri.capture.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF

/** 把 [set] 的帧依次画到同一块画布 [bitmap] 上，得到每一刻的完整画面。长边超过 [side] 时按比例缩小。 */
class FramePainter(private val set: StillFrames, side: Int = Int.MAX_VALUE) : AutoCloseable {
    private val scale = minOf(1f, side.toFloat() / maxOf(set.width, set.height))
    val bitmap: Bitmap = Bitmap.createBitmap(
        (set.width * scale).toInt().coerceAtLeast(1), (set.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888,
    )
    private val canvas = Canvas(bitmap)
    private val over = Paint(Paint.FILTER_BITMAP_FLAG)
    private val replace = Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC) }
    private val erase = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
    private val options = BitmapFactory.Options().apply { inSampleSize = Integer.highestOneBit((1f / scale).toInt().coerceAtLeast(1)) }
    private var painted = 0
    private var before: Bitmap? = null

    /** 画下一帧；放完了或这帧解不开时返回 false。 */
    fun next(): Boolean {
        val f = set.frames.getOrNull(painted) ?: return false
        val part = BitmapFactory.decodeByteArray(f.file, 0, f.file.size, options) ?: return false
        settle()
        if (f.after == StillFrames.After.RESTORE) before = bitmap.copy(Bitmap.Config.ARGB_8888, false)
        canvas.drawBitmap(part, null, area(f), if (f.blend) over else replace)
        part.recycle()
        painted++
        return true
    }

    /** 上一帧放完之后要做的处理，留到画下一帧时才做：在那之前 [bitmap] 还要给人看。 */
    private fun settle() {
        val last = set.frames.getOrNull(painted - 1) ?: return
        when (last.after) {
            StillFrames.After.KEEP -> Unit
            StillFrames.After.CLEAR -> canvas.drawRect(area(last), erase)
            StillFrames.After.RESTORE -> before?.let { canvas.drawBitmap(it, 0f, 0f, replace); it.recycle(); before = null }
        }
    }

    private fun area(f: StillFrames.Frame): RectF {
        val sx = bitmap.width.toFloat() / set.width
        val sy = bitmap.height.toFloat() / set.height
        return RectF(f.x * sx, f.y * sy, (f.x + f.width) * sx, (f.y + f.height) * sy)
    }

    override fun close() {
        bitmap.recycle()
        before?.recycle()
    }
}
