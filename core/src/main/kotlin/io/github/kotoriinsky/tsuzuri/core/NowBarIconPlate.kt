package io.github.kotoriinsky.tsuzuri.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 实时窗图标的底板：超级岛自带的图标是给黑底胶囊画的透明字形，直接放进实时窗只剩一个光秃秃的图形，
 * 和旁边满格的应用图标不成套。这里判断一张图是不是「没有底」，是就给出该垫什么颜色、字形在哪。
 *
 * 只做像素判断，不依赖 Android；字形本身的颜色和形状一律不改。
 */
object NowBarIconPlate {

    /** 字形较长的一边占底板边长的比例：圆形缩略图（内接正方形约 0.71）里也不会被裁到。 */
    const val GLYPH_SHARE = 0.58f

    /** 字形在原图里的范围（右、下不含）与底板颜色。 */
    data class Plan(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val plateColor: Int,
    )

    /** 需要垫底板时返回方案；本来就有底（满铺、圆形徽标）或整张透明时返回 null，原图照用。 */
    fun plan(pixels: IntArray, width: Int, height: Int): Plan? {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return null
        var left = width
        var top = height
        var right = 0
        var bottom = 0
        var solid = 0
        var r = 0L
        var g = 0L
        var b = 0L
        for (y in 0 until height) {
            for (x in 0 until width) {
                val c = pixels[y * width + x]
                val a = c ushr 24
                if (a < VISIBLE_ALPHA) continue
                left = min(left, x)
                top = min(top, y)
                right = max(right, x + 1)
                bottom = max(bottom, y + 1)
                if (a < SOLID_ALPHA) continue
                solid++
                r += c shr 16 and 0xFF
                g += c shr 8 and 0xFF
                b += c and 0xFF
            }
        }
        if (solid == 0) return null
        val w = right - left
        val h = bottom - top
        val spansImage = w >= width * FULL_SPAN && h >= height * FULL_SPAN
        if (spansImage && solid >= w * h * FULL_COVERAGE) return null

        val glyph = argb((r / solid).toInt(), (g / solid).toInt(), (b / solid).toInt())
        return Plan(left, top, right, bottom, plateColor(glyph))
    }

    /** 底板带一点字形自己的色相；岛的字形本就按黑底设计，深底看得清就用深底，深色字形才换浅底。 */
    private fun plateColor(glyph: Int): Int {
        val dark = mix(glyph, DARK_BASE, DARK_TINT)
        val darkContrast = contrast(glyph, dark)
        if (darkContrast >= MIN_CONTRAST) return dark
        val light = mix(glyph, LIGHT_BASE, LIGHT_TINT)
        return if (contrast(glyph, light) > darkContrast) light else dark
    }

    /** WCAG 2 对比度，1～21。 */
    fun contrast(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }

    private fun luminance(c: Int): Double {
        fun ch(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * ch(c shr 16 and 0xFF) + 0.7152 * ch(c shr 8 and 0xFF) + 0.0722 * ch(c and 0xFF)
    }

    private fun mix(over: Int, base: Int, share: Float): Int {
        fun ch(shift: Int) =
            ((over shr shift and 0xFF) * share + (base shr shift and 0xFF) * (1f - share)).roundToInt()
        return argb(ch(16), ch(8), ch(0))
    }

    private fun argb(r: Int, g: Int, b: Int): Int = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    private const val VISIBLE_ALPHA = 24
    private const val SOLID_ALPHA = 128

    /** 有底的图标至少横竖都占到这么多，且范围内大半是实心（圆形约 0.785，环形和线条图标不到 0.5）。 */
    private const val FULL_SPAN = 0.7f
    private const val FULL_COVERAGE = 0.7f

    private const val DARK_BASE = 0xFF1C1C1E.toInt()
    private const val LIGHT_BASE = 0xFFFFFFFF.toInt()
    private const val DARK_TINT = 0.18f
    private const val LIGHT_TINT = 0.08f
    private const val MIN_CONTRAST = 3.0
}
