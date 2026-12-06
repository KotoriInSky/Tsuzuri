package io.github.kotoriinsky.tsuzuri.ui.kit

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.kotoriinsky.tsuzuri.core.LockscreenNowBar
import io.github.kotoriinsky.tsuzuri.core.geometry.LockscreenNowBarLayout
import io.github.kotoriinsky.tsuzuri.core.geometry.ScreenRect
import kotlin.math.min

enum class NowBarPreviewMode {
    COLLAPSED,
    EXPANDED,
    STACKED,
}

enum class NowBarPreviewTone {
    DARK,
    LIGHT,
    AOD,
}

/**
 * 锁屏实时窗与锁屏精简的 **1:1 下半屏实时预览画布**。
 *
 * 严格使用 [LockscreenNowBarLayout] 给出的整屏几何解：
 * - 真实壁纸下半屏切片，支持「深色壁纸 / 浅色壁纸 / 息屏」三态视觉切换；
 * - 屏下指纹传感圆（响应 `hideFodIcon`，重叠时高亮警示）；
 * - 底部快捷图标与实机 `keyguard_shortcut_container` 齐平；
 * - 锁屏通知避让/下沉示意卡（响应 `avoidNotifications` 与 `notifSinkDp`）；
 * - Now Bar 收起 / 展开 / 堆叠三态与材质预览。
 */
