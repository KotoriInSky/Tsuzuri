package io.github.kotoriinsky.tsuzuri.core

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sign

/** 胶囊横滑关闭的跟手曲线；数值与小爱建议胶囊的实测手感一致，传送门胶囊照此对齐。 */
object CapsuleSwipeMotion {
    /** 横向位移超过它才算滑动，此前仍按点击处理。 */
    const val SLOP_PX = 20f

    /** 松手时位移超过胶囊宽度的这个比例就关闭，否则弹回。 */
    const val DISMISS_FRACTION = 0.4f

    const val REBOUND_MS = 200L
    const val EXIT_MS = 150L

    private const val RESISTANCE = 0.4f
    private const val FADE = 0.6f

    fun isDrag(dx: Float): Boolean = abs(dx) > SLOP_PX

    /** 跟手位移：越往外阻力越大，左右对称。 */
    fun offset(dx: Float, width: Int): Float {
        if (width <= 0) return 0f
        return dx * RESISTANCE.pow(abs(dx) / width)
    }

    fun alpha(dx: Float, width: Int): Float {
        if (width <= 0) return 1f
        return (1f - FADE * abs(dx) / width).coerceIn(0f, 1f)
    }

    fun shouldDismiss(dx: Float, width: Int): Boolean = width > 0 && abs(dx) > width * DISMISS_FRACTION

    /** 关闭时滑出的终点：朝松手方向越过自身宽度与屏幕边距。 */
    fun exitOffset(dx: Float, width: Int, edge: Int): Float = sign(dx) * (width + edge)
}
