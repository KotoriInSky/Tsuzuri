package io.github.kotoriinsky.tsuzuri.ui.kit

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.kotoriinsky.tsuzuri.core.geometry.FingerprintQuickGeometry
import io.github.kotoriinsky.tsuzuri.core.geometry.FingerprintQuickLayout
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 预览槽位展示数据（由调用方准备，画布只负责 1:1 绘制与点击命中）。
 */
data class FingerprintSlotVisual(
    val title: String,
    val subtitle: String,
    val icon: ImageBitmap? = null,
    val badgeColor: Color = Color(0xFF4A80F7),
    val badgeGlyph: String = "",
    val isAddSlot: Boolean = false,
    val isPlaceholder: Boolean = false,
)

/**
 * 锁屏长按指纹快捷环 **1:1 分区预览画布**。
 *
 * 只裁切呈现长按指纹呼出所在的下半屏分区（[FingerprintQuickLayout.viewport]）：
 *  - 底图：按真实屏幕宽高铺满裁切当前壁纸，仅呈现该分区对应的真实壁纸切片，并叠原生同款高斯模糊与暗层；
 *  - 前景：按 `MiuiGxzwQuickOpenView` 1:1 几何绘制标题区、半圆弧 1–5 个槽位、选中光圈与底部指纹传感器；
 *  - 交互：点击已填槽位直接切换选中态；点击 `+` 空槽位直接触发添加。
 */