@Composable
fun LockscreenNowBarPreviewCanvas(
    layout: LockscreenNowBarLayout,
    material: String,
    mode: NowBarPreviewMode,
    tone: NowBarPreviewTone,
    wallpaper: ImageBitmap?,
    hideFodIcon: Boolean,
    hideBottomText: Boolean,
    avoidNotifications: Boolean,
    notifSinkDp: Float,
    overlapWarningText: String,
    modifier: Modifier = Modifier,
) {
    val kit = LocalFpKit.current
    val colors = kit.colors()
    val density = LocalDensity.current
    val shape = RoundedCornerShape(16.dp)

    val vp = layout.previewViewport
    val vpW = vp.width.coerceAtLeast(1f)
    val vpH = vp.height.coerceAtLeast(1f)
    val aspect = vpW / vpH

    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val canvasWidthDp = maxWidth
        val canvasHeightDp = (canvasWidthDp / aspect).coerceIn(220.dp, 360.dp)
        val canvasWidthPx = with(density) { canvasWidthDp.toPx() }
        val canvasHeightPx = with(density) { canvasHeightDp.toPx() }

        val scale = canvasWidthPx / vpW
        val offsetY = (canvasHeightPx - vpH * scale) * 0.5f
        val sx: (Float) -> Float = { x -> x * scale }
        val sy: (Float) -> Float = { y -> (y - vp.top) * scale + offsetY }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(canvasHeightDp)
                .clip(shape)
                .border(1.dp, colors.outline.copy(alpha = 0.20f), shape),
        ) {
            // ── 层 1：真实壁纸下半屏切片 + 深色 / 浅色 / 息屏氛围层 ──────────
            if (wallpaper != null) {
                Canvas(Modifier.fillMaxSize()) {
                    val fullTop = sy(0f)
                    val fullW = layout.screenWidthPx * scale
                    val fullH = layout.screenHeightPx * scale
                    with(ScreenFrame) {
                        drawCover(wallpaper, 0f, fullTop, fullW, fullH)
                    }
                }
                val overlay = when (tone) {
                    NowBarPreviewTone.DARK -> listOf(Color.Black.copy(alpha = 0.16f), Color.Black.copy(alpha = 0.44f))
                    NowBarPreviewTone.LIGHT -> listOf(Color.White.copy(alpha = 0.30f), Color(0x66E8EFF8))
                    NowBarPreviewTone.AOD -> listOf(Color.Black.copy(alpha = 0.84f), Color.Black.copy(alpha = 0.94f))
                }
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(overlay)))
            } else {
                val fallback = when (tone) {
                    NowBarPreviewTone.DARK -> listOf(Color(0xFF1B2436), Color(0xFF101522))
                    NowBarPreviewTone.LIGHT -> listOf(Color(0xFFDCE7F7), Color(0xFFEFF3FA))
                    NowBarPreviewTone.AOD -> listOf(Color(0xFF06070B), Color(0xFF030407))
                }
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(fallback)))
            }

            // ── 层 2：锁屏元素（通知示意、指纹圆、左右快捷、底部文字、Now Bar） ──
            Canvas(Modifier.fillMaxSize()) {
                if (tone != NowBarPreviewTone.AOD) {
                    drawMockNotification(
                        layout = layout,
                        scale = scale,
                        sx = sx,
                        sy = sy,
                        avoidNotifications = avoidNotifications,
                        notifSinkDp = notifSinkDp,
                        tone = tone,
                    )
                }

                drawFingerSensorReference(
                    cx = sx(layout.sensor.centerX),
                    cy = sy(layout.sensor.centerY),
                    r = layout.sensor.radius * scale,
                    hideIcon = hideFodIcon,
                    overlaps = layout.overlapsFingerSensor,
                    tone = tone,
                )

                val scR = layout.shortcutRadiusPx * scale
                val scY = sy(layout.shortcutCenterY)
                drawShortcutPlaceholder(sx(layout.leftShortcutCenterX), scY, scR, isCamera = false, tone = tone)
                drawShortcutPlaceholder(sx(layout.rightShortcutCenterX), scY, scR, isCamera = true, tone = tone)

                if (!hideBottomText && tone != NowBarPreviewTone.AOD) {
                    val barW = size.width * 0.24f
                    val barH = (3.5f * layout.density * scale).coerceIn(3f, 7f)
                    val cy = sy(layout.bottomTextCenterY)
                    val barColor = if (tone == NowBarPreviewTone.LIGHT) {
                        Color(0xFF111318).copy(alpha = 0.36f)
                    } else {
                        Color.White.copy(alpha = 0.45f)
                    }
                    drawRoundRect(
                        color = barColor,
                        topLeft = Offset((size.width - barW) * 0.5f, cy - barH * 0.5f),
                        size = Size(barW, barH),
                        cornerRadius = CornerRadius(barH * 0.5f, barH * 0.5f),
                    )
                }

                when (mode) {
                    NowBarPreviewMode.COLLAPSED -> drawCollapsedPill(
                        rect = mapRect(layout.collapsedRect, sx, sy),
                        radius = layout.collapsedRadiusPx * scale,
                        material = material,
                        tone = tone,
                        isCharging = false,
                        stacked = false,
                    )
                    NowBarPreviewMode.STACKED -> drawCollapsedPill(
                        rect = mapRect(layout.collapsedRect, sx, sy),
                        radius = layout.collapsedRadiusPx * scale,
                        material = material,
                        tone = tone,
                        isCharging = true,
                        stacked = true,
                    )
                    NowBarPreviewMode.EXPANDED -> {
                        // 展开态轻暗遮罩 + 抬升至快捷方式上方
                        drawRect(Color.Black.copy(alpha = 0.26f))
                        val expBottom = min(
                            layout.collapsedRect.bottom,
                            layout.shortcutCenterY - layout.shortcutRadiusPx - 18f * layout.density,
                        )
                        val expH = 190f * layout.density
                        val liftedRect = ScreenRect(
                            left = layout.expandedRect.left,
                            top = (expBottom - expH).coerceAtLeast(layout.previewViewport.top + 8f * layout.density),
                            right = layout.expandedRect.right,
                            bottom = expBottom,
                        )
                        drawExpandedCard(
                            rect = mapRect(liftedRect, sx, sy),
                            radius = layout.expandedRadiusPx * scale,
                            material = material,
                            tone = tone,
                        )
                    }
                }
            }

            // ── 层 3：压到指纹区警示角标 ──────────────────────────────────
            if (layout.overlapsFingerSensor) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xD9DC2626))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = overlapWarningText,
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }
}

