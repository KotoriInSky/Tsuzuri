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
        // 内地 45 城原创极简几何徽章（覆盖全国全部已开通城市轨道交通城市）
        CN_BEIJING, CN_SHANGHAI, CN_GUANGZHOU, CN_SHENZHEN, CN_NANJING, CN_CHONGQING,
        CN_CHENGDU, CN_HANGZHOU, CN_WUHAN, CN_XIAN, CN_SUZHOU, CN_TIANJIN,
        CN_CHANGSHA, CN_ZHENGZHOU, CN_QINGDAO, CN_XIAMEN, CN_HEFEI, CN_NINGBO,
        CN_SHENYANG, CN_DALIAN, CN_HARBIN, CN_CHANGCHUN,
        CN_JINAN, CN_WUXI, CN_CHANGZHOU, CN_XUZHOU,
        CN_NANTONG, CN_FUZHOU, CN_NANCHANG, CN_KUNMING,
        CN_GUIYANG, CN_NANNING, CN_SHIJIAZHUANG, CN_TAIYUAN,
        CN_HOHHOT, CN_LANZHOU, CN_URUMQI, CN_FOSHAN,
        CN_DONGGUAN, CN_LUOYANG, CN_WUHU, CN_SHAOXING,
        CN_WENZHOU, CN_JINHUA, CN_TAIZHOU,
        // 港澳台与海外手绘标
        HK_MTR, TAIPEI_MRT, OSAKA_METRO, TRAIN_GLYPH,
    }

    /**
     * 声明式城市徽章配置表（一行一城，覆盖内地 18 城 + 全球 52+ 标志性地铁系统）。
     * 未列出的城市自动回退到「首线官方色圆底 + 极简地铁列车剪影」。
     */
    private val CITY_STYLES: Map<String, BadgeStyle> = mapOf(
        // ── 中国内地 45 座地铁城市（全国全覆盖极简几何标） ──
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
        "shenyang" to BadgeStyle.Custom(CustomKind.CN_SHENYANG),
        "dalian" to BadgeStyle.Custom(CustomKind.CN_DALIAN),
        "harbin" to BadgeStyle.Custom(CustomKind.CN_HARBIN),
        "changchun" to BadgeStyle.Custom(CustomKind.CN_CHANGCHUN),
        "jinan" to BadgeStyle.Custom(CustomKind.CN_JINAN),
        "wuxi" to BadgeStyle.Custom(CustomKind.CN_WUXI),
        "changzhou" to BadgeStyle.Custom(CustomKind.CN_CHANGZHOU),
        "xuzhou" to BadgeStyle.Custom(CustomKind.CN_XUZHOU),
        "nantong" to BadgeStyle.Custom(CustomKind.CN_NANTONG),
        "fuzhou" to BadgeStyle.Custom(CustomKind.CN_FUZHOU),
        "nanchang" to BadgeStyle.Custom(CustomKind.CN_NANCHANG),
        "kunming" to BadgeStyle.Custom(CustomKind.CN_KUNMING),
        "guiyang" to BadgeStyle.Custom(CustomKind.CN_GUIYANG),
        "nanning" to BadgeStyle.Custom(CustomKind.CN_NANNING),
        "shijiazhuang" to BadgeStyle.Custom(CustomKind.CN_SHIJIAZHUANG),
        "taiyuan" to BadgeStyle.Custom(CustomKind.CN_TAIYUAN),
        "hohhot" to BadgeStyle.Custom(CustomKind.CN_HOHHOT),
        "lanzhou" to BadgeStyle.Custom(CustomKind.CN_LANZHOU),
        "urumqi" to BadgeStyle.Custom(CustomKind.CN_URUMQI),
        "foshan" to BadgeStyle.Custom(CustomKind.CN_FOSHAN),
        "dongguan" to BadgeStyle.Custom(CustomKind.CN_DONGGUAN),
        "luoyang" to BadgeStyle.Custom(CustomKind.CN_LUOYANG),
        "wuhu" to BadgeStyle.Custom(CustomKind.CN_WUHU),
        "shaoxing" to BadgeStyle.Custom(CustomKind.CN_SHAOXING),
        "wenzhou" to BadgeStyle.Custom(CustomKind.CN_WENZHOU),
        "jinhua" to BadgeStyle.Custom(CustomKind.CN_JINHUA),
        "taizhou" to BadgeStyle.Custom(CustomKind.CN_TAIZHOU),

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
                    // 北京：白底圆 + 深蓝外环 G 与居中圆角 D
                    val blue = 0xFF004A98.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = blue
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeWidth = s * 0.088f
                    canvas.drawArc(RectF(s * 0.14f, s * 0.14f, s * 0.86f, s * 0.86f), 6f, 330f, false, stroke)
                    canvas.drawLine(s * 0.64f, cy, s * 0.88f, cy, stroke)
                    val dPath = Path().apply {
                        moveTo(s * 0.35f, s * 0.34f)
                        lineTo(s * 0.51f, s * 0.34f)
                        arcTo(RectF(s * 0.38f, s * 0.34f, s * 0.65f, s * 0.66f), -90f, 180f, false)
                        lineTo(s * 0.35f, s * 0.66f)
                        close()
                    }
                    stroke.strokeWidth = s * 0.082f
                    stroke.strokeJoin = Paint.Join.MITER
                    canvas.drawPath(dPath, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeJoin = Paint.Join.ROUND
                }
                CustomKind.CN_SHANGHAI -> {
                    // 上海：白底圆 + 正红上下开口环 + 中央双峰 M
                    val red = 0xFFE60012.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = red
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeJoin = Paint.Join.MITER
                    stroke.strokeWidth = s * 0.095f
                    canvas.drawArc(RectF(s * 0.14f, s * 0.14f, s * 0.86f, s * 0.86f), 178f, 166f, false, stroke)
                    canvas.drawArc(RectF(s * 0.14f, s * 0.14f, s * 0.86f, s * 0.86f), -2f, 166f, false, stroke)
                    val mPath = Path().apply {
                        moveTo(s * 0.15f, s * 0.53f)
                        lineTo(s * 0.30f, s * 0.53f)
                        lineTo(s * 0.40f, s * 0.40f)
                        lineTo(cx, s * 0.51f)
                        lineTo(s * 0.60f, s * 0.40f)
                        lineTo(s * 0.70f, s * 0.53f)
                        lineTo(s * 0.85f, s * 0.53f)
                    }
                    stroke.strokeWidth = s * 0.092f
                    canvas.drawPath(mPath, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeJoin = Paint.Join.ROUND
                }
                CustomKind.CN_GUANGZHOU -> {
                    // 广州：白底圆 + 羊角红对称双外翻弧「羊角 Y」
                    val red = 0xFFC8102E.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = red
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeWidth = s * 0.092f
                    val leftHorn = Path().apply {
                        moveTo(s * 0.22f, s * 0.25f)
                        cubicTo(s * 0.35f, s * 0.26f, s * 0.42f, s * 0.37f, s * 0.42f, s * 0.52f)
                        lineTo(s * 0.42f, s * 0.77f)
                    }
                    val rightHorn = Path().apply {
                        moveTo(s * 0.78f, s * 0.25f)
                        cubicTo(s * 0.65f, s * 0.26f, s * 0.58f, s * 0.37f, s * 0.58f, s * 0.52f)
                        lineTo(s * 0.58f, s * 0.77f)
                    }
                    canvas.drawPath(leftHorn, stroke)
                    canvas.drawPath(rightHorn, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                }
                CustomKind.CN_SHENZHEN -> {
                    // 深圳：白底圆 + 翡翠绿上下双半圆与双平行竖轨
                    val green = 0xFF00A859.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = green
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeWidth = s * 0.088f
                    canvas.drawArc(RectF(s * 0.22f, s * 0.04f, s * 0.78f, s * 0.46f), 15f, 150f, false, stroke)
                    canvas.drawArc(RectF(s * 0.22f, s * 0.54f, s * 0.78f, s * 0.96f), 195f, 150f, false, stroke)
                    canvas.drawLine(s * 0.41f, s * 0.16f, s * 0.41f, s * 0.84f, stroke)
                    canvas.drawLine(s * 0.59f, s * 0.16f, s * 0.59f, s * 0.84f, stroke)
                    stroke.strokeWidth = s * 0.075f
                    canvas.drawLine(s * 0.41f, cy, s * 0.59f, cy, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                }
                CustomKind.CN_NANJING -> {
                    // 南京：白底圆 + 正红五瓣梅花 + 白色倒 U 拱与出头竖柱
                    val red = 0xFFD6001C.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    fill.color = red
                    val orbit = s * 0.205f
                    val petalR = s * 0.175f
                    for (k in 0 until 5) {
                        val rad = Math.toRadians(-90.0 + k * 72.0)
                        val px = cx + (kotlin.math.cos(rad) * orbit).toFloat()
                        val py = s * 0.51f + (kotlin.math.sin(rad) * orbit).toFloat()
                        canvas.drawCircle(px, py, petalR, fill)
                    }
                    canvas.drawCircle(cx, s * 0.51f, s * 0.21f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeWidth = s * 0.072f
                    canvas.drawArc(RectF(s * 0.30f, s * 0.35f, s * 0.70f, s * 0.75f), 150f, 240f, false, stroke)
                    canvas.drawLine(cx, s * 0.24f, cx, s * 0.72f, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                }
                CustomKind.CN_CHONGQING -> {
                    // 重庆：白底圆 + 深绿斜体 CRT 列车剪影
                    val green = 0xFF007A33.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = green
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeJoin = Paint.Join.MITER
                    stroke.strokeWidth = s * 0.068f
                    val cPath = Path().apply {
                        moveTo(s * 0.34f, s * 0.37f)
                        lineTo(s * 0.22f, s * 0.37f)
                        lineTo(s * 0.14f, s * 0.63f)
                        lineTo(s * 0.30f, s * 0.63f)
                    }
                    val rPath = Path().apply {
                        moveTo(s * 0.39f, s * 0.64f)
                        lineTo(s * 0.47f, s * 0.37f)
                        lineTo(s * 0.61f, s * 0.37f)
                        lineTo(s * 0.58f, s * 0.50f)
                        lineTo(s * 0.44f, s * 0.50f)
                    }
                    canvas.drawPath(cPath, stroke)
                    canvas.drawPath(rPath, stroke)
                    canvas.drawLine(s * 0.53f, s * 0.50f, s * 0.58f, s * 0.64f, stroke)
                    canvas.drawLine(s * 0.67f, s * 0.37f, s * 0.87f, s * 0.37f, stroke)
                    canvas.drawLine(s * 0.76f, s * 0.37f, s * 0.69f, s * 0.64f, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeJoin = Paint.Join.ROUND
                }
                CustomKind.CN_CHENGDU -> {
                    // 成都：白底圆 + 清秀蓝流线型飞驰列车与蜀山波浪
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    fill.color = 0xFF0072CE.toInt()
                    val wave = Path().apply {
                        moveTo(s * 0.14f, s * 0.60f)
                        cubicTo(s * 0.18f, s * 0.38f, s * 0.34f, s * 0.31f, s * 0.52f, s * 0.38f)
                        cubicTo(s * 0.66f, s * 0.44f, s * 0.78f, s * 0.51f, s * 0.88f, s * 0.56f)
                        cubicTo(s * 0.70f, s * 0.52f, s * 0.52f, s * 0.45f, s * 0.37f, s * 0.48f)
                        cubicTo(s * 0.29f, s * 0.50f, s * 0.25f, s * 0.58f, s * 0.30f, s * 0.64f)
                        lineTo(s * 0.18f, s * 0.64f)
                        close()
                    }
                    canvas.drawPath(wave, fill)
                    fill.color = 0xFF38A1E5.toInt()
                    val inner = Path().apply {
                        moveTo(s * 0.28f, s * 0.57f)
                        cubicTo(s * 0.36f, s * 0.47f, s * 0.52f, s * 0.46f, s * 0.83f, s * 0.56f)
                        cubicTo(s * 0.58f, s * 0.52f, s * 0.42f, s * 0.52f, s * 0.28f, s * 0.57f)
                        close()
                    }
                    canvas.drawPath(inner, fill)
                }
                CustomKind.CN_HANGZHOU -> {
                    // 杭州：白底圆 + 正红细外环 + 居中粗体小写 hm
                    val red = 0xFFE60012.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = red
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeWidth = s * 0.062f
                    canvas.drawArc(RectF(s * 0.14f, s * 0.14f, s * 0.86f, s * 0.86f), 102f, 156f, false, stroke)
                    canvas.drawArc(RectF(s * 0.14f, s * 0.14f, s * 0.86f, s * 0.86f), -78f, 156f, false, stroke)
                    stroke.strokeWidth = s * 0.088f
                    canvas.drawLine(s * 0.32f, s * 0.24f, s * 0.32f, s * 0.72f, stroke)
                    val mArch = Path().apply {
                        moveTo(s * 0.32f, s * 0.52f)
                        arcTo(RectF(s * 0.32f, s * 0.42f, s * 0.52f, s * 0.62f), 180f, 180f, false)
                        lineTo(s * 0.52f, s * 0.72f)
                        moveTo(s * 0.52f, s * 0.52f)
                        arcTo(RectF(s * 0.52f, s * 0.42f, s * 0.72f, s * 0.62f), 180f, 180f, false)
                        lineTo(s * 0.72f, s * 0.72f)
                    }
                    canvas.drawPath(mArch, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                }
                CustomKind.CN_WUHAN -> {
                    // 武汉：白底圆 + 上红粗体 M + 下深蓝 WH 倒影三段水波
                    val red = 0xFFE60012.toInt()
                    val navy = 0xFF002E8A.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = red
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeJoin = Paint.Join.MITER
                    stroke.strokeWidth = s * 0.092f
                    val mPath = Path().apply {
                        moveTo(s * 0.23f, s * 0.59f)
                        lineTo(s * 0.23f, s * 0.24f)
                        lineTo(cx, s * 0.54f)
                        lineTo(s * 0.77f, s * 0.24f)
                        lineTo(s * 0.77f, s * 0.59f)
                    }
                    canvas.drawPath(mPath, stroke)
                    stroke.color = navy
                    stroke.strokeWidth = s * 0.062f
                    val wPath = Path().apply {
                        moveTo(s * 0.22f, s * 0.69f)
                        lineTo(s * 0.34f, s * 0.69f)
                        lineTo(cx, s * 0.61f)
                        lineTo(s * 0.66f, s * 0.69f)
                        lineTo(s * 0.78f, s * 0.69f)
                    }
                    canvas.drawPath(wPath, stroke)
                    stroke.strokeWidth = s * 0.058f
                    canvas.drawLine(s * 0.22f, s * 0.78f, s * 0.38f, s * 0.78f, stroke)
                    canvas.drawLine(s * 0.43f, s * 0.78f, s * 0.57f, s * 0.78f, stroke)
                    canvas.drawLine(s * 0.62f, s * 0.78f, s * 0.78f, s * 0.78f, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeJoin = Paint.Join.ROUND
                }
                CustomKind.CN_XIAN -> {
                    // 西安：经典中国红圆角方印「城墙章」+ 白色城垛双拱门
                    val red = 0xFFC8102E.toInt()
                    fill.color = red
                    val pad = s * 0.06f
                    canvas.drawRoundRect(RectF(pad, pad, s - pad, s - pad), s * 0.20f, s * 0.20f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeJoin = Paint.Join.MITER
                    stroke.strokeWidth = s * 0.070f
                    val wall = Path().apply {
                        moveTo(pad, s * 0.62f)
                        lineTo(s * 0.20f, s * 0.62f)
                        lineTo(s * 0.20f, s * 0.47f)
                        lineTo(s * 0.43f, s * 0.47f)
                        lineTo(s * 0.43f, s * 0.62f)
                        lineTo(s * 0.57f, s * 0.62f)
                        lineTo(s * 0.57f, s * 0.47f)
                        lineTo(s * 0.80f, s * 0.47f)
                        lineTo(s * 0.80f, s * 0.62f)
                        lineTo(s - pad, s * 0.62f)
                    }
                    canvas.drawPath(wall, stroke)
                    stroke.strokeWidth = s * 0.052f
                    canvas.drawArc(RectF(s * 0.25f, s * 0.53f, s * 0.38f, s * 0.71f), 180f, 180f, false, stroke)
                    canvas.drawArc(RectF(s * 0.62f, s * 0.53f, s * 0.75f, s * 0.71f), 180f, 180f, false, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeJoin = Paint.Join.ROUND
                }
                CustomKind.CN_SUZHOU -> {
                    // 苏州：白底圆 + 斜体流线型左上深蓝与右下酒红相向双轨 S
                    val navy = 0xFF0F3B78.toInt()
                    val wine = 0xFF8A243C.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeJoin = Paint.Join.ROUND
                    stroke.strokeWidth = s * 0.095f
                    stroke.color = navy
                    val topTrain = Path().apply {
                        moveTo(s * 0.78f, s * 0.27f)
                        lineTo(s * 0.43f, s * 0.27f)
                        cubicTo(s * 0.28f, s * 0.27f, s * 0.18f, s * 0.41f, s * 0.22f, s * 0.51f)
                        cubicTo(s * 0.24f, s * 0.55f, s * 0.30f, s * 0.55f, s * 0.38f, s * 0.55f)
                        lineTo(s * 0.58f, s * 0.55f)
                    }
                    canvas.drawPath(topTrain, stroke)
                    stroke.color = wine
                    val botTrain = Path().apply {
                        moveTo(s * 0.22f, s * 0.73f)
                        lineTo(s * 0.57f, s * 0.73f)
                        cubicTo(s * 0.72f, s * 0.73f, s * 0.82f, s * 0.59f, s * 0.78f, s * 0.49f)
                        cubicTo(s * 0.76f, s * 0.45f, s * 0.70f, s * 0.45f, s * 0.62f, s * 0.45f)
                        lineTo(s * 0.42f, s * 0.45f)
                    }
                    canvas.drawPath(botTrain, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                }
                CustomKind.CN_TIANJIN -> {
                    // 天津：正红圆底 + 白色横带与收窄竖道（红铆钉 + 白 T / 天）
                    val red = 0xFFD6001C.toInt()
                    val clip = Path().apply { addCircle(cx, cy, s * 0.49f, Path.Direction.CW) }
                    canvas.save()
                    canvas.clipPath(clip)
                    fill.color = red
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    fill.color = Color.WHITE
                    canvas.drawRect(RectF(0f, s * 0.42f, s * 0.44f, s * 0.52f), fill)
                    canvas.drawRect(RectF(s * 0.56f, s * 0.42f, s, s * 0.52f), fill)
                    val shaft = Path().apply {
                        moveTo(s * 0.44f, s * 0.52f)
                        lineTo(s * 0.56f, s * 0.52f)
                        lineTo(s * 0.63f, s)
                        lineTo(s * 0.37f, s)
                        close()
                    }
                    canvas.drawPath(shaft, fill)
                    canvas.restore()
                }
                CustomKind.CN_CHANGSHA -> {
                    // 长沙：白底圆 + 上红新月弧 + 中间深蓝流线快车 S + 下蓝半弧
                    val red = 0xFFE60012.toInt()
                    val navy = 0xFF0A1F8F.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = red
                    stroke.strokeWidth = s * 0.088f
                    canvas.drawArc(RectF(s * 0.18f, s * 0.15f, s * 0.82f, s * 0.72f), 195f, 150f, false, stroke)
                    stroke.color = navy
                    canvas.drawArc(RectF(s * 0.18f, s * 0.28f, s * 0.82f, s * 0.85f), 15f, 150f, false, stroke)
                    fill.color = navy
                    val train = Path().apply {
                        moveTo(s * 0.16f, s * 0.49f)
                        cubicTo(s * 0.24f, s * 0.37f, s * 0.46f, s * 0.38f, s * 0.82f, s * 0.49f)
                        lineTo(s * 0.76f, s * 0.57f)
                        lineTo(s * 0.22f, s * 0.54f)
                        close()
                    }
                    canvas.drawPath(train, fill)
                    fill.color = Color.WHITE
                    canvas.drawLine(s * 0.32f, s * 0.47f, s * 0.62f, s * 0.51f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.WHITE
                        strokeWidth = s * 0.042f
                        strokeCap = Paint.Cap.ROUND
                    })
                }
                CustomKind.CN_ZHENGZHOU -> {
                    // 郑州：白底圆 + 金黄色青铜回纹对称「中」字
                    val gold = 0xFFB88B32.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = gold
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeJoin = Paint.Join.MITER
                    stroke.strokeWidth = s * 0.092f
                    canvas.drawLine(cx, s * 0.16f, cx, s * 0.84f, stroke)
                    stroke.strokeWidth = s * 0.075f
                    val leftWing = Path().apply {
                        moveTo(s * 0.45f, s * 0.34f)
                        lineTo(s * 0.22f, s * 0.34f)
                        lineTo(s * 0.22f, s * 0.64f)
                        lineTo(s * 0.45f, s * 0.64f)
                    }
                    val rightWing = Path().apply {
                        moveTo(s * 0.55f, s * 0.34f)
                        lineTo(s * 0.78f, s * 0.34f)
                        lineTo(s * 0.78f, s * 0.64f)
                        lineTo(s * 0.55f, s * 0.64f)
                    }
                    canvas.drawPath(leftWing, stroke)
                    canvas.drawPath(rightWing, stroke)
                    stroke.strokeWidth = s * 0.062f
                    canvas.drawLine(s * 0.32f, s * 0.49f, s * 0.45f, s * 0.49f, stroke)
                    canvas.drawLine(s * 0.55f, s * 0.49f, s * 0.68f, s * 0.49f, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeJoin = Paint.Join.ROUND
                }
                CustomKind.CN_QINGDAO -> {
                    // 青岛：白底圆 + 深青绿 Q 外环、底部海浪尾与内拱隧道
                    val green = 0xFF115E3C.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = green
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeWidth = s * 0.092f
                    canvas.drawArc(RectF(s * 0.15f, s * 0.14f, s * 0.85f, s * 0.82f), 110f, 305f, false, stroke)
                    val waveTail = Path().apply {
                        moveTo(s * 0.20f, s * 0.81f)
                        cubicTo(s * 0.36f, s * 0.73f, s * 0.60f, s * 0.86f, s * 0.84f, s * 0.74f)
                    }
                    stroke.strokeWidth = s * 0.080f
                    canvas.drawPath(waveTail, stroke)
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeWidth = s * 0.082f
                    val arch = Path().apply {
                        moveTo(s * 0.35f, s * 0.72f)
                        lineTo(s * 0.35f, s * 0.50f)
                        arcTo(RectF(s * 0.35f, s * 0.35f, s * 0.65f, s * 0.65f), 180f, 180f, false)
                        lineTo(s * 0.65f, s * 0.72f)
                    }
                    canvas.drawPath(arch, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                }
                CustomKind.CN_XIAMEN -> {
                    // 厦门：白底圆 + 深蓝粗体 M + 底部交叉正红闽南屋顶 A
                    val navy = 0xFF002B7F.toInt()
                    val red = 0xFFD6001C.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeJoin = Paint.Join.ROUND
                    stroke.strokeWidth = s * 0.105f
                    stroke.color = navy
                    val mPath = Path().apply {
                        moveTo(s * 0.22f, s * 0.73f)
                        lineTo(s * 0.22f, s * 0.27f)
                        lineTo(cx, s * 0.52f)
                        lineTo(s * 0.78f, s * 0.27f)
                        lineTo(s * 0.78f, s * 0.73f)
                    }
                    canvas.drawPath(mPath, stroke)
                    stroke.color = red
                    val roof = Path().apply {
                        moveTo(s * 0.26f, s * 0.73f)
                        lineTo(cx, s * 0.50f)
                        lineTo(s * 0.74f, s * 0.73f)
                    }
                    canvas.drawPath(roof, stroke)
                }
                CustomKind.CN_HEFEI -> {
                    // 合肥：白底圆 + 红色双层圆角隧道拱内嵌圆润地铁车头
                    val red = 0xFFC9372C.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = red
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeJoin = Paint.Join.ROUND
                    // 外层粗隧道拱
                    stroke.strokeWidth = s * 0.082f
                    val outerArch = Path().apply {
                        moveTo(s * 0.18f, s * 0.75f)
                        lineTo(s * 0.19f, s * 0.45f)
                        cubicTo(s * 0.20f, s * 0.25f, s * 0.31f, s * 0.23f, cx, s * 0.23f)
                        cubicTo(s * 0.69f, s * 0.23f, s * 0.80f, s * 0.25f, s * 0.81f, s * 0.45f)
                        lineTo(s * 0.82f, s * 0.75f)
                    }
                    canvas.drawPath(outerArch, stroke)
                    // 内层细隧道拱
                    stroke.strokeWidth = s * 0.044f
                    val innerArch = Path().apply {
                        moveTo(s * 0.29f, s * 0.75f)
                        lineTo(s * 0.30f, s * 0.48f)
                        cubicTo(s * 0.31f, s * 0.35f, s * 0.38f, s * 0.34f, cx, s * 0.34f)
                        cubicTo(s * 0.62f, s * 0.34f, s * 0.69f, s * 0.35f, s * 0.70f, s * 0.48f)
                        lineTo(s * 0.71f, s * 0.75f)
                    }
                    canvas.drawPath(innerArch, stroke)
                    // 居中红色车头 + 白色前窗 + 双圆车灯
                    fill.color = red
                    canvas.drawRoundRect(RectF(s * 0.36f, s * 0.42f, s * 0.64f, s * 0.75f), s * 0.09f, s * 0.09f, fill)
                    fill.color = Color.WHITE
                    canvas.drawRoundRect(RectF(s * 0.42f, s * 0.47f, s * 0.58f, s * 0.62f), s * 0.04f, s * 0.04f, fill)
                    canvas.drawCircle(s * 0.43f, s * 0.69f, s * 0.032f, fill)
                    canvas.drawCircle(s * 0.57f, s * 0.69f, s * 0.032f, fill)
                    stroke.strokeCap = Paint.Cap.ROUND
                }
                CustomKind.CN_NINGBO -> {
                    // 宁波：海洋蓝实心圆 + 倾斜白色几何「甬」字负形
                    val blue = 0xFF2B6CB0.toInt()
                    val clip = Path().apply { addCircle(cx, cy, s * 0.49f, Path.Direction.CW) }
                    canvas.save()
                    canvas.clipPath(clip)
                    fill.color = blue
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeWidth = s * 0.076f
                    canvas.drawLine(s * 0.18f, s * 0.38f, s * 0.66f, s * 0.16f, stroke)
                    canvas.drawLine(s * 0.16f, s * 0.58f, s * 0.78f, s * 0.30f, stroke)
                    canvas.drawLine(s * 0.24f, s * 0.76f, s * 0.86f, s * 0.48f, stroke)
                    canvas.drawLine(s * 0.38f, s * 0.30f, s * 0.58f, s * 0.78f, stroke)
                    canvas.drawLine(s * 0.57f, s * 0.22f, s * 0.77f, s * 0.70f, stroke)
                    canvas.restore()
                    stroke.strokeCap = Paint.Cap.ROUND
                }
                CustomKind.CN_SHENYANG -> {
                    // 沈阳：白底圆 + 正红 S 环与竖贯中轴
                    val red = 0xFFC81018.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = red
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeWidth = s * 0.090f
                    val ring = RectF(s * 0.19f, s * 0.19f, s * 0.81f, s * 0.81f)
                    canvas.drawArc(ring, 174f, 158f, false, stroke)
                    canvas.drawArc(ring, -6f, 158f, false, stroke)
                    canvas.drawLine(s * 0.145f, cy, s * 0.855f, cy, stroke)
                    stroke.strokeWidth = s * 0.086f
                    canvas.drawLine(cx, s * 0.11f, cx, s * 0.37f, stroke)
                    canvas.drawLine(cx, s * 0.63f, cx, s * 0.89f, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                }
                CustomKind.CN_DALIAN -> {
                    // 大连：白底圆 + 钴蓝圆盘切出白色 D 型轨道缺口
                    val blue = 0xFF0058A8.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    val clip = Path().apply { addCircle(cx, cy, s * 0.40f, Path.Direction.CW) }
                    canvas.save()
                    canvas.clipPath(clip)
                    fill.color = blue
                    canvas.drawCircle(cx, cy, s * 0.40f, fill)
                    fill.color = Color.WHITE
                    canvas.drawRect(RectF(s * 0.08f, s * 0.355f, s * 0.40f, s * 0.42f), fill)
                    canvas.drawRect(RectF(s * 0.08f, s * 0.58f, s * 0.36f, s * 0.645f), fill)
                    canvas.drawRect(RectF(s * 0.72f, s * 0.468f, s * 0.92f, s * 0.532f), fill)
                    stroke.color = Color.WHITE
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeJoin = Paint.Join.MITER
                    stroke.strokeWidth = s * 0.058f
                    val dGap = Path().apply {
                        moveTo(s * 0.32f, s * 0.33f)
                        lineTo(s * 0.54f, s * 0.33f)
                        arcTo(RectF(s * 0.38f, s * 0.33f, s * 0.71f, s * 0.67f), -90f, 180f, false)
                        lineTo(s * 0.28f, s * 0.67f)
                    }
                    canvas.drawPath(dGap, stroke)
                    val win = Path().apply {
                        moveTo(s * 0.44f, s * 0.44f)
                        lineTo(s * 0.53f, s * 0.44f)
                        arcTo(RectF(s * 0.46f, s * 0.44f, s * 0.59f, s * 0.56f), -90f, 180f, false)
                        lineTo(s * 0.42f, s * 0.56f)
                        close()
                    }
                    canvas.drawPath(win, fill)
                    canvas.restore()
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeJoin = Paint.Join.ROUND
                }
                CustomKind.CN_HARBIN -> {
                    // 哈尔滨：白底圆 + 绯红南北开口环与中心回纹 H/S
                    val red = 0xFFE00010.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = red
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeJoin = Paint.Join.MITER
                    stroke.strokeWidth = s * 0.080f
                    val ring = RectF(s * 0.17f, s * 0.17f, s * 0.83f, s * 0.83f)
                    canvas.drawArc(ring, 108f, 144f, false, stroke)
                    canvas.drawArc(ring, -72f, 144f, false, stroke)
                    stroke.strokeWidth = s * 0.074f
                    val topHook = Path().apply {
                        moveTo(s * 0.35f, s * 0.22f)
                        lineTo(s * 0.35f, s * 0.37f)
                        lineTo(s * 0.61f, s * 0.37f)
                        lineTo(s * 0.61f, cy)
                    }
                    val botHook = Path().apply {
                        moveTo(s * 0.65f, s * 0.78f)
                        lineTo(s * 0.65f, s * 0.63f)
                        lineTo(s * 0.39f, s * 0.63f)
                        lineTo(s * 0.39f, cy)
                    }
                    canvas.drawPath(topHook, stroke)
                    canvas.drawPath(botHook, stroke)
                    canvas.drawLine(s * 0.35f, cy, s * 0.65f, cy, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeJoin = Paint.Join.ROUND
                }
                CustomKind.CN_CHANGCHUN -> {
                    // 长春：白底圆 + 正红圆盘内嵌白色新月流线列车 C
                    val red = 0xFFE00010.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    fill.color = red
                    canvas.drawCircle(cx, cy, s * 0.41f, fill)
                    fill.color = Color.WHITE
                    val crescent = Path().apply {
                        moveTo(s * 0.78f, s * 0.28f)
                        cubicTo(s * 0.42f, s * 0.25f, s * 0.21f, s * 0.38f, s * 0.21f, s * 0.52f)
                        cubicTo(s * 0.21f, s * 0.67f, s * 0.42f, s * 0.77f, s * 0.75f, s * 0.75f)
                        cubicTo(s * 0.46f, s * 0.70f, s * 0.34f, s * 0.61f, s * 0.34f, s * 0.51f)
                        cubicTo(s * 0.34f, s * 0.40f, s * 0.48f, s * 0.32f, s * 0.78f, s * 0.28f)
                        close()
                    }
                    val innerTip = Path().apply {
                        moveTo(s * 0.74f, s * 0.40f)
                        cubicTo(s * 0.54f, s * 0.42f, s * 0.45f, s * 0.47f, s * 0.45f, s * 0.52f)
                        cubicTo(s * 0.45f, s * 0.57f, s * 0.54f, s * 0.61f, s * 0.72f, s * 0.62f)
                        cubicTo(s * 0.58f, s * 0.58f, s * 0.52f, s * 0.55f, s * 0.52f, s * 0.52f)
                        cubicTo(s * 0.52f, s * 0.48f, s * 0.58f, s * 0.44f, s * 0.74f, s * 0.40f)
                        close()
                    }
                    canvas.drawPath(crescent, fill)
                    canvas.drawPath(innerTip, fill)
                }
                CustomKind.CN_JINAN -> {
                    // 济南：白底圆 + 泉城蓝圆角方印内嵌白色泉门拱与 T 柱
                    val blue = 0xFF0078C0.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    fill.color = blue
                    canvas.drawRoundRect(RectF(s * 0.16f, s * 0.16f, s * 0.84f, s * 0.84f), s * 0.16f, s * 0.16f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeJoin = Paint.Join.ROUND
                    stroke.strokeWidth = s * 0.088f
                    val arch = Path().apply {
                        moveTo(s * 0.27f, s * 0.74f)
                        cubicTo(s * 0.35f, s * 0.74f, s * 0.36f, s * 0.62f, s * 0.33f, s * 0.50f)
                        arcTo(RectF(s * 0.32f, s * 0.25f, s * 0.68f, s * 0.59f), 180f, 180f, false)
                        cubicTo(s * 0.64f, s * 0.62f, s * 0.65f, s * 0.74f, s * 0.73f, s * 0.74f)
                    }
                    canvas.drawPath(arch, stroke)
                    stroke.strokeWidth = s * 0.075f
                    canvas.drawLine(cx, s * 0.44f, cx, s * 0.75f, stroke)
                    canvas.drawLine(s * 0.41f, s * 0.44f, s * 0.59f, s * 0.44f, stroke)
                }
                CustomKind.CN_WUXI -> {
                    // 无锡：白底圆 + 红色圆盘内嵌白色流线 W 飞翼波
                    val red = 0xFFE00010.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    fill.color = red
                    canvas.drawCircle(cx, cy, s * 0.41f, fill)
                    fill.color = Color.WHITE
                    val wing = Path().apply {
                        moveTo(s * 0.16f, s * 0.59f)
                        cubicTo(s * 0.25f, s * 0.46f, s * 0.33f, s * 0.34f, s * 0.39f, s * 0.34f)
                        cubicTo(s * 0.44f, s * 0.34f, s * 0.46f, s * 0.46f, s * 0.50f, s * 0.46f)
                        cubicTo(s * 0.56f, s * 0.46f, s * 0.61f, s * 0.38f, s * 0.68f, s * 0.41f)
                        cubicTo(s * 0.74f, s * 0.43f, s * 0.79f, s * 0.51f, s * 0.85f, s * 0.62f)
                        cubicTo(s * 0.75f, s * 0.54f, s * 0.70f, s * 0.49f, s * 0.65f, s * 0.49f)
                        cubicTo(s * 0.60f, s * 0.49f, s * 0.55f, s * 0.57f, s * 0.49f, s * 0.57f)
                        cubicTo(s * 0.44f, s * 0.57f, s * 0.41f, s * 0.45f, s * 0.38f, s * 0.45f)
                        cubicTo(s * 0.33f, s * 0.45f, s * 0.25f, s * 0.53f, s * 0.16f, s * 0.59f)
                        close()
                    }
                    canvas.drawPath(wing, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeWidth = s * 0.044f
                    val sub = Path().apply {
                        moveTo(s * 0.23f, s * 0.63f)
                        cubicTo(s * 0.31f, s * 0.54f, s * 0.37f, s * 0.52f, s * 0.43f, s * 0.58f)
                    }
                    canvas.drawPath(sub, stroke)
                }
                CustomKind.CN_CHANGZHOU -> {
                    // 常州：白底圆 + 深红回纹 C 框与居中 m 字柱
                    val red = 0xFFC80008.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = red
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeJoin = Paint.Join.MITER
                    stroke.strokeWidth = s * 0.078f
                    val outer = Path().apply {
                        moveTo(s * 0.76f, s * 0.38f)
                        lineTo(s * 0.76f, s * 0.22f)
                        lineTo(s * 0.23f, s * 0.22f)
                        lineTo(s * 0.23f, s * 0.78f)
                        lineTo(s * 0.76f, s * 0.78f)
                        lineTo(s * 0.76f, s * 0.60f)
                    }
                    val inner = Path().apply {
                        moveTo(s * 0.38f, s * 0.67f)
                        lineTo(s * 0.38f, s * 0.37f)
                        lineTo(s * 0.62f, s * 0.37f)
                        lineTo(s * 0.62f, s * 0.67f)
                    }
                    canvas.drawPath(outer, stroke)
                    canvas.drawPath(inner, stroke)
                    canvas.drawLine(cx, s * 0.49f, cx, s * 0.67f, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeJoin = Paint.Join.ROUND
                }
                CustomKind.CN_XUZHOU -> {
                    // 徐州：白底圆 + 正红三段断点环与居中地铁车头
                    val red = 0xFFD80008.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = red
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeJoin = Paint.Join.ROUND
                    stroke.strokeWidth = s * 0.088f
                    val ring = RectF(s * 0.16f, s * 0.16f, s * 0.84f, s * 0.84f)
                    canvas.drawArc(ring, 195f, 95f, false, stroke)
                    canvas.drawArc(ring, 305f, 95f, false, stroke)
                    canvas.drawArc(ring, 55f, 120f, false, stroke)
                    stroke.strokeWidth = s * 0.064f
                    canvas.drawRoundRect(RectF(s * 0.35f, s * 0.31f, s * 0.65f, s * 0.68f), s * 0.08f, s * 0.08f, stroke)
                    fill.color = red
                    canvas.drawRoundRect(RectF(s * 0.40f, s * 0.37f, s * 0.60f, s * 0.50f), s * 0.03f, s * 0.03f, fill)
                    canvas.drawCircle(s * 0.42f, s * 0.60f, s * 0.034f, fill)
                    canvas.drawCircle(s * 0.58f, s * 0.60f, s * 0.034f, fill)
                    stroke.strokeCap = Paint.Cap.ROUND
                }
                CustomKind.CN_NANTONG -> {
                    // 南通：白底圆 + 正红外环 + 内圆上半红色切割白色流线列车波
                    val red = 0xFFE00010.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = red
                    stroke.strokeWidth = s * 0.070f
                    canvas.drawCircle(cx, cy, s * 0.39f, stroke)
                    val clip = Path().apply { addCircle(cx, cy, s * 0.295f, Path.Direction.CW) }
                    canvas.save()
                    canvas.clipPath(clip)
                    fill.color = red
                    canvas.drawRect(RectF(s * 0.19f, s * 0.19f, s * 0.81f, s * 0.56f), fill)
                    fill.color = Color.WHITE
                    val wave = Path().apply {
                        moveTo(s * 0.21f, s * 0.515f)
                        cubicTo(s * 0.27f, s * 0.41f, s * 0.35f, s * 0.36f, s * 0.44f, s * 0.39f)
                        lineTo(s * 0.49f, s * 0.44f)
                        cubicTo(s * 0.54f, s * 0.37f, s * 0.63f, s * 0.38f, s * 0.76f, s * 0.515f)
                        lineTo(s * 0.63f, s * 0.515f)
                        cubicTo(s * 0.58f, s * 0.46f, s * 0.53f, s * 0.46f, s * 0.49f, s * 0.515f)
                        lineTo(s * 0.41f, s * 0.515f)
                        cubicTo(s * 0.38f, s * 0.45f, s * 0.33f, s * 0.45f, s * 0.29f, s * 0.515f)
                        close()
                    }
                    canvas.drawPath(wave, fill)
                    canvas.restore()
                }
                CustomKind.CN_FUZHOU -> {
                    // 福州：白底圆 + 榕城绿三瓣榕树轮廓与双干
                    val green = 0xFF009840.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = green
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeJoin = Paint.Join.ROUND
                    stroke.strokeWidth = s * 0.078f
                    val canopy = Path().apply {
                        arcTo(RectF(s * 0.16f, s * 0.40f, s * 0.46f, s * 0.69f), 95f, 195f, true)
                        arcTo(RectF(s * 0.31f, s * 0.22f, s * 0.69f, s * 0.56f), 195f, 150f, false)
                        arcTo(RectF(s * 0.54f, s * 0.40f, s * 0.84f, s * 0.69f), 250f, 195f, false)
                    }
                    canvas.drawPath(canopy, stroke)
                    stroke.strokeWidth = s * 0.072f
                    canvas.drawLine(s * 0.45f, s * 0.43f, s * 0.42f, s * 0.76f, stroke)
                    canvas.drawLine(s * 0.55f, s * 0.43f, s * 0.58f, s * 0.76f, stroke)
                }
                CustomKind.CN_NANCHANG -> {
                    // 南昌：白底圆 + 映山红圆角方章内嵌白色双峰跃动弧
                    val red = 0xFFE00038.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    fill.color = red
                    canvas.drawRoundRect(RectF(s * 0.14f, s * 0.23f, s * 0.86f, s * 0.77f), s * 0.10f, s * 0.10f, fill)
                    fill.color = Color.WHITE
                    val peaks = Path().apply {
                        moveTo(s * 0.22f, s * 0.63f)
                        cubicTo(s * 0.27f, s * 0.44f, s * 0.36f, s * 0.38f, s * 0.43f, s * 0.49f)
                        cubicTo(s * 0.51f, s * 0.33f, s * 0.67f, s * 0.31f, s * 0.78f, s * 0.56f)
                        cubicTo(s * 0.66f, s * 0.53f, s * 0.55f, s * 0.57f, s * 0.46f, s * 0.62f)
                        cubicTo(s * 0.38f, s * 0.56f, s * 0.30f, s * 0.59f, s * 0.22f, s * 0.63f)
                        close()
                    }
                    canvas.drawPath(peaks, fill)
                }
                CustomKind.CN_KUNMING -> {
                    // 昆明：白底圆 + 嫩绿双竖与飞翼 + 蔚蓝交叉弧线 K
                    val lime = 0xFF90D030.toInt()
                    val blue = 0xFF2870F8.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeWidth = s * 0.072f
                    stroke.color = lime
                    canvas.drawLine(s * 0.35f, s * 0.20f, s * 0.27f, s * 0.80f, stroke)
                    canvas.drawLine(s * 0.47f, s * 0.20f, s * 0.39f, s * 0.80f, stroke)
                    val wing = Path().apply {
                        moveTo(s * 0.44f, s * 0.52f)
                        cubicTo(s * 0.58f, s * 0.46f, s * 0.68f, s * 0.35f, s * 0.76f, s * 0.22f)
                    }
                    stroke.strokeWidth = s * 0.095f
                    canvas.drawPath(wing, stroke)
                    stroke.color = blue
                    stroke.strokeWidth = s * 0.068f
                    canvas.drawLine(s * 0.22f, s * 0.54f, s * 0.52f, s * 0.54f, stroke)
                    val foot = Path().apply {
                        moveTo(s * 0.46f, s * 0.54f)
                        cubicTo(s * 0.58f, s * 0.56f, s * 0.67f, s * 0.64f, s * 0.76f, s * 0.78f)
                    }
                    stroke.strokeWidth = s * 0.092f
                    canvas.drawPath(foot, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                }
                CustomKind.CN_GUIYANG -> {
                    // 贵阳：白底圆 + 蓝青倾椭圆环与飞驰双轨 E/G
                    val teal = 0xFF00A896.toInt()
                    val blue = 0xFF0078C8.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeWidth = s * 0.080f
                    val oval = RectF(s * 0.16f, s * 0.21f, s * 0.84f, s * 0.79f)
                    stroke.color = teal
                    canvas.drawArc(oval, 205f, 150f, false, stroke)
                    stroke.color = blue
                    canvas.drawArc(oval, 15f, 155f, false, stroke)
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeJoin = Paint.Join.ROUND
                    stroke.strokeWidth = s * 0.072f
                    stroke.color = blue
                    val eStem = Path().apply {
                        moveTo(s * 0.58f, s * 0.38f)
                        lineTo(s * 0.32f, s * 0.38f)
                        lineTo(s * 0.24f, s * 0.55f)
                        lineTo(s * 0.52f, s * 0.55f)
                    }
                    canvas.drawPath(eStem, stroke)
                    canvas.drawLine(s * 0.27f, s * 0.49f, s * 0.82f, s * 0.49f, stroke)
                    stroke.color = teal
                    canvas.drawLine(s * 0.53f, s * 0.62f, s * 0.80f, s * 0.62f, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                }
                CustomKind.CN_NANNING -> {
                    // 南宁：白底圆 + 深蓝与天蓝三瓣朱槿对称拱轨 M
                    val navy = 0xFF0068B8.toInt()
                    val sky = 0xFF56C2F0.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeWidth = s * 0.078f
                    stroke.color = sky
                    val rPetal = Path().apply {
                        moveTo(s * 0.48f, s * 0.76f)
                        cubicTo(s * 0.48f, s * 0.52f, s * 0.60f, s * 0.34f, s * 0.79f, s * 0.28f)
                    }
                    val rOuter = Path().apply {
                        moveTo(s * 0.58f, s * 0.74f)
                        cubicTo(s * 0.60f, s * 0.56f, s * 0.68f, s * 0.44f, s * 0.83f, s * 0.39f)
                    }
                    canvas.drawPath(rPetal, stroke)
                    canvas.drawPath(rOuter, stroke)
                    stroke.color = navy
                    val lPetal = Path().apply {
                        moveTo(s * 0.52f, s * 0.76f)
                        cubicTo(s * 0.52f, s * 0.52f, s * 0.40f, s * 0.34f, s * 0.21f, s * 0.28f)
                    }
                    val lOuter = Path().apply {
                        moveTo(s * 0.42f, s * 0.74f)
                        cubicTo(s * 0.40f, s * 0.56f, s * 0.32f, s * 0.44f, s * 0.17f, s * 0.39f)
                    }
                    canvas.drawPath(lPetal, stroke)
                    canvas.drawPath(lOuter, stroke)
                    canvas.drawLine(cx, s * 0.22f, cx, s * 0.78f, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                }
                CustomKind.CN_SHIJIAZHUANG -> {
                    // 石家庄：白底圆 + 翡翠绿圆角方章切出白色「石/SJZ」回字轨
                    val green = 0xFF00A038.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    val box = RectF(s * 0.16f, s * 0.16f, s * 0.84f, s * 0.84f)
                    val clip = Path().apply { addRoundRect(box, s * 0.15f, s * 0.15f, Path.Direction.CW) }
                    canvas.save()
                    canvas.clipPath(clip)
                    fill.color = green
                    canvas.drawRoundRect(box, s * 0.15f, s * 0.15f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeJoin = Paint.Join.MITER
                    stroke.strokeWidth = s * 0.068f
                    val outerGap = Path().apply {
                        moveTo(s * 0.33f, s * 0.86f)
                        lineTo(s * 0.33f, s * 0.33f)
                        lineTo(s * 0.86f, s * 0.33f)
                    }
                    val innerGap = Path().apply {
                        moveTo(s * 0.49f, s * 0.86f)
                        lineTo(s * 0.49f, s * 0.51f)
                        lineTo(s * 0.67f, s * 0.51f)
                        lineTo(s * 0.67f, s * 0.86f)
                    }
                    canvas.drawPath(outerGap, stroke)
                    canvas.drawPath(innerGap, stroke)
                    canvas.restore()
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeJoin = Paint.Join.ROUND
                }
                CustomKind.CN_TAIYUAN -> {
                    // 太原：白底圆 + 琥珀金圆角方印切出白色「太」字山轨线
                    val gold = 0xFFE6A410.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    val box = RectF(s * 0.16f, s * 0.16f, s * 0.84f, s * 0.84f)
                    val clip = Path().apply { addRoundRect(box, s * 0.15f, s * 0.15f, Path.Direction.CW) }
                    canvas.save()
                    canvas.clipPath(clip)
                    fill.color = gold
                    canvas.drawRoundRect(box, s * 0.15f, s * 0.15f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeJoin = Paint.Join.MITER
                    stroke.strokeWidth = s * 0.068f
                    canvas.drawLine(cx, s * 0.14f, cx, s * 0.37f, stroke)
                    canvas.drawLine(s * 0.14f, s * 0.37f, s * 0.86f, s * 0.37f, stroke)
                    val peak = Path().apply {
                        moveTo(s * 0.15f, s * 0.78f)
                        lineTo(cx, s * 0.44f)
                        lineTo(s * 0.85f, s * 0.78f)
                    }
                    canvas.drawPath(peak, stroke)
                    canvas.drawLine(s * 0.46f, s * 0.63f, s * 0.64f, s * 0.86f, stroke)
                    canvas.restore()
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeJoin = Paint.Join.ROUND
                }
                CustomKind.CN_HOHHOT -> {
                    // 呼和浩特：白底圆 + 草原蓝外环内嵌倾斜 H/G 轨道
                    val blue = 0xFF0078B0.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = blue
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeJoin = Paint.Join.ROUND
                    stroke.strokeWidth = s * 0.074f
                    canvas.drawCircle(cx, cy, s * 0.38f, stroke)
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeWidth = s * 0.062f
                    canvas.drawLine(s * 0.36f, s * 0.35f, s * 0.25f, s * 0.65f, stroke)
                    canvas.drawLine(s * 0.47f, s * 0.35f, s * 0.36f, s * 0.65f, stroke)
                    canvas.drawLine(s * 0.31f, s * 0.50f, s * 0.42f, s * 0.50f, stroke)
                    val gArc = Path().apply {
                        moveTo(s * 0.74f, s * 0.40f)
                        cubicTo(s * 0.58f, s * 0.34f, s * 0.49f, s * 0.42f, s * 0.47f, s * 0.54f)
                        cubicTo(s * 0.46f, s * 0.65f, s * 0.60f, s * 0.68f, s * 0.72f, s * 0.57f)
                        lineTo(s * 0.59f, s * 0.57f)
                    }
                    canvas.drawPath(gArc, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                }
                CustomKind.CN_LANZHOU -> {
                    // 兰州：白底圆 + 黄河蓝圆盘切出白色穿拱列车与斜向波轨
                    val blue = 0xFF0068B0.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    val clip = Path().apply { addCircle(cx, cy, s * 0.41f, Path.Direction.CW) }
                    canvas.save()
                    canvas.clipPath(clip)
                    fill.color = blue
                    canvas.drawCircle(cx, cy, s * 0.41f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeWidth = s * 0.068f
                    val arch = Path().apply {
                        moveTo(s * 0.24f, s * 0.44f)
                        cubicTo(s * 0.36f, s * 0.24f, s * 0.64f, s * 0.24f, s * 0.78f, s * 0.44f)
                    }
                    canvas.drawPath(arch, stroke)
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeWidth = s * 0.062f
                    canvas.drawLine(s * 0.08f, s * 0.47f, s * 0.92f, s * 0.65f, stroke)
                    canvas.drawLine(s * 0.08f, s * 0.59f, s * 0.92f, s * 0.77f, stroke)
                    canvas.restore()
                    stroke.strokeCap = Paint.Cap.ROUND
                }
                CustomKind.CN_URUMQI -> {
                    // 乌鲁木齐：白底圆 + 天山深蓝双峰飞弧 M
                    val navy = 0xFF003878.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    fill.color = navy
                    val peaks = Path().apply {
                        moveTo(s * 0.14f, s * 0.61f)
                        cubicTo(s * 0.24f, s * 0.34f, s * 0.36f, s * 0.28f, s * 0.44f, s * 0.42f)
                        cubicTo(s * 0.53f, s * 0.30f, s * 0.65f, s * 0.40f, s * 0.87f, s * 0.63f)
                        cubicTo(s * 0.68f, s * 0.52f, s * 0.56f, s * 0.40f, s * 0.45f, s * 0.51f)
                        cubicTo(s * 0.36f, s * 0.37f, s * 0.26f, s * 0.44f, s * 0.18f, s * 0.64f)
                        close()
                    }
                    canvas.drawPath(peaks, fill)
                    stroke.color = navy
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeWidth = s * 0.056f
                    val ridge = Path().apply {
                        moveTo(s * 0.28f, s * 0.62f)
                        cubicTo(s * 0.35f, s * 0.50f, s * 0.43f, s * 0.50f, s * 0.51f, s * 0.60f)
                    }
                    canvas.drawPath(ridge, stroke)
                }
                CustomKind.CN_FOSHAN -> {
                    // 佛山：白底圆 + 醒目正红飞翼列车 F
                    val red = 0xFFC81018.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    fill.color = red
                    val wing = Path().apply {
                        moveTo(s * 0.16f, s * 0.64f)
                        cubicTo(s * 0.22f, s * 0.42f, s * 0.36f, s * 0.30f, s * 0.56f, s * 0.31f)
                        lineTo(s * 0.86f, s * 0.38f)
                        cubicTo(s * 0.60f, s * 0.40f, s * 0.42f, s * 0.49f, s * 0.30f, s * 0.68f)
                        cubicTo(s * 0.22f, s * 0.70f, s * 0.17f, s * 0.68f, s * 0.16f, s * 0.64f)
                        close()
                    }
                    canvas.drawPath(wing, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeWidth = s * 0.052f
                    canvas.drawLine(s * 0.34f, s * 0.48f, s * 0.64f, s * 0.41f, stroke)
                }
                CustomKind.CN_DONGGUAN -> {
                    // 东莞：白底圆 + 芽绿流线旋翼 e/9 轨迹
                    val green = 0xFF88B830.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    fill.color = green
                    val swirl = Path().apply {
                        moveTo(s * 0.76f, s * 0.38f)
                        cubicTo(s * 0.68f, s * 0.24f, s * 0.32f, s * 0.25f, s * 0.28f, s * 0.45f)
                        cubicTo(s * 0.25f, s * 0.59f, s * 0.48f, s * 0.64f, s * 0.84f, s * 0.55f)
                        cubicTo(s * 0.62f, s * 0.74f, s * 0.30f, s * 0.76f, s * 0.18f, s * 0.67f)
                        cubicTo(s * 0.36f, s * 0.68f, s * 0.54f, s * 0.65f, s * 0.66f, s * 0.58f)
                        cubicTo(s * 0.40f, s * 0.57f, s * 0.34f, s * 0.48f, s * 0.42f, s * 0.41f)
                        cubicTo(s * 0.50f, s * 0.34f, s * 0.66f, s * 0.35f, s * 0.76f, s * 0.38f)
                        close()
                    }
                    canvas.drawPath(swirl, fill)
                }
                CustomKind.CN_LUOYANG -> {
                    // 洛阳：白底圆 + 牡丹红五瓣花冠内嵌白色飞驰列车头
                    val red = 0xFFC80008.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    fill.color = red
                    val petals = listOf(
                        Triple(-90.0, 0.20f, 0.145f),
                        Triple(-134.0, 0.205f, 0.135f),
                        Triple(-46.0, 0.205f, 0.135f),
                        Triple(-170.0, 0.215f, 0.125f),
                        Triple(-10.0, 0.215f, 0.125f),
                    )
                    for ((deg, dist, pr) in petals) {
                        val rad = Math.toRadians(deg)
                        val px = cx + (kotlin.math.cos(rad) * s * dist).toFloat()
                        val py = s * 0.51f + (kotlin.math.sin(rad) * s * dist).toFloat()
                        canvas.drawCircle(px, py, s * pr, fill)
                    }
                    canvas.drawCircle(s * 0.34f, s * 0.61f, s * 0.135f, fill)
                    canvas.drawCircle(s * 0.66f, s * 0.61f, s * 0.135f, fill)
                    canvas.drawRect(RectF(s * 0.32f, s * 0.48f, s * 0.68f, s * 0.69f), fill)
                    fill.color = Color.WHITE
                    val train = Path().apply {
                        moveTo(s * 0.21f, s * 0.64f)
                        cubicTo(s * 0.32f, s * 0.47f, s * 0.53f, s * 0.44f, s * 0.72f, s * 0.56f)
                        lineTo(s * 0.68f, s * 0.64f)
                        close()
                    }
                    canvas.drawPath(train, fill)
                    fill.color = red
                    val slit = Path().apply {
                        moveTo(s * 0.34f, s * 0.59f)
                        cubicTo(s * 0.41f, s * 0.53f, s * 0.51f, s * 0.53f, s * 0.59f, s * 0.59f)
                        close()
                    }
                    canvas.drawPath(slit, fill)
                }
                CustomKind.CN_WUHU -> {
                    // 芜湖：白底圆 + 江城蓝双弧环抱跨江 H 桥拱
                    val blue = 0xFF0078B0.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = blue
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeJoin = Paint.Join.ROUND
                    stroke.strokeWidth = s * 0.076f
                    val ring = RectF(s * 0.16f, s * 0.16f, s * 0.84f, s * 0.84f)
                    canvas.drawArc(ring, 114f, 132f, false, stroke)
                    canvas.drawArc(ring, -66f, 132f, false, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                    stroke.strokeWidth = s * 0.082f
                    canvas.drawLine(s * 0.37f, s * 0.18f, s * 0.37f, s * 0.82f, stroke)
                    canvas.drawLine(s * 0.63f, s * 0.18f, s * 0.63f, s * 0.82f, stroke)
                    canvas.drawLine(s * 0.37f, s * 0.48f, s * 0.63f, s * 0.48f, stroke)
                    stroke.strokeWidth = s * 0.064f
                    canvas.drawArc(RectF(s * 0.37f, s * 0.56f, s * 0.63f, s * 0.82f), 185f, 170f, false, stroke)
                }
                CustomKind.CN_SHAOXING -> {
                    // 绍兴：白底圆 + 鉴湖酒红圆盘内嵌白色乌篷船 S 波轨
                    val red = 0xFFB01830.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    fill.color = red
                    canvas.drawCircle(cx, cy, s * 0.41f, fill)
                    fill.color = Color.WHITE
                    val boat = Path().apply {
                        moveTo(s * 0.24f, s * 0.47f)
                        cubicTo(s * 0.31f, s * 0.32f, s * 0.43f, s * 0.28f, s * 0.54f, s * 0.34f)
                        lineTo(s * 0.77f, s * 0.34f)
                        lineTo(s * 0.71f, s * 0.45f)
                        lineTo(s * 0.54f, s * 0.45f)
                        cubicTo(s * 0.47f, s * 0.37f, s * 0.40f, s * 0.38f, s * 0.35f, s * 0.47f)
                        close()
                    }
                    val track = Path().apply {
                        moveTo(s * 0.15f, s * 0.53f)
                        lineTo(s * 0.79f, s * 0.53f)
                        cubicTo(s * 0.74f, s * 0.63f, s * 0.62f, s * 0.64f, s * 0.44f, s * 0.64f)
                        lineTo(s * 0.18f, s * 0.64f)
                        close()
                    }
                    canvas.drawPath(boat, fill)
                    canvas.drawPath(track, fill)
                }
                CustomKind.CN_WENZHOU -> {
                    // 温州：白底圆 + 瓯越深红交叠环抱 W 丝带
                    val red = 0xFFB02030.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = red
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeJoin = Paint.Join.ROUND
                    stroke.strokeWidth = s * 0.105f
                    val ribbon = Path().apply {
                        moveTo(s * 0.43f, s * 0.18f)
                        cubicTo(s * 0.15f, s * 0.24f, s * 0.14f, s * 0.65f, s * 0.35f, s * 0.80f)
                        lineTo(s * 0.56f, s * 0.49f)
                        cubicTo(s * 0.58f, s * 0.43f, s * 0.55f, s * 0.36f, cx, s * 0.36f)
                        cubicTo(s * 0.45f, s * 0.36f, s * 0.42f, s * 0.43f, s * 0.44f, s * 0.49f)
                        lineTo(s * 0.65f, s * 0.80f)
                        cubicTo(s * 0.86f, s * 0.65f, s * 0.85f, s * 0.24f, s * 0.57f, s * 0.18f)
                    }
                    canvas.drawPath(ribbon, stroke)
                    stroke.strokeCap = Paint.Cap.ROUND
                }
                CustomKind.CN_JINHUA -> {
                    // 金华：白底圆 + 正红双龙上下环弧与右指 JH 快车矢
                    val red = 0xFFD6001C.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    stroke.color = red
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeWidth = s * 0.088f
                    val ring = RectF(s * 0.17f, s * 0.17f, s * 0.83f, s * 0.83f)
                    canvas.drawArc(ring, 200f, 145f, false, stroke)
                    canvas.drawArc(ring, 20f, 145f, false, stroke)
                    fill.color = red
                    val arrow = Path().apply {
                        moveTo(s * 0.16f, s * 0.56f)
                        cubicTo(s * 0.30f, s * 0.42f, s * 0.46f, s * 0.38f, s * 0.86f, s * 0.47f)
                        lineTo(s * 0.62f, s * 0.54f)
                        lineTo(s * 0.72f, s * 0.58f)
                        lineTo(s * 0.38f, s * 0.61f)
                        lineTo(s * 0.48f, s * 0.53f)
                        cubicTo(s * 0.36f, s * 0.52f, s * 0.24f, s * 0.55f, s * 0.16f, s * 0.56f)
                        close()
                    }
                    canvas.drawPath(arrow, fill)
                    stroke.strokeCap = Paint.Cap.ROUND
                }
                CustomKind.CN_TAIZHOU -> {
                    // 台州：白底圆 + 赤红圆角方章切出白色对称双拱台轨
                    val red = 0xFFE03030.toInt()
                    fill.color = Color.WHITE
                    canvas.drawCircle(cx, cy, s * 0.49f, fill)
                    val box = RectF(s * 0.16f, s * 0.16f, s * 0.84f, s * 0.84f)
                    val clip = Path().apply { addRoundRect(box, s * 0.15f, s * 0.15f, Path.Direction.CW) }
                    canvas.save()
                    canvas.clipPath(clip)
                    fill.color = red
                    canvas.drawRoundRect(box, s * 0.15f, s * 0.15f, fill)
                    stroke.color = Color.WHITE
                    stroke.strokeCap = Paint.Cap.BUTT
                    stroke.strokeJoin = Paint.Join.ROUND
                    stroke.strokeWidth = s * 0.086f
                    val lCurve = Path().apply {
                        moveTo(s * 0.34f, s * 0.14f)
                        cubicTo(s * 0.35f, s * 0.44f, s * 0.36f, s * 0.54f, s * 0.15f, s * 0.86f)
                    }
                    val rCurve = Path().apply {
                        moveTo(s * 0.66f, s * 0.14f)
                        cubicTo(s * 0.65f, s * 0.44f, s * 0.64f, s * 0.54f, s * 0.85f, s * 0.86f)
                    }
                    canvas.drawPath(lCurve, stroke)
                    canvas.drawPath(rCurve, stroke)
                    canvas.drawLine(s * 0.35f, s * 0.50f, s * 0.65f, s * 0.50f, stroke)
                    canvas.restore()
                    stroke.strokeCap = Paint.Cap.ROUND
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
