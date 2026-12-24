package io.github.kotoriinsky.tsuzuri.capture.engine

import java.util.BitSet

/** 一组颜色，每个通道取高 5 位存放；查询时允许差一档，容得下 RGB_565 位图的精度损失。 */
class ColorSet {
    private val bits = BitSet(1 shl 15)

    fun add(rgb: Int) = bits.set(key(rgb))

    fun near(rgb: Int): Boolean {
        val r = rgb shr 19 and 31
        val g = rgb shr 11 and 31
        val b = rgb shr 3 and 31
        for (i in maxOf(r - 1, 0)..minOf(r + 1, 31)) for (j in maxOf(g - 1, 0)..minOf(g + 1, 31)) {
            for (k in maxOf(b - 1, 0)..minOf(b + 1, 31)) if (bits[i shl 10 or (j shl 5) or k]) return true
        }
        return false
    }

    companion object {
        fun key(rgb: Int) = (rgb shr 19 and 31 shl 10) or (rgb shr 11 and 31 shl 5) or (rgb shr 3 and 31)
    }
}
