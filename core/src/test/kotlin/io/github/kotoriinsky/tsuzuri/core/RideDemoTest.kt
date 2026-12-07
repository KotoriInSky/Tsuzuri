package io.github.kotoriinsky.tsuzuri.core

import io.github.kotoriinsky.tsuzuri.core.SyntheticRide.Phase
import io.github.kotoriinsky.tsuzuri.core.SyntheticRide.Seg
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 端到端模拟：按 12-07 南京 3 号线那趟重建一程（真实到站 = 小爱报站时间 − 60 s），
 * 加速度用合成信号，小爱报站晚 60 s，并在诚信大道之后插入那次「天元西路」误报。
 * 时间线写到 core/build/reports/ride-demo/nanjing-3-20261207.txt。
 */
class RideDemoTest {

    private data class Arrival(val station: String, val arriveS: Long, val reportS: Long?)

    @Test
    fun `南京 3 号线 12-07 模拟：停站检测比小爱早约 45 秒报出到站，误报被拦下`() {
        val walkS = 60L
        val waitS = 120L
        val dwellS = 30L
        // 真实到站时刻（相对 14:41:21 进站），小爱报站 = 到站 + 60 s
        val arrivals = listOf(
            Arrival("宏运大道站", 327, 387),
            Arrival("胜太西路站", 470, 530),
            Arrival("天元西路站", 674, 734),
            Arrival("九龙湖站", 873, 933),
            Arrival("诚信大道站", 1102, 1162),
            Arrival("东大九龙湖校区站", 1282, null), // 小爱没报这一站
        )
        val segs = ArrayList<Seg>()
        segs += Seg(Phase.WALK, walkS * 1000)
        segs += Seg(Phase.QUIET, waitS * 1000)
        var depart = walkS + waitS
        for (a in arrivals) {
            segs += SyntheticRide.run((a.arriveS - depart) * 1000)
            segs += Seg(Phase.QUIET, dwellS * 1000)
            depart = a.arriveS + dwellS
        }
        segs += SyntheticRide.run(60_000)

        val reports = buildList {
            add(0L to "南京南站")
            for (a in arrivals) a.reportS?.let { add(it * 1000 to a.station) }
            add(1269_000L to "天元西路站") // 15:02:30 的误报
        }.sortedBy { it.first }

        val engine = RideEngine(RideTrackerTest.routes)
        val log = ArrayList<RideEngine.Output>()
        var ri = 0
        for (s in SyntheticRide.generate(segs)) {
            while (ri < reports.size && reports[ri].first <= s.t) {
                log += engine.onStation(reports[ri].first, reports[ri].second, "nanjing", "xiaoai")
                ri++
            }
            engine.onAccel(s.t, s.x, s.y, s.z)?.let { log += it }
        }

        writeTimeline(log, arrivals)

        assertEquals(arrivals.size, log.count { it.kind == "stop" }, "每站一次停站")

        // 第一站方向未定（南京南两个方向都可能），从第二站起应由停站检测提前报出
        for (a in arrivals.drop(1)) {
            val shown = log.firstOrNull { it.display.atStation && it.display.current == a.station }
            assertNotNull(shown, "${a.station} 没有显示到站")
            val lag = shown.t - a.arriveS * 1000
            assertTrue(lag in 0..15_000, "${a.station} 到站后 ${lag / 1000} s 才显示")
            a.reportS?.let { assertTrue(shown.t < it * 1000 - 40_000, "${a.station} 应比小爱早 40 s 以上") }
        }
        val mis = log.first { it.kind == "station" && it.t == 1269_000L }
        assertTrue(mis.detail.startsWith("REJECT"), mis.detail)
        assertEquals("诚信大道站", mis.display.current)
        assertEquals("东大九龙湖校区站", mis.display.next)
    }

    private fun writeTimeline(log: List<RideEngine.Output>, arrivals: List<Arrival>) {
        val base = 14 * 3600 + 41 * 60 + 21
        fun clock(ms: Long): String {
            val s = base + ms / 1000
            return "%02d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
        }
        val sb = StringBuilder()
        sb.append("# 南京 3 号线 12-07 模拟（合成加速度 + 小爱报站晚 60 s + 15:02:30 误报）\n")
        sb.append("# 真实到站：").append(arrivals.joinToString { "${it.station.removeSuffix("站")} ${clock(it.arriveS * 1000)}" }).append("\n\n")
        for (o in log) {
            sb.append(clock(o.t)).append("  ").append(o.kind.padEnd(8)).append(o.detail.padEnd(36))
                .append("→ ").append(o.display.text()).append('\n')
        }
        val f = File("build/reports/ride-demo/nanjing-3-20261207.txt")
        f.parentFile.mkdirs()
        f.writeText(sb.toString(), Charsets.UTF_8)
        print(sb)
    }
}
