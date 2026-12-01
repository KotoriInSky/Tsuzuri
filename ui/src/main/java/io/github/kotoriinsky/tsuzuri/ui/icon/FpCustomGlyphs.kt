package io.github.kotoriinsky.tsuzuri.ui.icon

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

/**
 * 本仓库自绘的色块图形。
 *
 * 与 [FpGlyphs] 分开放：那边是 Material Icons 的路径、由 `gen_glyphs.py` 生成，
 * 这里是手写的几何，改图形直接改这里的参数。画布同为 24×24，填充黑色（由色块着色）。
 */
object FpCustomGlyphs {

    /**
     * 扇形小窗：一排圆点沿四分之一弧排开（用户 2026-10-27）。
     *
     * 照真机的样子画：扇子以屏幕底角为圆心，应用沿弧排开。圆心本身不画
     * （第二版画了空心圆环当圆心，用户：不需要，一行圆点就行，圆大一些）。
     * 圆心取在左下画布外沿 (5.5, 18.5)，4 个点在 0° / 30° / 60° / 90°，
     * 外框约 (3, 3)–(21, 21)，占满画布。
     */
    val FanWindow: ImageVector by lazy {
        val cx = 5.5f
        val cy = 18.5f
        ImageVector.Builder(
            name = "Fp.FanWindow",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            path(fill = SolidColor(Color.Black)) {
                // 角度从水平向右起、逆时针（向上）量
                for (deg in listOf(0f, 30f, 60f, 90f)) dotOnArc(cx, cy, radius = 13f, deg = deg, r = 2.6f)
            }
        }.build()
    }

    /** 横向圆角电池（24×24）：壳体 + 右侧电极帽，用于「电池样式」功能图标。 */
    val Battery: ImageVector by lazy {
        ImageVector.Builder(
            name = "Fp.Battery",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            path(fill = SolidColor(Color.Black)) {
                // 电池主体：圆角矩形 (2.5, 6.5) - (19.5, 17.5)，r=2.5
                moveTo(5f, 6.5f)
                lineTo(17f, 6.5f)
                arcToRelative(2.5f, 2.5f, 0f, isMoreThanHalf = false, isPositiveArc = true, dx1 = 2.5f, dy1 = 2.5f)
                lineTo(19.5f, 15f)
                arcToRelative(2.5f, 2.5f, 0f, isMoreThanHalf = false, isPositiveArc = true, dx1 = -2.5f, dy1 = 2.5f)
                lineTo(5f, 17.5f)
                arcToRelative(2.5f, 2.5f, 0f, isMoreThanHalf = false, isPositiveArc = true, dx1 = -2.5f, dy1 = -2.5f)
                lineTo(2.5f, 9f)
                arcToRelative(2.5f, 2.5f, 0f, isMoreThanHalf = false, isPositiveArc = true, dx1 = 2.5f, dy1 = -2.5f)
                close()
                // 内部电芯条（负空间留白改用外壳空心？改为右极帽 + 主体实心，与同页色块内白色实心风一致）
                // 右侧正极帽：(20.5, 9.8) - (22.2, 14.2)，圆角
                moveTo(20.5f, 9.8f)
                lineTo(21.2f, 9.8f)
                arcToRelative(1f, 1f, 0f, isMoreThanHalf = false, isPositiveArc = true, dx1 = 1f, dy1 = 1f)
                lineTo(22.2f, 13.2f)
                arcToRelative(1f, 1f, 0f, isMoreThanHalf = false, isPositiveArc = true, dx1 = -1f, dy1 = 1f)
                lineTo(20.5f, 14.2f)
                close()
            }
        }.build()
    }

    /** 小窗增强（24×24）：大屏主窗与左下迷你小窗交叠。 */
    val FreeformEnhance: ImageVector by lazy {
        ImageVector.Builder(
            name = "Fp.FreeformEnhance",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            path(fill = SolidColor(Color.Black)) {
                // 后方主窗：右上 (8, 3.5) - (20.5, 16)，r=2.5
                roundRect(8f, 3.5f, 20.5f, 16f, 2.5f)
            }
            path(fill = SolidColor(Color.Black)) {
                // 前方迷你小窗：左下 (3.5, 11) - (13.5, 20.5)，r=2.2
                roundRect(3.5f, 11f, 13.5f, 20.5f, 2.2f)
            }
        }.build()
    }

