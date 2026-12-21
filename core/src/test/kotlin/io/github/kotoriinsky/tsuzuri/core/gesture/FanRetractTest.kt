package io.github.kotoriinsky.tsuzuri.core.gesture

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FanRetractTest {

    /** 本机实测：呼出距离 244px、最内圈半径 857px、命中半径 84.5px。 */
    private fun fold(d: Float) = FanRetract.fold(d, triggerPx = 244f, innerReachPx = 772f)

    @Test
    fun freshlyOpenedFanIsNotFolding() {
        assertEquals(0f, fold(244f))
        assertEquals(0f, fold(900f))
    }

    @Test
    fun foldGrowsMonotonicallyBackToTheStart() {
        val folds = listOf(230f, 200f, 170f, 140f, 110f, 80f, 0f).map(::fold)
        assertEquals(folds.sorted(), folds)
        assertEquals(1f, folds.last())
        assertFalse(FanRetract.commits(fold(190f)))
        assertTrue(FanRetract.commits(fold(100f)))
    }

    @Test
    fun longTriggerDistanceNeverFoldsOverTheInnerRing() {
        // 呼出距离拉到 80% 屏宽（976px）时，最内圈图标附近不能算在收
        assertEquals(0f, FanRetract.fold(772f, triggerPx = 976f, innerReachPx = 772f))
        assertEquals(0f, FanRetract.fold(470f, triggerPx = 976f, innerReachPx = 772f))
    }

    @Test
    fun badInputMeansNoFold() {
        assertEquals(0f, FanRetract.fold(Float.NaN, 244f, 772f))
        assertEquals(0f, FanRetract.fold(10f, 0f, 772f))
        assertEquals(0f, FanRetract.fold(10f, 244f, -5f))
    }

    @Test
    fun outerRingLeavesFirstAndAllRingsFinishTogether() {
        for (rings in 1..3) for (r in 0 until rings) {
            assertEquals(0f, FanRetract.ringCollapse(0f, r, rings))
            assertEquals(1f, FanRetract.ringCollapse(1f, r, rings), 1e-4f)
        }
        assertTrue(FanRetract.ringCollapse(0.4f, 2, 3) > FanRetract.ringCollapse(0.4f, 0, 3))
    }

    @Test
    fun durationIsBounded() {
        assertEquals(200L, FanRetract.durationMs(200f, 0f, 1f, 100f))
        assertEquals(80L, FanRetract.durationMs(200f, 0.95f, 1f, 100f))
        assertEquals(400L, FanRetract.durationMs(200f, 0f, 1f, 1f))
        assertEquals(200L, FanRetract.durationMs(200f, 0f, 1f, Float.NaN))
    }
}