@Composable
fun FingerprintQuickPreviewCanvas(
    layout: FingerprintQuickLayout,
    slots: List<FingerprintSlotVisual>,
    selectedIndex: Int,
    wallpaper: ImageBitmap?,
    headerTitle: String,
    headerSubtitle: String,
    modifier: Modifier = Modifier,
    onSelectSlot: (Int) -> Unit = {},
    onTapAdd: () -> Unit = {},
) {
    val kit = LocalFpKit.current
    val colors = kit.colors()
    val density = LocalDensity.current
    val shape = RoundedCornerShape(22.dp)

    val viewportW = layout.viewport.width.coerceAtLeast(1f)
    val viewportH = layout.viewport.height.coerceAtLeast(1f)
    val aspect = viewportW / viewportH

    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val canvasWidthDp = maxWidth
        val canvasHeightDp = (canvasWidthDp / aspect).coerceIn(240.dp, 380.dp)
        val canvasWidthPx = with(density) { canvasWidthDp.toPx() }
        val canvasHeightPx = with(density) { canvasHeightDp.toPx() }

        // 按真实屏宽等比缩放，保证指纹位置、103dp 弧半径、图标直径与真实壁纸切片严格 1:1 对齐
        val scale = canvasWidthPx / viewportW
        val offsetY = (canvasHeightPx - viewportH * scale) * 0.5f
        val sx: (Float) -> Float = { x -> x * scale }
        val sy: (Float) -> Float = { y -> (y - layout.viewport.top) * scale + offsetY }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(canvasHeightDp)
                .clip(shape)
                .border(1.dp, colors.outline.copy(alpha = 0.22f), shape),
        ) {
            // ── 层 1：1:1 壁纸切片 + 原生同款模糊与暗层 ─────────────────────────
            if (wallpaper != null) {
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .blur(16.dp),
                ) {
                    val fullTop = sy(0f)
                    val fullW = layout.screenWidthPx * scale
                    val fullH = layout.screenHeightPx * scale
                    with(ScreenFrame) {
                        drawCover(wallpaper, 0f, fullTop, fullW, fullH)
                    }
                }
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    Color.Black.copy(alpha = 0.34f),
                                    Color.Black.copy(alpha = 0.52f),
                                ),
                            ),
                        ),
                )
            } else {
                // 未开启壁纸或暂未拿到壁纸时的中性深色锁屏示意底
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(
                                    Color(0xFF1A2130),
                                    Color(0xFF101520),
                                ),
                            ),
                        ),
                )
            }

            // ── 层 2：1:1 标题区（位于指纹中心上方 192dp） ──────────────────────
            val titleSizeSp = (FingerprintQuickGeometry.TITLE_SIZE_SP * scale * layout.density / density.density)
                .coerceIn(14f, 22f)
            val subtitleSizeSp = (FingerprintQuickGeometry.SUBTITLE_SIZE_SP * scale * layout.density / density.density)
                .coerceIn(10.5f, 14f)
            val titleTopDp = with(density) {
                (sy(layout.titleBottomY) - 44.dp.toPx()).coerceAtLeast(14.dp.toPx()).toDp()
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .fillMaxWidth()
                    .offset(y = titleTopDp)
                    .padding(horizontal = 20.dp),
            ) {
                Text(
                    text = headerTitle,
                    color = Color.White,
                    fontSize = titleSizeSp.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
                if (headerSubtitle.isNotEmpty()) {
                    Text(
                        text = headerSubtitle,
                        color = Color.White.copy(alpha = 0.68f),
                        fontSize = subtitleSizeSp.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            // ── 层 3：1:1 指纹弧、图标槽位、选中光圈与点击命中 ──────────────────
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(layout, slots) {
                        detectTapGestures { tap ->
                            val hit = layout.slots.indices.minByOrNull { i ->
                                val g = layout.slots[i]
                                hypot(tap.x - sx(g.centerX), tap.y - sy(g.centerY))
                            } ?: return@detectTapGestures
                            val g = layout.slots[hit]
                            val dist = hypot(tap.x - sx(g.centerX), tap.y - sy(g.centerY))
                            val hitRadius = (g.selectedBgRadius * scale).coerceAtLeast(28.dp.toPx())
                            if (dist <= hitRadius) {
                                val visual = slots.getOrNull(hit) ?: return@detectTapGestures
                                if (visual.isAddSlot || visual.isPlaceholder) {
                                    onTapAdd()
                                } else {
                                    onSelectSlot(hit)
                                }
                            }
                        }
                    },
            ) {
                val fCx = sx(layout.sensor.centerX)
                val fCy = sy(layout.sensor.centerY)
                val fR = (layout.sensor.radius * scale).coerceIn(18.dp.toPx(), 36.dp.toPx())

                // 辅助半圆虚线弧（极淡，帮助预览对齐）
                val arcR = layout.circleRadiusPx * scale
                drawArc(
                    color = Color.White.copy(alpha = 0.12f),
                    startAngle = 180f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(fCx - arcR, fCy - arcR),
                    size = Size(arcR * 2f, arcR * 2f),
                    style = Stroke(
                        width = 1.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)),
                    ),
                )

                // 底部指纹传感器图形（模拟小米屏下指纹发光环）
                drawFingerprintRing(Offset(fCx, fCy), fR)

                // 1–5 个槽位图标
                layout.slots.forEachIndexed { idx, g ->
                    val visual = slots.getOrNull(idx) ?: return@forEachIndexed
                    val cx = sx(g.centerX)
                    val cy = sy(g.centerY)
                    val isSelected = idx == selectedIndex && !visual.isAddSlot && !visual.isPlaceholder

                    if (isSelected) {
                        // 原生选中半透明白圆：gxzw_quick_open_item_background_radius (40dp), 0x33FFFFFF
                        drawCircle(
                            color = Color(0x33FFFFFF),
                            radius = g.selectedBgRadius * scale,
                            center = Offset(cx, cy),
                        )
                    }

                    val r = (if (isSelected) g.selectedRadius else g.radius) * scale
                    when {
                        visual.isAddSlot || visual.isPlaceholder -> {
                            drawCircle(
                                color = Color.White.copy(alpha = if (visual.isAddSlot) 0.14f else 0.08f),
                                radius = r,
                                center = Offset(cx, cy),
                            )
                            drawCircle(
                                color = Color.White.copy(alpha = if (visual.isAddSlot) 0.65f else 0.35f),
                                radius = r,
                                center = Offset(cx, cy),
                                style = Stroke(
                                    width = 1.5.dp.toPx(),
                                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f)),
                                ),
                            )
                            if (visual.isAddSlot) {
                                val arm = r * 0.42f
                                val stroke = 2.dp.toPx()
                                drawLine(
                                    color = Color.White.copy(alpha = 0.9f),
                                    start = Offset(cx - arm, cy),
                                    end = Offset(cx + arm, cy),
                                    strokeWidth = stroke,
                                    cap = StrokeCap.Round,
                                )
                                drawLine(
                                    color = Color.White.copy(alpha = 0.9f),
                                    start = Offset(cx, cy - arm),
                                    end = Offset(cx, cy + arm),
                                    strokeWidth = stroke,
                                    cap = StrokeCap.Round,
                                )
                            }
                        }
                        visual.icon != null -> {
                            val clip = Path().apply {
                                addOval(Rect(cx - r, cy - r, cx + r, cy + r))
                            }
                            clipPath(clip) {
                                drawImage(
                                    image = visual.icon,
                                    dstOffset = IntOffset((cx - r).roundToInt(), (cy - r).roundToInt()),
                                    dstSize = IntSize((r * 2f).roundToInt().coerceAtLeast(1), (r * 2f).roundToInt().coerceAtLeast(1)),
                                    filterQuality = FilterQuality.Medium,
                                )
                            }
                        }
                        else -> {
                            drawCircle(
                                color = visual.badgeColor,
                                radius = r,
                                center = Offset(cx, cy),
                            )
                            drawCircle(
                                color = Color.White.copy(alpha = 0.25f),
                                radius = r,
                                center = Offset(cx, cy),
                                style = Stroke(width = 1.dp.toPx()),
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun DrawScope.drawFingerprintRing(center: Offset, radius: Float) {
    // 外晕
    drawCircle(
        color = Color.White.copy(alpha = 0.14f),
        radius = radius * 1.05f,
        center = center,
    )
    drawCircle(
        color = Color.White.copy(alpha = 0.55f),
        radius = radius * 0.92f,
        center = center,
        style = Stroke(width = 1.6.dp.toPx()),
    )
    // 三道同心指纹弧
    val stroke = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round)
    for (ratio in listOf(0.68f, 0.46f, 0.24f)) {
        val r = radius * ratio
        drawArc(
            color = Color.White.copy(alpha = 0.72f),
            startAngle = 205f,
            sweepAngle = 150f,
            useCenter = false,
            topLeft = Offset(center.x - r, center.y - r),
            size = Size(r * 2f, r * 2f),
            style = stroke,
        )
        drawArc(
            color = Color.White.copy(alpha = 0.42f),
            startAngle = 25f,
            sweepAngle = 120f,
            useCenter = false,
            topLeft = Offset(center.x - r, center.y - r),
            size = Size(r * 2f, r * 2f),
            style = stroke,
        )
    }
}
