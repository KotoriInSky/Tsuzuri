package io.github.kotoriinsky.tsuzuri.core.geometry

import io.github.kotoriinsky.tsuzuri.core.LockscreenNowBar
import kotlin.math.max
import kotlin.math.min

private fun ScreenRect.intersectsCircle(cx: Float, cy: Float, radius: Float): Boolean {
    val nearestX = cx.coerceIn(left, right)
    val nearestY = cy.coerceIn(top, bottom)
    val dx = cx - nearestX
    val dy = cy - nearestY
    return dx * dx + dy * dy < radius * radius
}

/**
 * 锁屏实时窗（Now Bar）在真实屏幕坐标系中的 1:1 几何解。
 *
 * `hook` 侧布局与 `ui` 侧下半屏实时预览台共用这一份结果，保证所见即所得。
 */
data class LockscreenNowBarLayout(
    val screenWidthPx: Float,
    val screenHeightPx: Float,
    val density: Float,
    /** 收起态药丸胶囊在整屏坐标中的矩形。 */
    val collapsedRect: ScreenRect,
    /** 展开态卡片在整屏坐标中的矩形。 */
    val expandedRect: ScreenRect,
    /** 收起态圆角半径（px，不超过高度一半）。 */
    val collapsedRadiusPx: Float,
    /** 展开态圆角半径（px）。 */
    val expandedRadiusPx: Float,
    /** 屏下指纹圆心与半径（来自 `MiuiGxzwUtils` 比例或硬件属性）。 */
    val sensor: FingerSensor,
    /** 左/右下角锁屏快捷按钮参考圆心与半径。 */
    val leftShortcutCenterX: Float,
    val rightShortcutCenterX: Float,
    val shortcutCenterY: Float,
    val shortcutRadiusPx: Float,
    /** 底部系统提示文字参考 Y 中心。 */
    val bottomTextCenterY: Float,
    /** 收起态胶囊是否压到屏下指纹传感区。 */
    val overlapsFingerSensor: Boolean,
    /** 开启通知避让时，锁屏通知栈允许的最低底边 Y（px）。 */
    val notificationMaxBottomPx: Float,
    /** 下半屏实时预览台的裁剪视口（整屏坐标系）。 */
    val previewViewport: ScreenRect,
    /** 主岛左侧活动缩略图标圆形矩形；无则 null。 */
    val leftSideIconRect: ScreenRect? = null,
    /** 主岛右侧活动缩略图标圆形矩形；无则 null。 */
    val rightSideIconRect: ScreenRect? = null,
)

/**
 * 锁屏底部左右快捷方式的实际几何参数（整屏 px 坐标系）。
 *
 * 默认值按 HyperOS 4 实机实测（`keyguard_affordance_fixed_width/height = 104.3dp`）推导；
 * SystemUI 运行时可直接传入 `keyguard_shortcut_container` 的真实测量值。
 */
data class ShortcutMetrics(
    val leftCenterX: Float,
    val rightCenterX: Float,
    val centerY: Float,
    val iconRadiusPx: Float,
)

object LockscreenNowBarGeometry {

    const val EXPANDED_WIDTH_RATIO = 0.90f
    const val EXPANDED_HEIGHT_DP = 160f
    const val EXPANDED_RADIUS_DP = 28f
    /** HyperOS 4 `keyguard_affordance_fixed_height` / `fixed_width` 实测值（339px @ 3.25 = 104.3dp）。 */
    const val SHORTCUT_BAND_DP = 104.3f
    const val SHORTCUT_RADIUS_DP = 24f
    const val SHORTCUT_SAFE_GAP_DP = 10f
    const val NOTIFICATION_GAP_DP = 14f
    const val BOTTOM_TEXT_MARGIN_DP = 18f
    /** 两侧活动缩略图标最大直径（dp）。 */
    const val SIDE_ICON_MAX_DP = 36f
    /** 缩略图标直径占胶囊高度的比例。 */
    const val SIDE_ICON_HEIGHT_RATIO = 0.72f
    /** 缩略图标与主岛的间隔（dp）。 */
    const val SIDE_ICON_GAP_DP = 6f
    /** 主岛为两侧图标让位后的最小宽度（dp）。 */
    const val MIN_COLLAPSED_WIDTH_DP = 112f

