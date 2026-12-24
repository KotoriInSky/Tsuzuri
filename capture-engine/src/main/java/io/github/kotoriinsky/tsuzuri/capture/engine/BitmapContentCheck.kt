package io.github.kotoriinsky.tsuzuri.capture.engine

import android.graphics.Bitmap
import android.graphics.Color

/**
 * 判断位图中心有效区域是否为「全透明 / 单一纯色」空白图。
 *
 * 原厂 `ViewContentFetcher.isPureBackgroundColor()` 只检查左上角 15×15 像素是否为 0，
 * 任何带圆角裁剪的封面图（四角透明）都会被误判为纯色而被 `Interceptor` 丢弃位图。
 * 这里改采位图内部 `[15%..85%]` 5×5 网格，避开圆角与细边框，快速且准确区分真实图片与纯色占位图。
 */
object BitmapContentCheck {
    private const val GRID = 5
    private const val MIN_ALPHA = 16
    private const val MIN_CHANNEL_DIFF = 12
    private const val FAINT_GRID = 48

    @JvmStatic
    fun isBlankOrSolid(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled) return true
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return true
        // HARDWARE 位图无法直接 getPixel，保守认为含有效内容（不误判为纯色丢弃）
        if (bitmap.config == Bitmap.Config.HARDWARE) return false

        var firstOpaque = 0
        var hasOpaque = false
        var hasVariation = false

        for (gy in 0 until GRID) {
            val y = ((0.15f + 0.70f * gy / (GRID - 1)) * (h - 1)).toInt().coerceIn(0, h - 1)
            for (gx in 0 until GRID) {
                val x = ((0.15f + 0.70f * gx / (GRID - 1)) * (w - 1)).toInt().coerceIn(0, w - 1)
                val px = bitmap.getPixel(x, y)
                if (Color.alpha(px) < MIN_ALPHA) continue
                if (!hasOpaque) {
                    hasOpaque = true
                    firstOpaque = px
                } else if (differs(firstOpaque, px)) {
                    hasVariation = true
                    break
                }
            }
            if (hasVariation) break
        }
        // 至少有不透明像素且中心网格存在色彩变化才算真实图片；纯黑/纯白/全透明视为无内容
        return !hasOpaque || !hasVariation
    }

    /** 整张图都淡到看得见后面的内容：预先调淡的水印。硬件位图读不了像素，当作不是。 */
    @JvmStatic
    fun isFaint(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled || bitmap.config == Bitmap.Config.HARDWARE || !bitmap.hasAlpha()) return false
        for (gy in 0 until FAINT_GRID) for (gx in 0 until FAINT_GRID) {
            val px = bitmap.getPixel((gx * 2 + 1) * bitmap.width / (FAINT_GRID * 2), (gy * 2 + 1) * bitmap.height / (FAINT_GRID * 2))
            if (Color.alpha(px) >= 128) return false
        }
        return true
    }

    private fun differs(a: Int, b: Int): Boolean =
        kotlin.math.abs(Color.red(a) - Color.red(b)) >= MIN_CHANNEL_DIFF ||
            kotlin.math.abs(Color.green(a) - Color.green(b)) >= MIN_CHANNEL_DIFF ||
            kotlin.math.abs(Color.blue(a) - Color.blue(b)) >= MIN_CHANNEL_DIFF
}
