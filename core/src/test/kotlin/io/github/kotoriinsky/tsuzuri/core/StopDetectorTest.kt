package io.github.kotoriinsky.tsuzuri.core

import io.github.kotoriinsky.tsuzuri.core.SyntheticRide.Phase
import io.github.kotoriinsky.tsuzuri.core.SyntheticRide.Seg
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StopDetectorTest {

    private fun events(segs: List<Seg>): List<StopDetector.Event> {
        val d = StopDetector()
        return SyntheticRide.generate(segs).mapNotNull { d.feed(it.t, it.x, it.y, it.z) }
    }

    @Test
    fun `行驶 → 停站 35 秒 → 开动：一次停站一次开动，停站时间回填到安静开始`() {
        val segs = SyntheticRide.run(120_000) + Seg(Phase.QUIET, 35_000) + SyntheticRide.run(90_000)
        val ev = events(segs)
        val kinds = ev.map { it.kind }
        assertEquals(listOf(StopDetector.Kind.DEPART, StopDetector.Kind.STOP, StopDetector.Kind.DEPART), kinds)
        val stop = ev[1]
        // 真实停车时刻 120 s；窗口 2 s 带来的滞后应在几秒内
        assertTrue(stop.t in 120_000L..123_000L, "stop.t=${stop.t}")
        assertTrue(stop.detectedAt - stop.t >= 10_000L, "至少安静 10 秒才判定")
        assertTrue(ev[2].t in 155_000L..158_000L, "depart.t=${ev[2].t}")
    }

    @Test
    fun `区间短暂停车 5 秒不算停站`() {
        val segs = SyntheticRide.run(60_000) + Seg(Phase.QUIET, 5_000) + SyntheticRide.run(60_000)
        assertEquals(listOf(StopDetector.Kind.DEPART), events(segs).map { it.kind })
    }

    @Test
    fun `走路进站再站着等车：不算停站`() {
        val segs = listOf(Seg(Phase.WALK, 60_000), Seg(Phase.QUIET, 90_000))
        assertEquals(emptyList(), events(segs).map { it.kind })
    }

    @Test
    fun `开出不到 25 秒又停：不算一站（例如出站后临时停车）`() {
        val segs = listOf(Seg(Phase.TRAIN, 15_000), Seg(Phase.QUIET, 30_000))
        assertEquals(listOf(StopDetector.Kind.DEPART), events(segs).map { it.kind })
    }

    @Test
    fun `连续三站：三次停站`() {
        val segs = ArrayList<Seg>()
        repeat(3) {
            segs += SyntheticRide.run(110_000)
            segs += Seg(Phase.QUIET, 30_000)
        }
        val stops = events(segs).count { it.kind == StopDetector.Kind.STOP }
        assertEquals(3, stops)
    }
}
