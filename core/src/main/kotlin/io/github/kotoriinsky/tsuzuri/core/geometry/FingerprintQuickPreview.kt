package io.github.kotoriinsky.tsuzuri.core.geometry

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 锁屏长按指纹快捷环 1:1 几何求解（纯 JVM，无 Android 依赖）。
 *
 * 所有常量直接取自真机 `MiuiSystemUI.apk`（`MiuiGxzwQuickOpenView.java` + `dimens.xml`）：
 *  - `gxzw_quick_open_circle_radius = 103dp`
 *  - `gxzw_quick_open_item_radius = 26dp`（3 格 +10px，4 格 +5px，同 `updatePixelSize`）
 *  - `gxzw_quick_open_item_scale_radius = 33dp`（选中态图标半径）
 *  - `gxzw_quick_open_item_background_radius = 40dp`（选中态半透明底圆半径）
 *  - `gxzw_quick_open_title_margin = 192dp`（标题基线距指纹中心高度）
 *  - 角度步进：`size == 5 ? 45° : 60°`，起始角 `((180 - (size - 1) * step) / 2) - 180`
 */
object FingerprintQuickGeometry {
    const val CIRCLE_RADIUS_DP = 103f
    const val ITEM_RADIUS_DP = 26f
    const val ITEM_SCALE_RADIUS_DP = 33f
    const val SELECT_BG_RADIUS_DP = 40f
    const val TITLE_MARGIN_DP = 192f
    const val TITLE_SIZE_SP = 25f
    const val SUBTITLE_SIZE_SP = 15f

    /** `MiuiGxzwUtils` 找不到硬件属性时的默认兜底（1080×2400 基准）。 */
    const val DEFAULT_FOD_CENTER_X_RATIO = (453f + 173f / 2f) / 1080f
    const val DEFAULT_FOD_CENTER_Y_RATIO = (1640f + 173f / 2f) / 2400f
    const val DEFAULT_FOD_RADIUS_RATIO = (173f / 2f) / 1080f

    /**
     * 按 `MiuiGxzwUtils.caculateGxzwIconSize` 的比例换算硬件指纹圆心与半径（屏幕 px）。
     * 任一参数非法时回退标准比例。
     */
    fun resolveFingerSensor(
        screenWidthPx: Float,
        screenHeightPx: Float,
        physicalWidthPx: Int = 0,
        physicalHeightPx: Int = 0,
        fodX: Int = -1,
        fodY: Int = -1,
        fodWidth: Int = -1,
        fodHeight: Int = -1,
    ): FingerSensor {
        val sw = max(1f, screenWidthPx)
        val sh = max(1f, screenHeightPx)
        if (physicalWidthPx > 0 && physicalHeightPx > 0 && fodX >= 0 && fodY >= 0 && fodWidth > 0 && fodHeight > 0) {
            val sx = sw / physicalWidthPx.toFloat()
            val sy = sh / physicalHeightPx.toFloat()
            val cx = (fodX + fodWidth * 0.5f) * sx
            val cy = (fodY + fodHeight * 0.5f) * sy
            val r = max(fodWidth * sx, fodHeight * sy) * 0.5f
            return FingerSensor(cx, cy, r)
        }
        return FingerSensor(
            centerX = sw * DEFAULT_FOD_CENTER_X_RATIO,
            centerY = sh * DEFAULT_FOD_CENTER_Y_RATIO,
            radius = sw * DEFAULT_FOD_RADIUS_RATIO,
        )
    }

    /**
     * 求解锁屏长按快捷环在真实屏幕坐标里的 1:1 几何，以及仅包含该分区的裁剪视口 [FingerprintQuickLayout.viewport]。
     *
     * @param slotCount 弧上要画的圆槽总数（1..5，含可选的 `+` 槽位）
     */
    fun solve(
        screenWidthPx: Float,
        screenHeightPx: Float,
        density: Float,
        slotCount: Int,
        sensor: FingerSensor = resolveFingerSensor(screenWidthPx, screenHeightPx),
    ): FingerprintQuickLayout {
        val sw = max(1f, screenWidthPx)
        val sh = max(1f, screenHeightPx)
        val d = max(0.5f, density)
        val count = slotCount.coerceIn(1, 5)

        val circleRadius = CIRCLE_RADIUS_DP * d
        val baseItemRadius = ITEM_RADIUS_DP * d
        val itemRadius = baseItemRadius + when (count) {
            3 -> 10f
            4 -> 5f
            else -> 0f
        }
        val itemScaleRadius = ITEM_SCALE_RADIUS_DP * d
        val selectBgRadius = SELECT_BG_RADIUS_DP * d
        val titleCenterY = sensor.centerY - TITLE_MARGIN_DP * d

        // 与 MiuiGxzwQuickOpenView.startShowQuickOpenItemAnimation() 逐字一致
        val stepDeg = if (count == 5) 45f else 60f
        val startDeg = ((180f - (count - 1) * stepDeg) * 0.5f) - 180f

        val slots = List(count) { i ->
            val deg = startDeg + i * stepDeg
            val rad = deg * PI / 180.0
            val cx = sensor.centerX + (circleRadius * cos(rad)).toFloat()
            val cy = sensor.centerY + (circleRadius * sin(rad)).toFloat()
            FingerprintQuickSlotGeom(
                index = i,
                angleDeg = deg,
                centerX = cx,
                centerY = cy,
                radius = itemRadius,
                selectedRadius = itemScaleRadius,
                selectedBgRadius = selectBgRadius,
            )
        }

        // 只裁出长按指纹呼出分区（上含标题与顶部弧，下含指纹图标与底边留白），保持真实屏宽 1:1
        val topPadding = 56f * d
        val bottomPadding = 44f * d
        val topBound = min(titleCenterY - topPadding, sensor.centerY - circleRadius - selectBgRadius - 24f * d)
        val bottomBound = max(sensor.centerY + sensor.radius + bottomPadding, sensor.centerY + selectBgRadius + 24f * d)
        val cropTop = topBound.coerceIn(0f, max(0f, sh - 1f))
        val cropBottom = bottomBound.coerceIn(cropTop + 1f, sh)

        return FingerprintQuickLayout(
            screenWidthPx = sw,
            screenHeightPx = sh,
            density = d,
            sensor = sensor,
            circleRadiusPx = circleRadius,
            titleBottomY = titleCenterY,
            slots = slots,
            viewport = ScreenRect(
                left = 0f,
                top = cropTop,
                right = sw,
                bottom = cropBottom,
            ),
        )
    }
}

data class FingerSensor(
    val centerX: Float,
    val centerY: Float,
    val radius: Float,
)

data class FingerprintQuickSlotGeom(
    val index: Int,
    val angleDeg: Float,
    val centerX: Float,
    val centerY: Float,
    val radius: Float,
    val selectedRadius: Float,
    val selectedBgRadius: Float,
)

data class FingerprintQuickLayout(
    val screenWidthPx: Float,
    val screenHeightPx: Float,
    val density: Float,
    val sensor: FingerSensor,
    val circleRadiusPx: Float,
    val titleBottomY: Float,
    val slots: List<FingerprintQuickSlotGeom>,
    val viewport: ScreenRect,
)
