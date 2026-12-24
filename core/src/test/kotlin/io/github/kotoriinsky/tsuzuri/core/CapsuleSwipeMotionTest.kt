package io.github.kotoriinsky.tsuzuri.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CapsuleSwipeMotionTest {

    @Test
    fun smallMoveStaysATap() {
        assertFalse(CapsuleSwipeMotion.isDrag(20f))
        assertFalse(CapsuleSwipeMotion.isDrag(-20f))
        assertTrue(CapsuleSwipeMotion.isDrag(21f))
        assertTrue(CapsuleSwipeMotion.isDrag(-21f))
    }

    @Test
    fun offsetFollowsFingerWithGrowingResistance() {
        val width = 400
        assertEquals(0f, CapsuleSwipeMotion.offset(0f, width))
        // 起手几乎贴手，拉满一个宽度时只走 40%。
        assertTrue(CapsuleSwipeMotion.offset(20f, width) > 18f)
        assertEquals(160f, CapsuleSwipeMotion.offset(400f, width), 0.01f)
        var last = 0f
        for (dx in 1..400) {
            val now = CapsuleSwipeMotion.offset(dx.toFloat(), width)
            assertTrue(now > last && now < dx, "dx=$dx offset=$now")
            last = now
        }
    }

    @Test
    fun leftAndRightAreSymmetric() {
        for (dx in listOf(5f, 60f, 230f)) {
            assertEquals(-CapsuleSwipeMotion.offset(dx, 300), CapsuleSwipeMotion.offset(-dx, 300))
            assertEquals(CapsuleSwipeMotion.alpha(dx, 300), CapsuleSwipeMotion.alpha(-dx, 300))
        }
        assertEquals(312f, CapsuleSwipeMotion.exitOffset(50f, 300, 12))
        assertEquals(-312f, CapsuleSwipeMotion.exitOffset(-50f, 300, 12))
    }

    @Test
    fun dismissesOnlyPastFortyPercent() {
        assertFalse(CapsuleSwipeMotion.shouldDismiss(120f, 300))
        assertTrue(CapsuleSwipeMotion.shouldDismiss(121f, 300))
        assertTrue(CapsuleSwipeMotion.shouldDismiss(-121f, 300))
    }

    @Test
    fun alphaStaysInRangeAndZeroWidthIsSafe() {
        for (dx in 0..2000 step 50) assertTrue(CapsuleSwipeMotion.alpha(dx.toFloat(), 200) in 0f..1f)
        assertEquals(0f, CapsuleSwipeMotion.offset(80f, 0))
        assertEquals(1f, CapsuleSwipeMotion.alpha(80f, 0))
        assertFalse(CapsuleSwipeMotion.shouldDismiss(80f, 0))
        assertTrue(abs(CapsuleSwipeMotion.exitOffset(0f, 200, 12)) == 0f)
    }
}
