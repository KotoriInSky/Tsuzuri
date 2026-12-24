package io.github.kotoriinsky.tsuzuri.capture.engine

import kotlin.math.abs

/**
 * 一帧画面的缩略指纹：[GRID]×[GRID] 格，每格取 [STEP]×[STEP] 个点求平均。
 *
 * 用来认「屏幕上这一帧」与「缓存文件里的某一帧」是不是同一张画面。两边按相对位置取点，
 * 应用把图缩放过也对得上；透明处统一垫中灰，免得一边是透明黑、一边是透明白。
 */
class FrameThumb private constructor(private val cells: IntArray, private val spread: Int, private val colors: IntArray) {

    /** 几乎纯色的帧（片头白屏、全透明）和谁都像，不能拿来认图。 */
    val flat: Boolean get() = spread < cells.size * MIN_SPREAD

    /**
     * 与 [other] 的差异占自身明暗起伏的比例：0 = 完全相同。
     * 不直接用平均色差：白底线条表情大片都是白的，两张不同的表情平均色差也很小。
     */
    fun errorTo(other: FrameThumb): Float {
        var sum = 0
        for (i in cells.indices) sum += abs(cells[i] - other.cells[i])
        return sum.toFloat() / spread.coerceAtLeast(1)
    }

    /**
     * 这一帧的颜色是否都出自 [palette]：GIF 的画面只能用自己调色板里的颜色，不用解画面就能排除大半文件。
     * 只适用于没缩放过的帧，缩放会混出新颜色。按不同颜色计数，免得大片白底把比例撑高。
     */
    fun drawnFrom(palette: ColorSet): Boolean = colors.count(palette::near) >= colors.size * 0.9f

    companion object {
        const val GRID = 24
        const val STEP = 8
        private const val MIN_SPREAD = 3
        private const val BACKDROP = 128

        /** [pixelAt] 返回未预乘的 ARGB；按行从上到下取，同一行连续取完。 */
        fun of(width: Int, height: Int, pixelAt: (x: Int, y: Int) -> Int): FrameThumb {
            require(width > 0 && height > 0) { "尺寸越界" }
            val points = GRID * STEP
            val cells = IntArray(GRID * GRID * 3)
            val seen = java.util.BitSet(1 shl 15)
            val colors = ArrayList<Int>()
            for (gy in 0 until points) {
                val y = ((gy * 2 + 1L) * height / (points * 2)).toInt()
                for (gx in 0 until points) {
                    val c = pixelAt(((gx * 2 + 1L) * width / (points * 2)).toInt(), y)
                    val a = c ushr 24
                    // 每格只看一个点就够代表全图配色
                    if (a == 255 && gx % STEP == 0 && gy % STEP == 0) ColorSet.key(c).let { if (!seen[it]) { seen.set(it); colors += c } }
                    val at = (gy / STEP * GRID + gx / STEP) * 3
                    val under = BACKDROP * (255 - a)
                    cells[at] += ((c shr 16 and 255) * a + under) / 255
                    cells[at + 1] += ((c shr 8 and 255) * a + under) / 255
                    cells[at + 2] += ((c and 255) * a + under) / 255
                }
            }
            for (i in cells.indices) cells[i] /= STEP * STEP
            var spread = 0
            for (channel in 0 until 3) {
                var sum = 0
                for (i in channel until cells.size step 3) sum += cells[i]
                val mean = sum / (GRID * GRID)
                for (i in channel until cells.size step 3) spread += abs(cells[i] - mean)
            }
            return FrameThumb(cells, spread, colors.toIntArray())
        }
    }
}
