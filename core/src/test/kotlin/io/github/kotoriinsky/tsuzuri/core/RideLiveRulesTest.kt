package io.github.kotoriinsky.tsuzuri.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 接进真机岛要守的规则：进站下楼不算开车、换站台重取基准、下车就走也算到站、岛上文字、真机的压站逻辑。 */
class RideLiveRulesTest {

    private val base = 1035.0f

    private fun wave(t: Long, amp: Double = 1.4, level: Float = base): Float = level + (amp * sin(2 * PI * t / 12_000.0)).toFloat()

    private fun drive(
        eng: RideEngine,
        from: Long,
        to: Long,
        pressure: (Long) -> Float,
        walking: (Long) -> Boolean = { false },
    ): List<RideEngine.Output> {
        val out = ArrayList<RideEngine.Output>()
        var t = from
        while (t < to) {
            if (t % 1_000L == 0L) eng.onPressure(t, pressure(t))?.let { out += it }
            if (walking(t)) {
                eng.onAccel(
                    t,
                    (2.5 * sin(2 * PI * t / 300.0)).toFloat(),
                    (2.5 * cos(2 * PI * t / 500.0)).toFloat(),
                    (9.81 + 2.5 * sin(2 * PI * t / 400.0)).toFloat(),
                )
            } else {
                eng.onAccel(t, 0f, 0f, 9.81f)
            }
            t += 100L
        }
        return out
    }

    @Test
    fun `进站下楼再等车：不算开车，邻车进站也不算，真发车才算`() {
        val eng = RideEngine(RideTrackerTest.routes)
        eng.onStation(0, "雨花门站", "nanjing")
        val low = base + 1.5f
        val out = drive(eng, 0, 400_000, pressure = { t ->
            when {
                t < 20_000 -> base
                t < 38_000 -> base + 1.5f * (t - 20_000) / 18_000f // 走楼梯下到站台
                t in 150_000 until 168_000 -> low + (0.5 * sin(2 * PI * t / 6_000.0)).toFloat() // 邻车进站
                t < 300_000 -> low
                else -> wave(t, level = low)
            }
        }, walking = { it in 20_000 until 40_000 })
        assertEquals(listOf("depart"), out.map { it.kind }, out.toString())
        assertTrue(out.single().t in 300_000L..340_000L, out.toString())
    }

    @Test
    fun `报了即将到站之后下车就走：算到了这站，不往后推`() {
        val eng = RideEngine(RideTrackerTest.routes)
        eng.onStation(0, "雨花门站", "nanjing")
        drive(eng, 0, 90_000, pressure = { wave(it) })
        eng.onStation(90_000, "卡子门站", "nanjing")
        assertTrue(eng.tracker.display().approaching)
        val out = drive(eng, 90_000, 260_000, pressure = { if (it < 120_000) wave(it) else base }, walking = { it >= 125_000 })
        assertEquals(listOf("stop"), out.map { it.kind }, out.toString())
        assertEquals("到站 卡子门站 · 下一站 大明路站", eng.tracker.display().text())
    }

    @Test
    fun `下车走了一阵才报到这站：显示到站，不当成又上了车`() {
        val eng = RideEngine(RideTrackerTest.routes)
        eng.onStation(0, "雨花门站", "nanjing")
        drive(eng, 0, 260_000, pressure = { if (it < 120_000) wave(it) else base }, walking = { it >= 125_000 })
        eng.onStation(260_000, "卡子门站", "nanjing")
        assertTrue(eng.tracker.display().atStation)
        assertTrue(eng.pressureDetector.platformMode, "人已下车，仍按站台口径等下一趟")
    }

    /** 到卡子门下车；[up] = 走 40 秒后上一层到站厅。 */
    private fun getOff(up: Boolean, report: Boolean = true, drift: Float = 0f): Pair<RideEngine, List<RideEngine.Output>> {
        val eng = RideEngine(RideTrackerTest.routes)
        eng.onStation(0, "雨花门站", "nanjing")
        drive(eng, 0, 90_000, pressure = { wave(it) })
        if (report) eng.onStation(90_000, "卡子门站", "nanjing")
        val out = drive(eng, 90_000, 300_000, pressure = { t ->
            when {
                t < 120_000 -> wave(t)
                !up -> base - drift * (t - 120_000) / 180_000f
                t < 200_000 -> base
                t < 220_000 -> base - 0.7f * (t - 200_000) / 20_000f
                else -> base - 0.7f
            }
        }, walking = { it >= 160_000 })
        return eng to out
    }

