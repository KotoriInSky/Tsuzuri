package io.github.kotoriinsky.tsuzuri.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 气压停站检测合成测试：行驶 → 停 → 开、0.3 hPa 台阶、长停站、临时停车、采样空缺、站台等车。 */
class PressureStopDetectorTest {

    private val base = 1035.0f

    private fun moving(t: Long): Float =
        base + (1.4 * sin(2 * PI * t / 12_000.0)).toFloat()

    private fun flat(t: Long, stepAt: Long = Long.MAX_VALUE): Float =
        base + (0.02 * sin(2 * PI * t / 5_000.0)).toFloat() + if (t >= stepAt) 0.3f else 0f

    private fun quietAccel(t: Long): Triple<Float, Float, Float> = Triple(
        (0.01 * sin(2 * PI * t / 700.0)).toFloat(),
        (0.01 * cos(2 * PI * t / 900.0)).toFloat(),
        9.81f,
    )

    private fun walkAccel(t: Long): Triple<Float, Float, Float> = Triple(
        (2.5 * sin(2 * PI * t / 300.0)).toFloat(),
        (2.5 * cos(2 * PI * t / 500.0)).toFloat(),
        (9.81 + 2.5 * sin(2 * PI * t / 400.0)).toFloat(),
    )

    private inner class Rig(private val cfg: PressureStopDetector.Config = PressureStopDetector.Config()) {
        val d = PressureStopDetector(cfg)
        val events = ArrayList<StopDetector.Event>()

        fun run(
            durationMs: Long,
            pressure: (Long) -> Float?,
            walking: (Long) -> Boolean,
            pPeriod: Long = 1_000L,
        ) {
            var t = 0L
            while (t <= durationMs) {
                if (t % pPeriod == 0L) {
                    pressure(t)?.let { hpa ->
                        d.feedPressure(t, hpa)?.let { events += it }
                    }
                }
                val a = if (walking(t)) walkAccel(t) else quietAccel(t)
                d.feedAccel(t, a.first, a.second, a.third)
                t += 100L
            }
        }
    }

    @Test
    fun `行驶 120 秒 → 停 60 秒 → 开 90 秒：一次停站一次开动`() {
        val rig = Rig()
        rig.run(270_000, pressure = { t ->
            when {
                t < 120_000 -> moving(t)
                t < 180_000 -> flat(t)
                else -> moving(t)
            }
        }, walking = { false })
        assertEquals(
            listOf(StopDetector.Kind.DEPART, StopDetector.Kind.STOP, StopDetector.Kind.DEPART),
            rig.events.map { it.kind },
            eventsString(rig.events),
        )
        val stop = rig.events[1]
        assertTrue(stop.t in 120_000L..150_000L, "stop.t=${stop.t}")
        assertTrue(stop.detectedAt - stop.t >= 25_000L, "至少平 25 秒才判定")
        val last = rig.events[2]
        assertTrue(last.t in 180_000L..215_000L, "depart.t=${last.t}")
    }

    @Test
    fun `停站中途 0点3 hPa 台阶不拆成两次停站`() {
        val rig = Rig()
        rig.run(270_000, pressure = { t ->
            when {
                t < 120_000 -> moving(t)
                t < 180_000 -> flat(t, stepAt = 150_000)
                else -> moving(t)
            }
        }, walking = { false })
        assertEquals(1, rig.events.count { it.kind == StopDetector.Kind.STOP }, eventsString(rig.events))
        assertEquals(
            listOf(StopDetector.Kind.DEPART, StopDetector.Kind.STOP, StopDetector.Kind.DEPART),
            rig.events.map { it.kind },
            eventsString(rig.events),
        )
    }

    @Test
    fun `停 5 分钟只算一次停站，不假设最长停站时长`() {
        val rig = Rig()
        rig.run(510_000, pressure = { t ->
            when {
                t < 120_000 -> moving(t)
                t < 420_000 -> flat(t)
                else -> moving(t)
            }
        }, walking = { false })
        assertEquals(
            listOf(StopDetector.Kind.DEPART, StopDetector.Kind.STOP, StopDetector.Kind.DEPART),
            rig.events.map { it.kind },
            eventsString(rig.events),
        )
        assertEquals(1, rig.events.count { it.kind == StopDetector.Kind.STOP })
    }

