package io.github.kotoriinsky.tsuzuri.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 开关门台阶的数值取自 2026-12-22 实录的量级（开门掉 0.25、关门弹回 0.25 hPa）。 */
class DoorStepDetectorTest {

    private fun feed(n: Int, p: (Int) -> Double): List<DoorStepDetector.Step> {
        val d = DoorStepDetector()
        return (0 until n).mapNotNull { d.feed(it * 1_000L, p(it)) }
    }

    /** 平坦段里的采样抖动。 */
    private fun jitter(i: Int) = if (i % 2 == 0) 0.01 else -0.01

    @Test
    fun `停站：开门掉下去、关门弹回来，各认一次，时刻准到两秒`() {
        val steps = feed(80) { i -> 1027.0 + jitter(i) + if (i in 30 until 52) -0.25 else 0.0 }
        assertEquals(listOf(DoorStepDetector.Kind.OPEN, DoorStepDetector.Kind.CLOSE), steps.map { it.kind })
        assertTrue(steps[0].t in 29_000L..31_000L, steps.toString())
        assertTrue(steps[1].t in 51_000L..53_000L, steps.toString())
        assertEquals(1026.75, steps[0].level, 0.02)
    }

    @Test
    fun `扶梯缓慢上下、隧道里大幅起伏都不是开关门`() {
        assertTrue(feed(120) { 1027.0 - it * 0.03 }.isEmpty())
        assertTrue(feed(120) { 1027.0 + it * 0.03 }.isEmpty())
        assertTrue(feed(120) { 1027.0 + 1.4 * kotlin.math.sin(it / 2.0) }.isEmpty())
    }

    @Test
    fun `进站冲高再回落不是开门，之后真开门才认`() {
        // 12-22 九龙湖：先冲高 1 hPa 再回落 0.3，二十几秒后才真正开门
        val steps = feed(60) { i ->
            when {
                i < 14 -> 1027.0 + i * 0.075
                i < 18 -> 1028.0
                i < 42 -> 1027.7 + jitter(i)
                else -> 1027.45 + jitter(i)
            }
        }
        assertEquals(listOf(DoorStepDetector.Kind.OPEN), steps.map { it.kind }, steps.toString())
        assertTrue(steps.single().t in 41_000L..43_000L, steps.toString())
    }

    @Test
    fun `采样断档不拼接前后气压`() {
        val d = DoorStepDetector()
        for (i in 0 until 20) d.feed(i * 1_000L, 1027.0)
        d.clearWindow()
        val after = (0 until 12).mapNotNull { d.feed(60_000L + it * 1_000L, 1026.75) }
        assertTrue(after.isEmpty(), after.toString())
    }
}
