package io.github.kotoriinsky.tsuzuri.core.gesture

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FanDimTest {

    @Test
    fun `展开从亮到最暗且一路变暗`() {
        assertEquals(0f, FanDim.opening(0f, 300f), 0f)
        assertEquals(1f, FanDim.opening(300f, 300f), 0f)
        assertEquals(1f, FanDim.opening(900f, 300f), 0f)
        val steps = (0..10).map { FanDim.opening(it * 30f, 300f) }
        assertTrue(steps.zipWithNext().all { (a, b) -> b > a })
    }

    @Test
    fun `时长为零时直接最暗`() {
        assertEquals(1f, FanDim.opening(0f, 0f), 0f)
    }

    @Test
    fun `收起从当前程度接着走不跳变`() {
        assertEquals(0.4f, FanDim.closing(0.4f, 0f), 0f)
        assertEquals(0f, FanDim.closing(0.4f, 1f), 0f)
    }

    /** 120Hz、200ms 的收起，相邻两帧的亮度差不能超过一成。 */
    @Test
    fun `收起没有一帧跳变`() {
        val frames = (0..24).map { FanDim.closing(1f, it / 24f) }
        assertTrue(frames.zipWithNext().all { (a, b) -> a - b < 0.1f })
    }
}
