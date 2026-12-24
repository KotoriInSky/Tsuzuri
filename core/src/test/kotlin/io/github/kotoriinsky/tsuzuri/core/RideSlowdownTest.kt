package io.github.kotoriinsky.tsuzuri.core

import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 减速即提示「即将到站」、误判撤回、在不在车上。时间轴单位都是秒。 */
class RideSlowdownTest {

    /** 折线气压：(秒, hPa)。 */
    private fun line(vararg pts: Pair<Int, Double>): (Int) -> Double = { s ->
        val i = pts.indexOfLast { it.first <= s }.coerceIn(0, pts.size - 2)
        val (a, b) = pts[i] to pts[i + 1]
        a.second + (b.second - a.second) * ((s - a.first).toDouble() / (b.first - a.first)).coerceIn(0.0, 1.0)
    }

    private fun firstSlowing(hpa: (Int) -> Double, until: Int): Int? {
        val d = SlowdownDetector()
        return (0 until until).firstOrNull { d.feed(it * 1_000L, hpa(it)); d.slowing }
    }

    @Test
    fun `隧道低压持续回升：几秒内认出减速，不必等气压走平`() {
        // 60 秒跌到谷底，80 秒开始减速，110 秒才平
        val at = assertNotNull(firstSlowing(line(0 to 1027.0, 60 to 1025.0, 80 to 1025.0, 110 to 1026.8, 140 to 1026.8), 140))
        assertTrue(at in 85..100, "$at")
    }

    @Test
    fun `通风井：冲过本段最高值又掉回去，不算减速`() {
        val shaft = line(0 to 1027.0, 60 to 1026.0, 63 to 1027.4, 70 to 1027.2, 73 to 1025.9, 140 to 1025.9)
        assertEquals(null, firstSlowing(shaft, 140))
    }

    @Test
    fun `没到高点就掉回去：先认了也要撤回`() {
        val d = SlowdownDetector()
        val hpa = line(0 to 1027.0, 60 to 1025.0, 66 to 1026.2, 72 to 1026.2, 76 to 1025.1, 140 to 1025.1)
        val seen = (0 until 140).map { d.feed(it * 1_000L, hpa(it)); d.slowing }
        assertTrue(seen[71])
        assertFalse(seen[80])
        assertFalse(seen.last())
    }

    private fun tunnel(s: Int) = 1024.9 + 0.5 * sin(2 * PI * s / 8.0)

    /** 卡子门 115 秒关门，下一站大明路 220 秒开门；[leg] 是关门后到开门前的气压。 */
    private fun hpa(s: Int, leg: (Int) -> Double): Float {
        val j = if (s % 2 == 0) 0.01 else -0.01
        return when {
            s < 65 -> tunnel(s)
            s in 65..89 -> 1027.0 + j
            s in 90..115 || s in 220..245 -> 1026.75 + j
            s <= 127 -> 1027.0 + j
            s < 220 -> leg(s) + j
            else -> 1027.0 + j
        }.toFloat()
    }

    private fun ride(eng: RideEngine, from: Int, to: Int, walking: Boolean = false, hpa: (Int) -> Float): List<RideEngine.Output> {
        val out = ArrayList<RideEngine.Output>()
        for (s in from until to) {
            val t = s * 1_000L
            eng.onPressure(t, hpa(s))?.let { out += it }
            for (k in 0 until 10) {
                val shake = if (walking) (2.5 * sin(2 * PI * (t + k * 100L) / 400.0)).toFloat() else 0f
                eng.onAccel(t + k * 100L, shake, 0f, 9.81f + shake)
            }
        }
        return out
    }

    private fun toKazimen(): RideEngine {
        val eng = RideEngine(RideTrackerTest.routes)
        eng.onStation(0, "雨花门站", "nanjing")
        ride(eng, 0, 60) { s -> hpa(s) { 0.0 } }
        eng.onStation(60_000, "卡子门站", "nanjing")
        return eng
    }

    @Test
    fun `一减速就说即将到站，比气压走平早`() {
        val eng = toKazimen()
        // 180 秒开始减速，215 秒才平
        val out = ride(eng, 60, 222) { s -> hpa(s, line(127 to 1027.0, 160 to 1024.6, 180 to 1024.6, 215 to 1026.9, 220 to 1027.0)) }
        val near = out.first { it.capsule?.title == "即将到站 大明路站" }
        assertTrue(near.t / 1000 in 185..200, near.toString())
    }

    @Test
    fun `减速是误判：改回下一站，真减速再说`() {
        val eng = toKazimen()
        val leg = line(
            127 to 1027.0, 150 to 1024.6, 168 to 1024.6, 172 to 1025.8, 183 to 1025.8, 186 to 1024.6, 188 to 1024.6, 202 to 1027.0, 220 to 1027.0,
        )
        val out = ride(eng, 60, 235) { s -> hpa(s, leg) }
        assertEquals(
            listOf("下一站 大明路站", "即将到站 大明路站", "下一站 大明路站", "即将到站 大明路站", "到站 大明路站"),
            out.filter { it.t >= 116_000 }.mapNotNull { it.capsule?.title }.fold(ArrayList<String>()) { a, s -> if (a.lastOrNull() != s) a += s; a },
        )
    }

    @Test
    fun `在车上：开走后算，下车走动就不算`() {
        val eng = toKazimen()
        assertTrue(eng.onTrain(60_000), "刚从雨花门开出来")
        ride(eng, 60, 100) { s -> hpa(s) { 0.0 } }
        assertTrue(eng.onTrain(100_000), "停在卡子门，人还坐着")
        ride(eng, 100, 160, walking = true) { 1026.75f }
        assertFalse(eng.onTrain(160_000), "在站台走了一分钟")
    }

    @Test
    fun `在车上：没坐过车、停了很久都不算`() {
        val fresh = RideEngine(RideTrackerTest.routes)
        fresh.onStation(0, "雨花门站", "nanjing")
        ride(fresh, 0, 30) { 1027.0f }
        assertFalse(fresh.onTrain(30_000))
        val eng = toKazimen()
        ride(eng, 60, 100) { s -> hpa(s) { 0.0 } }
        assertFalse(eng.onTrain(100_000 + 5 * 60_000L), "停站不会停五分钟")
    }

    @Test
    fun `漏判开动后报到前方站：下一次停就是那一站`() {
        val eng = toKazimen()
        // 停在卡子门后气压一直没大动，开动没判出来
        ride(eng, 60, 200) { s -> if (s < 116) hpa(s) { 0.0 } else (1026.75 + if (s % 2 == 0) 0.01 else -0.01).toFloat() }
        assertTrue(eng.tracker.display().atStation)
        eng.onStation(200_000, "大明路站", "nanjing")
        assertTrue(eng.tracker.awaitingStop)
        // 之后途中的波动不会再被当成从大明路开走
        val out = ride(eng, 200, 300) { s -> if (s < 240) tunnel(s).toFloat() else 1027.0f }
        assertEquals("到站 大明路站", out.first { it.kind == "stop" }.capsule?.title, out.toString())
    }
}
