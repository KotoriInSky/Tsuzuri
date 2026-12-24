package io.github.kotoriinsky.tsuzuri.capture.engine

import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GifEncoderTest {
    private val red = 0xFFFF0000.toInt()
    private val blue = 0xFF0000FF.toInt()

    private fun gif(w: Int, h: Int, frames: List<IntArray>, delays: List<Int> = frames.map { 50 }) = ByteArrayOutputStream().also {
        GifEncoder.write(w, h, frames.map { f -> GifEncoder.frame(w, h, f) }, delays, it)
    }.toByteArray()

    private fun decode(bytes: ByteArray) = ArrayList<IntArray>().also { out ->
        GifFrames.forEach(bytes, 1000) { p, _, _ -> out += p.copyOf(); true }
    }

    /** 各帧的时长，单位 10 毫秒。 */
    private fun delays(bytes: ByteArray) = (0 until bytes.size - 8).filter {
        bytes[it].toInt() == 0x21 && bytes[it + 1] == 0xF9.toByte() && bytes[it + 2].toInt() == 4 && bytes[it + 7].toInt() == 0 && bytes[it + 8].toInt() == 0x2C
    }.map { (bytes[it + 4].toInt() and 255) or (bytes[it + 5].toInt() and 255 shl 8) }

    @Test fun `颜色与透明原样还原，透明处不留上一帧`() {
        val a = IntArray(12) { if (it % 2 == 0) red else blue }
        val b = IntArray(12) { if (it < 6) 0 else blue }
        val bytes = gif(4, 3, listOf(a, b))
        assertEquals("GIF89a", String(bytes, 0, 6, Charsets.US_ASCII))
        assertTrue(String(bytes, Charsets.ISO_8859_1).contains("NETSCAPE2.0"))
        val frames = decode(bytes)
        assertContentEquals(a, frames[0])
        assertContentEquals(b, frames[1])
    }

    @Test fun `各种颜色数都能还原`() {
        val random = Random(11)
        for (colors in listOf(1, 2, 3, 4, 5, 16, 17, 128, 129, 255, 256)) for (clear in listOf(false, true)) {
            if (clear && colors == 256) continue // 透明要占一项
            val palette = IntArray(colors) { (255 shl 24) or (it * 65793) }
            val frame = IntArray(90 * 70) { if (clear && it % 5 == 0) 0 else palette[random.nextInt(colors)] }
            assertContentEquals(frame, decode(gif(90, 70, listOf(frame)))[0], "$colors 色 透明=$clear")
        }
    }

    @Test fun `颜色太多时压到 256 色且接近原色`() {
        val gradient = IntArray(256 * 256) { (255 shl 24) or (it % 256 shl 16) or (it / 256 shl 8) or (it % 256 + it / 256) / 2 }
        val noise = IntArray(128 * 128) { (255 shl 24) or ((it * 2654435761L).toInt() and 0xFFFFFF) }
        for ((w, src, limit) in listOf(Triple(256, gradient, 20.0), Triple(128, noise, 90.0))) {
            assertTrue(GifEncoder.quantize(src).palette.size <= 256)
            val got = decode(gif(w, w, listOf(src)))[0]
            val error = src.indices.sumOf { i -> listOf(16, 8, 0).sumOf { abs((src[i] shr it and 255) - (got[i] shr it and 255)) } } / src.size.toDouble()
            assertTrue(error < limit, "平均偏差 $error")
        }
        // 透明像素不参与配色，也不会被近似成某个颜色
        val holed = gradient.copyOf().also { for (i in it.indices step 3) it[i] = 0x00FFFFFF }
        val got = decode(gif(256, 256, listOf(holed)))[0]
        for (i in holed.indices) assertEquals(i % 3 == 0, got[i] == 0)
    }

    @Test fun `时长误差不累积`() {
        val frames = List(9) { i -> IntArray(4) { if (it <= i % 3) red else blue } }
        val cs = delays(gif(2, 2, frames, frames.map { 33 }))
        assertEquals(30, cs.sum())
        assertTrue(cs.all { it in 3..4 })
        assertEquals(listOf(2, 100), delays(gif(2, 2, frames.take(2), listOf(1, 1000))))
    }

    @Test fun `逐帧回调与先压后写结果一致`() {
        val frames = List(3) { i -> IntArray(100) { if (it % (i + 2) == 0) red else blue } }
        val out = ByteArrayOutputStream()
        GifEncoder.encode(10, 10, 3, frames::get, { 50 }, out)
        assertContentEquals(gif(10, 10, frames), out.toByteArray())
    }

    @Test fun `参数对不上时报错`() {
        assertFailsWith<IllegalArgumentException> { GifEncoder.frame(2, 2, IntArray(3)) }
        assertFailsWith<IllegalArgumentException> { GifEncoder.write(2, 2, emptyList(), emptyList(), ByteArrayOutputStream()) }
        assertFailsWith<IllegalArgumentException> {
            GifEncoder.write(2, 2, listOf(GifEncoder.frame(2, 2, IntArray(4))), listOf(1, 2), ByteArrayOutputStream())
        }
    }
}