private fun mapRect(r: ScreenRect, sx: (Float) -> Float, sy: (Float) -> Float): ScreenRect =
    ScreenRect(sx(r.left), sy(r.top), sx(r.right), sy(r.bottom))

private fun DrawScope.drawMockNotification(
    layout: LockscreenNowBarLayout,
    scale: Float,
    sx: (Float) -> Float,
    sy: (Float) -> Float,
    avoidNotifications: Boolean,
    notifSinkDp: Float,
    tone: NowBarPreviewTone,
) {
    val cardH = 44f * layout.density * scale
    val marginH = 18f * layout.density * scale
    val baseTopScreenY = layout.previewViewport.top + 16f * layout.density + notifSinkDp * layout.density
    val maxBottomScreenY = if (avoidNotifications) layout.notificationMaxBottomPx else layout.screenHeightPx * 0.84f
    val clampedTopScreenY = min(baseTopScreenY, maxBottomScreenY - 44f * layout.density)
        .coerceAtLeast(layout.previewViewport.top + 8f * layout.density)

    val top = sy(clampedTopScreenY)
    val left = sx(0f) + marginH
    val width = (size.width - marginH * 2f).coerceAtLeast(1f)
    val r = 14f * layout.density * scale

    val isLight = tone == NowBarPreviewTone.LIGHT
    drawRoundRect(
        color = if (isLight) Color.White.copy(alpha = 0.70f) else Color.White.copy(alpha = 0.14f),
        topLeft = Offset(left, top),
        size = Size(width, cardH),
        cornerRadius = CornerRadius(r, r),
    )
    drawRoundRect(
        color = if (isLight) Color(0xFF111318).copy(alpha = 0.12f) else Color.White.copy(alpha = 0.16f),
        topLeft = Offset(left, top),
        size = Size(width, cardH),
        cornerRadius = CornerRadius(r, r),
        style = Stroke(width = 1f),
    )
    val iconR = cardH * 0.28f
    val iconCx = left + cardH * 0.5f
    val iconCy = top + cardH * 0.5f
    drawCircle(Color(0xCC38BDF8), radius = iconR, center = Offset(iconCx, iconCy))
    val lineX = iconCx + iconR + cardH * 0.24f
    val fg = if (isLight) Color(0xFF111318) else Color.White
    drawRoundRect(
        color = fg.copy(alpha = 0.72f),
        topLeft = Offset(lineX, top + cardH * 0.28f),
        size = Size(width * 0.34f, cardH * 0.15f),
        cornerRadius = CornerRadius(4f, 4f),
    )
    drawRoundRect(
        color = fg.copy(alpha = 0.40f),
        topLeft = Offset(lineX, top + cardH * 0.56f),
        size = Size(width * 0.52f, cardH * 0.13f),
        cornerRadius = CornerRadius(4f, 4f),
    )
}

private fun DrawScope.drawFingerSensorReference(
    cx: Float,
    cy: Float,
    r: Float,
    hideIcon: Boolean,
    overlaps: Boolean,
    tone: NowBarPreviewTone,
) {
    val baseFg = when (tone) {
        NowBarPreviewTone.LIGHT -> Color(0xFF111318)
        NowBarPreviewTone.AOD -> Color.White.copy(alpha = 0.52f)
        NowBarPreviewTone.DARK -> Color.White
    }
    val ringColor = when {
        overlaps -> Color(0xFFF87171)
        hideIcon -> baseFg.copy(alpha = 0.26f)
        else -> baseFg.copy(alpha = 0.76f)
    }
    if (hideIcon) {
        drawCircle(
            color = ringColor,
            radius = r,
            center = Offset(cx, cy),
            style = Stroke(
                width = 2f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f)),
            ),
        )
        return
    }
    drawCircle(
        color = if (overlaps) Color(0x33EF4444) else baseFg.copy(alpha = 0.08f),
        radius = r,
        center = Offset(cx, cy),
    )
    drawCircle(
        color = ringColor,
        radius = r,
        center = Offset(cx, cy),
        style = Stroke(width = 2.2f),
    )
    for (factor in listOf(0.68f, 0.44f, 0.22f)) {
        drawCircle(
            color = ringColor.copy(alpha = 0.62f),
            radius = r * factor,
            center = Offset(cx, cy),
            style = Stroke(width = 1.6f, cap = StrokeCap.Round),
        )
    }
}

