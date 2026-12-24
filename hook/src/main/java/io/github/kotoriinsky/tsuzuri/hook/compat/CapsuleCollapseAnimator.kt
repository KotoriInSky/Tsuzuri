package io.github.kotoriinsky.tsuzuri.hook.compat

import android.animation.TimeAnimator
import android.animation.ValueAnimator
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import io.github.kotoriinsky.tsuzuri.core.CapsuleCollapseMotion
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * 建议与传送门胶囊的「退让为图标 ↔ 点击重新展开」共享动画控制器，并统一提供轻描边与淡阴影的位置提示。
 *
 * 视觉与运动学原理：
 * - 胶囊本身已具备圆角药丸轮廓与右侧对齐布局，将容器宽度经二阶阻尼弹簧收缩至等于自身高度（正方形）时，
 *   圆角轮廓自然过渡为圆形贴边图标，完整保留宿主原生高斯模糊与材质，零 View 替换闪烁；
 * - **文字快速消失/显现与胶囊几何解耦**：
 *   - 动画期间临时锁定文字容器展开宽度并启用 `clipToOutline`，彻底消除收缩/展开过程中文字逐帧重排与省略号抖动；
 *   - 收缩时文字在前 80ms 内极速淡出并轻移收向图标，胶囊壳体随后以近临界弹簧（damping=0.90）干脆收口，图标轻柔落锁；
 *   - 展开时胶囊以轻欠阻尼弹簧（damping=0.78）迅速弹开并带极克制回弹（上限 10dp），45ms 撑开空间后文字在 115ms 内顺势浮现；
 * - **中途打断无缝衔接**：反向切换时直接继承当前物理位置、速度与文字透明度，60/90/120Hz 全帧率连贯；
 * - 通过 `View.foreground` 叠加发丝级自适应明暗描边（约 0.85dp）与柔和淡阴影（展开 3.5dp / 退让图标 5dp），
 *   不覆盖原生毛玻璃背景；帧更新走轻量快路径，卸载时完整还原。
 */
internal object CapsuleCollapseAnimator {

    private const val EXPANDED_ELEVATION_DP = 3.5f
    private const val COLLAPSED_ELEVATION_DP = 5.0f
    private const val STROKE_WIDTH_DP = 0.85f
    private const val MAX_ANIM_SEC = 0.75f

    data class Targets(
        /** 实际负责宽度、内边距与圆角背景的胶囊主体容器。 */
        val pill: ViewGroup,
        /** 退让后居中保留的图标节点（必须处于 VISIBLE）。 */
        val anchorIcon: View,
        /** 收缩时需淡出隐藏的内容节点（文字组、标题、副标题、尾部图标等）。 */
        val collapsibleViews: List<View>,
        /** 收缩时需把 marginStart 归零的节点（避免文字容器占位偏移）。 */
        val zeroStartMarginViews: List<View> = emptyList(),
    )

    private class EdgeHintState(
        val origForeground: Drawable?,
        val origElevation: Float,
        val origAmbientColor: Int,
        val origSpotColor: Int,
        val strokeDrawable: GradientDrawable,
        val layoutListener: View.OnLayoutChangeListener,
        val detachListener: View.OnAttachStateChangeListener,
        var density: Float,
        var night: Boolean,
        var strokePx: Int,
    )

    private class CollapsibleNode(
        val viewRef: WeakReference<View>,
        val origVisibility: Int,
        val origWidthParam: Int,
        val lockedWidth: Int,
        val origTranslationX: Float,
        val iconOnRight: Boolean,
    )

    /**
     * 所有 View 引用统一用 [WeakReference]：避免 `WeakHashMap<ViewGroup, State>` 的 value
     * 反向强引用 key `pill` 导致整个胶囊 View 树在窗口关闭后无法被 GC 回收。
     */
    private class State(
        val pillRef: WeakReference<ViewGroup>,
        val anchorIconRef: WeakReference<View>,
        val nodes: List<CollapsibleNode>,
        val expandedWidth: Int,
        val collapsedSize: Int,
        val density: Float,
        val origWidthParam: Int,
        val origClipToOutline: Boolean,
        val origPadStart: Int,
        val origPadTop: Int,
        val origPadEnd: Int,
        val origPadBottom: Int,
        val origIconMarginStart: Int,
        val origIconMarginEnd: Int,
        val origStartMargins: List<Pair<WeakReference<View>, Int>>,
        val detachListener: View.OnAttachStateChangeListener,
        var collapsed: Boolean = false,
        var progress: Float = 0f, // 0f = 展开态, 1f = 图标态
        var velocity: Float = 0f,
        var textAlpha: Float = 1f,
        var textShift: Float = 0f,
        var textStartAlpha: Float = 1f,
        var textStartShift: Float = 0f,
        var elapsedSec: Float = 0f,
        var animator: TimeAnimator? = null,
        var pendingStart: Runnable? = null,
    )

