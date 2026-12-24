package io.github.kotoriinsky.tsuzuri.capture.engine

/** 只看文件开头 [BYTES] 字节，判断是不是 GIF / 动态 WebP 并读出尺寸；翻缓存时每个文件只读这么多。 */
class AnimatedImageHead private constructor(val webp: Boolean, val width: Int, val height: Int) {

    /** 宽高比与 [w]×[h] 对得上：应用可以缩放图，但不会改比例。小图取整误差大，放宽一像素。 */
    fun sameShape(w: Int, h: Int): Boolean {
        if (w <= 0 || h <= 0) return false
        val slack = maxOf(0.03f, 1f / minOf(w, h, width, height))
        val ratio = width.toFloat() * h / (height.toFloat() * w)
        return ratio in 1f - slack..1f + slack
    }

    companion object {
        const val BYTES = 30

        fun parse(b: ByteArray, length: Int = b.size): AnimatedImageHead? {
            fun at(i: Int) = b[i].toInt() and 255
            fun ascii(i: Int, s: String) = s.indices.all { b[i + it].toInt() == s[it].code }
            if (length >= 10 && (ascii(0, "GIF89a") || ascii(0, "GIF87a"))) {
                return of(false, at(6) or (at(7) shl 8), at(8) or (at(9) shl 8))
            }
            if (length >= BYTES && ascii(0, "RIFF") && ascii(8, "WEBP") && ascii(12, "VP8X") && at(20) and 0x02 != 0) {
                return of(true, 1 + (at(24) or (at(25) shl 8) or (at(26) shl 16)), 1 + (at(27) or (at(28) shl 8) or (at(29) shl 16)))
            }
            return null
        }

        private fun of(webp: Boolean, w: Int, h: Int) = if (w > 0 && h > 0) AnimatedImageHead(webp, w, h) else null
    }
}
