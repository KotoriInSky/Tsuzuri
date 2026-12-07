package io.github.kotoriinsky.tsuzuri.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 站序匹配场景：全部用真实 OSM 序列（assets/transit/metro_sequences.json）。 */
class RideTrackerTest {

    companion object {
        val routes: MetroRoutes by lazy {
            val f = File("../app/src/main/assets/transit/metro_sequences.json")
            MetroRoutes.parseJson(f.readText(Charsets.UTF_8))
        }
    }

    private fun tracker() = RideTracker(routes)

    @Test
    fun `南京 3 号线 12-07：顺序报站全接受，诚信大道之后回报天元西路被拒`() {
        val t = tracker()
        assertEquals(RideTracker.Verdict.START, t.onStation("南京南站", 0, "nanjing"))
        // 只确认一站，上下行都可能：不显示下一站、不显示方向
        assertNull(t.display().next)
        assertNull(t.display().heading)

        var now = 0L
        for (s in listOf("宏运大道站", "胜太西路站", "天元西路站", "九龙湖站", "诚信大道站")) {
            now += 180_000
            assertEquals(RideTracker.Verdict.ACCEPT, t.onStation(s, now, "nanjing"), s)
        }
        assertEquals("东大九龙湖校区站", t.display().next)
        assertEquals("开往 秣陵站", t.display().heading)

        now += 107_000
        assertEquals(RideTracker.Verdict.REJECT_ORDER, t.onStation("天元西路站", now, "nanjing"))
        assertEquals("诚信大道站", t.display().current)
    }

    @Test
    fun `被拒的站连报两次就重新起算（真的换了方向或重新上车）`() {
        val t = tracker()
        t.onStation("宏运大道站", 0, "nanjing")
        t.onStation("胜太西路站", 120_000, "nanjing")
        t.onStation("天元西路站", 240_000, "nanjing")
        assertEquals(RideTracker.Verdict.REJECT_ORDER, t.onStation("宏运大道站", 600_000, "nanjing"))
        assertEquals(RideTracker.Verdict.RESET, t.onStation("宏运大道站", 700_000, "nanjing"))
        assertEquals("宏运大道站", t.display().current)
    }

    @Test
    fun `速度不合理的报站被拒：3 公里 60 秒`() {
        val t = tracker()
        t.onStation("宏运大道站", 0, "nanjing")
        // 宏运大道 → 天元西路 隔一站，约 3 km；30 s 就是 100 m/s
        assertEquals(RideTracker.Verdict.REJECT_SPEED, t.onStation("天元西路站", 30_000, "nanjing"))
    }

    @Test
    fun `上海 16 号线：龙阳路上车，停一次后报罗山路 = 大站车`() {
        val t = tracker()
        t.onStation("龙阳路站", 0, "shanghai")
        // 龙阳路是 2 / 7 / 16 / 18 号线换乘站：线路、方向、车型都未定
        assertNull(t.display().heading)
        assertNull(t.display().next)

        t.onDepart(30_000)
        assertNull(t.onStop(150_000), "停站推算出的站三种车不一致")
        t.onDepart(180_000)
        assertEquals(RideTracker.Verdict.CONFIRM, t.onStation("罗山路站", 200_000, "shanghai"))
        assertEquals("新场站", t.display().next)
        assertEquals("开往 滴水湖站", t.display().heading)
        assertEquals(1, t.display().candidates)
    }

    @Test
    fun `上海 16 号线：没有停站检测时，报罗山路不足以断定车型`() {
        val t = tracker()
        t.onStation("龙阳路站", 0, "shanghai")
        assertEquals(RideTracker.Verdict.ACCEPT, t.onStation("罗山路站", 300_000, "shanghai"))
        // 普通车漏报华夏中路也能解释：下一站不显示，只显示方向
        assertNull(t.display().next)
        assertEquals("开往 滴水湖站", t.display().heading)
    }

    @Test
    fun `上海 10 号线往西到龙溪路：分岔口前显示两个终点`() {
        val t = tracker()
        t.onStation("伊犁路站", 0, "shanghai")
        t.onStation("水城路站", 120_000, "shanghai")
        assertEquals("龙溪路站", t.display().next)
        assertEquals("开往 航中路站 / 虹桥火车站", t.display().heading)
        t.onStation("龙溪路站", 240_000, "shanghai")
        assertNull(t.display().next, "龙柏新村 还是 上海动物园")
        t.onStation("上海动物园站", 360_000, "shanghai")
        assertEquals("虹桥1号航站楼站", t.display().next)
        assertEquals("开往 虹桥火车站", t.display().heading)
    }

    @Test
    fun `重庆环线：华龙到重庆西再到上桥，跨过序列首尾仍判顺时针`() {
        val t = tracker()
        t.onStation("华龙站", 0, "chongqing")
        assertEquals(RideTracker.Verdict.ACCEPT, t.onStation("重庆西站", 150_000, "chongqing"))
        assertEquals(RideTracker.Verdict.ACCEPT, t.onStation("上桥站", 300_000, "chongqing"))
        assertEquals("顺时针", t.display().heading)
        assertEquals("凤鸣山站", t.display().next)
    }

    @Test
    fun `重庆 4–环–5 直通：民安大道之后普通 4 号线与直通车分岔，停站后报冉家坝即定为直通`() {
        val t = tracker()
        t.onStation("重庆北站北广场站", 0, "chongqing")
        t.onStation("民安大道站", 150_000, "chongqing")
        assertNull(t.display().next, "4 号线去嘉州路，直通车去冉家坝")
        assertEquals("开往 石马河立交站 / 跳磴站", t.display().heading)

        t.onDepart(180_000)
        t.onStop(300_000)
        t.onDepart(330_000)
        assertEquals(RideTracker.Verdict.CONFIRM, t.onStation("冉家坝站", 360_000, "chongqing"))
        assertEquals("沙坪坝站", t.display().next)
        assertEquals("开往 跳磴站", t.display().heading)
    }

    @Test
    fun `停站推算领先、小爱迟到报上一站：只确认不回退`() {
        val t = tracker()
        t.onStation("宏运大道站", 0, "nanjing")
        t.onStation("胜太西路站", 120_000, "nanjing") // 方向确定：往秣陵
        t.onDepart(150_000)
        assertEquals("天元西路站", t.onStop(280_000))
        t.onDepart(310_000)
        assertEquals("九龙湖站", t.onStop(470_000))
        // 小爱这时才报天元西路（晚了约 3 分钟）
        assertEquals(RideTracker.Verdict.CONFIRM, t.onStation("天元西路站", 480_000, "nanjing"))
        assertEquals("九龙湖站", t.display().current)
        assertTrue(t.display().atStation)
        assertEquals("诚信大道站", t.display().next)
    }

    @Test
    fun `序列里没有的站：只显示站名`() {
        val t = tracker()
        assertEquals(RideTracker.Verdict.UNKNOWN, t.onStation("不存在站", 0, "nanjing"))
        assertEquals("不存在站", t.display().current)
        assertNull(t.display().next)
    }
}
