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
    private enum class CustomKind {
        // 内地 18 城原创极简几何抽象标
        CN_BEIJING, CN_SHANGHAI, CN_GUANGZHOU, CN_SHENZHEN, CN_NANJING, CN_CHONGQING,
        CN_CHENGDU, CN_HANGZHOU, CN_WUHAN, CN_XIAN, CN_SUZHOU, CN_TIANJIN,
        CN_CHANGSHA, CN_ZHENGZHOU, CN_QINGDAO, CN_XIAMEN, CN_HEFEI, CN_NINGBO,
        // 港澳台与海外手绘标
        HK_MTR, TAIPEI_MRT, OSAKA_METRO, TRAIN_GLYPH,
    }

    /**
     * 声明式城市徽章配置表（一行一城，覆盖内地 18 城 + 全球 52+ 标志性地铁系统）。
     * 未列出的城市自动回退到「首线官方色圆底 + 极简地铁列车剪影」。
     */
    private val CITY_STYLES: Map<String, BadgeStyle> = mapOf(
        // ── 中国内地 18 大地铁城市（全量原创抽象几何标） ──
        "beijing" to BadgeStyle.Custom(CustomKind.CN_BEIJING),
        "shanghai" to BadgeStyle.Custom(CustomKind.CN_SHANGHAI),
        "guangzhou" to BadgeStyle.Custom(CustomKind.CN_GUANGZHOU),
        "shenzhen" to BadgeStyle.Custom(CustomKind.CN_SHENZHEN),
        "nanjing" to BadgeStyle.Custom(CustomKind.CN_NANJING),
        "chongqing" to BadgeStyle.Custom(CustomKind.CN_CHONGQING),
        "chengdu" to BadgeStyle.Custom(CustomKind.CN_CHENGDU),
        "hangzhou" to BadgeStyle.Custom(CustomKind.CN_HANGZHOU),
        "wuhan" to BadgeStyle.Custom(CustomKind.CN_WUHAN),
        "xian" to BadgeStyle.Custom(CustomKind.CN_XIAN),
        "suzhou" to BadgeStyle.Custom(CustomKind.CN_SUZHOU),
        "tianjin" to BadgeStyle.Custom(CustomKind.CN_TIANJIN),
        "changsha" to BadgeStyle.Custom(CustomKind.CN_CHANGSHA),
        "zhengzhou" to BadgeStyle.Custom(CustomKind.CN_ZHENGZHOU),
        "qingdao" to BadgeStyle.Custom(CustomKind.CN_QINGDAO),
        "xiamen" to BadgeStyle.Custom(CustomKind.CN_XIAMEN),
        "hefei" to BadgeStyle.Custom(CustomKind.CN_HEFEI),
        "ningbo" to BadgeStyle.Custom(CustomKind.CN_NINGBO),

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
                CustomKind.CN_BEIJING -> {
                    // 北京：深蓝底 + 白色开口双环隧道拱
                    fill.color = 0xFF00529B.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = s * 0.085f
                    canvas.drawArc(RectF(s * 0.18f, s * 0.18f, s * 0.82f, s * 0.82f), 25f, 310f, false, stroke)
                    canvas.drawArc(RectF(s * 0.32f, s * 0.32f, s * 0.68f, s * 0.68f), 195f, 240f, false, stroke)
                    canvas.drawLine(cx, cy, s * 0.72f, cy, stroke)
                }
                CustomKind.CN_SHANGHAI -> {
                    // 上海：正红底 + 相向双弧拱门几何标
                    fill.color = 0xFFE4002B.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = s * 0.09f
                    canvas.drawArc(RectF(s * 0.18f, s * 0.24f, s * 0.56f, s * 0.78f), 195f, 155f, false, stroke)
                    canvas.drawArc(RectF(s * 0.44f, s * 0.24f, s * 0.82f, s * 0.78f), 190f, 155f, false, stroke)
                    canvas.drawLine(s * 0.22f, s * 0.50f, s * 0.22f, s * 0.72f, stroke)
                    canvas.drawLine(s * 0.78f, s * 0.50f, s * 0.78f, s * 0.72f, stroke)
                }
                CustomKind.CN_GUANGZHOU -> {
                    // 广州：羊角红底 + 白色极简对称双弧羊角
                    fill.color = 0xFFC8102E.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = s * 0.095f
                    canvas.drawArc(RectF(s * 0.16f, s * 0.24f, s * 0.50f, s * 0.72f), 255f, 120f, false, stroke)
                    canvas.drawArc(RectF(s * 0.50f, s * 0.24f, s * 0.84f, s * 0.72f), 165f, 120f, false, stroke)
                    canvas.drawLine(cx, s * 0.46f, cx, s * 0.78f, stroke)
                }
                CustomKind.CN_SHENZHEN -> {
                    // 深圳：翡翠绿底 + 白色外半弧与中央横贯轨道线
                    fill.color = 0xFF00A859.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = s * 0.09f
                    canvas.drawArc(RectF(s * 0.24f, s * 0.24f, s * 0.76f, s * 0.76f), 205f, 130f, false, stroke)
                    canvas.drawArc(RectF(s * 0.24f, s * 0.24f, s * 0.76f, s * 0.76f), 25f, 130f, false, stroke)
                    canvas.drawLine(s * 0.20f, cy, s * 0.80f, cy, stroke)
                }
                CustomKind.CN_NANJING -> {
                    // 南京：梅花红底 + 极简五瓣梅花几何标
                    fill.color = 0xFFD6001C.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    fill.color = Color.WHITE
                    val orbit = s * 0.19f
                    val petalR = s * 0.115f
                    for (k in 0 until 5) {
                        val rad = Math.toRadians(-90.0 + k * 72.0)
                        val px = cx + (kotlin.math.cos(rad) * orbit).toFloat()
                        val py = cy + (kotlin.math.sin(rad) * orbit).toFloat()
                        canvas.drawCircle(px, py, petalR, fill)
                    }
                    fill.color = 0xFFD6001C.toInt()
                    canvas.drawCircle(cx, cy, s * 0.105f, fill)
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.045f, fill)
                }
                CustomKind.CN_CHONGQING -> {
                    // 重庆：山城绿底 + 白色圆环与明黄斜穿单轨
                    fill.color = 0xFF007A33.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = s * 0.085f
                    canvas.drawArc(RectF(s * 0.22f, s * 0.22f, s * 0.78f, s * 0.78f), 40f, 280f, false, stroke)
                    stroke.color = 0xFFF4DA40.toInt()
                    stroke.strokeWidth = s * 0.095f
                    canvas.drawLine(s * 0.20f, s * 0.68f, s * 0.80f, s * 0.32f, stroke)
                }
                CustomKind.CN_CHENGDU -> {
                    // 成都：天府蓝底 + 白色双流线波浪 + 翡翠绿点
                    fill.color = 0xFF0072CE.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = s * 0.085f
                    canvas.drawArc(RectF(s * 0.18f, s * 0.24f, s * 0.62f, s * 0.62f), 190f, 160f, false, stroke)
                    canvas.drawArc(RectF(s * 0.38f, s * 0.38f, s * 0.82f, s * 0.76f), 10f, 160f, false, stroke)
                    fill.color = 0xFF00A859.toInt()
                    canvas.drawCircle(cx, cy, s * 0.075f, fill)
                }
                CustomKind.CN_HANGZHOU -> {
                    // 杭州：杭铁红底 + 西湖双拱桥流线
                    fill.color = 0xFFD71920.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = s * 0.085f
                    canvas.drawArc(RectF(s * 0.18f, s * 0.32f, s * 0.54f, s * 0.76f), 180f, 180f, false, stroke)
                    canvas.drawArc(RectF(s * 0.46f, s * 0.32f, s * 0.82f, s * 0.76f), 180f, 180f, false, stroke)
                    canvas.drawLine(s * 0.20f, s * 0.68f, s * 0.80f, s * 0.68f, stroke)
                }
                CustomKind.CN_WUHAN -> {
                    // 武汉：江城蓝底 + 两江双峰折线轨
                    fill.color = 0xFF0078C8.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = s * 0.085f
                    val p = Path().apply {
                        moveTo(s * 0.20f, s * 0.34f)
                        lineTo(s * 0.35f, s * 0.68f)
                        lineTo(cx, s * 0.42f)
                        lineTo(s * 0.65f, s * 0.68f)
                        lineTo(s * 0.80f, s * 0.34f)
                    }
                    canvas.drawPath(p, stroke)
                }
                CustomKind.CN_XIAN -> {
                    // 西安：古都朱红底 + 城门双拱轮廓
                    fill.color = 0xFFB81C22.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = s * 0.085f
                    canvas.drawLine(s * 0.22f, s * 0.34f, s * 0.78f, s * 0.34f, stroke)
                    canvas.drawArc(RectF(s * 0.28f, s * 0.44f, s * 0.72f, s * 0.86f), 180f, 180f, false, stroke)
                    canvas.drawLine(s * 0.28f, s * 0.65f, s * 0.28f, s * 0.72f, stroke)
                    canvas.drawLine(s * 0.72f, s * 0.65f, s * 0.72f, s * 0.72f, stroke)
                }
                CustomKind.CN_SUZHOU -> {
                    // 苏州：园林绿底 + 对称双环花窗
                    fill.color = 0xFF008C45.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = s * 0.08f
                    canvas.drawCircle(s * 0.40f, s * 0.42f, s * 0.16f, stroke)
                    canvas.drawCircle(s * 0.60f, s * 0.58f, s * 0.16f, stroke)
                }
                CustomKind.CN_TIANJIN -> {
                    // 天津：津门红底 + 海河双环交汇
                    fill.color = 0xFFDA291C.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = s * 0.085f
                    canvas.drawCircle(cx, s * 0.42f, s * 0.20f, stroke)
                    canvas.drawLine(s * 0.24f, s * 0.72f, s * 0.76f, s * 0.72f, stroke)
                }
                CustomKind.CN_CHANGSHA -> {
                    // 长沙：星城红底 + 极简星芒轨道标
                    fill.color = 0xFFE60012.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = s * 0.085f
                    canvas.drawLine(cx, s * 0.22f, cx, s * 0.78f, stroke)
                    canvas.drawLine(s * 0.24f, s * 0.36f, s * 0.76f, s * 0.64f, stroke)
                    canvas.drawLine(s * 0.76f, s * 0.36f, s * 0.24f, s * 0.64f, stroke)
                }
                CustomKind.CN_ZHENGZHOU -> {
                    // 郑州：中原红底 + 十字枢纽双轨
                    fill.color = 0xFFDF0024.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = s * 0.085f
                    canvas.drawLine(s * 0.24f, cy, s * 0.76f, cy, stroke)
                    canvas.drawLine(cx, s * 0.24f, cx, s * 0.76f, stroke)
                    canvas.drawCircle(cx, cy, s * 0.12f, stroke)
                }
                CustomKind.CN_QINGDAO -> {
                    // 青岛：海湾绿底 + 圆环浪尾
                    fill.color = 0xFF00843D.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = s * 0.085f
                    canvas.drawCircle(cx, cy, s * 0.24f, stroke)
                    canvas.drawLine(s * 0.56f, s * 0.56f, s * 0.76f, s * 0.76f, stroke)
                }
                CustomKind.CN_XIAMEN -> {
                    // 厦门：鹭岛蓝底 + 展翅海鸥双弧
                    fill.color = 0xFF0066B3.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = s * 0.09f
                    canvas.drawArc(RectF(s * 0.16f, s * 0.36f, s * 0.52f, s * 0.72f), 200f, 140f, false, stroke)
                    canvas.drawArc(RectF(s * 0.48f, s * 0.36f, s * 0.84f, s * 0.72f), 200f, 140f, false, stroke)
                }
                CustomKind.CN_HEFEI -> {
                    // 合肥：徽派红底 + 对称双轨拱
                    fill.color = 0xFFD71920.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = s * 0.085f
                    canvas.drawLine(s * 0.32f, s * 0.26f, s * 0.32f, s * 0.74f, stroke)
                    canvas.drawLine(s * 0.68f, s * 0.26f, s * 0.68f, s * 0.74f, stroke)
                    canvas.drawArc(RectF(s * 0.32f, s * 0.38f, s * 0.68f, s * 0.68f), 180f, 180f, false, stroke)
                }
                CustomKind.CN_NINGBO -> {
                    // 宁波：港城蓝底 + 海波三叠弧
                    fill.color = 0xFF0070BD.toInt()
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = s * 0.08f
                    canvas.drawArc(RectF(s * 0.24f, s * 0.22f, s * 0.76f, s * 0.50f), 200f, 140f, false, stroke)
                    canvas.drawArc(RectF(s * 0.20f, s * 0.38f, s * 0.80f, s * 0.66f), 200f, 140f, false, stroke)
                    canvas.drawArc(RectF(s * 0.26f, s * 0.54f, s * 0.74f, s * 0.82f), 200f, 140f, false, stroke)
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
