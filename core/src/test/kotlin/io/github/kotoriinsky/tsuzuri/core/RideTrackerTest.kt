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

    /** hh:mm:ss → 毫秒。 */
    private fun at(hms: String): Long = hms.split(':').map { it.toLong() }.let { (h, m, s) -> ((h * 60 + m) * 60 + s) * 1000 }

    @Test
    fun `南京 12-11 实录：1 号线南京南换乘 3 号线，两次回跳误报被拒，漏报九龙湖仍接得上`() {
        val t = tracker()
        // aicr debug_log 的进站时刻
        assertEquals(RideTracker.Verdict.START, t.onStation("三山街站", at("13:59:02"), "nanjing"))
        assertEquals(RideTracker.Verdict.ACCEPT, t.onStation("安德门站", at("14:06:34"), "nanjing"))
        t.onStation("软件大道站", at("14:11:35"), "nanjing")
        t.onStation("花神庙站", at("14:12:51"), "nanjing")
        t.onStation("南京南站", at("14:15:26"), "nanjing")
        assertEquals("双龙大道站", t.display().next)
        // 南京南之后又报安德门：往回 4 站
        assertEquals(RideTracker.Verdict.REJECT_ORDER, t.onStation("安德门站", at("14:22:29"), "nanjing"))
        // 换乘 3 号线：宏运大道是南京南在 3 号线上的下一站
        assertEquals(RideTracker.Verdict.TRANSFER, t.onStation("宏运大道站", at("14:23:30"), "nanjing"))
        assertEquals("胜太西路站", t.display().next)
        assertEquals("开往 秣陵站", t.display().heading)
        t.onStation("胜太西路站", at("14:25:33"), "nanjing")
        t.onStation("天元西路站", at("14:29:03"), "nanjing")
        assertEquals(RideTracker.Verdict.REJECT_ORDER, t.onStation("宏运大道站", at("14:30:47"), "nanjing"))
        assertEquals("九龙湖站", t.display().next)
        // 九龙湖没报，直接报诚信大道
        assertEquals(RideTracker.Verdict.ACCEPT, t.onStation("诚信大道站", at("14:35:46"), "nanjing"))
        assertEquals("东大九龙湖校区站", t.display().next)
    }

    @Test
    fun `小爱报站间隔不足 140 秒先压着：12-11 实录花神庙压下，南京南照常接上`() {
        val t = tracker()
        fun v(s: String, hms: String) = t.onStation(s, at(hms), "nanjing", gated = true)
        assertEquals(RideTracker.Verdict.START, v("三山街站", "13:59:02"))
        assertEquals(RideTracker.Verdict.ACCEPT, v("安德门站", "14:06:34"))
        assertEquals(RideTracker.Verdict.ACCEPT, v("软件大道站", "14:11:35"))
        // 软件大道之后 76 s 就报花神庙
        assertEquals(RideTracker.Verdict.DEFER, v("花神庙站", "14:12:51"))
        assertEquals(at("14:13:55"), t.deferUntil)
        // 到点前南京南先来了：按漏一站接受，压着的花神庙作废
        assertEquals(RideTracker.Verdict.ACCEPT, v("南京南站", "14:15:26"))
        assertEquals(RideTracker.Verdict.REJECT_ORDER, v("安德门站", "14:22:29"))
        assertEquals(RideTracker.Verdict.TRANSFER, v("宏运大道站", "14:23:30"))
        assertEquals("胜太西路站", t.display().next)
    }

    @Test
    fun `压着的报站到点再送：仍要过站序，顺的接受、回跳的照样拒`() {
        val t = tracker()
        t.onStation("宏运大道站", 0, "nanjing")
        t.onStation("胜太西路站", 200_000, "nanjing", gated = true)
        assertEquals(RideTracker.Verdict.DEFER, t.onStation("天元西路站", 300_000, "nanjing", gated = true))
        assertEquals(RideTracker.Verdict.ACCEPT, t.onStation("天元西路站", t.deferUntil, "nanjing"))
        assertEquals("九龙湖站", t.display().next)

        assertEquals(RideTracker.Verdict.DEFER, t.onStation("宏运大道站", 400_000, "nanjing", gated = true))
        assertEquals(RideTracker.Verdict.REJECT_ORDER, t.onStation("宏运大道站", t.deferUntil, "nanjing"))
    }

    @Test
    fun `不设 gated 的来源（我们自己的围栏）不受间隔限制`() {
        val t = tracker()
        t.onStation("宏运大道站", 0, "nanjing")
        t.onStation("胜太西路站", 120_000, "nanjing")
        assertEquals(RideTracker.Verdict.ACCEPT, t.onStation("天元西路站", 180_000, "nanjing"))
    }

    @Test
    fun `换乘站漏报：被拒的站之后紧接着来一站能接上，就改认这两站`() {
        val t = tracker()
        t.onStation("软件大道站", 0, "nanjing")
        t.onStation("花神庙站", 120_000, "nanjing")
        // 南京南没报，直接到了 3 号线宏运大道
        assertEquals(RideTracker.Verdict.REJECT_ORDER, t.onStation("宏运大道站", 600_000, "nanjing"))
        assertEquals(RideTracker.Verdict.RESET, t.onStation("胜太西路站", 750_000, "nanjing"))
        assertEquals("天元西路站", t.display().next)
        assertEquals("开往 秣陵站", t.display().heading)
    }

    @Test
    fun `往回坐一站：按折返接受`() {
        val t = tracker()
        t.onStation("宏运大道站", 0, "nanjing")
        t.onStation("胜太西路站", 120_000, "nanjing")
        assertEquals(RideTracker.Verdict.TRANSFER, t.onStation("宏运大道站", 600_000, "nanjing"))
        assertEquals("南京南站", t.display().next)
    }

    @Test
    fun `报回上一站太快（1 分 44 秒）：当误报，不翻方向`() {
        val t = tracker()
        t.onStation("胜太西路站", 0, "nanjing")
        t.onStation("天元西路站", 200_000, "nanjing")
        assertEquals(RideTracker.Verdict.REJECT_ORDER, t.onStation("胜太西路站", 304_000, "nanjing"))
        assertEquals("九龙湖站", t.display().next)
        assertEquals(RideTracker.Verdict.ACCEPT, t.onStation("九龙湖站", 400_000, "nanjing"))
        assertEquals("诚信大道站", t.display().next)
    }

    @Test
    fun `很快就真的往回坐：报回上一站先待定，再报一站接得上就改认反方向`() {
        val t = tracker()
        t.onStation("胜太西路站", 0, "nanjing")
        t.onStation("天元西路站", 200_000, "nanjing")
        assertEquals(RideTracker.Verdict.REJECT_ORDER, t.onStation("胜太西路站", 330_000, "nanjing"))
        assertEquals(RideTracker.Verdict.RESET, t.onStation("宏运大道站", 480_000, "nanjing"))
        assertEquals("南京南站", t.display().next)
    }

    @Test
    fun `北京 2 号线：积水潭到西直门跨过序列首尾，下一站接着走`() {
        val t = tracker()
        t.onStation("鼓楼大街站", 0, "beijing")
        t.onStation("积水潭站", 120_000, "beijing")
        assertEquals(RideTracker.Verdict.ACCEPT, t.onStation("西直门站", 240_000, "beijing"))
        assertEquals("车公庄站", t.display().next)
        assertEquals("外环", t.display().heading)
    }

    @Test
    fun `郑州 5 号线名字里没写方向：按坐标给顺逆时针，不把线路名当方向`() {
        val t = tracker()
        t.onStation("月季公园站", 0, "zhengzhou")
        t.onStation("沙口路站", 120_000, "zhengzhou")
        assertEquals("海滩寺站", t.display().next)
        val heading = t.display().heading
        assertTrue(heading == "顺时针" || heading == "逆时针", "heading=$heading")
    }

    @Test
    fun `环线坐标绕向与名字里写的顺逆时针一致`() {
        val named = routes.sequences.filter { it.loop && (it.name.contains("顺时针") || it.name.contains("逆时针")) }
        assertTrue(named.isNotEmpty())
        for (s in named) {
            val geo = if (MetroRoutes.signedArea(s.stops) > 0) "逆时针" else "顺时针"
            assertTrue(s.name.contains(geo), "${s.name} 算出 $geo")
        }
        for (s in routes.sequences.filter { it.loop }) {
            assertTrue(s.heading.length <= 3, "${s.name} 的方向文案是 ${s.heading}")
        }
    }

    @Test
    fun `序列里没有的线路：只拦回跳两站以前的误报`() {
        val t = tracker()
        assertEquals(RideTracker.Verdict.UNKNOWN, t.onStation("甲站", 0, "nanjing"))
        assertEquals(RideTracker.Verdict.UNKNOWN, t.onStation("乙站", 120_000, "nanjing"))
        assertEquals(RideTracker.Verdict.UNKNOWN, t.onStation("丙站", 240_000, "nanjing"))
        assertEquals(RideTracker.Verdict.REJECT_ORDER, t.onStation("甲站", 360_000, "nanjing"))
        assertEquals("丙站", t.display().current)
    }

    @Test
    fun `序列里没有的站：只显示站名`() {
        val t = tracker()
        assertEquals(RideTracker.Verdict.UNKNOWN, t.onStation("不存在站", 0, "nanjing"))
        assertEquals("不存在站", t.display().current)
        assertNull(t.display().next)
    }
}