    /** 后背敲击（24×24）：侧面竖立机身 + 右侧手指斜向点敲机身背部与短波纹。 */
    val BackTap: ImageVector by lazy {
        ImageVector.Builder(
            name = "Fp.BackTap",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            // 左侧竖立机身侧面（实心圆角长条）
            path(fill = SolidColor(Color.Black)) {
                roundRect(5f, 3f, 8.6f, 21f, 1.8f)
            }
            // 接触点上方与下方敲击小波纹点
            path(fill = SolidColor(Color.Black)) {
                circle(10.8f, 7.6f, 1.1f)
                circle(10.8f, 16.4f, 1.1f)
            }
            // 右侧斜向敲击手指（圆润指尖靠近机身背面中段 (9.6, 12)，掌侧向右下方延伸）
            path(fill = SolidColor(Color.Black)) {
                // 指尖圆头：以 (11.2, 12.0) 为中心朝右下斜伸的粗胶囊手指
                moveTo(9.8f, 11.1f)
                arcToRelative(1.7f, 1.7f, 0f, isMoreThanHalf = false, isPositiveArc = true, dx1 = 1.6f, dy1 = -0.8f)
                lineTo(19.3f, 13.6f)
                arcToRelative(1.9f, 1.9f, 0f, isMoreThanHalf = false, isPositiveArc = true, dx1 = -1.4f, dy1 = 3.5f)
                lineTo(10.2f, 13.6f)
                arcToRelative(1.7f, 1.7f, 0f, isMoreThanHalf = false, isPositiveArc = true, dx1 = -0.4f, dy1 = -2.5f)
                close()
            }
        }.build()
    }

    /** 翻面静音（24×24）：水平扣置机身条 + 上方翻转弧形箭头。 */
    val FlipSilent: ImageVector by lazy {
        ImageVector.Builder(
            name = "Fp.FlipSilent",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            // 扣置平放的手机截面（底部实心圆角条）
            path(fill = SolidColor(Color.Black)) {
                roundRect(3.5f, 15.5f, 20.5f, 19.5f, 2f)
            }
            // 翻转弧形主体（半圆弧环）
            path(
                fill = SolidColor(Color.Black),
                pathFillType = androidx.compose.ui.graphics.PathFillType.EvenOdd,
            ) {
                // 外圆环与内圆环裁出上半圆弧太复杂，直接用细实心封闭弧条：
                moveTo(5.8f, 12.5f)
                arcToRelative(6.5f, 6.5f, 0f, isMoreThanHalf = false, isPositiveArc = true, dx1 = 12.2f, dy1 = -1.6f)
                lineTo(16.1f, 11.7f)
                arcToRelative(4.5f, 4.5f, 0f, isMoreThanHalf = false, isPositiveArc = false, dx1 = -8.3f, dy1 = 0.8f)
                close()
            }
            // 右侧箭头三角
            path(fill = SolidColor(Color.Black)) {
                moveTo(19.5f, 13f)
                lineTo(14.5f, 11.5f)
                lineTo(18.6f, 8.0f)
                close()
            }
        }.build()
    }

    /**
     * 指纹快捷（24×24）：底部指纹圆点与微弧 + 上方半圆弧排开的 3 颗快捷圆点。
     * 呼应 [FanWindow] 的点弧视觉语言，一眼识别「长按指纹呼出快捷弧」。
     */
    val FingerprintQuick: ImageVector by lazy {
        val cx = 12f
        val cy = 16.5f
        ImageVector.Builder(
            name = "Fp.FingerprintQuick",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            // 上方半圆弧 3 颗快捷圆点（30° / 90° / 150°）
            path(fill = SolidColor(Color.Black)) {
                for (deg in listOf(28f, 90f, 152f)) {
                    dotOnArc(cx, cy, radius = 9.2f, deg = deg, r = 2.35f)
                }
            }
            // 底部指纹中心实心圆点
            path(fill = SolidColor(Color.Black)) {
                circle(cx, cy, 2.6f)
            }
            // 指纹外围极简半弧（底部托环）
            path(fill = SolidColor(Color.Black)) {
                moveTo(7.4f, 16.5f)
                arcToRelative(4.6f, 4.6f, 0f, isMoreThanHalf = false, isPositiveArc = false, dx1 = 9.2f, dy1 = 0f)
                lineTo(15.1f, 16.5f)
                arcToRelative(3.1f, 3.1f, 0f, isMoreThanHalf = false, isPositiveArc = true, dx1 = -6.2f, dy1 = 0f)
                close()
            }
        }.build()
    }

    /**
     * 取码上岛：两侧带缺口的票券 + 中间三格码位，与控制中心磁贴 `ic_tile_pickup_island` 同一个图形，
     * 首页和磁贴看到的是同一个东西。码位用偶奇规则挖空。
     */
    val PickupTicket: ImageVector by lazy {
        ImageVector.Builder(
            name = "Fp.PickupTicket",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            path(
                fill = SolidColor(Color.Black),
                pathFillType = androidx.compose.ui.graphics.PathFillType.EvenOdd,
            ) {
                moveTo(3f, 6f)
                lineTo(21f, 6f)
                lineTo(21f, 10f)
                arcToRelative(2f, 2f, 0f, isMoreThanHalf = false, isPositiveArc = false, dx1 = 0f, dy1 = 4f)
                lineTo(21f, 18f)
                lineTo(3f, 18f)
                lineTo(3f, 14f)
                arcToRelative(2f, 2f, 0f, isMoreThanHalf = false, isPositiveArc = false, dx1 = 0f, dy1 = -4f)
                close()
                for (x in listOf(7f, 11f, 15f)) {
                    moveTo(x, 11f)
                    lineTo(x + 2f, 11f)
                    lineTo(x + 2f, 13f)
                    lineTo(x, 13f)
                    close()
                }
            }
        }.build()
    }