private fun DrawScope.drawShortcutPlaceholder(
    cx: Float,
    cy: Float,
    r: Float,
    isCamera: Boolean,
    tone: NowBarPreviewTone,
) {
    val bg = when (tone) {
        NowBarPreviewTone.LIGHT -> Color.White.copy(alpha = 0.68f)
        NowBarPreviewTone.AOD -> Color(0xFF14161D).copy(alpha = 0.42f)
        NowBarPreviewTone.DARK -> Color.Black.copy(alpha = 0.34f)
    }
    val stroke = when (tone) {
        NowBarPreviewTone.LIGHT -> Color(0xFF111318).copy(alpha = 0.14f)
        NowBarPreviewTone.AOD -> Color.White.copy(alpha = 0.18f)
        NowBarPreviewTone.DARK -> Color.White.copy(alpha = 0.24f)
    }
    val fg = when (tone) {
        NowBarPreviewTone.LIGHT -> Color(0xFF111318).copy(alpha = 0.78f)
        NowBarPreviewTone.AOD -> Color.White.copy(alpha = 0.50f)
        NowBarPreviewTone.DARK -> Color.White.copy(alpha = 0.80f)
    }
    drawCircle(bg, radius = r, center = Offset(cx, cy))
    drawCircle(stroke, radius = r, center = Offset(cx, cy), style = Stroke(width = 1.2f))
    if (isCamera) {
        val bw = r * 0.84f
        val bh = r * 0.56f
        drawRoundRect(
            color = fg,
            topLeft = Offset(cx - bw * 0.5f, cy - bh * 0.5f),
            size = Size(bw, bh),
            cornerRadius = CornerRadius(bh * 0.22f, bh * 0.22f),
            style = Stroke(width = 1.6f),
        )
        drawCircle(fg, radius = bh * 0.24f, center = Offset(cx, cy))
    } else {
        drawCircle(fg, radius = r * 0.26f, center = Offset(cx, cy), style = Stroke(width = 1.6f))
    }
}

private fun DrawScope.drawPillBackground(
    rect: ScreenRect,
    radius: Float,
    material: String,
    tone: NowBarPreviewTone,
) {
    val tl = Offset(rect.left, rect.top)
    val sz = Size(rect.width, rect.height)
    val cr = CornerRadius(radius, radius)

    if (tone == NowBarPreviewTone.AOD) {
        drawRoundRect(
            brush = Brush.verticalGradient(
                listOf(Color(0x8812141B), Color(0x740B0C10)),
                startY = rect.top,
                endY = rect.bottom,
            ),
            topLeft = tl,
            size = sz,
            cornerRadius = cr,
        )
        drawRoundRect(
            color = Color.White.copy(alpha = 0.22f),
            topLeft = tl,
            size = sz,
            cornerRadius = cr,
            style = Stroke(width = 1.2f),
        )
        return
    }

    val isLight = tone == NowBarPreviewTone.LIGHT
    when (material) {
        LockscreenNowBar.MATERIAL_GLASS -> {
            drawRoundRect(
                brush = Brush.verticalGradient(
                    if (isLight) listOf(Color(0xBCFFFFFF), Color(0x9AE8EEF8))
                    else listOf(Color(0xAA2B3245), Color(0x90161A25)),
                    startY = rect.top,
                    endY = rect.bottom,
                ),
                topLeft = tl,
                size = sz,
                cornerRadius = cr,
            )
            drawRoundRect(
                color = if (isLight) Color.White.copy(alpha = 0.72f) else Color.White.copy(alpha = 0.44f),
                topLeft = tl,
                size = sz,
                cornerRadius = cr,
                style = Stroke(width = 1.5f),
            )
        }
        LockscreenNowBar.MATERIAL_SOLID -> {
            drawRoundRect(
                color = if (isLight) Color(0xF4F6F8FC) else Color(0xF214161D),
                topLeft = tl,
                size = sz,
                cornerRadius = cr,
            )
            drawRoundRect(
                color = if (isLight) Color(0xFF111318).copy(alpha = 0.14f) else Color.White.copy(alpha = 0.18f),
                topLeft = tl,
                size = sz,
                cornerRadius = cr,
                style = Stroke(width = 1.2f),
            )
        }
        else -> {
            drawRoundRect(
                brush = Brush.verticalGradient(
                    if (isLight) listOf(Color(0xDEF8FAFE), Color(0xCEEAEEF7))
                    else listOf(Color(0xD61D222F), Color(0xCA10131B)),
                    startY = rect.top,
                    endY = rect.bottom,
                ),
                topLeft = tl,
                size = sz,
                cornerRadius = cr,
            )
            drawRoundRect(
                color = if (isLight) Color(0xFF111318).copy(alpha = 0.18f) else Color.White.copy(alpha = 0.28f),
                topLeft = tl,
                size = sz,
                cornerRadius = cr,
                style = Stroke(width = 1.4f),
            )
        }
    }
}

