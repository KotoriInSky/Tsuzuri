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
)

object LockscreenNowBarGeometry {

    const val EXPANDED_WIDTH_RATIO = 0.90f
    const val EXPANDED_HEIGHT_DP = 160f
    const val EXPANDED_RADIUS_DP = 28f
    const val SHORTCUT_MARGIN_H_DP = 36f
    const val SHORTCUT_MARGIN_BOTTOM_DP = 38f
    const val SHORTCUT_RADIUS_DP = 24f
    const val NOTIFICATION_GAP_DP = 14f
    const val BOTTOM_TEXT_MARGIN_DP = 22f

    fun solve(
        screenWidthPx: Float,
        screenHeightPx: Float,
        density: Float,
        widthPercent: Float = LockscreenNowBar.DEFAULT_WIDTH_PERCENT,
        heightDp: Float = LockscreenNowBar.DEFAULT_HEIGHT_DP,
        bottomOffsetDp: Float = LockscreenNowBar.DEFAULT_BOTTOM_OFFSET_DP,
        cornerRadiusDp: Float = LockscreenNowBar.DEFAULT_CORNER_RADIUS_DP,
        sensor: FingerSensor = FingerprintQuickGeometry.resolveFingerSensor(screenWidthPx, screenHeightPx),
    ): LockscreenNowBarLayout {
        val sw = max(1f, screenWidthPx)
        val sh = max(1f, screenHeightPx)
        val d = max(0.5f, density)

        val wRatio = widthPercent.coerceIn(
            LockscreenNowBar.MIN_WIDTH_PERCENT,
            LockscreenNowBar.MAX_WIDTH_PERCENT,
        ) / 100f
        val collapsedW = sw * wRatio
        val collapsedH = heightDp.coerceIn(
            LockscreenNowBar.MIN_HEIGHT_DP,
            LockscreenNowBar.MAX_HEIGHT_DP,
        ) * d
        val bottomMargin = bottomOffsetDp.coerceIn(
            LockscreenNowBar.MIN_BOTTOM_OFFSET_DP,
            LockscreenNowBar.MAX_BOTTOM_OFFSET_DP,
        ) * d

        val collapsedBottom = (sh - bottomMargin).coerceIn(collapsedH, sh)
        val collapsedTop = max(0f, collapsedBottom - collapsedH)
        val collapsedLeft = (sw - collapsedW) * 0.5f
        val collapsedRect = ScreenRect(
            left = collapsedLeft,
            top = collapsedTop,
            right = collapsedLeft + collapsedW,
            bottom = collapsedBottom,
        )

        val expandedW = min(sw - 20f * d, sw * EXPANDED_WIDTH_RATIO).coerceAtLeast(collapsedW)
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

        val shortcutR = SHORTCUT_RADIUS_DP * d
        val shortcutCenterY = sh - SHORTCUT_MARGIN_BOTTOM_DP * d - shortcutR
        val leftShortcutX = SHORTCUT_MARGIN_H_DP * d + shortcutR
        val rightShortcutX = sw - SHORTCUT_MARGIN_H_DP * d - shortcutR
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
        )
    }
}
