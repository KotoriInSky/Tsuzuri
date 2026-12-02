package io.github.kotoriinsky.tsuzuri.hook.feature.transitisland

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import io.github.kotoriinsky.tsuzuri.core.TransitIsland

/**
 * 海外地铁城市标志性极简几何徽章渲染器（纯 Canvas 矢量，零位图依赖）。
 *
 * 采用「声明式样式表 + 6 种几何模板」设计，保证 72+ 城市的高维护性：
 * 新增或调整任意城市只需在 [CITY_STYLES] 中增改一行声明，无需堆叠绘制分支。
 */
internal object OverseasMetroBadges {

    private sealed class BadgeStyle {
        /** 经典圆底/方底 + 居中粗体字母（如 U-Bahn 蓝底 U、莫斯科红 M、华盛顿 M）。 */
        data class SolidLetter(
            val bgColor: Int,
            val letter: String,
            val textColor: Int = Color.WHITE,
            val roundedSquare: Boolean = false,
            val borderColor: Int? = null,
        ) : BadgeStyle()

        /** 白底 + 彩色圆环 + 居中固定字母（如巴黎蓝环 M、斯德哥尔摩蓝环 T、波士顿黑环 T）。 */
        data class RingLetter(
            val ringColor: Int,
            val letter: String,
            val textColor: Int = ringColor,
            val thinRing: Boolean = true,
        ) : BadgeStyle()

        /** 白底 + 首条线路官方色粗环 + 动态线路代号（如东京丸之内红环 M、首尔绿环 2）。 */
        data class DynamicLineRing(val mode: LineCodeMode) : BadgeStyle()

        /** 首条线路官方色实心圆 + 动态线路代号（如纽约 Subway Bullet）。 */
        data class DynamicBullet(val mode: LineCodeMode) : BadgeStyle()

        /** 伦敦 Underground Roundel（白底 + 红环 + 横穿蓝条）。 */
        data class Roundel(val ringColor: Int, val barColor: Int) : BadgeStyle()

        /** 经典菱形地铁标（如马德里红框白菱蓝条、巴塞罗那红菱白 M）。 */
        data class Diamond(val fillColor: Int, val strokeColor: Int, val letter: String, val textColor: Int) : BadgeStyle()

        /** 极少数独特城市的手绘几何原型。 */
        data class Custom(val kind: CustomKind) : BadgeStyle()
    }

    private enum class LineCodeMode { TOKYO_LETTER, DIGITS, ALPHANUM }
    private enum class CustomKind { HK_MTR, TAIPEI_MRT, OSAKA_METRO, TRAIN_GLYPH }