    private val states = WeakHashMap<ViewGroup, State>()
    private val edgeHints = WeakHashMap<ViewGroup, EdgeHintState>()

    private fun newDetachCleaner(): View.OnAttachStateChangeListener =
        object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                val pill = v as? ViewGroup ?: return
                v.removeOnAttachStateChangeListener(this)
                states.remove(pill)?.let { st ->
                    cancelRunning(pill, st)
                    pill.removeOnAttachStateChangeListener(st.detachListener)
                }
                edgeHints.remove(pill)?.let { hint ->
                    pill.removeOnLayoutChangeListener(hint.layoutListener)
                    pill.removeOnAttachStateChangeListener(hint.detachListener)
                }
            }
        }

    private fun cancelRunning(pill: ViewGroup?, state: State) {
        state.pendingStart?.let { task ->
            pill?.removeCallbacks(task)
            state.pendingStart = null
        }
        state.animator?.let { anim ->
            anim.setTimeListener(null)
            anim.cancel()
        }
        state.animator = null
    }

    fun isCollapsed(pill: ViewGroup): Boolean = states[pill]?.collapsed == true

    /**
     * 为胶囊（展开态或退让图标态）叠加极克制的自适应轻描边与淡外阴影，明确提示边缘位置。
     * 仅使用 `foreground` 与 `elevation`，绝不覆盖宿主原有高斯模糊背景；卸载时通过 [clearEdgeHint] 完整还原。
     */
    fun applyEdgeHint(pill: ViewGroup, collapsedProgress: Float = 0f) {
        val density = pill.resources.displayMetrics.density.coerceAtLeast(1f)
        val night = (pill.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val strokePx = (STROKE_WIDTH_DP * density).roundToInt().coerceAtLeast(1)

        val hint = edgeHints[pill]?.apply {
            this.density = density
            this.night = night
            this.strokePx = strokePx
        } ?: run {
            val stroke = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(Color.TRANSPARENT)
            }
            val listener = View.OnLayoutChangeListener { v, _, top, _, bottom, _, oldTop, _, oldBottom ->
                val h = bottom - top
                if (h > 0 && h != (oldBottom - oldTop)) {
                    stroke.cornerRadius = h / 2f
                    v.invalidateOutline()
                }
            }
            val detach = newDetachCleaner()
            pill.addOnLayoutChangeListener(listener)
            pill.addOnAttachStateChangeListener(detach)
            EdgeHintState(
                origForeground = pill.foreground,
                origElevation = pill.elevation,
                origAmbientColor = pill.outlineAmbientShadowColor,
                origSpotColor = pill.outlineSpotShadowColor,
                strokeDrawable = stroke,
                layoutListener = listener,
                detachListener = detach,
                density = density,
                night = night,
                strokePx = strokePx,
            ).also { edgeHints[pill] = it }
        }

        val radius = (pill.height.takeIf { it > 0 } ?: (44f * density).roundToInt()) / 2f
        hint.strokeDrawable.cornerRadius = radius
        if (pill.foreground !== hint.strokeDrawable) {
            pill.foreground = hint.strokeDrawable
        }
        // 允许淡阴影在直接父容器边缘自然晕开，不被紧贴裁剪
        (pill.parent as? ViewGroup)?.let { parent ->
            if (parent.clipToPadding) parent.clipToPadding = false
            if (parent.clipChildren) parent.clipChildren = false
        }
        applyEdgeHintMetrics(pill, hint, collapsedProgress)
        pill.invalidateOutline()
    }

    /** 帧更新快路径：直接复用已缓存的 density 与夜间模式，避免动画每帧查资源与改父容器属性。 */
    private fun updateEdgeHintProgress(pill: ViewGroup, collapsedProgress: Float) {
        val hint = edgeHints[pill]
        if (hint == null) {
            applyEdgeHint(pill, collapsedProgress)
            return
        }
        // miuix 按压反馈会把前景换成着色层：着色图按按下那一刻的圆形截取，包在里面的描边也不再跟着
        // 改边界，要等松手动画结束才还原。点图标展开时两者正好重叠，胶囊里会留下一圈圆形边界，
        // 所以形变期间每帧拿回自己的描边；着色层可能在松手后才异步挂上，只在起步时换一次不够。
        if (pill.foreground !== hint.strokeDrawable) {
            pill.foreground = hint.strokeDrawable
        }
        applyEdgeHintMetrics(pill, hint, collapsedProgress)
    }

    private fun applyEdgeHintMetrics(pill: ViewGroup, hint: EdgeHintState, collapsedProgress: Float) {
        val p = collapsedProgress.coerceIn(0f, 1f)
        val strokeColor = if (hint.night) {
            Color.argb((52 + 24 * p).roundToInt(), 255, 255, 255)
        } else {
            Color.argb((34 + 18 * p).roundToInt(), 0, 0, 0)
        }
        hint.strokeDrawable.setStroke(hint.strokePx, strokeColor)

        val targetElevation =
            (EXPANDED_ELEVATION_DP + (COLLAPSED_ELEVATION_DP - EXPANDED_ELEVATION_DP) * p) * hint.density
        if (pill.elevation < targetElevation || p > 0f) {
            pill.elevation = maxOf(hint.origElevation, targetElevation)
        }
        val shadowAlpha = if (hint.night) (78 + 26 * p).roundToInt() else (46 + 22 * p).roundToInt()
        val shadowColor = Color.argb(shadowAlpha, 0, 0, 0)
        pill.outlineAmbientShadowColor = shadowColor
        pill.outlineSpotShadowColor = shadowColor
    }

    /** 还原单个胶囊的轻描边与淡阴影。 */
    fun clearEdgeHint(pill: ViewGroup) {
        val hint = edgeHints.remove(pill) ?: return
        pill.removeOnLayoutChangeListener(hint.layoutListener)
        pill.removeOnAttachStateChangeListener(hint.detachListener)
        if (pill.foreground === hint.strokeDrawable) {
            pill.foreground = hint.origForeground
        }
        pill.elevation = hint.origElevation
        pill.outlineAmbientShadowColor = hint.origAmbientColor
        pill.outlineSpotShadowColor = hint.origSpotColor
        pill.invalidateOutline()
    }

    /**
     * 将胶囊平滑退让收缩为贴边圆形图标。
     * @param startDelayMs 多张胶囊同时退让时的阶梯错峰延迟（单张传 0）。
     * @return true 表示触发了收缩；false 表示当前尺寸/结构不适合收缩或已处于收缩态。
     */
    fun collapse(targets: Targets, startDelayMs: Long = 0L): Boolean {
        val pill = targets.pill
        if (pill.visibility != View.VISIBLE) return false
        if (targets.anchorIcon.visibility != View.VISIBLE) return false

        val existing = states[pill]
        if (existing != null) {
            if (existing.collapsed) return false
            animateTo(existing, targetCollapsed = true, startDelayMs = startDelayMs)
            return true
        }

        val width = pill.width
        val height = pill.height
        if (width <= 0 || height <= 0 || width <= height + 8) return false

        val density = pill.resources.displayMetrics.density.coerceAtLeast(1f)
        val iconLp = targets.anchorIcon.layoutParams as? ViewGroup.MarginLayoutParams
        val iconLeft = targets.anchorIcon.left
        val nodes = targets.collapsibleViews.map { view ->
            val measured = view.width.takeIf { it > 0 } ?: view.measuredWidth.coerceAtLeast(0)
            CollapsibleNode(
                viewRef = WeakReference(view),
                origVisibility = view.visibility,
                origWidthParam = view.layoutParams?.width ?: ViewGroup.LayoutParams.WRAP_CONTENT,
                lockedWidth = measured,
                origTranslationX = view.translationX,
                iconOnRight = iconLeft > view.left,
            )
        }
        val detach = newDetachCleaner()
        pill.addOnAttachStateChangeListener(detach)
        val state = State(
            pillRef = WeakReference(pill),
            anchorIconRef = WeakReference(targets.anchorIcon),
            nodes = nodes,
            expandedWidth = width,
            collapsedSize = height,
            density = density,
            origWidthParam = pill.layoutParams?.width ?: ViewGroup.LayoutParams.WRAP_CONTENT,
            origClipToOutline = pill.clipToOutline,
            origPadStart = pill.paddingStart,
            origPadTop = pill.paddingTop,
            origPadEnd = pill.paddingEnd,
            origPadBottom = pill.paddingBottom,
            origIconMarginStart = iconLp?.marginStart ?: 0,
            origIconMarginEnd = iconLp?.marginEnd ?: 0,
            origStartMargins = targets.zeroStartMarginViews.map {
                WeakReference(it) to ((it.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart ?: 0)
            },
            detachListener = detach,
        )
        states[pill] = state
        applyEdgeHint(pill, 0f)
        animateTo(state, targetCollapsed = true, startDelayMs = startDelayMs)
        return true
    }

    /** 将已退让为图标的胶囊平滑展开回完整胶囊。 */
    fun expand(pill: ViewGroup, startDelayMs: Long = 0L): Boolean {
        val state = states[pill] ?: return false
        if (!state.collapsed && state.progress <= 0.01f) return false
        animateTo(state, targetCollapsed = false, startDelayMs = startDelayMs)
        return true
    }

    /**
     * 从加载圆标尺寸在原位直接弹簧展开为完整胶囊（用于 Loading → Results 一体化形变）。
     *
     * 必须在胶囊已完成首次测量/布局（`pill.width > pill.height + 8`）后调用，
     * 推荐在 `OnPreDrawListener` 中调用并返回 `false` 使首帧即以圆标态起播，零宽态闪烁。
     */
    fun expandFromCircle(targets: Targets, startDiameter: Int = 0, startDelayMs: Long = 0L): Boolean {
        val pill = targets.pill
        if (pill.visibility != View.VISIBLE) return false
        if (targets.anchorIcon.visibility != View.VISIBLE) return false
        if (states.containsKey(pill)) return false

        val width = pill.width
        val height = pill.height
        if (width <= 0 || height <= 0 || width <= height + 8) return false

        val collapsedSize = startDiameter.takeIf { it in (height / 2)..(width - 8) } ?: height
        val density = pill.resources.displayMetrics.density.coerceAtLeast(1f)
        val iconLp = targets.anchorIcon.layoutParams as? ViewGroup.MarginLayoutParams
        val iconLeft = targets.anchorIcon.left
        val nodes = targets.collapsibleViews.map { view ->
            val measured = view.width.takeIf { it > 0 } ?: view.measuredWidth.coerceAtLeast(0)
            CollapsibleNode(
                viewRef = WeakReference(view),
                origVisibility = view.visibility,
                origWidthParam = view.layoutParams?.width ?: ViewGroup.LayoutParams.WRAP_CONTENT,
                lockedWidth = measured,
                origTranslationX = view.translationX,
                iconOnRight = iconLeft > view.left,
            )
        }
        val detach = newDetachCleaner()
        pill.addOnAttachStateChangeListener(detach)
        val state = State(
            pillRef = WeakReference(pill),
            anchorIconRef = WeakReference(targets.anchorIcon),
            nodes = nodes,
            expandedWidth = width,
            collapsedSize = collapsedSize,
            density = density,
            origWidthParam = pill.layoutParams?.width ?: ViewGroup.LayoutParams.WRAP_CONTENT,
            origClipToOutline = pill.clipToOutline,
            origPadStart = pill.paddingStart,
            origPadTop = pill.paddingTop,
            origPadEnd = pill.paddingEnd,
            origPadBottom = pill.paddingBottom,
            origIconMarginStart = iconLp?.marginStart ?: 0,
            origIconMarginEnd = iconLp?.marginEnd ?: 0,
            origStartMargins = targets.zeroStartMarginViews.map {
                WeakReference(it) to ((it.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart ?: 0)
            },
            detachListener = detach,
            collapsed = true,
            progress = 1f,
            velocity = 0f,
            textAlpha = 0f,
            textShift = 1f,
            textStartAlpha = 0f,
            textStartShift = 1f,
        )
        states[pill] = state
        applyEdgeHint(pill, 1f)

        val iconW = targets.anchorIcon.width.takeIf { it > 0 }
            ?: targets.anchorIcon.measuredWidth.takeIf { it > 0 }
            ?: (collapsedSize / 2)
        val collapsedPad = ((collapsedSize - iconW) / 2).coerceAtLeast(0)

        // 首帧直接定格在圆标态（与刚退隐的加载圆标严丝合缝重合），再立即启动物理弹簧展开
        if (!pill.clipToOutline) pill.clipToOutline = true
        lockTextWidthsForTransition(state, revealVisible = true)
        applyFrame(pill, state, collapsedPad, iconScale = 0.90f)
        // 图标做极短交叉淡入，与加载圈顺滑接力
        if (ValueAnimator.areAnimatorsEnabled()) {
            targets.anchorIcon.alpha = 0.2f
            targets.anchorIcon.animate().cancel()
            targets.anchorIcon.animate().alpha(1f).setDuration(90L).start()
        }
        animateTo(state, targetCollapsed = false, startDelayMs = startDelayMs)
        return true
    }

    /** 立即还原单个胶囊状态（用于视图复用、关闭或模块卸载）。 */
    fun restoreImmediate(pill: ViewGroup) {
        val state = states.remove(pill) ?: return
        cancelRunning(pill, state)
        pill.removeOnAttachStateChangeListener(state.detachListener)
        applyFullRestored(state)
    }

    /**
     * 冻结胶囊当前折叠/展开动画但**保留当前视觉形态**（用于洗槽幽灵退场）：
     * 避免退让圆标在退场瞬间闪回完整胶囊；待浮窗从 WindowManager 移除时由 `detachListener` 自动清理状态。
     */
    fun freezeForGhostExit(pill: ViewGroup) {
        val state = states[pill] ?: return
        cancelRunning(pill, state)
    }

    /** 立即还原当前进程中所有已跟踪的胶囊（用于模块热卸载）。 */
    fun restoreAllImmediate() {
        val snapshot = states.values.toList()
        states.clear()
        for (state in snapshot) {
            val pill = state.pillRef.get()
            cancelRunning(pill, state)
            pill?.removeOnAttachStateChangeListener(state.detachListener)
            applyFullRestored(state)
        }
        val hinted = edgeHints.keys.toList()
        for (pill in hinted) {
            clearEdgeHint(pill)
        }
    }

    private fun animateTo(state: State, targetCollapsed: Boolean, startDelayMs: Long) {
        val pill = state.pillRef.get() ?: return
        cancelRunning(pill, state)
        state.collapsed = targetCollapsed
        state.textStartAlpha = state.textAlpha
        state.textStartShift = state.textShift
        state.elapsedSec = 0f

        val anchorIcon = state.anchorIconRef.get()
        val iconW = anchorIcon?.width?.takeIf { it > 0 }
            ?: anchorIcon?.measuredWidth?.takeIf { it > 0 }
            ?: (state.collapsedSize / 2)
        val collapsedPad = ((state.collapsedSize - iconW) / 2).coerceAtLeast(0)

        // 启用圆角裁切并锁定文字展开宽：防止收缩/展开途中 TextView 逐帧重排与省略号跳动
        if (!pill.clipToOutline) pill.clipToOutline = true
        lockTextWidthsForTransition(state, revealVisible = !targetCollapsed)

        // 无障碍关闭系统动画时直接落到终态，绝不卡住
        if (!ValueAnimator.areAnimatorsEnabled()) {
            finishTransition(pill, state, collapsedPad)
            return
        }

        val startLoop = Runnable {
            state.pendingStart = null
            if (states[pill] !== state || state.collapsed != targetCollapsed) return@Runnable
            if (!pill.isAttachedToWindow) {
                finishTransition(pill, state, collapsedPad)
                return@Runnable
            }
            val target = if (targetCollapsed) 1f else 0f
            val damping = if (targetCollapsed) {
                CapsuleCollapseMotion.COLLAPSE_DAMPING
            } else {
                CapsuleCollapseMotion.EXPAND_DAMPING
            }
            val response = if (targetCollapsed) {
                CapsuleCollapseMotion.COLLAPSE_RESPONSE_SEC
            } else {
                CapsuleCollapseMotion.EXPAND_RESPONSE_SEC
            }

            val anim = TimeAnimator()
            anim.setTimeListener { _, _, deltaTime ->
                val currentPill = state.pillRef.get()
                if (currentPill == null || states[currentPill] !== state) {
                    anim.setTimeListener(null)
                    anim.cancel()
                    return@setTimeListener
                }
                val dtSec = (deltaTime / 1000f).coerceIn(0.001f, 0.033f)
                state.elapsedSec += dtSec

                val spring = CapsuleCollapseMotion.stepSpring(
                    position = state.progress,
                    velocity = state.velocity,
                    target = target,
                    dampingRatio = damping,
                    responseSec = response,
                    dtSec = dtSec,
                )
                state.progress = spring.position
                state.velocity = spring.velocity

                val textFrame = CapsuleCollapseMotion.evalText(
                    collapsing = targetCollapsed,
                    elapsedSec = state.elapsedSec,
                    startAlpha = state.textStartAlpha,
                    startShift = state.textStartShift,
                )
                state.textAlpha = textFrame.alpha
                state.textShift = textFrame.shiftFactor

                val settled = (CapsuleCollapseMotion.isSpringSettled(spring, target) && textFrame.done) ||
                    state.elapsedSec >= MAX_ANIM_SEC

                if (settled) {
                    anim.setTimeListener(null)
                    anim.cancel()
                    state.animator = null
                    finishTransition(currentPill, state, collapsedPad)
                } else {
                    val iconScale = CapsuleCollapseMotion.evalIconScale(
                        collapsing = targetCollapsed,
                        elapsedSec = state.elapsedSec,
                        progressClamped = state.progress.coerceIn(0f, 1f),
                    )
                    applyFrame(currentPill, state, collapsedPad, iconScale)
                }
            }
            state.animator = anim
            anim.start()
        }

        if (startDelayMs > 0L) {
            state.pendingStart = startLoop
            pill.postDelayed(startLoop, startDelayMs)
        } else {
            startLoop.run()
        }
    }

    private fun lockTextWidthsForTransition(state: State, revealVisible: Boolean) {
        val shiftPx = (if (state.collapsed) {
            CapsuleCollapseMotion.COLLAPSE_TEXT_SHIFT_DP
        } else {
            CapsuleCollapseMotion.EXPAND_TEXT_SHIFT_DP
        }) * state.density
        state.nodes.forEach { node ->
            val view = node.viewRef.get() ?: return@forEach
            if (node.origVisibility != View.VISIBLE) return@forEach
            if (node.lockedWidth > 0) {
                val lp = view.layoutParams
                if (lp != null && lp.width != node.lockedWidth) {
                    lp.width = node.lockedWidth
                    view.layoutParams = lp
                }
            }
            if (revealVisible && view.visibility != View.VISIBLE) {
                view.visibility = View.VISIBLE
                view.alpha = state.textAlpha
                val dir = if (node.iconOnRight) 1f else -1f
                view.translationX = node.origTranslationX + dir * shiftPx * state.textShift
            }
        }
    }

    private fun finishTransition(pill: ViewGroup, state: State, collapsedPad: Int) {
        if (state.collapsed) {
            state.progress = 1f
            state.velocity = 0f
            state.textAlpha = 0f
            state.textShift = 1f
            applyFrame(pill, state, collapsedPad, iconScale = 1f)
            state.nodes.forEach { node ->
                node.viewRef.get()?.let { view ->
                    view.visibility = View.GONE
                    view.translationX = node.origTranslationX
                }
            }
            pill.invalidateOutline()
        } else {
            states.remove(pill)
            pill.removeOnAttachStateChangeListener(state.detachListener)
            applyFullRestored(state)
        }
    }

    private fun applyFrame(pill: ViewGroup, state: State, collapsedPad: Int, iconScale: Float) {
        val pClamped = state.progress.coerceIn(0f, 1f)
        var layoutDirty = false

        val lp = pill.layoutParams
        if (lp != null) {
            val maxOvershootPx = (CapsuleCollapseMotion.MAX_OVERSHOOT_DP * state.density).roundToInt()
            val parentWidth = (pill.parent as? View)?.width?.takeIf { it > 0 } ?: Int.MAX_VALUE
            val w = CapsuleCollapseMotion.resolveWidthPx(
                expandedWidth = state.expandedWidth,
                collapsedSize = state.collapsedSize,
                progress = state.progress,
                maxOvershootPx = maxOvershootPx,
                maxParentWidth = parentWidth,
            )
            if (lp.width != w) {
                lp.width = w
                pill.layoutParams = lp
                layoutDirty = true
            }
        }

        val padStart = lerpInt(state.origPadStart, collapsedPad, pClamped)
        val padEnd = lerpInt(state.origPadEnd, collapsedPad, pClamped)
        if (pill.paddingStart != padStart || pill.paddingEnd != padEnd) {
            pill.setPaddingRelative(padStart, state.origPadTop, padEnd, state.origPadBottom)
            layoutDirty = true
        }

        val anchorIcon = state.anchorIconRef.get()
        if (anchorIcon != null) {
            val iconLp = anchorIcon.layoutParams as? ViewGroup.MarginLayoutParams
            if (iconLp != null) {
                val mStart = lerpInt(state.origIconMarginStart, 0, pClamped)
                val mEnd = lerpInt(state.origIconMarginEnd, 0, pClamped)
                if (iconLp.marginStart != mStart || iconLp.marginEnd != mEnd) {
                    iconLp.marginStart = mStart
                    iconLp.marginEnd = mEnd
                    anchorIcon.layoutParams = iconLp
                    layoutDirty = true
                }
            }
            if (anchorIcon.scaleX != iconScale) anchorIcon.scaleX = iconScale
            if (anchorIcon.scaleY != iconScale) anchorIcon.scaleY = iconScale
        }

        state.origStartMargins.forEach { (viewRef, origMargin) ->
            val view = viewRef.get() ?: return@forEach
            val vlp = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return@forEach
            val m = lerpInt(origMargin, 0, pClamped)
            if (vlp.marginStart != m) {
                vlp.marginStart = m
                view.layoutParams = vlp
                layoutDirty = true
            }
        }

        val shiftPx = (if (state.collapsed) {
            CapsuleCollapseMotion.COLLAPSE_TEXT_SHIFT_DP
        } else {
            CapsuleCollapseMotion.EXPAND_TEXT_SHIFT_DP
        }) * state.density
        state.nodes.forEach { node ->
            val view = node.viewRef.get() ?: return@forEach
            if (node.origVisibility != View.VISIBLE) return@forEach
            if (view.alpha != state.textAlpha) view.alpha = state.textAlpha
            val dir = if (node.iconOnRight) 1f else -1f
            val tx = node.origTranslationX + dir * shiftPx * state.textShift
            if (view.translationX != tx) view.translationX = tx
        }

        updateEdgeHintProgress(pill, pClamped)
        if (layoutDirty) {
            pill.requestLayout()
            pill.invalidateOutline()
        }
    }

    private fun applyFullRestored(state: State) {
        val pill = state.pillRef.get() ?: return
        pill.clipToOutline = state.origClipToOutline
        pill.layoutParams?.let { lp ->
            lp.width = state.origWidthParam
            pill.layoutParams = lp
        }
        pill.setPaddingRelative(state.origPadStart, state.origPadTop, state.origPadEnd, state.origPadBottom)
        val anchorIcon = state.anchorIconRef.get()
        if (anchorIcon != null) {
            anchorIcon.animate().cancel()
            anchorIcon.alpha = 1f
            anchorIcon.scaleX = 1f
            anchorIcon.scaleY = 1f
            (anchorIcon.layoutParams as? ViewGroup.MarginLayoutParams)?.let { iconLp ->
                iconLp.marginStart = state.origIconMarginStart
                iconLp.marginEnd = state.origIconMarginEnd
                anchorIcon.layoutParams = iconLp
            }
        }
        state.origStartMargins.forEach { (viewRef, origMargin) ->
            val view = viewRef.get() ?: return@forEach
            (view.layoutParams as? ViewGroup.MarginLayoutParams)?.let { vlp ->
                vlp.marginStart = origMargin
                view.layoutParams = vlp
            }
        }
        state.nodes.forEach { node ->
            val view = node.viewRef.get() ?: return@forEach
            view.layoutParams?.let { vlp ->
                if (vlp.width != node.origWidthParam) {
                    vlp.width = node.origWidthParam
                    view.layoutParams = vlp
                }
            }
            view.visibility = node.origVisibility
            view.alpha = 1f
            view.translationX = node.origTranslationX
        }
        if (edgeHints.containsKey(pill)) {
            updateEdgeHintProgress(pill, 0f)
        }
        pill.requestLayout()
        pill.invalidateOutline()
    }

    private fun lerpInt(from: Int, to: Int, fraction: Float): Int =
        (from + (to - from) * fraction).roundToInt()
}
