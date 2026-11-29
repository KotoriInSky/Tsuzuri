package io.github.kotoriinsky.tsuzuri.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CapsuleCollapseMotionTest {

    @Test
    fun collapseSpringSettlesQuicklyWithoutWildOvershoot() {
        var state = CapsuleCollapseMotion.SpringState(position = 0f, velocity = 0f)
        val dt = 1f / 120f
        var maxPos = 0f
        var settledAt = -1f
        for (frame in 1..120) {
            state = CapsuleCollapseMotion.stepSpring(
                position = state.position,
                velocity = state.velocity,
                target = 1f,
                dampingRatio = CapsuleCollapseMotion.COLLAPSE_DAMPING,
                responseSec = CapsuleCollapseMotion.COLLAPSE_RESPONSE_SEC,
                dtSec = dt,
            )
            if (state.position > maxPos) maxPos = state.position
            if (settledAt < 0f && CapsuleCollapseMotion.isSpringSettled(state, 1f)) {
                settledAt = frame * dt
            }
        }
        assertTrue(settledAt in 0.15f..0.45f, "收缩弹簧应在 150~450ms 内落稳，实际=${settledAt}s")
        assertTrue(maxPos <= 1.01f, "收缩不应出现明显反向过冲，实际 maxPos=$maxPos")
        assertTrue(abs(state.position - 1f) < 0.001f)
    }

    @Test
    fun expandSpringHasSubtleOvershootAndSettlesSmoothly() {
        var state = CapsuleCollapseMotion.SpringState(position = 1f, velocity = 0f)
        val dt = 1f / 120f
        var minPos = 1f
        var posAt60ms = 1f
        var settledAt = -1f
        for (frame in 1..140) {
            state = CapsuleCollapseMotion.stepSpring(
                position = state.position,
                velocity = state.velocity,
                target = 0f,
                dampingRatio = CapsuleCollapseMotion.EXPAND_DAMPING,
                responseSec = CapsuleCollapseMotion.EXPAND_RESPONSE_SEC,
                dtSec = dt,
            )
            if (state.position < minPos) minPos = state.position
            if (frame == 7) posAt60ms = state.position // ~58ms
            if (settledAt < 0f && CapsuleCollapseMotion.isSpringSettled(state, 0f)) {
                settledAt = frame * dt
            }
        }
        assertTrue(posAt60ms < 0.65f, "展开前 60ms 应已撑开可观宽度，实际 progress=$posAt60ms")
        assertTrue(minPos in -0.04f..-0.005f, "展开应有克制的约 1%~3% 弹性过冲，实际 minPos=$minPos")
        assertTrue(settledAt in 0.22f..0.55f, "展开弹簧应在 220~550ms 内落稳，实际=${settledAt}s")
    }

    @Test
    fun textFadesOutFastOnCollapseAndAppearsSnappilyAfterExpandDelay() {
        // 收缩：80ms 内文字彻底淡出，并收向图标
        val midCollapse = CapsuleCollapseMotion.evalText(
            collapsing = true,
            elapsedSec = 0.040f,
            startAlpha = 1f,
            startShift = 0f,
        )
        assertTrue(midCollapse.alpha in 0.05f..0.35f, "40ms 时 easeOut 应已大幅淡出，实际=${midCollapse.alpha}")
        assertFalse(midCollapse.done)

        val endCollapse = CapsuleCollapseMotion.evalText(
            collapsing = true,
            elapsedSec = CapsuleCollapseMotion.COLLAPSE_TEXT_DURATION_SEC,
            startAlpha = 1f,
            startShift = 0f,
        )
        assertEquals(0f, endCollapse.alpha)
        assertEquals(1f, endCollapse.shiftFactor)
        assertTrue(endCollapse.done)

        // 展开：前 45ms 保持隐藏等待胶囊先撑开，之后 115ms 快速淡入
        val beforeDelay = CapsuleCollapseMotion.evalText(
            collapsing = false,
            elapsedSec = 0.030f,
            startAlpha = 0f,
            startShift = 1f,
        )
        assertEquals(0f, beforeDelay.alpha)
        assertEquals(1f, beforeDelay.shiftFactor)
        assertFalse(beforeDelay.done)

        val midExpand = CapsuleCollapseMotion.evalText(
            collapsing = false,
            elapsedSec = 0.105f,
            startAlpha = 0f,
            startShift = 1f,
        )
        assertTrue(midExpand.alpha > 0.6f, "105ms 时文字应快速浮现过半，实际=${midExpand.alpha}")
        assertTrue(midExpand.shiftFactor < 0.4f)

        val endExpand = CapsuleCollapseMotion.evalText(
            collapsing = false,
            elapsedSec = CapsuleCollapseMotion.EXPAND_TEXT_DELAY_SEC + CapsuleCollapseMotion.EXPAND_TEXT_DURATION_SEC,
            startAlpha = 0f,
            startShift = 1f,
        )
        assertEquals(1f, endExpand.alpha)
        assertEquals(0f, endExpand.shiftFactor)
        assertTrue(endExpand.done)
    }

    @Test
    fun midFlightInterruptionPreservesStartingAlphaAndShortensExpandDelay() {
        val interrupted = CapsuleCollapseMotion.evalText(
            collapsing = false,
            elapsedSec = 0.030f,
            startAlpha = 0.5f,
            startShift = 0.5f,
        )
        // startAlpha=0.5 时延迟折半至 22.5ms，30ms 时已经开始平滑回升而非停顿或归零跳变
        assertTrue(interrupted.alpha > 0.5f, "中途反向打断应从当前透明度平滑回升，实际=${interrupted.alpha}")
        assertTrue(interrupted.shiftFactor < 0.5f)
    }

    @Test
    fun widthClampProtectsOvershootAndParentBound() {
        assertEquals(
            132,
            CapsuleCollapseMotion.resolveWidthPx(
                expandedWidth = 500,
                collapsedSize = 132,
                progress = 1.05f,
                maxOvershootPx = 28,
                maxParentWidth = 520,
            ),
        )
        assertEquals(
            520,
            CapsuleCollapseMotion.resolveWidthPx(
                expandedWidth = 500,
                collapsedSize = 132,
                progress = -0.15f,
                maxOvershootPx = 28,
                maxParentWidth = 520,
            ),
        )
        assertEquals(
            528,
            CapsuleCollapseMotion.resolveWidthPx(
                expandedWidth = 500,
                collapsedSize = 132,
                progress = -0.15f,
                maxOvershootPx = 28,
                maxParentWidth = 800,
            ),
        )
    }
}
