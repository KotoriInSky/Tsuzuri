package io.github.kotoriinsky.tsuzuri.hook.feature.transitisland

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import io.github.kotoriinsky.tsuzuri.core.TransitIsland
import kotlin.math.cos
import kotlin.math.sin

/**
 * 手动地图导航超级岛的高对比度矢量转向图标绘制器。
 * 在 96x96 抗锯齿圆角徽章内绘制清晰白线转向箭头，适配胶囊小图标与展开大卡主图。
 */
internal object NavManeuverIcons {

    private const val SIZE = 96
    private const val COLOR_NAV_BLUE = 0xFF1677FF.toInt()
    private const val COLOR_TRANSIT_GREEN = 0xFF00A870.toInt()
    private const val COLOR_ARRIVED_GREEN = 0xFF16A34A.toInt()

    fun render(maneuver: TransitIsland.NavManeuver): Bitmap {
        val bmp = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val bgColor = when (maneuver) {
            TransitIsland.NavManeuver.TRANSIT -> COLOR_TRANSIT_GREEN
            TransitIsland.NavManeuver.ARRIVED -> COLOR_ARRIVED_GREEN
            else -> COLOR_NAV_BLUE
        }
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = bgColor
            style = Paint.Style.FILL
        }
        c.drawRoundRect(RectF(2f, 2f, SIZE - 2f, SIZE - 2f), 24f, 24f, bgPaint)

        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 9.5f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val faintStroke = Paint(stroke).apply {
            alpha = 115
            strokeWidth = 8.0f
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        when (maneuver) {
            TransitIsland.NavManeuver.STRAIGHT -> {
                c.drawLine(48f, 76f, 48f, 26f, stroke)
                drawArrowHead(c, 48f, 22f, -90.0, 17f, stroke)
            }
            TransitIsland.NavManeuver.LEFT -> {
                val p = Path().apply {
                    moveTo(62f, 76f)
                    lineTo(62f, 46f)
                    quadTo(62f, 36f, 52f, 36f)
                    lineTo(28f, 36f)
                }
                c.drawPath(p, stroke)
                drawArrowHead(c, 24f, 36f, 180.0, 16f, stroke)
            }
            TransitIsland.NavManeuver.RIGHT -> {
                val p = Path().apply {
                    moveTo(34f, 76f)
                    lineTo(34f, 46f)
                    quadTo(34f, 36f, 44f, 36f)
                    lineTo(68f, 36f)
                }
                c.drawPath(p, stroke)
                drawArrowHead(c, 72f, 36f, 0.0, 16f, stroke)
            }
            TransitIsland.NavManeuver.SLIGHT_LEFT -> {
                val p = Path().apply {
                    moveTo(58f, 76f)
                    lineTo(58f, 54f)
                    lineTo(32f, 28f)
                }
                c.drawPath(p, stroke)
                drawArrowHead(c, 29f, 25f, -135.0, 16f, stroke)
            }
            TransitIsland.NavManeuver.SLIGHT_RIGHT -> {
                val p = Path().apply {
                    moveTo(38f, 76f)
                    lineTo(38f, 54f)
                    lineTo(64f, 28f)
                }
                c.drawPath(p, stroke)
                drawArrowHead(c, 67f, 25f, -45.0, 16f, stroke)
            }
            TransitIsland.NavManeuver.RAMP -> {
                // 主路虚线直行 + 右侧匝道分流箭头
                c.drawLine(36f, 76f, 36f, 24f, faintStroke)
                val p = Path().apply {
                    moveTo(36f, 76f)
                    lineTo(36f, 54f)
                    lineTo(66f, 28f)
                }
                c.drawPath(p, stroke)
                drawArrowHead(c, 69f, 25f, -42.0, 15f, stroke)
            }
            TransitIsland.NavManeuver.UTURN -> {
                val p = Path().apply {
                    moveTo(64f, 76f)
                    lineTo(64f, 38f)
                    arcTo(RectF(32f, 22f, 64f, 54f), 0f, -180f, false)
                    lineTo(32f, 64f)
                }
                c.drawPath(p, stroke)
                drawArrowHead(c, 32f, 68f, 90.0, 15f, stroke)
            }
            TransitIsland.NavManeuver.ROUNDABOUT -> {
                val ring = Paint(stroke).apply { strokeWidth = 8.0f }
                c.drawCircle(48f, 54f, 16f, ring)
                c.drawLine(48f, 78f, 48f, 70f, ring)
                c.drawLine(58f, 42f, 70f, 28f, stroke)
                drawArrowHead(c, 72f, 25f, -50.0, 14f, stroke)
            }
            TransitIsland.NavManeuver.TRANSIT -> {
                // 简洁公交车正面轮廓：车身 + 车窗 + 双大灯
                val body = Paint(stroke).apply { strokeWidth = 6.5f }
                c.drawRoundRect(RectF(26f, 22f, 70f, 68f), 11f, 11f, body)
                c.drawLine(26f, 48f, 70f, 48f, body)
                c.drawCircle(36f, 58f, 4.2f, fill)
                c.drawCircle(60f, 58f, 4.2f, fill)
                c.drawLine(34f, 69f, 34f, 76f, body)
                c.drawLine(62f, 69f, 62f, 76f, body)
            }
            TransitIsland.NavManeuver.ARRIVED -> {
                val p = Path().apply {
                    moveTo(27f, 50f)
                    lineTo(42f, 66f)
                    lineTo(71f, 33f)
                }
                c.drawPath(p, stroke)
            }
        }
        return bmp
    }

    private fun drawArrowHead(
        canvas: Canvas,
        tipX: Float,
        tipY: Float,
        angleDeg: Double,
        wingLen: Float,
        paint: Paint,
    ) {
        val rad = Math.toRadians(angleDeg)
        val leftRad = rad + Math.toRadians(140.0)
        val rightRad = rad - Math.toRadians(140.0)
        val p = Path().apply {
            moveTo(tipX + (wingLen * cos(leftRad)).toFloat(), tipY + (wingLen * sin(leftRad)).toFloat())
            lineTo(tipX, tipY)
            lineTo(tipX + (wingLen * cos(rightRad)).toFloat(), tipY + (wingLen * sin(rightRad)).toFloat())
        }
        canvas.drawPath(p, paint)
    }
}