    /** 后台音频暂停（24×24）：实心圆环内嵌双竖条暂停符。 */
    val BgPause: ImageVector by lazy {
        ImageVector.Builder(
            name = "Fp.BgPause",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            path(
                fill = SolidColor(Color.Black),
                pathFillType = androidx.compose.ui.graphics.PathFillType.EvenOdd,
            ) {
                circle(12f, 12f, 9.5f)
                roundRect(8.2f, 7.6f, 10.9f, 16.4f, 1.2f)
                roundRect(13.1f, 7.6f, 15.8f, 16.4f, 1.2f)
            }
        }.build()
    }

    /** VPN 热点共享（24×24）：经典 Wi-Fi 热点双层发射弧 + 中心节点圆点。 */
    val VpnHotspot: ImageVector by lazy {
        ImageVector.Builder(
            name = "Fp.VpnHotspot",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            // 中心发射点
            path(fill = SolidColor(Color.Black)) {
                circle(12f, 13f, 2.2f)
            }
            // 内环双侧弧（约 250° 开口朝下）
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineCap = androidx.compose.ui.graphics.StrokeCap.Round,
            ) {
                moveTo(8.1f, 16.9f)
                arcTo(5.5f, 5.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, 15.9f, 16.9f)
            }
            // 外环双侧弧
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineCap = androidx.compose.ui.graphics.StrokeCap.Round,
            ) {
                moveTo(5.3f, 19.7f)
                arcTo(9.5f, 9.5f, 0f, isMoreThanHalf = true, isPositiveArc = true, 18.7f, 19.7f)
            }
        }.build()
    }

    /** 验证码超级岛（24×24）：圆角安全盾牌内嵌水平验证码三点。 */
    val OtpShield: ImageVector by lazy {
        ImageVector.Builder(
            name = "Fp.OtpShield",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            path(
                fill = SolidColor(Color.Black),
                pathFillType = androidx.compose.ui.graphics.PathFillType.EvenOdd,
            ) {
                moveTo(12f, 2.5f)
                lineTo(19.5f, 5.5f)
                lineTo(19.5f, 11.4f)
                curveTo(19.5f, 16.4f, 16.3f, 20.3f, 12f, 21.8f)
                curveTo(7.7f, 20.3f, 4.5f, 16.4f, 4.5f, 11.4f)
                lineTo(4.5f, 5.5f)
                close()
                circle(8.6f, 12f, 1.35f)
                circle(12f, 12f, 1.35f)
                circle(15.4f, 12f, 1.35f)
            }
        }.build()
    }

    /** 出行上岛（24×24）：纸飞机/导航指针箭头。 */
    val TransitNav: ImageVector by lazy {
        ImageVector.Builder(
            name = "Fp.TransitNav",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 3f)
                lineTo(20f, 20.5f)
                lineTo(12f, 16.8f)
                lineTo(4f, 20.5f)
                close()
            }
        }.build()
    }
}

private fun PathBuilder.roundRect(l: Float, t: Float, r: Float, b: Float, rad: Float) {
    moveTo(l + rad, t)
    lineTo(r - rad, t)
    arcToRelative(rad, rad, 0f, isMoreThanHalf = false, isPositiveArc = true, dx1 = rad, dy1 = rad)
    lineTo(r, b - rad)
    arcToRelative(rad, rad, 0f, isMoreThanHalf = false, isPositiveArc = true, dx1 = -rad, dy1 = rad)
    lineTo(l + rad, b)
    arcToRelative(rad, rad, 0f, isMoreThanHalf = false, isPositiveArc = true, dx1 = -rad, dy1 = -rad)
    lineTo(l, t + rad)
    arcToRelative(rad, rad, 0f, isMoreThanHalf = false, isPositiveArc = true, dx1 = rad, dy1 = -rad)
    close()
}

private fun PathBuilder.circle(x: Float, y: Float, r: Float) {
    moveTo(x - r, y)
    arcToRelative(r, r, 0f, isMoreThanHalf = true, isPositiveArc = true, dx1 = 2 * r, dy1 = 0f)
    arcToRelative(r, r, 0f, isMoreThanHalf = true, isPositiveArc = true, dx1 = -2 * r, dy1 = 0f)
    close()
}

/** 在以 (cx, cy) 为圆心、[radius] 为半径的弧上 [deg] 度处画一个半径 [r] 的点（屏幕坐标 y 向下）。 */
private fun PathBuilder.dotOnArc(cx: Float, cy: Float, radius: Float, deg: Float, r: Float) {
    val rad = Math.toRadians(deg.toDouble())
    circle(cx + radius * cos(rad).toFloat(), cy - radius * sin(rad).toFloat(), r)
}
