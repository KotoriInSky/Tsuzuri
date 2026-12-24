package io.github.kotoriinsky.tsuzuri.hook.feature.portal

import io.github.kotoriinsky.tsuzuri.capture.engine.AnimatedImageHead
import io.github.kotoriinsky.tsuzuri.capture.engine.ApngFrames
import io.github.kotoriinsky.tsuzuri.capture.engine.FramePainter
import io.github.kotoriinsky.tsuzuri.capture.engine.GifEncoder
import io.github.kotoriinsky.tsuzuri.core.PortalMediaContract.Format
import io.github.kotoriinsky.tsuzuri.hook.feature.portal.PortalOriginalMedia.MediaFailure
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream

/** 把一帧帧画面编成 GIF 或动态 WebP。 */
internal object PortalAnimatedEncoder {
    /** 编码时才逐帧取像素，整段动图不同时驻留内存；[pixels] 用完即可复用。 */
    class Frame(val pixels: IntArray, val delayMs: Int)
    class Encoded(val bytes: ByteArray, val format: Format, val frames: Int)

    /** 动态 WebP 有损质量；表情包在 90 下与原图几乎无差。 */
    private const val WEBP_QUALITY = 90
    private const val MAX_FRAMES = 1000

    /** WebP 原生库不可用时退回 GIF。 */
    fun usable(requested: Format): Format =
        if (requested == Format.WEBP && !PortalWebpNative.available) Format.GIF else requested

    /** [format] 要先经过 [usable]。返回写入的帧数。 */
    fun write(format: Format, width: Int, height: Int, frames: Iterator<Frame>, output: OutputStream): Int {
        var count = 0
        val webp = format == Format.WEBP
        if (!webp && !PortalGifNative.available) {
            val packed = ArrayList<GifEncoder.Frame>()
            val delays = ArrayList<Int>()
            for (f in frames) { packed += GifEncoder.frame(width, height, f.pixels); delays += f.delayMs }
            BufferedOutputStream(output, 64 * 1024).also { GifEncoder.write(width, height, packed, delays, it) }.flush()
            return packed.size
        }
        val handle = if (webp) PortalWebpNative.open(width, height, WEBP_QUALITY, false) else PortalGifNative.open(width, height)
        if (handle == 0L) throw MediaFailure("animated_native_open")
        var owned = true
        try {
            for (f in frames) {
                val added = if (webp) PortalWebpNative.addFrame(handle, f.pixels, f.delayMs)
                    else PortalGifNative.addFrame(handle, f.pixels, (f.delayMs + 5) / 10)
                if (!added) throw MediaFailure("animated_native_frame")
                count++
            }
            owned = false // finish 无论成败都会释放句柄。
            val bytes = if (webp) PortalWebpNative.finish(handle) else PortalGifNative.finish(handle)
            output.write(bytes ?: throw MediaFailure("animated_native_finish"))
        } finally { if (owned) { if (webp) PortalWebpNative.close(handle) else PortalGifNative.close(handle) } }
        return count
    }

    fun isApng(bytes: ByteArray) = AnimatedImageHead.parse(bytes)?.kind == AnimatedImageHead.Kind.APNG

    /** 系统、图库和多数聊天应用只认 APNG 的第一帧，要转成 [requested] 才会动。[check] 在每帧之前调用，超时由它抛出。 */
    fun fromApng(bytes: ByteArray, requested: Format, check: () -> Unit): Encoded {
        val set = ApngFrames.parse(bytes, MAX_FRAMES) ?: throw MediaFailure("apng_no_frames")
        val format = usable(requested)
        val output = ByteArrayOutputStream(bytes.size)
        val count = FramePainter(set).use { painter ->
            val pixels = IntArray(set.width * set.height)
            write(format, set.width, set.height, set.frames.asSequence().map { frame ->
                check()
                if (!painter.next()) throw MediaFailure("apng_bad_frame")
                painter.bitmap.getPixels(pixels, 0, set.width, 0, 0, set.width, set.height)
                Frame(pixels, frame.delayMs)
            }.iterator(), output)
        }
        return Encoded(output.toByteArray(), format, count)
    }
}
