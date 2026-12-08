package io.github.kotoriinsky.tsuzuri.core.geometry

import kotlin.math.abs

/**
 * 小窗「与全屏同宽」：照 Flyme 的做法，让小窗里的 App 按**全屏宽度**排版，只在屏上等比缩小。
 *
 * MIUI 的普通竖屏小窗逻辑宽度 = 屏幕短边 × originalRatio（真机 1220 → 1394），
 * App 因此按 sw429dp 排版（全屏是 sw375dp），进小窗就换成另一套布局。
 * Flyme 的小窗逻辑宽度恒等于屏宽，位置与缩放只作用在 leash 上（docs/110 §4.1）。
 *
 * 做法：逻辑宽度改为屏幕短边、高度按同比缩小（保持 MIUI 给的宽高比），
 * 缩放乘以 [Fit.scaleFactor]。**屏上可见尺寸 = bounds × scale 不变**，
 * 所以 MIUI 里所有按「可见尺寸」或「相对倍率」算的逻辑（摆位、缩放上下限、迷你小窗）都不受影响。
 */
object FreeformNativeWidth {

    /** 宽度差在这个像素以内视为已经同宽，不动。 */
    private const val SAME_WIDTH_EPSILON = 1f

    /**
     * @property width 新的逻辑宽度（= 屏幕短边）
     * @property height 新的逻辑高度（宽高比不变）
     * @property scaleFactor 缩放要乘的倍数（= 原宽 / 新宽），乘完屏上大小不变
     */
    data class Fit(val width: Float, val height: Float, val scaleFactor: Float)

    /** 不需要或无法换算时返回 null（调用方照 MIUI 原值放行）。 */
    fun fit(width: Float, height: Float, displayShortSide: Int): Fit? {
        if (!(width > 0f) || !(height > 0f) || displayShortSide <= 0) return null
        val target = displayShortSide.toFloat()
        if (abs(width - target) <= SAME_WIDTH_EPSILON) return null
        val factor = width / target
        return Fit(width = target, height = height / factor, scaleFactor = factor)
    }

    /** 缩放低于这个值视为可疑（窗口小到不可用），不按同宽换算。 */
    private const val MIN_SCALE = 0.2f

    /**
     * 「屏上要摆成这么大」→「交给 MIUI 的逻辑矩形 + 缩放」，按同宽口径。
     *
     * 自定义摆放（扇形小窗预设、沿用小窗摆放）原本是可见尺寸 ÷ MIUI 默认缩放，
     * 预设 976 宽 ÷ 0.7 = 1394，逻辑宽度又被撑回比屏宽还宽（2026-12-08 真机：sw429dp）。
     * 同宽口径下逻辑宽度固定为屏幕短边，缩放 = 可见宽 / 屏宽，原点不动。
     *
     * 可见宽比屏宽还宽（缩放 > 1）或缩放过小时返回 null，调用方走原来的补偿。
     */
    fun fromVisual(visual: ScreenRect, displayShortSide: Int): ScreenPlacement? {
        if (displayShortSide <= 0) return null
        val w = visual.right - visual.left
        val h = visual.bottom - visual.top
        if (!(w > 0f) || !(h > 0f)) return null
        val target = displayShortSide.toFloat()
        if (w > target + SAME_WIDTH_EPSILON) return null
        val scale = (w / target).coerceAtMost(1f)
        if (scale < MIN_SCALE) return null
        return ScreenPlacement(
            logical = ScreenRect(visual.left, visual.top, visual.left + target, visual.top + h / scale),
            scale = scale,
        )
    }

    /** [logical] 交给 `setLaunchBounds`，[scale] 写进 MIUI 的 freeformScale；两者相乘 = 屏上那一块。 */
    data class ScreenPlacement(val logical: ScreenRect, val scale: Float)
}