private fun DrawScope.drawCollapsedPill(
    rect: ScreenRect,
    radius: Float,
    material: String,
    tone: NowBarPreviewTone,
    isCharging: Boolean,
    stacked: Boolean,
) {
    val isLight = tone == NowBarPreviewTone.LIGHT
    val isAod = tone == NowBarPreviewTone.AOD

    if (stacked) {
        val fade = if (isAod) 0.35f else 1f
        for (layer in 2 downTo 1) {
            val insetX = rect.width * (0.048f * layer)
            val shiftY = rect.height * (0.11f * layer)
            val backRect = ScreenRect(
                rect.left + insetX,
                rect.top - shiftY,
                rect.right - insetX,
                rect.bottom - shiftY,
            )
            val br = radius * (1f - 0.06f * layer)
            drawRoundRect(
                color = (if (isLight) Color(0xFFF4F7FC) else Color(0xFF141822)).copy(alpha = 0.48f * fade / layer),
                topLeft = Offset(backRect.left, backRect.top),
                size = Size(backRect.width, backRect.height),
                cornerRadius = CornerRadius(br, br),
            )
            drawRoundRect(
                color = (if (isLight) Color(0xFF111318) else Color.White).copy(alpha = 0.20f * fade / layer),
                topLeft = Offset(backRect.left, backRect.top),
                size = Size(backRect.width, backRect.height),
                cornerRadius = CornerRadius(br, br),
                style = Stroke(width = 1f),
            )
        }
    }

    drawPillBackground(rect, radius, material, tone)

    if (isCharging) {
        val fillW = rect.width * 0.78f
        val pulseAlpha = if (isAod) 0.45f else 1f
        drawRoundRect(
            brush = Brush.horizontalGradient(
                listOf(Color(0xFF16A34A).copy(alpha = 0.40f * pulseAlpha), Color(0xFF34D399).copy(alpha = 0.24f * pulseAlpha)),
                startX = rect.left,
                endX = rect.left + fillW,
            ),
            topLeft = Offset(rect.left, rect.top),
            size = Size(fillW, rect.height),
            cornerRadius = CornerRadius(radius, radius),
        )
    }

    val cy = (rect.top + rect.bottom) * 0.5f
    val pad = rect.height * 0.18f
    val iconR = (rect.height - pad * 2f) * 0.5f
    val iconCx = rect.left + pad + iconR

    drawCircle(
        color = (if (isCharging) Color(0xFF22C55E) else Color(0xFF3B82F6)).copy(alpha = if (isAod) 0.72f else 1f),
        radius = iconR,
        center = Offset(iconCx, cy),
    )

    if (isCharging) {
        val bolt = Path().apply {
            moveTo(iconCx + iconR * 0.08f, cy - iconR * 0.52f)
            lineTo(iconCx - iconR * 0.34f, cy + iconR * 0.05f)
            lineTo(iconCx - iconR * 0.02f, cy + iconR * 0.05f)
            lineTo(iconCx - iconR * 0.12f, cy + iconR * 0.54f)
            lineTo(iconCx + iconR * 0.35f, cy - iconR * 0.06f)
            lineTo(iconCx + iconR * 0.04f, cy - iconR * 0.06f)
            close()
        }
        drawPath(bolt, Color.White)
    } else {
        val tri = Path().apply {
            moveTo(iconCx - iconR * 0.22f, cy - iconR * 0.34f)
            lineTo(iconCx + iconR * 0.36f, cy)
            lineTo(iconCx - iconR * 0.22f, cy + iconR * 0.34f)
            close()
        }
        drawPath(tri, Color.White)
    }

    val fg = when (tone) {
        NowBarPreviewTone.LIGHT -> Color(0xFF111318)
        NowBarPreviewTone.AOD -> Color.White.copy(alpha = 0.72f)
        NowBarPreviewTone.DARK -> Color.White
    }

    val textLeft = iconCx + iconR + pad * 0.85f
    val titleH = (rect.height * 0.18f).coerceIn(4f, 10f)
    val subH = (rect.height * 0.14f).coerceIn(3f, 8f)
    drawRoundRect(
        color = fg.copy(alpha = 0.90f),
        topLeft = Offset(textLeft, cy - titleH - subH * 0.25f),
        size = Size(rect.width * 0.34f, titleH),
        cornerRadius = CornerRadius(titleH * 0.5f, titleH * 0.5f),
    )
    drawRoundRect(
        color = fg.copy(alpha = 0.52f),
        topLeft = Offset(textLeft, cy + subH * 0.35f),
        size = Size(rect.width * 0.24f, subH),
        cornerRadius = CornerRadius(subH * 0.5f, subH * 0.5f),
    )

    val rightCx = rect.right - pad - iconR * 0.92f
    if (isCharging) {
        val badgeW = iconR * 1.9f
        val badgeH = iconR * 1.15f
        drawRoundRect(
            color = (if (isLight) Color(0xFF15803D) else Color(0xFF4ADE80)).copy(alpha = if (isAod) 0.24f else 0.32f),
            topLeft = Offset(rect.right - pad - badgeW, cy - badgeH * 0.5f),
            size = Size(badgeW, badgeH),
            cornerRadius = CornerRadius(badgeH * 0.5f, badgeH * 0.5f),
        )
    } else {
        drawCircle(fg.copy(alpha = 0.16f), radius = iconR * 0.88f, center = Offset(rightCx, cy))
        val bw = iconR * 0.22f
        val bh = iconR * 0.72f
        drawRoundRect(
            color = fg,
            topLeft = Offset(rightCx - bw * 1.35f, cy - bh * 0.5f),
            size = Size(bw, bh),
            cornerRadius = CornerRadius(2f, 2f),
        )
        drawRoundRect(
            color = fg,
            topLeft = Offset(rightCx + bw * 0.35f, cy - bh * 0.5f),
            size = Size(bw, bh),
            cornerRadius = CornerRadius(2f, 2f),
        )
    }
}