    /**
     * 声明式城市徽章配置表（一行一城，覆盖全球 35+ 标志性地铁系统）。
     * 未列出的城市自动回退到「首线官方色圆底 + 极简地铁列车剪影」。
     */
    private val CITY_STYLES: Map<String, BadgeStyle> = mapOf(
        // ── 港澳台 & 日韩 ──
        "hk" to BadgeStyle.Custom(CustomKind.HK_MTR),
        "taipei" to BadgeStyle.Custom(CustomKind.TAIPEI_MRT),
        "kaohsiung" to BadgeStyle.SolidLetter(0xFF0070BD.toInt(), "K", borderColor = 0xFF00A859.toInt()),
        "taichung" to BadgeStyle.SolidLetter(0xFF009B4C.toInt(), "M"),
        "tokyo" to BadgeStyle.DynamicLineRing(LineCodeMode.TOKYO_LETTER),
        "osaka" to BadgeStyle.Custom(CustomKind.OSAKA_METRO),
        "yokohama" to BadgeStyle.SolidLetter(0xFF005BA5.toInt(), "B"),
        "kyoto" to BadgeStyle.SolidLetter(0xFF00885A.toInt(), "K"),
        "nagoya" to BadgeStyle.SolidLetter(0xFFE6B422.toInt(), "H", textColor = 0xFF1A1A1A.toInt()),
        "fukuoka" to BadgeStyle.SolidLetter(0xFFE8521E.toInt(), "F"),
        "sapporo" to BadgeStyle.SolidLetter(0xFF008C45.toInt(), "T"),
        "seoul" to BadgeStyle.DynamicLineRing(LineCodeMode.DIGITS),
        "incheon" to BadgeStyle.DynamicLineRing(LineCodeMode.DIGITS),
        "busan" to BadgeStyle.DynamicLineRing(LineCodeMode.DIGITS),
        "daegu" to BadgeStyle.DynamicLineRing(LineCodeMode.DIGITS),
        "daejeon" to BadgeStyle.DynamicLineRing(LineCodeMode.DIGITS),

        // ── 欧洲 ──
        "london" to BadgeStyle.Roundel(0xFFDC241F.toInt(), 0xFF0019A8.toInt()),
        "paris" to BadgeStyle.RingLetter(0xFF003CA6.toInt(), "M"),
        "lyon" to BadgeStyle.SolidLetter(0xFFE2001A.toInt(), "M", roundedSquare = true),
        "marseille" to BadgeStyle.SolidLetter(0xFF0055A4.toInt(), "M", roundedSquare = true),
        "brussels" to BadgeStyle.SolidLetter(0xFF004B93.toInt(), "M", roundedSquare = true),
        "amsterdam" to BadgeStyle.SolidLetter(0xFF005CA9.toInt(), "M", roundedSquare = true),
        "rotterdam" to BadgeStyle.SolidLetter(0xFF007A33.toInt(), "M", roundedSquare = true),
        "berlin" to BadgeStyle.SolidLetter(0xFF003399.toInt(), "U", roundedSquare = true),
        "munich" to BadgeStyle.SolidLetter(0xFF003399.toInt(), "U", roundedSquare = true),
        "hamburg" to BadgeStyle.SolidLetter(0xFF003399.toInt(), "U", roundedSquare = true),
        "vienna" to BadgeStyle.SolidLetter(0xFF003399.toInt(), "U", roundedSquare = true),
        "madrid" to BadgeStyle.Diamond(Color.WHITE, 0xFFE30613.toInt(), "M", 0xFF0038A8.toInt()),
        "barcelona" to BadgeStyle.Diamond(0xFFE2001A.toInt(), Color.WHITE, "M", Color.WHITE),
        "lisbon" to BadgeStyle.SolidLetter(0xFF0066B3.toInt(), "M", roundedSquare = true),
        "milan" to BadgeStyle.SolidLetter(0xFFE30613.toInt(), "M", roundedSquare = true),
        "rome" to BadgeStyle.SolidLetter(0xFFD61F26.toInt(), "M", roundedSquare = true),
        "athens" to BadgeStyle.RingLetter(0xFF0055A4.toInt(), "M"),
        "stockholm" to BadgeStyle.RingLetter(0xFF005AA0.toInt(), "T"),
        "oslo" to BadgeStyle.RingLetter(0xFF005AA0.toInt(), "T"),
        "copenhagen" to BadgeStyle.SolidLetter(0xFF003F6B.toInt(), "M"),
        "helsinki" to BadgeStyle.SolidLetter(0xFFFF6600.toInt(), "M", roundedSquare = true),
        "warsaw" to BadgeStyle.SolidLetter(0xFFD61F26.toInt(), "M", roundedSquare = true),
        "prague" to BadgeStyle.SolidLetter(0xFF00843D.toInt(), "M", roundedSquare = true),
        "budapest" to BadgeStyle.SolidLetter(0xFF005AA0.toInt(), "M"),
        "moscow" to BadgeStyle.RingLetter(0xFFDA291C.toInt(), "M", thinRing = false),
        "stpetersburg" to BadgeStyle.SolidLetter(0xFF0055A4.toInt(), "M"),

        // ── 北美 & 拉美 & 澳非 & 中东 ──
        "nyc" to BadgeStyle.DynamicBullet(LineCodeMode.ALPHANUM),
        "boston" to BadgeStyle.RingLetter(0xFF1A1A1A.toInt(), "T"),
        "dc" to BadgeStyle.SolidLetter(0xFF222222.toInt(), "M", roundedSquare = true),
        "chicago" to BadgeStyle.SolidLetter(0xFF0056A3.toInt(), "L", roundedSquare = true),
        "toronto" to BadgeStyle.SolidLetter(0xFFDA291C.toInt(), "T"),
        "montreal" to BadgeStyle.SolidLetter(0xFF009EE0.toInt(), "M"),
        "sf" to BadgeStyle.SolidLetter(0xFF0099D8.toInt(), "B", roundedSquare = true),
        "sydney" to BadgeStyle.SolidLetter(0xFF009B77.toInt(), "M"),
        "dubai" to BadgeStyle.SolidLetter(0xFFE30613.toInt(), "M", roundedSquare = true),
        "istanbul" to BadgeStyle.SolidLetter(0xFFE30613.toInt(), "M"),
        "mexicocity" to BadgeStyle.SolidLetter(0xFFF04E98.toInt(), "M", roundedSquare = true),
        "buenosaires" to BadgeStyle.DynamicBullet(LineCodeMode.ALPHANUM),
    )

