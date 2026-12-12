package io.github.kotoriinsky.tsuzuri.core

/**
 * 地铁岛展开态线路色块条的排版（单位 dp，按 1 倍尺寸量好的文字宽度输入）。
 *
 * 展开卡总高有上限，线路条行数一多，底部「亮码 / 关闭」按钮会被裁掉。
 * 所以线路条有高度预算 [MAX_H]（两行，岗厦北 6 条线真机验证过放得下）：
 * 1. 1 倍尺寸放得进预算就照常排；
 * 2. 放不下就逐级缩小色块（文字、内边距、行高一起缩），让一行挤下更多条；
 * 3. 缩到 [SCALES] 最后一级还放不下，就在预算行数内排满，末尾折成「+N」。
 */
object LineStripLayout {
    const val ROW_H = 26f
    const val ROW_GAP = 6f
    const val GAP = 6f
    const val PAD_H = 8f
    const val TEXT_SP = 12f
    const val MAX_ROW_W = 296f
    const val MAX_H = ROW_H * 2 + ROW_GAP
    val SCALES = floatArrayOf(1f, 0.9f, 0.8f)

    /** 一块色块：[index] 是线路下标，-1 表示「+N」。 */
    data class Chip(val index: Int, val row: Int, val x: Float, val w: Float)

    data class Plan(val scale: Float, val chips: List<Chip>, val hidden: Int) {
        val rows: Int get() = (chips.maxOfOrNull { it.row } ?: 0) + 1
        val width: Float get() = chips.maxOfOrNull { it.x + it.w } ?: 0f
        val height: Float get() = heightOf(rows, scale)
    }

    fun heightOf(rows: Int, scale: Float): Float = rows * ROW_H * scale + (rows - 1).coerceAtLeast(0) * ROW_GAP * scale

    /**
     * @param textW 每条线路名在 [TEXT_SP] 下的文字宽度
     * @param moreTextW 「+N」在 [TEXT_SP] 下的文字宽度
     */
    fun plan(
        textW: List<Float>,
        moreTextW: (Int) -> Float,
        maxRowW: Float = MAX_ROW_W,
        maxH: Float = MAX_H,
    ): Plan {
        for (s in SCALES) {
            val chips = pack(textW.indices.map { it to chipW(textW[it], s, maxRowW) }, s, maxRowW)
            val p = Plan(s, chips, 0)
            if (p.height <= maxH + 0.01f) return p
        }
        val s = SCALES.last()
        val maxRows = ((maxH + ROW_GAP * s) / ((ROW_H + ROW_GAP) * s)).toInt().coerceAtLeast(1)
        // 从全部能放下的条数往回减，直到「前 n 条 + 「+N」」整体排得进 maxRows 行
        for (n in textW.size - 1 downTo 0) {
            val items = (0 until n).map { it to chipW(textW[it], s, maxRowW) } +
                (-1 to chipW(moreTextW(textW.size - n), s, maxRowW))
            val chips = pack(items, s, maxRowW)
            if (chips.maxOf { it.row } < maxRows) return Plan(s, chips, textW.size - n)
        }
        return Plan(s, pack(listOf(-1 to chipW(moreTextW(textW.size), s, maxRowW)), s, maxRowW), textW.size)
    }

    private fun chipW(textW: Float, s: Float, maxRowW: Float): Float = ((textW + PAD_H * 2) * s).coerceAtMost(maxRowW)

    private fun pack(items: List<Pair<Int, Float>>, s: Float, maxRowW: Float): List<Chip> {
        val out = ArrayList<Chip>(items.size)
        var row = 0
        var x = 0f
        for ((idx, w) in items) {
            if (x > 0f && x + w > maxRowW) {
                row++
                x = 0f
            }
            out += Chip(idx, row, x, w)
            x += w + GAP * s
        }
        return out
    }
}