private fun DrawScope.drawExpandedCard(
    rect: ScreenRect,
    radius: Float,
    material: String,
    tone: NowBarPreviewTone,
) {
    drawPillBackground(rect, radius, material, tone)

    val fg = when (tone) {
        NowBarPreviewTone.LIGHT -> Color(0xFF111318)
        NowBarPreviewTone.AOD -> Color.White.copy(alpha = 0.72f)
        NowBarPreviewTone.DARK -> Color.White
    }

    val pad = rect.height * 0.11f
    val coverSize = rect.height * 0.28f
    val coverLeft = rect.left + pad
    val coverTop = rect.top + pad
    drawRoundRect(
        brush = Brush.linearGradient(listOf(Color(0xFF3B82F6), Color(0xFF6366F1))),
        topLeft = Offset(coverLeft, coverTop),
        size = Size(coverSize, coverSize),
        cornerRadius = CornerRadius(coverSize * 0.24f, coverSize * 0.24f),
    )

    val textLeft = coverLeft + coverSize + pad * 0.75f
    drawRoundRect(
        color = fg.copy(alpha = 0.90f),
        topLeft = Offset(textLeft, coverTop + coverSize * 0.18f),
        size = Size(rect.width * 0.38f, coverSize * 0.24f),
        cornerRadius = CornerRadius(6f, 6f),
    )
    drawRoundRect(
        color = fg.copy(alpha = 0.52f),
        topLeft = Offset(textLeft, coverTop + coverSize * 0.58f),
        size = Size(rect.width * 0.25f, coverSize * 0.19f),
        cornerRadius = CornerRadius(5f, 5f),
    )

    val progY = coverTop + coverSize + pad * 0.75f
    val progW = rect.width - pad * 2f
    val progH = (rect.height * 0.032f).coerceIn(3f, 6f)
    drawRoundRect(
        color = fg.copy(alpha = 0.18f),
        topLeft = Offset(coverLeft, progY),
        size = Size(progW, progH),
        cornerRadius = CornerRadius(progH * 0.5f, progH * 0.5f),
    )
    drawRoundRect(
        color = Color(0xFF60A5FA),
        topLeft = Offset(coverLeft, progY),
        size = Size(progW * 0.58f, progH),
        cornerRadius = CornerRadius(progH * 0.5f, progH * 0.5f),
    )

    // 底部三枚媒体控制圆（高对比主播控圆 + 底部多卡指示点）
    val btnCy = rect.bottom - pad - rect.height * 0.19f
    val cx = (rect.left + rect.right) * 0.5f
    val bigR = rect.height * 0.13f
    val smallR = rect.height * 0.098f
    val step = rect.width * 0.21f

    drawCircle(fg.copy(alpha = 0.12f), radius = smallR, center = Offset(cx - step, btnCy))
    drawCircle(
        if (tone == NowBarPreviewTone.LIGHT) Color(0xE814171F) else Color(0xF0FFFFFF),
        radius = bigR,
        center = Offset(cx, btnCy),
    )
    drawCircle(fg.copy(alpha = 0.12f), radius = smallR, center = Offset(cx + step, btnCy))

    val centerGlyphColor = if (tone == NowBarPreviewTone.LIGHT) Color.White else Color(0xF0111318)
    val bw = bigR * 0.24f
    val bh = bigR * 0.72f
    drawRoundRect(
        color = centerGlyphColor,
        topLeft = Offset(cx - bw * 1.4f, btnCy - bh * 0.5f),
        size = Size(bw, bh),
        cornerRadius = CornerRadius(2f, 2f),
    )
    drawRoundRect(
        color = centerGlyphColor,
        topLeft = Offset(cx + bw * 0.4f, btnCy - bh * 0.5f),
        size = Size(bw, bh),
        cornerRadius = CornerRadius(2f, 2f),
    )

    // 底部多卡圆点指示器
    val dotY = rect.bottom - pad * 0.48f
    val dotR = (rect.height * 0.015f).coerceIn(2f, 4f)
    val pillW = dotR * 5.2f
    val gap = dotR * 2.4f
    val startX = cx - (pillW + dotR * 4f + gap * 2f) * 0.5f
    drawRoundRect(
        color = fg.copy(alpha = 0.78f),
        topLeft = Offset(startX, dotY - dotR),
        size = Size(pillW, dotR * 2f),
        cornerRadius = CornerRadius(dotR, dotR),
    )
    drawCircle(fg.copy(alpha = 0.28f), radius = dotR, center = Offset(startX + pillW + gap + dotR, dotY))
    drawCircle(fg.copy(alpha = 0.28f), radius = dotR, center = Offset(startX + pillW + gap * 2f + dotR * 3f, dotY))
}
