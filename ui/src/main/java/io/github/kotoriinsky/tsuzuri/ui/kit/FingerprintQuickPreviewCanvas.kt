package io.github.kotoriinsky.tsuzuri.ui.kit

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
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
 * 预览槽位展示数据（由调用方准备，画布只负责 1:1 绘制与交互命中）。
 */
data class FingerprintSlotVisual(
    val title: String,
    val subtitle: String,
    val icon: ImageBitmap? = null,
    val badgeColor: Color = Color(0xFF4A80F7),
    val isAddSlot: Boolean = false,
)

/**
 * 锁屏长按指纹快捷环 **1:1 分区预览画布**（5 个固定弧形位置自由放置 + 拖动交换）：
 *  - 底图：按真实屏幕宽高铺满裁切当前壁纸，仅呈现长按呼出分区对应的真实壁纸切片，并叠原生同款高斯模糊与暗层；
 *  - 前景：按 `MiuiGxzwQuickOpenView` 1:1 几何绘制标题区、5 格弧形槽位与底部屏下指纹；
 *  - 交互：
 *    - 空槽位显示 `+`，轻点直接进入添加界面并落入该槽位；
 *    - 已填槽位右上角带红色 `-` 角标，轻点速删；
 *    - 直接拖动已填槽位到任意空位或已填位，松手即自由落位或互换；
 *    - 长按已填槽位（不拖动）在当前槽位弹出原生浮层菜单（更换图标 / 移除）。
 */
