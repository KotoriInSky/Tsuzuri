package io.github.kotoriinsky.tsuzuri.core.gesture

import io.github.kotoriinsky.tsuzuri.core.gesture.FanArmPolicy.Verdict
import kotlin.test.Test
import kotlin.test.assertEquals

/** 数值按本机（密度 3.25）：2dp=6.5px、1dp=3.25px、10dp=32.5px、4×slop=104px。 */
class FanArmPolicyTest {

    private fun judge(inward: Float, upward: Float) = FanArmPolicy.judge(
        inward, upward,
        slopPx2 = 6.5f * 6.5f,
        minInwardPx = 3.25f,
        settlePx2 = 32.5f * 32.5f,
        strictPx2 = 104f * 104f,
    )

    /** 逐点喂一条轨迹，返回第一个非 WAIT 的结论。 */
    private fun run(vararg points: Pair<Float, Float>): Verdict =
        points.map { (i, u) -> judge(i, u) }.firstOrNull { it != Verdict.WAIT } ?: Verdict.WAIT

    @Test
    fun diagonalIsTakenAsSoonAsItLeavesTheNoise() {
        assertEquals(Verdict.WAIT, judge(3f, 3f))
        assertEquals(Verdict.TAKE, judge(6f, 6f))
    }

    @Test
    fun flatOrDownwardJitterAtTheStartDoesNotKillTheGesture() {
        assertEquals(Verdict.TAKE, run(8f to 1f, 14f to 4f, 24f to 14f))
        assertEquals(Verdict.TAKE, run(6f to -5f, 10f to 0f, 18f to 12f))
    }

    @Test
    fun flatSwipeIsStillRejectedOnceItSettles() {
        assertEquals(Verdict.REJECT, run(8f to 0f, 20f to 1f, 40f to 3f))
    }

    @Test
    fun straightUpGoesHome() {
        assertEquals(Verdict.WAIT, run(0f to 10f, 1f to 40f, 2f to 90f))
        assertEquals(Verdict.REJECT, run(0f to 10f, 1f to 40f, 2f to 110f))
        // 朝内刚过地板、仰角仍超上界：立刻放手，不等它蹭进锥里
        assertEquals(Verdict.REJECT, judge(4f, 60f))
    }

    @Test
    fun outwardSwipeIsNeverTaken() {
        assertEquals(Verdict.REJECT, run(-10f to 10f, -40f to 40f, -90f to 90f))
    }
}
