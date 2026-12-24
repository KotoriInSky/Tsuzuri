package io.github.kotoriinsky.tsuzuri.capture.engine

import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AnimatedFramesTest {
    private val black = 0xFF000000.toInt()
    private val white = 0xFFFFFFFF.toInt()

    /** 渐变底上一个会移动的方块。 */
    private fun scene(w: Int, h: Int, step: Int, tint: Int = 0) = IntArray(w * h) { i ->
        val x = i % w
        val y = i / w
        val side = h / 4
        if (x in step * w / 12 until step * w / 12 + side && y in h / 3 until h / 3 + side) 0xFFE02020.toInt()
        else (255 shl 24) or ((x * 7 / w * 32 + tint and 255) shl 16) or (y * 7 / h * 32 shl 8) or 64
    }

    private fun encode(w: Int, h: Int, frames: List<IntArray>) = ByteArrayOutputStream().also {
        GifEncoder.encode(w, h, frames.size, frames::get, { 50 }, it)
    }.toByteArray()

    private fun decode(bytes: ByteArray, max: Int = 100): List<IntArray> {
        val out = ArrayList<IntArray>()
        val n = GifFrames.forEach(bytes, max) { p, _, _ -> out += p.copyOf(); true }
        assertEquals(out.size, n)
        return out
    }

    private fun thumb(w: Int, h: Int, p: IntArray) = FrameThumb.of(w, h) { x, y -> p[y * w + x] }

    // ── GIF ──────────────────────────────────────────────

    @Test fun `压缩过的多帧逐像素还原`() {
        val frames = List(6) { scene(120, 90, it) }
        val decoded = decode(encode(120, 90, frames))
        assertEquals(6, decoded.size)
        frames.forEachIndexed { i, f -> assertContentEquals(f, decoded[i], "第 $i 帧") }
    }

    @Test fun `码表写满后仍能还原`() {
        // 噪声图很快写满 4096 项码表
        val random = Random(7)
        val palette = IntArray(200) { black or random.nextInt(0x1000000) }
        val frame = IntArray(200 * 200) { palette[random.nextInt(palette.size)] }
        assertContentEquals(frame, decode(encode(200, 200, listOf(frame, frame)))[1])
    }

    @Test fun `局部帧叠在前一帧上且透明处保留底图`() {
        val gif = gif(4, 4) {
            image(0, 0, 4, 4, List(16) { 1 })
            image(1, 1, 2, 2, listOf(2, 3, 3, 2), transparent = 3)
        }
        val (first, second) = decode(gif)
        assertTrue(first.all { it == color(1) })
        assertEquals(color(2), second[5])
        assertEquals(color(1), second[6])
        assertEquals(color(1), second[0])
    }

    @Test fun `处置方式二清空本帧区域，三恢复到画之前`() {
        val clear = decode(gif(2, 1) {
            image(0, 0, 2, 1, listOf(1, 1))
            image(0, 0, 1, 1, listOf(2), disposal = 2)
            image(1, 0, 1, 1, listOf(3))
        })
        assertContentEquals(intArrayOf(0, color(3)), clear[2])
        val restore = decode(gif(2, 1) {
            image(0, 0, 2, 1, listOf(1, 1))
            image(0, 0, 1, 1, listOf(2), disposal = 3)
            image(1, 0, 1, 1, listOf(3))
        })
        assertContentEquals(intArrayOf(color(2), color(1)), restore[1])
        assertContentEquals(intArrayOf(color(1), color(3)), restore[2])
    }

    @Test fun `隔行存储的行序还原`() {
        val h = 11
        val order = (0 until h step 8) + (4 until h step 8) + (2 until h step 4) + (1 until h step 2)
        val decoded = decode(gif(1, h) { image(0, 0, 1, h, order.map { it + 1 }, interlaced = true) })[0]
        assertContentEquals(IntArray(h) { color(it + 1) }, decoded)
    }

    @Test fun `残缺文件给出已解出的帧，不抛异常`() {
        val bytes = encode(60, 60, List(4) { scene(60, 60, it) })
        for (cut in bytes.indices step 97) assertTrue(decode(bytes.copyOf(cut)).size <= 4)
        val broken = Random(3)
        repeat(300) {
            val copy = bytes.copyOf()
            repeat(5) { copy[broken.nextInt(13, copy.size)] = broken.nextInt().toByte() }
            decode(copy)
        }
        assertEquals(0, GifFrames.forEach(ByteArray(0), 10) { _, _, _ -> true })
    }

    @Test fun `回调喊停就停`() {
        assertEquals(2, GifFrames.forEach(encode(20, 20, List(5) { scene(20, 20, it) }), 100, object : (IntArray, Int, Int) -> Boolean {
            var n = 0
            override fun invoke(p: IntArray, w: Int, h: Int) = ++n < 2
        }))
    }

    // ── 认图 ─────────────────────────────────────────────

    @Test fun `同一帧误差为零，不同帧明显更大`() {
        val a = thumb(300, 300, scene(300, 300, 2))
        assertEquals(0f, a.errorTo(thumb(300, 300, scene(300, 300, 2))))
        assertTrue(a.errorTo(thumb(300, 300, scene(300, 300, 6))) > 0.06f)
    }

    @Test fun `应用显示的是缩小版也对得上`() {
        val w = 480
        val big = scene(w, w, 3)
        // 2×2 求平均，相当于应用按一半尺寸解码
        val small = IntArray(240 * 240) { i ->
            val at = (i / 240 * 2) * w + i % 240 * 2
            fun mean(shift: Int) = listOf(at, at + 1, at + w, at + w + 1).sumOf { big[it] shr shift and 255 } / 4
            black or (mean(16) shl 16) or (mean(8) shl 8) or mean(0)
        }
        assertTrue(thumb(240, 240, small).errorTo(thumb(w, w, big)) < 0.06f)
    }

    @Test fun `白底线条表情不会互相认错`() {
        fun line(slope: Float) = IntArray(240 * 240) { i -> if (abs(i / 240 - 120 - (i % 240 - 120) * slope) < 4) black else white }
        assertTrue(thumb(240, 240, line(0.2f)).errorTo(thumb(240, 240, line(-1.5f))) > 0.5f)
    }

    @Test fun `纯色帧不能用来认图`() {
        assertTrue(thumb(100, 100, IntArray(10000) { white }).flat)
        assertTrue(thumb(100, 100, IntArray(10000)).flat)
        assertFalse(thumb(100, 100, scene(100, 100, 1)).flat)
    }

    @Test fun `配色能排除别的 GIF，不会排除自己`() {
        val frames = List(6) { scene(240, 240, it) }
        val own = GifFrames.colors(encode(240, 240, frames))
        val other = GifFrames.colors(encode(240, 240, List(3) { scene(240, 240, it, tint = 100) }))
        for (f in frames) {
            assertTrue(thumb(240, 240, f).drawnFrom(own))
            assertFalse(thumb(240, 240, f).drawnFrom(other))
        }
        // RGB_565 位图丢掉的低位不影响
        val coarse = frames[2].map { it and 0xFFF8FCF8.toInt() }.toIntArray()
        assertTrue(thumb(240, 240, coarse).drawnFrom(own))
        // 全局调色板与残缺文件
        val global = gif(4, 4) { image(0, 0, 4, 4, List(16) { 7 }) }
        assertTrue(GifFrames.colors(global).near(color(7)))
        for (cut in 0..global.size) GifFrames.colors(global.copyOf(cut))
    }

    // ── 文件头与 WebP ─────────────────────────────────────

    @Test fun `文件头认出动图与尺寸`() {
        val gif = assertNotNull(AnimatedImageHead.parse(encode(500, 300, listOf(scene(500, 300, 1)))))
        assertEquals(500 to 300, gif.width to gif.height)
        assertTrue(gif.sameShape(250, 150))
        assertTrue(gif.sameShape(333, 200))
        assertFalse(gif.sameShape(300, 300))
        val webp = assertNotNull(AnimatedImageHead.parse(webp(400, 200)))
        assertEquals(AnimatedImageHead.Kind.WEBP, webp.kind)
        assertEquals(400 to 200, webp.width to webp.height)
        assertNull(AnimatedImageHead.parse(webp(400, 200).also { it[20] = 0x10 }), "静态 WebP")
        assertNull(AnimatedImageHead.parse(ByteArray(30)))
        assertNull(AnimatedImageHead.parse("GIF89a".toByteArray()))
    }

    @Test fun `动态 WebP 拆成独立文件`() {
        val parsed = assertNotNull(WebpFrames.parse(webp(400, 200), 10))
        val (plain, alpha) = parsed.frames
        assertEquals(listOf(10, 20, 101, 50), listOf(plain.x, plain.y, plain.width, plain.height))
        assertTrue(plain.blend); assertEquals(StillFrames.After.KEEP, plain.after)
        assertFalse(alpha.blend); assertEquals(StillFrames.After.CLEAR, alpha.after)
        // 普通帧：RIFF 头 + 原区块；奇数长度补一个字节
        assertEquals("WEBPVP8L", String(plain.file, 8, 8, Charsets.US_ASCII))
        assertEquals(12 + 8 + 6, plain.file.size)
        // 带透明通道的帧必须补扩展头
        assertEquals("WEBPVP8X", String(alpha.file, 8, 8, Charsets.US_ASCII))
        assertEquals("ALPH", String(alpha.file, 30, 4, Charsets.US_ASCII))
        for (f in parsed.frames) assertEquals(f.file.size - 8, le(f.file, 4), "RIFF 长度")
        assertEquals(1, WebpFrames.parse(webp(400, 200), 1)?.frames?.size)
    }

    private fun le(b: ByteArray, at: Int) = (0..3).sumOf { (b[at + it].toInt() and 255) shl (8 * it) }

    private fun webp(w: Int, h: Int): ByteArray {
        fun n(v: Int, bytes: Int) = ByteArray(bytes) { (v shr (8 * it)).toByte() }
        fun chunk(name: String, data: ByteArray) =
            name.toByteArray() + n(data.size, 4) + data + if (data.size % 2 == 1) byteArrayOf(0) else byteArrayOf()
        fun frame(flags: Int, body: ByteArray) =
            chunk("ANMF", n(5, 3) + n(10, 3) + n(100, 3) + n(49, 3) + n(80, 3) + byteArrayOf(flags.toByte()) + body)
        val body = chunk("VP8X", byteArrayOf(2, 0, 0, 0) + n(w - 1, 3) + n(h - 1, 3)) + chunk("ANIM", ByteArray(6)) +
            frame(0, chunk("VP8L", ByteArray(5) { 1 })) +
            frame(3, chunk("ALPH", ByteArray(4)) + chunk("VP8 ", ByteArray(8)))
        return "RIFF".toByteArray() + n(4 + body.size, 4) + "WEBP".toByteArray() + body
    }

    // ── 手工拼 GIF：全局调色板、局部帧、隔行、处置方式 ──────────

    private fun color(i: Int) = black or (i * 9 shl 16) or (i * 5 shl 8) or i

    private class Builder(val out: ByteArrayOutputStream) {
        fun short(v: Int) { out.write(v and 255); out.write(v shr 8) }
        fun image(x: Int, y: Int, w: Int, h: Int, indices: List<Int>, transparent: Int = -1, disposal: Int = 0, interlaced: Boolean = false) {
            out.write(byteArrayOf(0x21, 0xF9.toByte(), 4, ((disposal shl 2) or (if (transparent >= 0) 1 else 0)).toByte()))
            short(5); out.write(maxOf(transparent, 0)); out.write(0)
            out.write(0x2C); short(x); short(y); short(w); short(h); out.write(if (interlaced) 0x40 else 0)
            // 7 位起始码长：每个码恰好一字节，码表变宽前就清一次，等于不压缩
            out.write(7)
            val codes = listOf(128) + indices.chunked(100).flatMap { it + 128 } + 129
            codes.chunked(255).forEach { c -> out.write(c.size); c.forEach(out::write) }
            out.write(0)
        }
    }

    private fun gif(w: Int, h: Int, build: Builder.() -> Unit): ByteArray {
        val out = ByteArrayOutputStream()
        val b = Builder(out)
        out.write("GIF89a".toByteArray()); b.short(w); b.short(h)
        out.write(0x80 or 4); out.write(0); out.write(0)
        for (i in 0 until 32) { val c = color(i); out.write(c shr 16 and 255); out.write(c shr 8 and 255); out.write(c and 255) }
        b.build()
        out.write(0x3B)
        return out.toByteArray()
    }
}