    fun render(
        density: Float,
        cityId: String,
        firstLineName: String,
        colorHex: String,
    ): Bitmap {
        val d = density.coerceAtLeast(2f)
        val size = (28f * d).toInt()
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val s = size.toFloat()
        val cx = s / 2f
        val cy = s / 2f
        val hex = TransitIsland.resolveAccentColor(colorHex)
        val lineColor = runCatching { Color.parseColor(hex) }.getOrDefault(0xFF1677FF.toInt())
        val isLightLine = TransitIsland.isLightHexColor(hex)

        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        fun drawText(label: String, color: Int, ratio: Float) {
            val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                textSize = s * ratio
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            val fm = tp.fontMetrics
            canvas.drawText(label, cx, cy - (fm.ascent + fm.descent) / 2f, tp)
        }

        fun drawTrainGlyph(bgColor: Int, isLightBg: Boolean) {
            fill.color = bgColor
            canvas.drawCircle(cx, cy, s * 0.49f, fill)
            val fg = if (isLightBg) 0xFF111111.toInt() else Color.WHITE
            fill.color = fg
            canvas.drawRoundRect(RectF(s * 0.27f, s * 0.21f, s * 0.73f, s * 0.69f), s * 0.11f, s * 0.11f, fill)
            fill.color = bgColor
            canvas.drawRoundRect(RectF(s * 0.34f, s * 0.29f, s * 0.66f, s * 0.47f), s * 0.04f, s * 0.04f, fill)
            canvas.drawCircle(s * 0.38f, s * 0.59f, s * 0.045f, fill)
            canvas.drawCircle(s * 0.62f, s * 0.59f, s * 0.045f, fill)
            stroke.color = fg
            stroke.strokeWidth = s * 0.065f
            canvas.drawLine(s * 0.38f, s * 0.72f, s * 0.30f, s * 0.81f, stroke)
            canvas.drawLine(s * 0.62f, s * 0.72f, s * 0.70f, s * 0.81f, stroke)
        }

        when (val style = CITY_STYLES[cityId.lowercase()]) {
            is BadgeStyle.SolidLetter -> {
                fill.color = style.bgColor
                if (style.roundedSquare) {
                    val pad = s * 0.06f
                    canvas.drawRoundRect(RectF(pad, pad, s - pad, s - pad), s * 0.22f, s * 0.22f, fill)
                } else {
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                }
                style.borderColor?.let { bc ->
                    stroke.color = bc
                    stroke.strokeWidth = s * 0.07f
                    canvas.drawCircle(cx, cy, s * 0.44f, stroke)
                }
                drawText(style.letter, style.textColor, 0.56f)
            }
            is BadgeStyle.RingLetter -> {
                fill.color = Color.WHITE
                canvas.drawCircle(cx, cy, s * 0.48f, fill)
                stroke.color = style.ringColor
                stroke.strokeWidth = if (style.thinRing) s * 0.09f else s * 0.14f
                canvas.drawCircle(cx, cy, if (style.thinRing) s * 0.43f else s * 0.40f, stroke)
                drawText(style.letter, style.textColor, if (style.thinRing) 0.52f else 0.46f)
            }
            is BadgeStyle.DynamicLineRing -> {
                val code = extractLineCode(style.mode, firstLineName)
                fill.color = Color.WHITE
                canvas.drawCircle(cx, cy, s * 0.48f, fill)
                stroke.color = lineColor
                stroke.strokeWidth = s * 0.16f
                canvas.drawCircle(cx, cy, s * 0.40f, stroke)
                drawText(code, 0xFF1A1A1A.toInt(), if (code.length >= 2) 0.36f else 0.44f)
            }
            is BadgeStyle.DynamicBullet -> {
                val code = extractLineCode(style.mode, firstLineName)
                fill.color = lineColor
                canvas.drawCircle(cx, cy, s * 0.49f, fill)
                val fg = if (isLightLine) 0xFF111111.toInt() else Color.WHITE
                drawText(code, fg, if (code.length >= 2) 0.44f else 0.56f)
            }
            is BadgeStyle.Roundel -> {
                fill.color = Color.WHITE
                canvas.drawCircle(cx, cy, s * 0.48f, fill)
                stroke.color = style.ringColor
                stroke.strokeWidth = s * 0.17f
                canvas.drawCircle(cx, cy, s * 0.34f, stroke)
                fill.color = style.barColor
                canvas.drawRoundRect(RectF(s * 0.04f, s * 0.39f, s * 0.96f, s * 0.61f), s * 0.04f, s * 0.04f, fill)
            }
            is BadgeStyle.Diamond -> {
                val path = Path().apply {
                    moveTo(cx, s * 0.08f)
                    lineTo(s * 0.92f, cy)
                    lineTo(cx, s * 0.92f)
                    lineTo(s * 0.08f, cy)
                    close()
                }
                fill.color = style.fillColor
                canvas.drawPath(path, fill)
                stroke.color = style.strokeColor
                stroke.strokeWidth = s * 0.09f
                canvas.drawPath(path, stroke)
                drawText(style.letter, style.textColor, 0.42f)
            }
            is BadgeStyle.Custom -> when (style.kind) {
                CustomKind.HK_MTR -> {
                    fill.color = 0xFFAC1D37.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = s * 0.085f
                    canvas.drawArc(RectF(s * 0.24f, s * 0.14f, s * 0.76f, s * 0.46f), 20f, 140f, false, stroke)
                    canvas.drawArc(RectF(s * 0.24f, s * 0.54f, s * 0.76f, s * 0.86f), 200f, 140f, false, stroke)
                    canvas.drawLine(cx, s * 0.30f, cx, s * 0.70f, stroke)
                }
                CustomKind.TAIPEI_MRT -> {
                    fill.color = 0xFF0070BD.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = s * 0.095f
                    canvas.drawArc(RectF(s * 0.18f, s * 0.24f, s * 0.62f, s * 0.68f), 200f, 150f, false, stroke)
                    canvas.drawArc(RectF(s * 0.38f, s * 0.34f, s * 0.82f, s * 0.78f), 20f, 150f, false, stroke)
                    fill.color = 0xFF00A859.toInt()
                    canvas.drawCircle(s * 0.72f, s * 0.30f, s * 0.075f, fill)
                }
                CustomKind.OSAKA_METRO -> {
                    fill.color = 0xFF003B8E.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = 0x66FFFFFF
                    stroke.strokeWidth = s * 0.055f
                    canvas.drawCircle(cx, cy, s * 0.40f, stroke)
                    drawText("M", Color.WHITE, 0.50f)
                }
                CustomKind.TRAIN_GLYPH -> drawTrainGlyph(lineColor, isLightLine)
            }
            null -> drawTrainGlyph(lineColor, isLightLine)
        }
        return bmp
    }

    private fun extractLineCode(mode: LineCodeMode, lineName: String): String = when (mode) {
        LineCodeMode.TOKYO_LETTER -> when {
            lineName.contains("银座") || lineName.contains("銀座") -> "G"
            lineName.contains("丸之内") || lineName.contains("丸ノ内") -> "M"
            lineName.contains("日比谷") -> "H"
            lineName.contains("东西") || lineName.contains("東西") -> "T"
            lineName.contains("千代田") -> "C"
            lineName.contains("有乐町") || lineName.contains("有楽町") -> "Y"
            lineName.contains("半藏门") || lineName.contains("半蔵門") -> "Z"
            lineName.contains("南北") -> "N"
            lineName.contains("副都心") -> "F"
            lineName.contains("浅草") || lineName.contains("淺草") -> "A"
            lineName.contains("三田") -> "I"
            lineName.contains("新宿") -> "S"
            lineName.contains("大江户") || lineName.contains("大江戸") -> "E"
            else -> "M"
        }
        LineCodeMode.DIGITS -> Regex("\\d+").find(lineName)?.value?.take(2) ?: "M"
        LineCodeMode.ALPHANUM -> lineName.takeWhile { it.isLetterOrDigit() }.ifEmpty { "M" }.take(2)
    }
}
