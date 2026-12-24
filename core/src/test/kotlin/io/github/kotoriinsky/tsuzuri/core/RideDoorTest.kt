package io.github.kotoriinsky.tsuzuri.core

import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 开关门台阶 + 站间时间驱动的岛文字。时间轴单位都是秒。 */
class RideDoorTest {

    /** 一段行程：run 内隧道起伏，靠站前 25 秒回到高位变平，open 内门开着。 */
    private class Track(private val stops: List<IntRange>, private val doors: Boolean = true) {
        fun hpa(s: Int): Float {
            val j = if (s % 2 == 0) 0.01 else -0.01
            val open = stops.firstOrNull { s in it }
            if (open != null) return (if (doors) 1026.75 + j else 1027.0 + j).toFloat()
            // 关门后 12 秒还没动
            val prev = stops.lastOrNull { it.last < s }
            if (prev != null && s - prev.last <= 12) return (1027.0 + j).toFloat()
            val next = stops.firstOrNull { it.first > s }
            if (next != null && next.first - s <= 25) return (1027.0 + j).toFloat()
            // 隧道里压得低，抖动快；真机上慢而大的起伏只出现在减速回升时
            return (1024.9 + 0.5 * sin(2 * PI * s / 8.0)).toFloat()
        }
    }

    private fun ride(eng: RideEngine, track: Track, from: Int, to: Int, reports: Map<Int, String> = emptyMap()): List<RideEngine.Output> {
        val out = ArrayList<RideEngine.Output>()
        for (s in from until to) {
            val t = s * 1_000L
            reports[s]?.let { out += eng.onStation(t, it, "nanjing") }
            eng.onPressure(t, track.hpa(s))?.let { out += it }
            for (k in 0 until 10) eng.onAccel(t + k * 100L, 0f, 0f, 9.81f)
        }
        return out
    }

    private fun titles(out: List<RideEngine.Output>) =
        out.map { it.t / 1000 to it.capsule?.title }.fold(ArrayList<Pair<Long, String?>>()) { acc, p ->
            if (acc.lastOrNull()?.second != p.second) acc += p
            acc
        }

    // 雨花门 → 卡子门 → 大明路 → 明发广场：关门到开门各约 105 秒
    private val stops = listOf(90..115, 220..245, 350..375)

    @Test
    fun `到站跟着开门走，关门几秒内就换下一站`() {
        val eng = RideEngine(RideTrackerTest.routes)
        eng.onStation(0, "雨花门站", "nanjing")
        val out = ride(eng, Track(stops), 0, 420, mapOf(60 to "卡子门站"))
        val doors = out.filter { it.kind == "stop" || it.kind == "depart" && it.t > 90_000 }
        assertEquals(listOf("stop", "depart", "stop", "depart", "stop", "depart"), doors.map { it.kind }, out.joinToString("\n"))
        val expect = stops.flatMap { listOf(it.first, it.last + 1) }
        doors.zip(expect).forEach { (o, s) -> assertTrue(o.t / 1000 - s in 0..7, "$o 应在 $s 秒后 7 秒内") }
        assertEquals(
            listOf("到站 卡子门站", "下一站 大明路站", "即将到站 大明路站", "到站 大明路站", "下一站 明发广场站"),
            titles(out).map { it.second }.dropWhile { it != "到站 卡子门站" }.take(5),
        )
    }

    @Test
    fun `报站提前一分钟：先说下一站，快到了才说即将到站`() {
        val eng = RideEngine(RideTrackerTest.routes)
        eng.onStation(0, "雨花门站", "nanjing")
        val out = ride(eng, Track(stops), 0, 260, mapOf(60 to "卡子门站", 160 to "大明路站"))
        val report = out.first { it.kind == "station" && it.t == 160_000L }
        assertEquals("下一站 大明路站", report.capsule?.title)
        val near = out.first { it.capsule?.title == "即将到站 大明路站" }
        assertTrue(220 - near.t / 1000 in 5..30, "开门前 ${220 - near.t / 1000} 秒")
        assertEquals("到站 大明路站", out.last { it.kind == "stop" }.capsule?.title, "报过的站不能再往后推一站")
    }

    @Test
    fun `没有开关门台阶时照旧能判，到站也不会一直挂着`() {
        val eng = RideEngine(RideTrackerTest.routes)
        eng.onStation(0, "雨花门站", "nanjing")
        // 大明路停得特别久
        val out = ride(eng, Track(listOf(90..115, 220..330), doors = false), 0, 325, mapOf(60 to "卡子门站"))
        val at = out.first { it.capsule?.title == "到站 大明路站" }
        val moved = out.first { it.t > at.t && it.capsule?.title == "下一站 明发广场站" }
        assertTrue((moved.t - at.t) / 1000 in 15..60, "到站显示了 ${(moved.t - at.t) / 1000} 秒")
        assertEquals("phase", moved.kind)
    }

    @Test
    fun `关门后又打开：还是同一站，不往后推`() {
        val eng = RideEngine(RideTrackerTest.routes)
        eng.onStation(0, "雨花门站", "nanjing")
        val track = Track(listOf(90..115, 125..140))
        ride(eng, track, 0, 160, mapOf(60 to "卡子门站"))
        assertEquals("大明路站", eng.tracker.display().next)
        assertFalse(eng.tracker.display().atStation)
    }

    @Test
    fun `报站早于判出来的开动：车正往那站去`() {
        val tr = RideTracker(RideTrackerTest.routes)
        tr.onStation("卡子门站", 0, "nanjing")
        tr.onStation("大明路站", 60_000, "nanjing")
        tr.onDepart(55_000)
        assertTrue(tr.awaitingStop)
        assertEquals("大明路站", tr.onStop(120_000), "停的就是报过的大明路，不是再下一站")
    }

    @Test
    fun `站间时间：实录各段都不早于门槛`() {
        // 直线距离（米）→ 关门到开门（秒）
        val real = listOf(1202 to 140, 1745 to 205, 1795 to 137, 1741 to 144, 1322 to 107, 890 to 117, 975 to 96, 1129 to 106)
        for ((d, s) in real) {
            assertTrue(s * 1_000L >= RideTiming.runMs(d.toDouble()) * RideTiming.GATE, "$d 米 $s 秒")
        }
        assertTrue(RideTiming.runMs(55_000.0) in 25 * 60_000L..45 * 60_000L, "市域长站距")
    }
}
