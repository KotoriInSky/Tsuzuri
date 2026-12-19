package io.github.kotoriinsky.tsuzuri.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** RideEngine / RideReplay 接入气压检测：喂 P 行能出停站，没有 P 行仍走旧加速度检测器。 */
class RideEnginePressureTest {

    private val base = 1035.0f

    @Test
    fun `回放喂 P 行：行驶→停→开能输出停站和开动`() {
        val head = RideRecord.header(1_797_600_000_000L, 0L, "Asia/Shanghai")
        val lines = ArrayList<String>()
        lines += head
        var t = 0L
        while (t <= 270_000L) {
            if (t % 1_000L == 0L) {
                val hpa = when {
                    t < 120_000L -> base + (1.4 * sin(2 * PI * t / 12_000.0)).toFloat()
                    t < 180_000L -> base
                    else -> base + (1.4 * sin(2 * PI * t / 12_000.0)).toFloat()
                }
                lines += RideRecord.pressure(t, hpa)
            }
            if (t % 100L == 0L) lines += RideRecord.accel(t, 0f, 0f, 9.81f)
            t += 100L
        }
        val res = RideReplay.run(lines.asSequence(), RideTrackerTest.routes, "nanjing")
        assertTrue(res.outputs.any { it.kind == "stop" }, res.text)
        assertTrue(res.outputs.any { it.kind == "depart" }, res.text)
    }

    @Test
    fun `站台模式中收到前方站报站退出站台模式`() {
        val eng = RideEngine(RideTrackerTest.routes)
        eng.onStation(0, "雨花门站", "nanjing")
        var t = 0L
        while (t <= 220_000L) {
            if (t % 1_000L == 0L) {
                val hpa = if (t < 100_000L) base + (1.4 * sin(2 * PI * t / 12_000.0)).toFloat() else base
                eng.onPressure(t, hpa)
            }
            val walking = t in 160_000L until 210_000L
            if (walking) {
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
        assertTrue(eng.pressureDetector.platformMode, "停站后走路 30 秒以上应先进入站台模式")
        // 报当前推算站（卡子门）不算前方站，不退出
        eng.onStation(230_000, "卡子门站", "nanjing")
        assertTrue(eng.pressureDetector.platformMode, "报当前推算站不应退出站台模式")
        // 报前方站（大明路）：人已经在车上
        eng.onStation(240_000, "大明路站", "nanjing")
        assertFalse(eng.pressureDetector.platformMode, "收到前方站报站后应退出站台模式")
    }

    @Test
    fun `没有 P 行时退回旧加速度检测器`() {
        val segs = SyntheticRide.run(120_000) +
            SyntheticRide.Seg(SyntheticRide.Phase.QUIET, 35_000) +
            SyntheticRide.run(90_000)
        val lines = ArrayList<String>()
        lines += RideRecord.header(1_797_600_000_000L, 0L, "Asia/Shanghai")
        for (s in SyntheticRide.generate(segs)) lines += RideRecord.accel(s.t, s.x, s.y, s.z)
        val res = RideReplay.run(lines.asSequence(), RideTrackerTest.routes, "nanjing")
        assertEquals(
            listOf("depart", "stop", "depart"),
            res.outputs.map { it.kind },
            res.text,
        )
    }
}