    @Test
    fun `下车上到站厅：算离开站台，提示出站亮码`() {
        val (eng, out) = getOff(up = true)
        assertEquals(listOf("stop", "alight"), out.map { it.kind }, out.toString())
        assertTrue(eng.alighted)
        val text = RideCapsule.of(eng.tracker.display(), eng.tracker.detecting, exiting = true)
        assertEquals(RideCapsule.Text("出站", "点击亮码", "出站 卡子门站", "卡子门站"), text)
    }

    @Test
    fun `同站台走动等下一趟：气压慢慢漂也不算出站`() {
        val (eng, out) = getOff(up = false, drift = 0.8f)
        assertEquals(listOf("stop"), out.map { it.kind }, out.toString())
        assertTrue(eng.pressureDetector.platformMode)
        assertEquals(false, eng.alighted)
    }

    @Test
    fun `进站下楼换层：没上过车，不算出站`() {
        val eng = RideEngine(RideTrackerTest.routes)
        eng.onStation(0, "雨花门站", "nanjing")
        val out = drive(eng, 0, 120_000, pressure = { t ->
            when {
                t < 30_000 -> base
                t < 50_000 -> base + 0.7f * (t - 30_000) / 20_000f
                else -> base + 0.7f
            }
        }, walking = { true })
        assertTrue(out.isEmpty(), out.toString())
        assertEquals(false, eng.alighted)
    }

    @Test
    fun `岛上文字：有停站检测才说即将到站和到站`() {
        fun d(at: Boolean, next: String?, approaching: Boolean = false) =
            RideTracker.Display("卡子门站", false, at, next, null, 1, approaching)
        assertEquals("即将到站 卡子门站", RideCapsule.of(d(false, "大明路站", true), true)?.title)
        assertEquals("到站 卡子门站", RideCapsule.of(d(true, "大明路站"), true)?.title)
        assertEquals("下一站 大明路站", RideCapsule.of(d(false, "大明路站"), true)?.title)
        assertEquals("下一站 大明路站", RideCapsule.of(d(true, "大明路站"), false)?.title, "没有检测时维持原来的显示")
        assertNull(RideCapsule.of(d(false, null), true))
    }

    @Test
    fun `推算出来的站只留所乘线路的色块`() {
        val items = listOf("3号线", "1号线", "S1号线(机场线)").map { TransitIsland.LineBadge(it, "#1677FF") }
        assertEquals(listOf("3号线"), RideCapsule.badgesOnLines(items, setOf("3号线")).map { it.name })
        assertEquals(listOf("S1号线(机场线)"), RideCapsule.badgesOnLines(items, setOf("S1号线")).map { it.name })
    }

    @Test
    fun `回放按真机的压站逻辑：太密的报站到点再送`() {
        fun report(t: Long, st: String) = RideRecord.event(
            t, "metro_in", mapOf("station" to st, "city" to "nanjing", "topic" to "metro_qr_code.open_metro_code"),
        )
        val lines = listOf(
            RideRecord.header(1_797_600_000_000L, 0L, "Asia/Shanghai"),
            report(0L, "雨花门站"),
            report(60_000L, "卡子门站"),
            RideRecord.accel(200_000L, 0f, 0f, 9.81f),
        )
        fun verdicts(gated: Boolean) =
            RideReplay.run(lines.asSequence(), RideTrackerTest.routes, "nanjing", gated = gated).outputs.map { it.verdict to it.t }
        assertEquals(listOf(RideTracker.Verdict.START to 0L, RideTracker.Verdict.ACCEPT to 60_000L), verdicts(false))
        assertEquals(
            listOf(
                RideTracker.Verdict.START to 0L,
                RideTracker.Verdict.DEFER to 60_000L,
                RideTracker.Verdict.ACCEPT to 140_300L,
            ),
            verdicts(true),
        )
    }
}