    fun defaultShortcuts(screenWidthPx: Float, screenHeightPx: Float, density: Float): ShortcutMetrics {
        val sw = max(1f, screenWidthPx)
        val sh = max(1f, screenHeightPx)
        val d = max(0.5f, density)
        val halfBand = SHORTCUT_BAND_DP * 0.5f * d
        return ShortcutMetrics(
            leftCenterX = halfBand,
            rightCenterX = sw - halfBand,
            centerY = sh - halfBand,
            iconRadiusPx = SHORTCUT_RADIUS_DP * d,
        )
    }

    fun solve(
        screenWidthPx: Float,
        screenHeightPx: Float,
        density: Float,
        widthPercent: Float = LockscreenNowBar.DEFAULT_WIDTH_PERCENT,
        heightDp: Float = LockscreenNowBar.DEFAULT_HEIGHT_DP,
        bottomOffsetDp: Float = LockscreenNowBar.DEFAULT_BOTTOM_OFFSET_DP,
        cornerRadiusDp: Float = LockscreenNowBar.DEFAULT_CORNER_RADIUS_DP,
        alignShortcuts: Boolean = LockscreenNowBar.DEFAULT_ALIGN_SHORTCUTS,
        sensor: FingerSensor = FingerprintQuickGeometry.resolveFingerSensor(screenWidthPx, screenHeightPx),
        shortcuts: ShortcutMetrics = defaultShortcuts(screenWidthPx, screenHeightPx, density),
        sideIcons: LockscreenNowBar.SideIconDemand = LockscreenNowBar.SideIconDemand.NONE,
    ): LockscreenNowBarLayout {
        val sw = max(1f, screenWidthPx)
        val sh = max(1f, screenHeightPx)
        val d = max(0.5f, density)

        val wRatio = widthPercent.coerceIn(
            LockscreenNowBar.MIN_WIDTH_PERCENT,
            LockscreenNowBar.MAX_WIDTH_PERCENT,
        ) / 100f
        val requestedW = sw * wRatio
        val collapsedH = heightDp.coerceIn(
            LockscreenNowBar.MIN_HEIGHT_DP,
            LockscreenNowBar.MAX_HEIGHT_DP,
        ) * d

        val shortcutSafeSpan = (
            (shortcuts.rightCenterX - shortcuts.leftCenterX) -
                shortcuts.iconRadiusPx * 2f -
                SHORTCUT_SAFE_GAP_DP * 2f * d
            ).coerceAtLeast(collapsedH * 2.2f)

        val baseCollapsedW = if (alignShortcuts) {
            min(requestedW, shortcutSafeSpan)
        } else {
            requestedW
        }

        // 两侧活动缩略图标：直径随胶囊高度收，主岛为它们让位，整组（图标 + 主岛 + 图标）居中，
        // 总宽不超过原本的主岛宽度，因此不会压到左右锁屏快捷按钮。
        val sideIconDiameter = min(SIDE_ICON_MAX_DP * d, collapsedH * SIDE_ICON_HEIGHT_RATIO)
        val sideIconGap = SIDE_ICON_GAP_DP * d
        val minPillW = MIN_COLLAPSED_WIDTH_DP * d
        fun pillWidthWithIconSides(sides: Int): Float =
            baseCollapsedW - sides * (sideIconDiameter + sideIconGap)

        var placedSideCount = 0
        var collapsedW = baseCollapsedW
        when (sideIcons) {
            LockscreenNowBar.SideIconDemand.NONE -> Unit
            LockscreenNowBar.SideIconDemand.RIGHT -> {
                val oneW = pillWidthWithIconSides(1)
                if (oneW >= minPillW) {
                    placedSideCount = 1
                    collapsedW = oneW
                }
            }
            LockscreenNowBar.SideIconDemand.BOTH -> {
                val twoW = pillWidthWithIconSides(2)
                val oneW = pillWidthWithIconSides(1)
                when {
                    twoW >= minPillW -> {
                        placedSideCount = 2
                        collapsedW = twoW
                    }
                    oneW >= minPillW -> {
                        placedSideCount = 1
                        collapsedW = oneW
                    }
                }
            }
        }
        val showLeftIcon = placedSideCount == 2
        val showRightIcon = placedSideCount >= 1

        val collapsedBottom = if (alignShortcuts) {
            (shortcuts.centerY + collapsedH * 0.5f).coerceIn(collapsedH, sh)
        } else {
            val bottomMargin = bottomOffsetDp.coerceIn(
                LockscreenNowBar.MIN_BOTTOM_OFFSET_DP,
                LockscreenNowBar.MAX_BOTTOM_OFFSET_DP,
            ) * d
            (sh - bottomMargin).coerceIn(collapsedH, sh)
        }
        val collapsedTop = max(0f, collapsedBottom - collapsedH)
        val groupWidth = collapsedW + placedSideCount * (sideIconDiameter + sideIconGap)
        val groupLeft = (sw - groupWidth) * 0.5f
        val collapsedLeft = if (showLeftIcon) groupLeft + sideIconDiameter + sideIconGap else groupLeft
        val collapsedRect = ScreenRect(
            left = collapsedLeft,
            top = collapsedTop,
            right = collapsedLeft + collapsedW,
            bottom = collapsedBottom,
        )
        val sideIconCenterY = (collapsedTop + collapsedBottom) * 0.5f
        val sideIconTop = sideIconCenterY - sideIconDiameter * 0.5f
        val leftSideIconRect = if (showLeftIcon) {
            ScreenRect(
                left = groupLeft,
                top = sideIconTop,
                right = groupLeft + sideIconDiameter,
                bottom = sideIconTop + sideIconDiameter,
            )
        } else {
            null
        }
        val rightSideIconRect = if (showRightIcon) {
            val rightLeft = collapsedRect.right + sideIconGap
            ScreenRect(
                left = rightLeft,
                top = sideIconTop,
                right = rightLeft + sideIconDiameter,
                bottom = sideIconTop + sideIconDiameter,
            )
        } else {
            null
        }

        val expandedW = min(sw - 20f * d, sw * EXPANDED_WIDTH_RATIO).coerceAtLeast(baseCollapsedW)
        val expandedH = EXPANDED_HEIGHT_DP * d
        val expandedBottom = collapsedBottom
        val expandedTop = max(0f, expandedBottom - expandedH)
        val expandedLeft = (sw - expandedW) * 0.5f
        val expandedRect = ScreenRect(
            left = expandedLeft,
            top = expandedTop,
            right = expandedLeft + expandedW,
            bottom = expandedBottom,
        )

        val collapsedRadius = min(
            cornerRadiusDp.coerceIn(
                LockscreenNowBar.MIN_CORNER_RADIUS_DP,
                LockscreenNowBar.MAX_CORNER_RADIUS_DP,
            ) * d,
            collapsedH * 0.5f,
        )
        val expandedRadius = EXPANDED_RADIUS_DP * d

        val shortcutR = shortcuts.iconRadiusPx
        val shortcutCenterY = shortcuts.centerY
        val leftShortcutX = shortcuts.leftCenterX
        val rightShortcutX = shortcuts.rightCenterX
        val bottomTextY = sh - BOTTOM_TEXT_MARGIN_DP * d

        val overlapsSensor = collapsedRect.intersectsCircle(
            sensor.centerX,
            sensor.centerY,
            sensor.radius,
        )
        val notifMaxBottom = max(0f, collapsedRect.top - NOTIFICATION_GAP_DP * d)

        // 预览视口覆盖下半屏并保证同时完整框住展开卡片与指纹传感圆
        val minTopForContent = min(
            expandedRect.top - 28f * d,
            sensor.centerY - sensor.radius - 32f * d,
        )
        val viewportTop = min(sh * 0.54f, minTopForContent).coerceIn(sh * 0.30f, sh * 0.65f)
        val previewViewport = ScreenRect(0f, viewportTop, sw, sh)

        return LockscreenNowBarLayout(
            screenWidthPx = sw,
            screenHeightPx = sh,
            density = d,
            collapsedRect = collapsedRect,
            expandedRect = expandedRect,
            collapsedRadiusPx = collapsedRadius,
            expandedRadiusPx = expandedRadius,
            sensor = sensor,
            leftShortcutCenterX = leftShortcutX,
            rightShortcutCenterX = rightShortcutX,
            shortcutCenterY = shortcutCenterY,
            shortcutRadiusPx = shortcutR,
            bottomTextCenterY = bottomTextY,
            overlapsFingerSensor = overlapsSensor,
            notificationMaxBottomPx = notifMaxBottom,
            previewViewport = previewViewport,
            leftSideIconRect = leftSideIconRect,
            rightSideIconRect = rightSideIconRect,
        )
    }
}
