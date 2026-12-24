package io.github.kotoriinsky.tsuzuri.capture.engine

/**
 * 把动态 WebP 拆成一帧帧独立的静态 WebP。
 * 系统的动图解码只能按时间播放、不能指定帧；拆开后逐帧用普通位图解码就行。
 */
class WebpFrames private constructor(val width: Int, val height: Int, val frames: List<Frame>) {

    /** [blend] = 叠在上一帧上；[clear] = 画完后把这块清成透明。 */
    class Frame(val x: Int, val y: Int, val width: Int, val height: Int, val blend: Boolean, val clear: Boolean, val file: ByteArray)

    companion object {
        fun parse(b: ByteArray, maxFrames: Int): WebpFrames? {
            val head = AnimatedImageHead.parse(b)?.takeIf { it.webp } ?: return null
            fun u24(i: Int) = (b[i].toInt() and 255) or (b[i + 1].toInt() and 255 shl 8) or (b[i + 2].toInt() and 255 shl 16)
            val frames = ArrayList<Frame>()
            for ((at, size) in chunks(b, 12, b.size)) {
                if (!named(b, at, "ANMF") || size < 24) continue
                val p = at + 8
                val flags = b[p + 15].toInt()
                val parts = chunks(b, p + 16, p + size)
                    .filter { (i, _) -> named(b, i, "ALPH") || named(b, i, "VP8 ") || named(b, i, "VP8L") }
                if (parts.isEmpty()) continue
                val w = u24(p + 6) + 1
                val h = u24(p + 9) + 1
                frames += Frame(u24(p) * 2, u24(p + 3) * 2, w, h, flags and 2 == 0, flags and 1 != 0, standalone(b, parts, w, h))
                if (frames.size >= maxFrames) break
            }
            return if (frames.isEmpty()) null else WebpFrames(head.width, head.height, frames)
        }

        /** 区块的（起点，数据长度）；长度越界就到此为止。 */
        private fun chunks(b: ByteArray, from: Int, to: Int): List<Pair<Int, Int>> {
            val out = ArrayList<Pair<Int, Int>>()
            var i = from
            while (i + 8 <= to) {
                val size = (0..3).fold(0L) { n, k -> n or ((b[i + 4 + k].toLong() and 255) shl (8 * k)) }
                if (size > to - i - 8) break
                out += i to size.toInt()
                i += 8 + size.toInt() + (size.toInt() and 1)
            }
            return out
        }

        private fun named(b: ByteArray, at: Int, name: String) = name.indices.all { b[at + it].toInt() == name[it].code }

        /** 单独成文件：带独立透明通道的必须补一个扩展头，否则解码器不认 ALPH。 */
        private fun standalone(b: ByteArray, parts: List<Pair<Int, Int>>, w: Int, h: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream(parts.sumOf { it.second + 9 } + 30)
            fun ascii(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
            fun le(v: Int, n: Int) { for (k in 0 until n) out.write(v shr (8 * k) and 255) }
            val alpha = named(b, parts[0].first, "ALPH")
            val body = parts.sumOf { 8 + it.second + (it.second and 1) } + if (alpha) 18 else 0
            ascii("RIFF"); le(4 + body, 4); ascii("WEBP")
            if (alpha) { ascii("VP8X"); le(10, 4); le(0x10, 4); le(w - 1, 3); le(h - 1, 3) }
            for ((at, size) in parts) {
                out.write(b, at, 8 + size)
                if (size and 1 != 0) out.write(0)
            }
            return out.toByteArray()
        }
    }
}
