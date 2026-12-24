package io.github.kotoriinsky.tsuzuri.capture.engine

/** 只看文件开头 [BYTES] 字节，判断是哪种动图并读出尺寸；翻缓存时每个文件只读这么多。 */
class AnimatedImageHead private constructor(val kind: Kind, val width: Int, val height: Int) {

    /** [SEQUENCE] = HEIF / AVIF 图像序列，里面装的是一段视频。 */
    enum class Kind { GIF, WEBP, APNG, SEQUENCE }

    /** 宽高比与 [w]×[h] 对得上：应用可以缩放图，但不会改比例。小图取整误差大，放宽一像素。 */
    fun sameShape(w: Int, h: Int): Boolean {
        if (w <= 0 || h <= 0) return false
        val slack = maxOf(0.03f, 1f / minOf(w, h, width, height))
        val ratio = width.toFloat() * h / (height.toFloat() * w)
        return ratio in 1f - slack..1f + slack
    }

    companion object {
        /** APNG 的动画标记前面可能隔着色彩信息和调色板，图像序列的尺寸在几百字节之后。 */
        const val BYTES = 4096

        fun parse(b: ByteArray, length: Int = b.size): AnimatedImageHead? = Reader(b, length).run {
            when {
                length >= 10 && (named(0, "GIF89a") || named(0, "GIF87a")) -> of(Kind.GIF, le(6, 2), le(8, 2))
                length >= 30 && named(0, "RIFF") && named(8, "WEBP") ->
                    if (named(12, "VP8X") && at(20) and 0x02 != 0) of(Kind.WEBP, 1 + le(24, 3), 1 + le(27, 3)) else null
                length >= 33 && be(0) == 0x89504E47.toInt() && named(12, "IHDR") -> if (moving()) of(Kind.APNG, be(16), be(20)) else null
                length >= 16 && named(4, "ftyp") -> if (sequence()) size(0, length)?.let { of(Kind.SEQUENCE, it.first, it.second) } else null
                else -> null
            }
        }

        private fun of(kind: Kind, w: Int, h: Int) = if (w > 0 && h > 0) AnimatedImageHead(kind, w, h) else null
    }

    private class Reader(private val b: ByteArray, private val length: Int) {
        fun at(i: Int) = b[i].toInt() and 255
        fun le(i: Int, n: Int) = (0 until n).fold(0) { v, k -> v or (at(i + k) shl (8 * k)) }
        fun be(i: Int) = (0..3).fold(0) { v, k -> (v shl 8) or at(i + k) }
        fun named(i: Int, s: String) = i + s.length <= length && s.indices.all { b[i + it].toInt() == s[it].code }

        /** PNG 的动画标记 acTL 一定在图像数据之前。 */
        fun moving(): Boolean {
            var i = 33
            while (i + 12 <= length) {
                if (named(i + 4, "acTL")) return be(i + 8) >= 2
                val size = be(i)
                if (size < 0 || size > length || named(i + 4, "IDAT")) return false
                i += 12 + size
            }
            return false
        }

        fun sequence(): Boolean {
            val end = minOf(be(0), length)
            return (8..end - 4 step 4).any { it != 12 && (named(it, "msf1") || named(it, "avis")) }
        }

        /** 以画面轨道的尺寸为准，读不到再用封面图的（分块存储时有好几个，整图最大）。盒子在末尾被截断时，看到哪算哪。 */
        fun size(from: Int, to: Int): Pair<Int, Int>? {
            var track: Pair<Int, Int>? = null
            var cover: Pair<Int, Int>? = null
            fun larger(a: Pair<Int, Int>?, w: Int, h: Int) =
                if (w <= 0 || h <= 0 || a != null && a.first.toLong() * a.second >= w.toLong() * h) a else w to h
            fun walk(from: Int, to: Int) {
                var i = from
                while (i + 8 <= to) {
                    val size = be(i)
                    if (size in 0..7) return
                    // 超过 2GB 的长度按无符号读会是负数，同样当作到末尾
                    val end = if (size < 0 || size > to - i) to else i + size
                    when {
                        named(i + 4, "moov") || named(i + 4, "trak") || named(i + 4, "iprp") || named(i + 4, "ipco") -> walk(i + 8, end)
                        named(i + 4, "meta") -> walk(i + 12, end)
                        named(i + 4, "tkhd") && size >= 92 && end == i + size -> track = larger(track, be(end - 8) ushr 16, be(end - 4) ushr 16)
                        named(i + 4, "ispe") && end >= i + 20 -> cover = larger(cover, be(i + 12), be(i + 16))
                    }
                    i = end
                }
            }
            walk(from, to)
            return track ?: cover
        }
    }
}
