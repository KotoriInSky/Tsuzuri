package io.github.kotoriinsky.tsuzuri.capture

import io.github.kotoriinsky.tsuzuri.capture.engine.AnimatedImageHead.Kind
import io.github.kotoriinsky.tsuzuri.capture.engine.ApngFrames
import io.github.kotoriinsky.tsuzuri.capture.engine.FramePainter
import io.github.kotoriinsky.tsuzuri.capture.engine.FrameThumb
import io.github.kotoriinsky.tsuzuri.capture.engine.GifFrames
import io.github.kotoriinsky.tsuzuri.capture.engine.SequenceFrames
import io.github.kotoriinsky.tsuzuri.capture.engine.StillFrames
import io.github.kotoriinsky.tsuzuri.capture.engine.WebpFrames

/** 判断一个动图文件里有没有屏幕上的画面（[wanted]）。[stopped] 返回 true 时尽快收手。 */
internal class FrameMatcher(private val wanted: List<FrameThumb>, private val stopped: () -> Boolean) {

    /** 应用没缩放过图时，先按调色板排除：表情常见尺寸就那几种，同尺寸的能有几百个，逐帧比对排不过来。 */
    fun paletteFits(gif: ByteArray): Boolean {
        val palette = GifFrames.colors(gif)
        return wanted.any { it.drawnFrom(palette) }
    }

    /** 与任一参考画面最像的那一帧的误差；只有一帧的不是动图，算 1。 */
    fun error(bytes: ByteArray, kind: Kind): Float = when (kind) {
        Kind.GIF -> gifError(bytes)
        Kind.WEBP -> stillError(WebpFrames.parse(bytes, MAX_FRAMES))
        Kind.APNG -> stillError(ApngFrames.parse(bytes, MAX_FRAMES))
        Kind.SEQUENCE -> sequenceError(bytes)
    }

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

    private fun stillError(set: StillFrames?): Float {
        if (set == null || set.frames.size < 2) return 1f
        var least = 1f
        FramePainter(set, SIDE).use { painter ->
            while (!stopped() && least > SURE && painter.next()) {
                val thumb = AnimatedSource.thumbOf(painter.bitmap)
                least = minOf(least, wanted.minOf { it.errorTo(thumb) })
            }
        }
        return least
    }

    private fun sequenceError(bytes: ByteArray): Float = SequenceFrames(bytes).use { frames ->
        var least = 1f
        var seen = 0
        while (!stopped() && (least > SURE || seen < 2) && seen < MAX_FRAMES && frames.hasNext()) {
            val pixels = frames.next()
            val thumb = FrameThumb.of(frames.width, frames.height) { x, y -> pixels[y * frames.width + x] }
            least = minOf(least, wanted.minOf { it.errorTo(thumb) })
            seen++
        }
        if (seen >= 2) least else 1f
    }

    companion object {
        /** 误差低于 [SURE] 立刻认定；低于 [CLOSE] 先留着，没有更像的再用（应用显示的是缩小版时会差一点）。 */
        const val SURE = 0.06f
        const val CLOSE = 0.2f
        private const val MAX_FRAMES = 300
        private const val SIDE = 384
    }
}