@Composable
fun FingerprintQuickPreviewCanvas(
    layout: FingerprintQuickLayout,
    slots: List<FingerprintSlotVisual>,
    selectedIndex: Int,
    wallpaper: ImageBitmap?,
    headerTitle: String,
    headerSubtitle: String,
    editable: Boolean = true,
    menuSlotIndex: Int = -1,
    menuHostSlotIndex: Int = -1,
    menuActions: List<FpPopupAction> = emptyList(),
    onDismissMenu: () -> Unit = {},
    modifier: Modifier = Modifier,
    onSelectSlot: (Int) -> Unit = {},
    onQuickDeleteSlot: (Int) -> Unit = {},
    onLongPressSlot: (Int) -> Unit = {},
    onSwapSlots: (from: Int, to: Int) -> Unit = { _, _ -> },
    onTapAdd: (slotIndex: Int) -> Unit = {},
) {
    val kit = LocalFpKit.current
    val colors = kit.colors()
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    // 与 MiuiX Card 圆角（16.dp）保持统一
    val shape = RoundedCornerShape(16.dp)

    val viewportW = layout.viewport.width.coerceAtLeast(1f)
    val viewportH = layout.viewport.height.coerceAtLeast(1f)
    val aspect = viewportW / viewportH

    var draggingIndex by remember { mutableIntStateOf(-1) }
    var hoverTargetIndex by remember { mutableIntStateOf(-1) }
    var dragPosition by remember { mutableStateOf(Offset.Zero) }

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

        fun deleteBadgeCenter(idx: Int): Offset {
            val g = layout.slots[idx]
            val cx = sx(g.centerX)
            val cy = sy(g.centerY)
            val isSelected = idx == selectedIndex
            val r = (if (isSelected) g.selectedRadius else g.radius) * scale
            return Offset(cx + r * 0.72f, cy - r * 0.72f)
        }

        val minHitRadiusPx = with(density) { 28.dp.toPx() }
        fun nearestSlot(pos: Offset, radiusMultiplier: Float = 1f): Int? {
            val hit = layout.slots.indices.minByOrNull { i ->
                val g = layout.slots[i]
                hypot(pos.x - sx(g.centerX), pos.y - sy(g.centerY))
            } ?: return null
            val g = layout.slots[hit]
            val dist = hypot(pos.x - sx(g.centerX), pos.y - sy(g.centerY))
            val hitRadius = (g.selectedBgRadius * scale * radiusMultiplier).coerceAtLeast(minHitRadiusPx)
            return if (dist <= hitRadius) hit else null
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(canvasHeightDp)
                .clip(shape)
                .border(1.dp, colors.outline.copy(alpha = 0.20f), shape),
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

            // ── 层 3：1:1 指纹弧、5 槽位、红 `-`、拖动换位与长按菜单 ────────────
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(layout, slots, selectedIndex, editable) {
                        val slop = viewConfiguration.touchSlop
                        val longPressMs = viewConfiguration.longPressTimeoutMillis
                        val deleteHitRadius = 17.dp.toPx()

                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val downPos = down.position

                            // 1) 优先判定右上角红色 `-` 速删角标
                            if (editable) {
                                val delIdx = layout.slots.indices
                                    .filter { i -> slots.getOrNull(i)?.isAddSlot == false }
                                    .minByOrNull { i ->
                                        val c = deleteBadgeCenter(i)
                                        hypot(downPos.x - c.x, downPos.y - c.y)
                                    }
                                if (delIdx != null) {
                                    val c = deleteBadgeCenter(delIdx)
                                    if (hypot(downPos.x - c.x, downPos.y - c.y) <= deleteHitRadius) {
                                        down.consume()
                                        var canceled = false
                                        while (true) {
                                            val ev = awaitPointerEvent()
                                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                            if (hypot(ch.position.x - downPos.x, ch.position.y - downPos.y) > slop) {
                                                canceled = true
                                            }
                                            if (!ch.pressed) {
                                                ch.consume()
                                                break
                                            }
                                        }
                                        if (!canceled) {
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            onQuickDeleteSlot(delIdx)
                                        }
                                        return@awaitEachGesture
                                    }
                                }
                            }

                            val hitSlot = nearestSlot(downPos) ?: return@awaitEachGesture
                            val visual = slots.getOrNull(hitSlot) ?: return@awaitEachGesture

                            // 2) 空槽位 `+`：轻点进入添加界面（落入当前槽位）
                            if (visual.isAddSlot) {
                                if (!editable) return@awaitEachGesture
                                var moved = false
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                    if (hypot(ch.position.x - downPos.x, ch.position.y - downPos.y) > slop) {
                                        moved = true
                                    }
                                    if (!ch.pressed) {
                                        if (!moved) {
                                            ch.consume()
                                            onTapAdd(hitSlot)
                                        }
                                        break
                                    }
                                }
                                return@awaitEachGesture
                            }

                            // 3) 已填槽位：轻点预览 / 移动超 slop 立即拖动换位 / 原地长按弹浮层菜单
                            if (!editable) {
                                var moved = false
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                    if (hypot(ch.position.x - downPos.x, ch.position.y - downPos.y) > slop) {
                                        moved = true
                                    }
                                    if (!ch.pressed) {
                                        if (!moved) {
                                            ch.consume()
                                            onSelectSlot(hitSlot)
                                        }
                                        break
                                    }
                                }
                                return@awaitEachGesture
                            }

                            var startedDrag = false
                            var triggeredLongPress = false
                            var releasedBeforeTimeout = false

                            try {
                                withTimeout(longPressMs) {
                                    while (true) {
                                        val ev = awaitPointerEvent()
                                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                        val dist = hypot(ch.position.x - downPos.x, ch.position.y - downPos.y)
                                        if (dist > slop) {
                                            ch.consume()
                                            startedDrag = true
                                            draggingIndex = hitSlot
                                            dragPosition = ch.position
                                            hoverTargetIndex = nearestSlot(ch.position, 1.3f) ?: hitSlot
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            break
                                        }
                                        if (!ch.pressed) {
                                            ch.consume()
                                            releasedBeforeTimeout = true
                                            break
                                        }
                                    }
                                }
                            } catch (_: PointerEventTimeoutCancellationException) {
                                triggeredLongPress = true
                            }

                            when {
                                releasedBeforeTimeout -> {
                                    onSelectSlot(hitSlot)
                                }
                                triggeredLongPress -> {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    onLongPressSlot(hitSlot)
                                    // 等待抬手，避免残留事件触发其他控件
                                    while (true) {
                                        val ev = awaitPointerEvent()
                                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                        ch.consume()
                                        if (!ch.pressed) break
                                    }
                                }
                                startedDrag -> {
                                    try {
                                        while (true) {
                                            val ev = awaitPointerEvent()
                                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                            ch.consume()
                                            dragPosition = ch.position
                                            val cand = nearestSlot(ch.position, 1.35f) ?: -1
                                            if (cand != hoverTargetIndex) {
                                                hoverTargetIndex = cand
                                                if (cand in layout.slots.indices && cand != hitSlot) {
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                }
                                            }
                                            if (!ch.pressed) {
                                                if (hoverTargetIndex in layout.slots.indices && hoverTargetIndex != hitSlot) {
                                                    onSwapSlots(hitSlot, hoverTargetIndex)
                                                }
                                                break
                                            }
                                        }
                                    } finally {
                                        draggingIndex = -1
                                        hoverTargetIndex = -1
                                    }
                                }
                            }
                        }
                    },
            ) {
                val fCx = sx(layout.sensor.centerX)
                val fCy = sy(layout.sensor.centerY)
                val fR = (layout.sensor.radius * scale).coerceIn(18.dp.toPx(), 36.dp.toPx())

                // 辅助半圆虚线弧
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

                // 底部指纹传感器图形
                drawFingerprintRing(Offset(fCx, fCy), fR)

                // 5 个槽位图标
                layout.slots.forEachIndexed { idx, g ->
                    val visual = slots.getOrNull(idx) ?: return@forEachIndexed
                    val cx = sx(g.centerX)
                    val cy = sy(g.centerY)
                    val isDraggingSource = idx == draggingIndex
                    val isDropTarget = draggingIndex >= 0 && idx == hoverTargetIndex && idx != draggingIndex
                    val isSelected = draggingIndex < 0 && idx == selectedIndex && !visual.isAddSlot

                    if (isSelected) {
                        drawCircle(
                            color = Color(0x33FFFFFF),
                            radius = g.selectedBgRadius * scale,
                            center = Offset(cx, cy),
                        )
                    } else if (isDropTarget) {
                        drawCircle(
                            color = Color(0x3BFFFFFF),
                            radius = g.selectedBgRadius * scale,
                            center = Offset(cx, cy),
                        )
                        drawCircle(
                            color = Color.White.copy(alpha = 0.85f),
                            radius = g.selectedBgRadius * scale,
                            center = Offset(cx, cy),
                            style = Stroke(width = 1.6.dp.toPx()),
                        )
                    }

                    val r = (if (isSelected) g.selectedRadius else g.radius) * scale
                    if (isDraggingSource) {
                        // 原槽位留淡淡虚线占位圆，提示已被提起
                        drawCircle(
                            color = Color.White.copy(alpha = 0.08f),
                            radius = r,
                            center = Offset(cx, cy),
                        )
                        drawCircle(
                            color = Color.White.copy(alpha = 0.40f),
                            radius = r,
                            center = Offset(cx, cy),
                            style = Stroke(
                                width = 1.4.dp.toPx(),
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f)),
                            ),
                        )
                    } else if (visual.isAddSlot) {
                        drawCircle(
                            color = Color.White.copy(alpha = if (isDropTarget) 0.22f else 0.12f),
                            radius = r,
                            center = Offset(cx, cy),
                        )
                        drawCircle(
                            color = Color.White.copy(alpha = if (isDropTarget) 0.90f else if (editable) 0.62f else 0.30f),
                            radius = r,
                            center = Offset(cx, cy),
                            style = Stroke(
                                width = 1.5.dp.toPx(),
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f)),
                            ),
                        )
                        val arm = r * 0.40f
                        val stroke = 2.dp.toPx()
                        val plusColor = Color.White.copy(alpha = if (editable) 0.90f else 0.40f)
                        drawLine(
                            color = plusColor,
                            start = Offset(cx - arm, cy),
                            end = Offset(cx + arm, cy),
                            strokeWidth = stroke,
                            cap = StrokeCap.Round,
                        )
                        drawLine(
                            color = plusColor,
                            start = Offset(cx, cy - arm),
                            end = Offset(cx, cy + arm),
                            strokeWidth = stroke,
                            cap = StrokeCap.Round,
                        )
                    } else {
                        drawSlotIcon(visual, cx, cy, r)

                        // 右上角红色 `-` 快速删除角标（拖动过程中隐藏以免干扰视线）
                        if (editable && draggingIndex < 0) {
                            val badgeCenter = deleteBadgeCenter(idx)
                            val badgeR = 8.5.dp.toPx()
                            drawCircle(
                                color = Color.Black.copy(alpha = 0.28f),
                                radius = badgeR + 1.2.dp.toPx(),
                                center = badgeCenter,
                            )
                            drawCircle(
                                color = Color(0xFFFF3B30),
                                radius = badgeR,
                                center = badgeCenter,
                            )
                            val barHalf = badgeR * 0.48f
                            drawLine(
                                color = Color.White,
                                start = Offset(badgeCenter.x - barHalf, badgeCenter.y),
                                end = Offset(badgeCenter.x + barHalf, badgeCenter.y),
                                strokeWidth = 2.dp.toPx(),
                                cap = StrokeCap.Round,
                            )
                        }
                    }
                }

                // 正在拖动的悬浮图标（画在最顶层，略微放大 + 柔和光圈）
                if (draggingIndex in layout.slots.indices) {
                    val draggedVisual = slots.getOrNull(draggingIndex)
                    val g = layout.slots[draggingIndex]
                    if (draggedVisual != null && !draggedVisual.isAddSlot) {
                        val dragR = g.selectedRadius * scale * 1.08f
                        drawCircle(
                            color = Color(0x3DFFFFFF),
                            radius = dragR * 1.24f,
                            center = dragPosition,
                        )
                        drawSlotIcon(draggedVisual, dragPosition.x, dragPosition.y, dragR)
                    }
                }
            }

            // ── 层 4：长按槽位原生浮层菜单（仅挂载在最近一次长按的单个槽位） ────
            if (menuHostSlotIndex in layout.slots.indices && menuActions.isNotEmpty()) {
                val g = layout.slots[menuHostSlotIndex]
                Box(
                    Modifier.offset {
                        IntOffset(sx(g.centerX).roundToInt(), sy(g.centerY).roundToInt())
                    },
                ) {
                    FpPopupMenu(
                        expanded = menuSlotIndex == menuHostSlotIndex,
                        alignEnd = menuHostSlotIndex >= 3,
                        actions = menuActions,
                        onDismiss = onDismissMenu,
                    )
                }
            }
        }
    }
}

private fun DrawScope.drawSlotIcon(visual: FingerprintSlotVisual, cx: Float, cy: Float, r: Float) {
    if (visual.icon != null) {
        val clip = Path().apply {
            addOval(Rect(cx - r, cy - r, cx + r, cy + r))
        }
        clipPath(clip) {
            drawImage(
                image = visual.icon,
                dstOffset = IntOffset((cx - r).roundToInt(), (cy - r).roundToInt()),
                dstSize = IntSize(
                    (r * 2f).roundToInt().coerceAtLeast(1),
                    (r * 2f).roundToInt().coerceAtLeast(1),
                ),
                filterQuality = FilterQuality.Medium,
            )
        }
    } else {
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

private fun DrawScope.drawFingerprintRing(center: Offset, radius: Float) {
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
