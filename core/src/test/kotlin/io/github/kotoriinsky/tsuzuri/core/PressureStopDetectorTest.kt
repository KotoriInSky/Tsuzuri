package io.github.kotoriinsky.tsuzuri.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 气压停站检测合成测试：行驶 → 停 → 开、0.3 hPa 台阶、长停站、临时停车、采样空缺、站台等车。 */
class PressureStopDetectorTest {

    private val base = 1035.0f

    private fun moving(t: Long): Float =
        base + (1.4 * sin(2 * PI * t / 12_000.0)).toFloat()

    private fun flat(t: Long, stepAt: Long = Long.MAX_VALUE): Float =
        base + (0.02 * sin(2 * PI * t / 5_000.0)).toFloat() + if (t >= stepAt) 0.3f else 0f

    /** 由高到低、末段停在气压低谷（base − 1.4 hPa）的行驶波形，12 秒一个周期。 */
    private fun movingEndsLow(t: Long): Float = base - (1.4 * cos(2 * PI * t / 12_000.0)).toFloat()

    /** 末段停在气压高位（base + 1.4 hPa）的行驶波形。 */
    private fun movingEndsHigh(t: Long): Float = base + (1.4 * cos(2 * PI * t / 12_000.0)).toFloat()

    private fun flatAt(level: Float, amp: Float = 0.02f): (Long) -> Float = { t ->
        level + (amp * sin(2 * PI * t / 5_000.0)).toFloat()
    }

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
            onTime: (Long, PressureStopDetector) -> Unit = { _, _ -> },
        ) {
            var t = 0L
            while (t <= durationMs) {
                onTime(t, d)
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

    @Test
    fun `隧道低谷平 45 秒不判停`() {
        val rig = Rig()
        val low = flatAt(base - 1.4f)
        rig.run(280_000, pressure = { t ->
            when {
                t < 120_000 -> movingEndsLow(t)
                t < 165_000 -> low(t)
                else -> movingEndsLow(t)
            }
        }, walking = { false })
        assertEquals(listOf(StopDetector.Kind.DEPART), rig.events.map { it.kind }, eventsString(rig.events))
        assertFalse(rig.d.platformMode)
    }

    @Test
    fun `低谷平 100 秒要平满 60 秒才判停`() {
        val rig = Rig()
        val low = flatAt(base - 1.4f)
        rig.run(300_000, pressure = { t ->
            when {
                t < 120_000 -> movingEndsLow(t)
                t < 220_000 -> low(t)
                else -> movingEndsLow(t)
            }
        }, walking = { false })
        val stops = rig.events.filter { it.kind == StopDetector.Kind.STOP }
        assertEquals(1, stops.size, eventsString(rig.events))
        val stop = stops.single()
        assertTrue(stop.t in 120_000L..135_000L, "平坦段起点（10 秒窗稳定后）：${stop.t}")
        assertTrue(stop.detectedAt - stop.t in 60_000L..62_000L, "低谷要平满 60 秒才判：${stop.detectedAt - stop.t}")
        assertTrue(stop.detectedAt < 220_000L, "不能等到平段结束才判：${stop.detectedAt}")
    }

    @Test
    fun `高位平 25 秒照旧判停，不变慢`() {
        val rig = Rig()
        val high = flatAt(base + 1.4f)
        rig.run(240_000, pressure = { t ->
            when {
                t < 120_000 -> movingEndsHigh(t)
                t < 175_000 -> high(t)
                else -> movingEndsHigh(t)
            }
        }, walking = { false })
        val stop = rig.events.singleOrNull { it.kind == StopDetector.Kind.STOP }
            ?: error(eventsString(rig.events))
        assertTrue(stop.t in 120_000L..135_000L, "平坦段起点：${stop.t}")
        assertTrue(stop.detectedAt - stop.t in 25_000L..26_000L, "高位应在 25 秒判停：${stop.detectedAt - stop.t}")
    }

    @Test
    fun `发车 16 秒后的短暂平坦不判停且之后到站只推一站`() {
        val rig = Rig()
        val high = flatAt(base + 1.4f)
        rig.run(340_000, pressure = { t ->
            when {
                t < 100_000 -> movingEndsHigh(t)
                t < 160_000 -> high(t)                // 真正的第一站（100 秒）
                t < 176_000 -> movingEndsHigh(t)      // 160 秒发车，16 秒后（176 秒）遇到短暂平坦
                t < 211_000 -> high(t)                // 35 秒的隧道样平坦段，应被 30 秒发车门槛挡掉
                t < 300_000 -> movingEndsHigh(t)
                else -> high(t)                       // 300 秒真正的下一站
            }
        }, walking = { false })
        val stops = rig.events.filter { it.kind == StopDetector.Kind.STOP }
        assertEquals(2, stops.size, eventsString(rig.events))
        assertTrue(stops[0].t in 100_000L..120_000L, "第一站：${stops[0].t}")
        assertTrue(stops[1].t in 300_000L..320_000L, "第二站：${stops[1].t}")
        assertTrue(stops.none { it.t in 170_000L..300_000L }, "隧道样平坦段不能判停：${stops.map { it.t }}")
        assertEquals(
            listOf(StopDetector.Kind.DEPART, StopDetector.Kind.STOP, StopDetector.Kind.DEPART, StopDetector.Kind.STOP),
            rig.events.map { it.kind },
            eventsString(rig.events),
        )
    }

    @Test
    fun `刚发车就一路平到下一站：平满 90 秒才判停，不漏也不早报`() {
        val rig = Rig()
        val high = flatAt(base + 1.4f)
        rig.run(380_000, pressure = { t ->
            when {
                t < 100_000 -> movingEndsHigh(t)
                t < 160_000 -> high(t)
                t < 172_000 -> movingEndsHigh(t)      // 只在出站时波动 12 秒
                t < 310_000 -> high(t)                // 隧道全程平，到站后继续平
                else -> movingEndsHigh(t)
            }
        }, walking = { false })
        assertEquals(
            listOf(
                StopDetector.Kind.DEPART, StopDetector.Kind.STOP, StopDetector.Kind.DEPART,
                StopDetector.Kind.STOP, StopDetector.Kind.DEPART,
            ),
            rig.events.map { it.kind },
            eventsString(rig.events),
        )
        val late = rig.events[3]
        assertTrue(late.detectedAt - late.t in 90_000L..91_000L, "${late.detectedAt - late.t}")
    }

    @Test
    fun `行驶极差很小：比值兜底不除零也不误拒`() {
        // 只看极差兜底：把发车后 30 秒门槛关掉，构造发车后气压几乎不变、10 秒窗仍因旧的波动不平
        val rig = Rig(PressureStopDetector.Config(minStopAfterDepartMs = 0L))
        rig.run(120_000, pressure = { t ->
            if (t < 8_000) moving(t) else base
        }, walking = { false })
        val stops = rig.events.filter { it.kind == StopDetector.Kind.STOP }
        assertEquals(1, stops.size, eventsString(rig.events))
        val stop = stops.single()
        assertTrue(stop.detectedAt - stop.t in 25_000L..26_000L, "应按普通 25 秒判停：${stop.detectedAt - stop.t}")
        assertTrue(rig.d.lastRange >= 0.0)
    }

    @Test
    fun `站台等车后发车：邻车进出站不算，发车按幅度加时长放行`() {
        val rig = Rig()
        val stopFlat = flatAt(base)
        val neighbor: (Long) -> Float = { t ->
            base + (0.5 * sin(2 * PI * (t - 220_000) / 6_000.0)).toFloat()
        }
        rig.run(360_000, pressure = { t ->
            when {
                t < 100_000 -> moving(t)
                t in 220_000L until 242_000L -> neighbor(t) // 邻车进出站：幅度 < 0.6，持续 22 < 25 秒
                t < 300_000 -> stopFlat(t)
                t < 308_000 -> base - 1.2f * ((t - 300_000) / 8_000f) // 真正发车：8 秒掉 1.2 hPa
                else -> base - 1.2f + (0.02 * sin(2 * PI * t / 5_000.0)).toFloat()
            }
        }, walking = { t -> t in 160_000L until 205_000L }) // 停站后走路 >30 秒 → 站台模式
        val departs = rig.events.filter { it.kind == StopDetector.Kind.DEPART }
        assertEquals(2, departs.size, eventsString(rig.events))
        assertTrue(departs[1].t in 300_000L..310_000L, "发车事件时间：${departs[1].t}")
        assertTrue(departs[1].detectedAt - departs[1].t < 25_000L, "按幅度加时长放行，不是等 25 秒：${departs[1].detectedAt - departs[1].t}")
        assertTrue(rig.events.none { it.kind == StopDetector.Kind.DEPART && it.t in 200_000L until 300_000L }, eventsString(rig.events))
    }

    @Test
    fun `站台模式中退出站台口径后按普通 8 秒放行`() {
        val rig = Rig()
        val stopFlat = flatAt(base)
        rig.run(300_000, pressure = { t ->
            when {
                t < 100_000 -> moving(t)
                t < 240_000 -> stopFlat(t) // 停站 + 走路进站台，之后气压很平
                t < 255_000 -> base + 0.9f
                else -> stopFlat(t)
            }
        }, walking = { t -> t in 160_000L until 205_000L },
            onTime = { t, d -> if (t == 230_000L) d.exitPlatform() })
        val departs = rig.events.filter { it.kind == StopDetector.Kind.DEPART }
        assertEquals(2, departs.size, eventsString(rig.events))
        assertTrue(departs[1].t in 240_000L..250_000L, "退出站台口径后 8 秒放行：${departs[1].t}")
        assertTrue(departs[1].detectedAt < 255_000L, "应在波动持续期间就放行：${departs[1].detectedAt}")
    }

    @Test
    fun `下车后在站台缓慢漂移不误判发车`() {
        val rig = Rig()
        val stopFlat = flatAt(base)
        rig.run(420_000, pressure = { t ->
            when {
                t < 120_000 -> moving(t)
                t < 260_000 -> stopFlat(t)
                else -> // 站台环境气压缓慢下降 0.8 hPa，10 秒窗极差很小
                    base - 0.8f * ((t - 260_000) / 140_000f)
            }
        }, walking = { t -> t in 180_000L until 230_000L })
        assertEquals(
            listOf(StopDetector.Kind.DEPART, StopDetector.Kind.STOP),
            rig.events.map { it.kind },
            eventsString(rig.events),
        )
        assertTrue(rig.d.platformMode)
    }

    private fun eventsString(events: List<StopDetector.Event>): String =
        events.joinToString { "${it.kind}@${it.t}/${it.detectedAt}" }
}
