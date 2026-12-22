package io.github.kotoriinsky.tsuzuri.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CapsuleMarqueePolicyTest {

    // 真机数据：14sp、density 3.25 左右，「胜太西路站」实测宽 215px；64dp=208px，84dp≈273px。
    private val density = 3.25f
    private fun dp(v: Float): Int = (v * density).toInt()
    private val pxPerSec = CapsuleMarqueePolicy.SCROLL_SPEED_DP_PER_SEC * density

    @Test
    fun `右侧限宽从 64dp 提高到 84dp 后，胜太西路站放得下不滚动`() {
        val single = 215f
        val old = CapsuleMarqueePolicy.plan(
            singlePx = single,
            cyclePx = 600,
            maxLimitPx = dp(64f),
            pxPerSecond = pxPerSec,
        )
        assertTrue(old.scroll, "64dp 时会误判要滚")

        val now = CapsuleMarqueePolicy.plan(
            singlePx = single,
            cyclePx = 600,
            maxLimitPx = dp(CapsuleMarqueePolicy.DEFAULT_RIGHT_MAX_DP),
            pxPerSecond = pxPerSec,
        )
        assertEquals(dp(84f), now.limitPx)
        assertFalse(now.scroll, "84dp 放得下 6 个汉字")
    }

    @Test
    fun `超过上限才滚动`() {
        val plan = CapsuleMarqueePolicy.plan(
            singlePx = 700f,
            cyclePx = 1400,
            maxLimitPx = 500,
            pxPerSecond = pxPerSec,
        )
        assertTrue(plan.scroll)
        assertEquals(500, plan.limitPx)
    }

    @Test
    fun `布局后控件被父布局压窄：以实际宽度为限并改为滚动`() {
        // 文本 215px 本来小于 273px 上限，但父布局只给了 200px
        val plan = CapsuleMarqueePolicy.plan(
            singlePx = 215f,
            cyclePx = 600,
            maxLimitPx = 273,
            viewWidthPx = 200,
            adaptiveToViewWidth = true,
            pxPerSecond = pxPerSec,
        )
        assertEquals(200, plan.limitPx)
        assertTrue(plan.scroll)
    }

    @Test
    fun `控件宽度是取整后的文字宽度：差不到两像素不滚`() {
        val plan = CapsuleMarqueePolicy.plan(215.6f, 600, 273, 215, adaptiveToViewWidth = true, pxPerSecond = pxPerSec)
        assertFalse(plan.scroll)
    }

    @Test
    fun `实际宽度大于上限时仍取上限`() {
        assertEquals(273, CapsuleMarqueePolicy.limitPx(273, 400, adaptiveToViewWidth = true))
        // 布局未完成（宽度 0）先用上限
        assertEquals(273, CapsuleMarqueePolicy.limitPx(273, 0, adaptiveToViewWidth = true))
    }

    @Test
    fun `左侧行为不变：不按实际宽度自适应`() {
        val plan = CapsuleMarqueePolicy.plan(
            singlePx = 180f,
            cyclePx = 500,
            maxLimitPx = 182,
            viewWidthPx = 120,
            adaptiveToViewWidth = false,
            pxPerSecond = pxPerSec,
        )
        assertEquals(182, plan.limitPx)
        assertFalse(plan.scroll)
        assertEquals(182, CapsuleMarqueePolicy.limitPx(182, 120, adaptiveToViewWidth = false))
    }

    @Test
    fun `循环周期按速度换算并夹在上下限内`() {
        // 600px / 104px/s ≈ 5.77 s
        assertEquals(5_769L, CapsuleMarqueePolicy.cycleMs(600, 104f))
        // 很短：夹到 1800
        assertEquals(CapsuleMarqueePolicy.MIN_CYCLE_MS, CapsuleMarqueePolicy.cycleMs(50, 104f))
        // 很长：夹到 9000
        assertEquals(CapsuleMarqueePolicy.MAX_CYCLE_MS, CapsuleMarqueePolicy.cycleMs(5_000, 104f))
        // 速度非法时不炸
        assertEquals(CapsuleMarqueePolicy.MAX_CYCLE_MS, CapsuleMarqueePolicy.cycleMs(600, 0f))
    }

    @Test
    fun `循环文本是双份文本加间隔`() {
        assertEquals("胜太西路站     胜太西路站", CapsuleMarqueePolicy.loopText("胜太西路站"))
    }

    @Test
    fun `内容判定：双份文本算循环中`() {
        val full = "胜太西路站"
        val loop = CapsuleMarqueePolicy.loopText(full)
        assertEquals(CapsuleMarqueePolicy.ContentMatch.LOOP, CapsuleMarqueePolicy.matchContent(loop, full))
    }

    @Test
    fun `内容判定：系统改回单份或被截断都算同一段，需要补回`() {
        val full = "胜太西路站"
        assertEquals(CapsuleMarqueePolicy.ContentMatch.SAME_CONTENT, CapsuleMarqueePolicy.matchContent(full, full))
        assertEquals(CapsuleMarqueePolicy.ContentMatch.SAME_CONTENT, CapsuleMarqueePolicy.matchContent("胜太西路…", full))
        assertEquals(CapsuleMarqueePolicy.ContentMatch.SAME_CONTENT, CapsuleMarqueePolicy.matchContent("胜太西路站   ", full))
        // createSafeText 把双份文本截断
        assertEquals(
            CapsuleMarqueePolicy.ContentMatch.SAME_CONTENT,
            CapsuleMarqueePolicy.matchContent("胜太西路站     胜太…", full),
        )
    }

    @Test
    fun `内容判定：换成别的站名就停`() {
        val full = "胜太西路站"
        assertEquals(CapsuleMarqueePolicy.ContentMatch.OTHER, CapsuleMarqueePolicy.matchContent("雨花门站", full))
        assertEquals(CapsuleMarqueePolicy.ContentMatch.OTHER, CapsuleMarqueePolicy.matchContent("九龙湖站", full))
        assertEquals(CapsuleMarqueePolicy.ContentMatch.OTHER, CapsuleMarqueePolicy.matchContent("", full))
        assertEquals(CapsuleMarqueePolicy.ContentMatch.OTHER, CapsuleMarqueePolicy.matchContent(null, full))
    }
}
