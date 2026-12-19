package io.github.kotoriinsky.tsuzuri.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 「先报站、后停站」与「先停站、后报站」两种顺序，以及无检测事件时的旧行为。 */
class RideTrackerApproachTest {

    private fun tracker() = RideTracker(RideTrackerTest.routes)

    @Test
    fun `先报站后停站：停在报站那一站，不往后推一站`() {
        val t = tracker()
        assertEquals(RideTracker.Verdict.START, t.onStation("雨花门站", 0, "nanjing"))
        t.onDepart(30_000)
        assertEquals(RideTracker.Verdict.ACCEPT, t.onStation("卡子门站", 60_000, "nanjing"))

        // 停稳前：能区分「快到 Y」和「已过 Y」
        val moving = t.display()
        assertFalse(moving.atStation)
        assertTrue(moving.approaching)
        assertTrue(moving.text().contains("快到 卡子门站"), moving.text())

        // 随后的第一次停站就是卡子门，不是下一站大明路
        assertEquals("卡子门站", t.onStop(120_000))
        val stopped = t.display()
        assertTrue(stopped.atStation)
        assertFalse(stopped.approaching)
        assertEquals("卡子门站", stopped.current)
        assertEquals("大明路站", stopped.next)
        assertTrue(stopped.text().startsWith("到站 卡子门站"), stopped.text())
    }

    @Test
    fun `先停站后报站旧行为不变`() {
        val t = tracker()
        t.onStation("宏运大道站", 0, "nanjing")
        t.onStation("胜太西路站", 120_000, "nanjing") // 方向已定为往秣陵
        t.onDepart(150_000)
        assertEquals("天元西路站", t.onStop(280_000))
        assertTrue(t.display().atStation)
        assertEquals(RideTracker.Verdict.CONFIRM, t.onStation("天元西路站", 290_000, "nanjing"))
        assertTrue(t.display().atStation)
        assertEquals("天元西路站", t.display().current)
        assertEquals("九龙湖站", t.display().next)
    }

    @Test
    fun `在本站等车后再开动：方向与序列不变，站不前进`() {
        val t = tracker()
        t.onStation("雨花门站", 0, "nanjing")
        t.onDepart(30_000)
        t.onStation("卡子门站", 60_000, "nanjing")
        assertEquals("卡子门站", t.onStop(120_000))
        assertEquals("开往 秣陵站", t.display().heading)

        // 站台等车 3 分钟（没有任何检测事件），再开动：下一次停站才是下一站
        t.onDepart(300_000)
        assertEquals("卡子门站", t.display().current, "开动后仍在卡子门")
        assertFalse(t.display().atStation)
        assertEquals("大明路站", t.onStop(400_000))
        assertEquals("大明路站", t.display().current)
        assertEquals("明发广场站", t.display().next)
        assertEquals("开往 秣陵站", t.display().heading)
    }

    @Test
    fun `没有任何停站开动事件时：不出现快到，行为与旧版一致`() {
        val t = tracker()
        t.onStation("宏运大道站", 0, "nanjing")
        assertTrue(t.display().atStation)
        assertFalse(t.display().approaching)
        assertNull(t.display().next)
        assertEquals(RideTracker.Verdict.ACCEPT, t.onStation("胜太西路站", 120_000, "nanjing"))
        assertTrue(t.display().atStation, "没有检测事件时报站即到站")
        assertFalse(t.display().approaching)
        assertTrue(t.display().text().startsWith("到站 胜太西路站"), t.display().text())
        assertEquals("天元西路站", t.display().next)
    }
}
