package io.github.kotoriinsky.tsuzuri.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LineStripLayoutTest {

    /** 「10号线」这类名字在 12sp 下约 40dp 宽。 */
    private fun lines(n: Int) = List(n) { 40f }
    private val more: (Int) -> Float = { 20f }

    private fun assertFits(p: LineStripLayout.Plan) {
        assertTrue(p.height <= LineStripLayout.MAX_H + 0.01f, "高 ${p.height}")
        assertTrue(p.chips.all { it.x + it.w <= LineStripLayout.MAX_ROW_W + 0.01f }, "有色块超出行宽")
    }

    @Test
    fun `一条线：原尺寸一行`() {
        val p = LineStripLayout.plan(lines(1), more)
        assertEquals(1f, p.scale)
        assertEquals(1, p.rows)
        assertEquals(0, p.hidden)
    }

    @Test
    fun `6 条线（岗厦北）：原尺寸两行，不缩`() {
        val p = LineStripLayout.plan(lines(6), more)
        assertEquals(1f, p.scale)
        assertEquals(2, p.rows)
        assertEquals(0, p.hidden)
        assertFits(p)
    }

    @Test
    fun `12 条线：原尺寸要三行，缩小后两行放下且一条不少`() {
        val p = LineStripLayout.plan(lines(12), more)
        assertTrue(p.scale < 1f)
        assertEquals(0, p.hidden)
        assertEquals(12, p.chips.count { it.index >= 0 })
        assertFits(p)
    }

    @Test
    fun `30 条线：缩到最小也放不下，末尾折成 +N，总数对得上`() {
        val p = LineStripLayout.plan(lines(30), more)
        assertEquals(LineStripLayout.SCALES.last(), p.scale)
        assertTrue(p.hidden > 0)
        val shown = p.chips.filter { it.index >= 0 }.map { it.index }
        assertEquals((0 until shown.size).toList(), shown, "按顺序显示前几条")
        assertEquals(30, shown.size + p.hidden)
        assertEquals(-1, p.chips.last().index)
        assertFits(p)
    }

    @Test
    fun `超长线路名：截到一行宽，不撑破`() {
        val p = LineStripLayout.plan(listOf(900f, 40f), more)
        assertFits(p)
        assertEquals(0, p.hidden)
    }
}
