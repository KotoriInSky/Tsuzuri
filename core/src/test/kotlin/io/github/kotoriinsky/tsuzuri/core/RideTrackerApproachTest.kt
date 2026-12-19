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

        // 停稳前：能区分「即将到站 Y」和「已过 Y」
        val moving = t.display()
        assertFalse(moving.atStation)
        assertTrue(moving.approaching)
        assertTrue(moving.text().contains("即将到站 卡子门站"), moving.text())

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
    fun `已有停站检测且方向确认时，远在身后的同一站连报两次不 RESET`() {
        val t = tracker()
        t.onStation("雨花门站", 0, "nanjing")
        t.onDepart(30_000)
        assertEquals(RideTracker.Verdict.ACCEPT, t.onStation("卡子门站", 60_000, "nanjing"))
        t.onStop(120_000) // 卡子门
        t.onDepart(150_000)
        t.onStop(300_000) // 大明路（无报站，靠停站推算）
        t.onDepart(330_000)
        assertEquals(RideTracker.Verdict.ACCEPT, t.onStation("南京南站", 500_000, "nanjing"))
        t.onStop(560_000) // 南京南
        t.onDepart(600_000)
        assertEquals(RideTracker.Verdict.ACCEPT, t.onStation("宏运大道站", 650_000, "nanjing"))
        t.onStop(700_000)
        t.onDepart(730_000)
        assertEquals(RideTracker.Verdict.ACCEPT, t.onStation("胜太西路站", 780_000, "nanjing"))
        t.onStop(850_000) // 胜太西路
        // 小爱两次报 5 站外的大明路：第一次待定，第二次也不能清掉站序
        assertEquals(RideTracker.Verdict.REJECT_ORDER, t.onStation("大明路站", 900_000, "nanjing"))
        t.onDepart(920_000)
        assertEquals(RideTracker.Verdict.REJECT_ORDER, t.onStation("大明路站", 980_000, "nanjing"))
        assertEquals("胜太西路站", t.display().current)
        assertEquals("天元西路站", t.display().next)
        // 后面的正常报站照常接上
        assertEquals(RideTracker.Verdict.ACCEPT, t.onStation("天元西路站", 1_040_000, "nanjing"))
        assertEquals("九龙湖站", t.display().next)
    }

    @Test
    fun `已有停站检测时，别的线路或远在前方的站连报两次仍 RESET`() {
        // 只挡远在身后的误报；换了线、漏了一大段都得能重新起算，否则站序永远停在旧线上
        for (far in listOf("花神庙站", "诚信大道站")) {
            val t = tracker()
            t.onStation("雨花门站", 0, "nanjing")
            t.onDepart(30_000)
            assertEquals(RideTracker.Verdict.ACCEPT, t.onStation("卡子门站", 60_000, "nanjing"))
            t.onStop(120_000)
            t.onDepart(150_000)
            assertEquals(RideTracker.Verdict.REJECT_ORDER, t.onStation(far, 1_200_000, "nanjing"), far)
            assertEquals(RideTracker.Verdict.RESET, t.onStation(far, 1_300_000, "nanjing"), far)
            assertEquals(far, t.display().current)
        }
    }

    @Test
    fun `已有停站检测时真折返仍按 TRANSFER 重新起算`() {
        val t = tracker()
        t.onStation("宏运大道站", 0, "nanjing")
        assertEquals(RideTracker.Verdict.ACCEPT, t.onStation("胜太西路站", 120_000, "nanjing"))
        t.onDepart(150_000)
        assertEquals("天元西路站", t.onStop(200_000))
        t.onDepart(230_000)
        assertEquals(RideTracker.Verdict.CONFIRM, t.onStation("天元西路站", 350_000, "nanjing"))
        // 真往回坐一站：隔够 minTurnBackMs（240 秒），按 TRANSFER 翻方向
        assertEquals(RideTracker.Verdict.TRANSFER, t.onStation("胜太西路站", 700_000, "nanjing"))
        assertEquals("宏运大道站", t.display().next)
    }

    @Test
    fun `已有停站检测时真换向靠 followPending 重新起算`() {
        val t = tracker()
        t.onStation("宏运大道站", 0, "nanjing")
        t.onStation("胜太西路站", 120_000, "nanjing")
        t.onDepart(150_000)
        t.onStop(200_000) // 天元西路
        t.onDepart(230_000)
        assertEquals(RideTracker.Verdict.CONFIRM, t.onStation("天元西路站", 350_000, "nanjing"))
        t.onDepart(380_000)
        // 太快报回上一站先待定；紧接着报再前一站接上了 → 真的往回坐
        assertEquals(RideTracker.Verdict.REJECT_ORDER, t.onStation("胜太西路站", 400_000, "nanjing"))
        assertEquals(RideTracker.Verdict.RESET, t.onStation("宏运大道站", 560_000, "nanjing"))
        assertEquals("南京南站", t.display().next)
    }

    @Test
    fun `已有停站检测时真换线仍按 TRANSFER 重新起算`() {
        val t = tracker()
        assertEquals(RideTracker.Verdict.START, t.onStation("软件大道站", 0, "nanjing"))
        assertEquals(RideTracker.Verdict.ACCEPT, t.onStation("花神庙站", 120_000, "nanjing"))
        assertEquals(RideTracker.Verdict.ACCEPT, t.onStation("南京南站", 240_000, "nanjing"))
        t.onDepart(260_000)
        // 1 号线南京南换 3 号线：宏运大道是南京南在 3 号线上的下一站
        assertEquals(RideTracker.Verdict.TRANSFER, t.onStation("宏运大道站", 600_000, "nanjing"))
        assertEquals("胜太西路站", t.display().next)
    }

    @Test
    fun `没有任何停站开动事件时：不出现即将到站，行为与旧版一致`() {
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
