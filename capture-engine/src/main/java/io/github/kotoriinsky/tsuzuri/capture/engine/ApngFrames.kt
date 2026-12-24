package io.github.kotoriinsky.tsuzuri.capture.engine

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

/** 把 APNG 拆成一帧帧独立的 PNG。 */
object ApngFrames {
    private const val IHDR = 8
    private const val FIRST_CHUNK = 33

    fun parse(b: ByteArray, maxFrames: Int): StillFrames? {
        val head = AnimatedImageHead.parse(b)?.takeIf { it.kind == AnimatedImageHead.Kind.APNG } ?: return null
        fun be(i: Int) = (0..3).fold(0) { v, k -> (v shl 8) or (b[i + k].toInt() and 255) }
        fun be2(i: Int) = ((b[i].toInt() and 255) shl 8) or (b[i + 1].toInt() and 255)
        fun named(i: Int, s: String) = s.indices.all { b[i + it].toInt() == s[it].code }

        val frames = ArrayList<StillFrames.Frame>()
        // 调色板、透明色、色彩信息只写一次，每一帧都要带上
        val shared = ByteArrayOutputStream()
        val data = ByteArrayOutputStream()
        var control = -1
        var started = false

        /** 上一帧的数据收齐了；尺寸越界说明文件坏了，返回 false。 */
        fun finish(): Boolean {
            val c = control
            control = -1
            if (c < 0 || data.size() == 0) return true
            val w = be(c + 4); val h = be(c + 8); val x = be(c + 12); val y = be(c + 16)
            if (w <= 0 || h <= 0 || x < 0 || y < 0 || x > head.width - w || y > head.height - h) return false
            val unit = be2(c + 22).let { if (it == 0) 100 else it }
            // 浏览器都把过短的时长当 100 毫秒放
            val delay = (be2(c + 20) * 1000 / unit).let { if (it <= 10) 100 else it }
            val after = when (b[c + 24].toInt()) {
                1 -> StillFrames.After.CLEAR
                2 -> StillFrames.After.RESTORE
                else -> StillFrames.After.KEEP
            }
            frames += StillFrames.Frame(x, y, w, h, delay, b[c + 25].toInt() == 1, after, standalone(b, w, h, shared, data))
            data.reset()
            return true
        }

        var i = FIRST_CHUNK
        while (i + 12 <= b.size && frames.size < maxFrames) {
            val size = be(i)
            if (size < 0 || size > b.size - i - 12) break
            when {
                named(i + 4, "fcTL") -> { if (!finish()) break; if (size >= 26) control = i + 8 }
                // 前面没有帧控制块的图像数据是给不支持动画的软件看的封面，不属于动画
                named(i + 4, "IDAT") -> { started = true; if (control >= 0) data.write(b, i + 8, size) }
                // 开头 4 字节是序号
                named(i + 4, "fdAT") -> if (control >= 0 && size > 4) data.write(b, i + 12, size - 4)
                named(i + 4, "IEND") -> { finish(); break }
                named(i + 4, "acTL") -> Unit
                else -> if (!started) shared.write(b, i, 12 + size)
            }
            i += 12 + size
        }
        return if (frames.isEmpty()) null else StillFrames(head.width, head.height, frames)
    }

    private fun standalone(b: ByteArray, w: Int, h: Int, shared: ByteArrayOutputStream, data: ByteArrayOutputStream): ByteArray {
        val out = ByteArrayOutputStream(IHDR + 25 + shared.size() + data.size() + 24)
        out.write(b, 0, IHDR)
        val header = b.copyOfRange(IHDR + 8, IHDR + 21)
        int(w).copyInto(header, 0)
        int(h).copyInto(header, 4)
        chunk(out, "IHDR", header)
        shared.writeTo(out)
        chunk(out, "IDAT", data.toByteArray())
        chunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun chunk(out: ByteArrayOutputStream, name: String, data: ByteArray) {
        val type = name.toByteArray(Charsets.US_ASCII)
        out.write(int(data.size))
        out.write(type)
        out.write(data)
        out.write(int(CRC32().apply { update(type); update(data) }.value.toInt()))
    }

    private fun int(v: Int) = ByteArray(4) { (v ushr (24 - 8 * it)).toByte() }
}
