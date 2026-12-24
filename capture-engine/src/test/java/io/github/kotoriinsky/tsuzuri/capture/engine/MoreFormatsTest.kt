package io.github.kotoriinsky.tsuzuri.capture.engine

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class MoreFormatsTest {
    private fun be(v: Int, bytes: Int = 4) = ByteArray(bytes) { (v ushr (8 * (bytes - 1 - it))).toByte() }
    private fun int(b: ByteArray, at: Int) = (0..3).fold(0) { v, k -> (v shl 8) or (b[at + k].toInt() and 255) }

    // ── APNG ─────────────────────────────────────────────

    private val signature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

    private fun chunk(name: String, data: ByteArray): ByteArray {
        val body = name.toByteArray() + data
        return be(data.size) + body + be(CRC32().apply { update(body) }.value.toInt())
    }

    /** 每个像素一字节灰度，整块同色。 */
    private fun pixels(w: Int, h: Int, gray: Int): ByteArray {
        val raw = ByteArray((w + 1) * h) { if (it % (w + 1) == 0) 0 else gray.toByte() }
        val out = ByteArray(raw.size + 64)
        val n = Deflater().run { setInput(raw); finish(); deflate(out).also { end() } }
        return out.copyOf(n)
    }

    private fun control(w: Int, h: Int, x: Int, y: Int, num: Int, den: Int, dispose: Int, blend: Int) =
        chunk("fcTL", be(0) + be(w) + be(h) + be(x) + be(y) + be(num, 2) + be(den, 2) + byteArrayOf(dispose.toByte(), blend.toByte()))

    private fun later(data: ByteArray) = chunk("fdAT", be(1) + data)

    private fun png(w: Int, h: Int, vararg chunks: ByteArray) =
        chunks.fold(signature + chunk("IHDR", be(w) + be(h) + byteArrayOf(8, 0, 0, 0, 0))) { a, c -> a + c } + chunk("IEND", ByteArray(0))

    private val sample = png(
        8, 6, chunk("gAMA", be(45455)), chunk("acTL", be(3) + be(0)),
        control(8, 6, 0, 0, 1, 20, 0, 0), chunk("IDAT", pixels(8, 6, 10)),
        // 一帧的数据可以分成几段
        control(4, 3, 2, 1, 5, 0, 1, 1), pixels(4, 3, 20).let { later(it.copyOf(5)) + later(it.copyOfRange(5, it.size)) },
        control(2, 2, 6, 4, 0, 100, 2, 0), later(pixels(2, 2, 30)),
    )

    /** 拆出来的必须是合法的 PNG：校验码对、尺寸对、像素对。 */
    private fun check(f: StillFrames.Frame, w: Int, h: Int, gray: Int, vararg names: String) {
        assertContentEquals(signature, f.file.copyOf(8))
        val seen = ArrayList<String>()
        var i = 8
        while (i < f.file.size) {
            val size = int(f.file, i)
            val name = String(f.file, i + 4, 4, Charsets.US_ASCII)
            seen += name
            assertEquals(CRC32().apply { update(f.file, i + 4, 4 + size) }.value.toInt(), int(f.file, i + 8 + size), "$name 校验码")
            if (name == "IHDR") assertEquals(w to h, int(f.file, i + 8) to int(f.file, i + 12))
            if (name == "IDAT") {
                val raw = ByteArray((w + 1) * h)
                val n = Inflater().run { setInput(f.file, i + 8, size); inflate(raw).also { end() } }
                assertEquals(raw.size, n)
                assertContentEquals(ByteArray(raw.size) { if (it % (w + 1) == 0) 0 else gray.toByte() }, raw)
            }
            i += 12 + size
        }
        assertEquals(names.toList(), seen)
    }

    @Test fun `APNG 拆成独立的 PNG`() {
        val set = assertNotNull(ApngFrames.parse(sample, 10))
        assertEquals(8 to 6, set.width to set.height)
        val (a, b, c) = set.frames
        check(a, 8, 6, 10, "IHDR", "gAMA", "IDAT", "IEND")
        check(b, 4, 3, 20, "IHDR", "gAMA", "IDAT", "IEND")
        check(c, 2, 2, 30, "IHDR", "gAMA", "IDAT", "IEND")
        assertEquals(listOf(2, 1, 6, 4), listOf(b.x, b.y, c.x, c.y))
        assertEquals(listOf(false, true, false), set.frames.map { it.blend })
        assertEquals(listOf(StillFrames.After.KEEP, StillFrames.After.CLEAR, StillFrames.After.RESTORE), set.frames.map { it.after })
        // 分母 0 按 100 算；时长为 0 的按 100 毫秒放
        assertEquals(listOf(50, 50, 100), set.frames.map { it.delayMs })
        assertEquals(2, ApngFrames.parse(sample, 2)?.frames?.size)
    }

    @Test fun `不属于动画的封面不算一帧`() {
        val cover = png(
            4, 4, chunk("acTL", be(2) + be(0)), chunk("IDAT", pixels(4, 4, 99)),
            control(4, 4, 0, 0, 1, 10, 0, 0), later(pixels(4, 4, 1)), control(4, 4, 0, 0, 1, 10, 0, 0), later(pixels(4, 4, 2)),
        )
        val frames = assertNotNull(ApngFrames.parse(cover, 10)).frames
        assertEquals(2, frames.size)
        check(frames[0], 4, 4, 1, "IHDR", "IDAT", "IEND")
        check(frames[1], 4, 4, 2, "IHDR", "IDAT", "IEND")
    }

    @Test fun `坏掉的 APNG 只留完整的帧`() {
        assertEquals(2, ApngFrames.parse(sample.copyOf(sample.size - 20), 10)?.frames?.size, "没下完")
        val outside = png(
            4, 4, chunk("acTL", be(2) + be(0)), control(4, 4, 0, 0, 1, 10, 0, 0), chunk("IDAT", pixels(4, 4, 1)),
            control(4, 4, 1, 0, 1, 10, 0, 0), later(pixels(4, 4, 2)),
        )
        assertEquals(1, ApngFrames.parse(outside, 10)?.frames?.size, "超出画布")
    }

    @Test fun `只有带动画标记的 PNG 算动图`() {
        val head = assertNotNull(AnimatedImageHead.parse(sample))
        assertEquals(AnimatedImageHead.Kind.APNG, head.kind)
        assertEquals(8 to 6, head.width to head.height)
        assertNull(AnimatedImageHead.parse(png(4, 4, chunk("IDAT", pixels(4, 4, 1)))), "静图")
        assertNull(AnimatedImageHead.parse(png(4, 4, chunk("acTL", be(1) + be(0)), chunk("IDAT", pixels(4, 4, 1)))), "只有一帧")
        assertNull(AnimatedImageHead.parse(png(4, 4, chunk("IDAT", pixels(4, 4, 1)), chunk("acTL", be(2) + be(0)))), "标记在图像后面")
        val far = png(4, 4, chunk("iCCP", ByteArray(3000)), chunk("PLTE", ByteArray(768)), chunk("acTL", be(2) + be(0)))
        assertNotNull(AnimatedImageHead.parse(far, AnimatedImageHead.BYTES), "前面隔着色彩信息")
        // 读到哪都不能越界
        for (n in 0..sample.size) AnimatedImageHead.parse(sample.copyOf(n))
    }

    // ── HEIF / AVIF 图像序列 ───────────────────────────────

    private fun box(name: String, vararg data: ByteArray) = data.fold(ByteArray(0)) { a, c -> a + c }.let { be(8 + it.size) + name.toByteArray() + it }
    private fun ftyp(vararg brands: String) = box("ftyp", brands[0].toByteArray(), be(0), *brands.map { it.toByteArray() }.toTypedArray())
    private fun ispe(w: Int, h: Int) = box("ispe", be(0), be(w), be(h))
    private fun cover(vararg items: ByteArray) = box("meta", be(0), box("iprp", box("ipco", *items)))
    private fun track(w: Int, h: Int) = box("trak", box("tkhd", ByteArray(76), be(w shl 16), be(h shl 16)))

    @Test fun `图像序列认得出来并读出尺寸`() {
        val moov = box("moov", box("mvhd", ByteArray(100)), track(320, 240), track(0, 0))
        val heif = ftyp("msf1", "hevc", "mif1") + cover(ispe(160, 120)) + moov
        val head = assertNotNull(AnimatedImageHead.parse(heif))
        assertEquals(AnimatedImageHead.Kind.SEQUENCE, head.kind)
        assertEquals(320 to 240, head.width to head.height, "以画面轨道为准")
        // 只读到封面信息、画面轨道在后面：用整图而不是分块的尺寸
        val far = ftyp("avis", "avif", "msf1") + cover(ispe(512, 512), ispe(1000, 700), ispe(512, 512)) + box("mdat", ByteArray(9000)) + moov
        assertEquals(1000 to 700, AnimatedImageHead.parse(far.copyOf(AnimatedImageHead.BYTES))?.let { it.width to it.height })
        for (n in 0..heif.size) AnimatedImageHead.parse(heif.copyOf(n))
    }

    @Test fun `静态 HEIF、AVIF 和普通视频不算动图`() {
        assertNull(AnimatedImageHead.parse(ftyp("avif", "mif1", "miaf") + cover(ispe(400, 300))))
        assertNull(AnimatedImageHead.parse(ftyp("heic", "mif1") + cover(ispe(400, 300))))
        assertNull(AnimatedImageHead.parse(ftyp("isom", "mp41") + box("moov", track(400, 300))))
    }
}