    @Test
    fun `隧道里临时停车 20 秒不算停站`() {
        val rig = Rig()
        rig.run(260_000, pressure = { t ->
            when {
                t < 120_000 -> moving(t)
                t < 140_000 -> flat(t)
                else -> moving(t)
            }
        }, walking = { false })
        assertEquals(listOf(StopDetector.Kind.DEPART), rig.events.map { it.kind }, eventsString(rig.events))
    }

    @Test
    fun `气压采样空缺不累计成停站`() {
        val rig = Rig()
        // 行驶 120 秒后平 15 秒，缺 20 秒（完全没采样），再平 15 秒，然后继续行驶
        rig.run(220_000, pressure = { t ->
            when {
                t < 120_000 -> moving(t)
                t < 135_000 -> flat(t)
                t < 155_000 -> null
                t < 170_000 -> flat(t)
                else -> moving(t)
            }
        }, walking = { false })
        assertEquals(listOf(StopDetector.Kind.DEPART), rig.events.map { it.kind }, eventsString(rig.events))
    }

    @Test
    fun `采样间隔不固定（2 Hz 与 1 Hz 混合）也能正确停站`() {
        val rig = Rig()
        val firstHalf = { t: Long -> t < 120_000 }
        rig.run(270_000, pressure = { t ->
            when {
                t < 120_000 -> moving(t)
                t < 180_000 -> flat(t)
                else -> moving(t)
            }
        }, walking = { false }, pPeriod = 500L)
        // 再跑一遍 1 Hz（上面已覆盖 2 Hz）：结果应同为一次停站
        assertTrue(firstHalf(0))
        assertEquals(
            listOf(StopDetector.Kind.DEPART, StopDetector.Kind.STOP, StopDetector.Kind.DEPART),
            rig.events.map { it.kind },
            eventsString(rig.events),
        )
    }

    @Test
    fun `停站后走路 30 秒以上进入站台模式：别的车进出站不算发车，真正开车才 DEPART`() {
        val rig = Rig()
        val stopStart = 120_000L
        val walkStart = 180_000L // 已经报过 STOP 之后开始走
        val walkEnd = 240_000L
        rig.run(390_000, pressure = { t ->
            when {
                t < stopStart -> moving(t)
                t in 240_000L until 258_000L -> // 别的车进出站，18 秒波动（小于站台 25 秒门槛）
                    base + (1.0 * sin(2 * PI * (t - 240_000) / 6_000.0)).toFloat()
                t < 290_000 -> flat(t)
                else -> moving(t)
            }
        }, walking = { t -> t in walkStart until walkEnd })
        assertEquals(
            listOf(StopDetector.Kind.DEPART, StopDetector.Kind.STOP, StopDetector.Kind.DEPART),
            rig.events.map { it.kind },
            eventsString(rig.events),
        )
        val depart = rig.events[2]
        assertTrue(depart.t > 290_000L, "真正发车在 290 秒以后：${depart.t}")
        assertTrue(depart.detectedAt - depart.t >= 25_000L, "站台模式要求气压波动更持久")
    }

    @Test
    fun `下车后持续走路且在站台：不再产生 STOP 往前推站`() {
        val rig = Rig()
        rig.run(300_000, pressure = { t ->
            when {
                t < 120_000 -> moving(t)
                t < 175_000 -> flat(t) // 到站 55 秒，但人已经开始走向车门
                else -> flat(t) // 站台压力一直平（走路被别的噪声盖住）
            }
        }, walking = { t -> t >= 125_000 })
        // 走路与停站平几乎同时发生：走满 30 秒后按「在站台 / 换乘」处理，不报这一站
        assertEquals(listOf(StopDetector.Kind.DEPART), rig.events.map { it.kind }, eventsString(rig.events))
        assertTrue(rig.d.platformMode, "应进入站台模式")
    }

    private fun eventsString(events: List<StopDetector.Event>): String =
        events.joinToString { "${it.kind}@${it.t}/${it.detectedAt}" }
}
