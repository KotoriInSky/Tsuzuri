package io.github.kotoriinsky.tsuzuri.hook.compat

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * 建议与传送门胶囊的「退让为图标 ↔ 点击重新展开」共享动画控制器，并统一提供轻描边与淡阴影的位置提示。
 *
 * 视觉原理：
 * - 胶囊本身已经具备圆角药丸轮廓与右侧对齐布局（小爱 `BubbleContainerView` 与传送门 `ALIGN_PARENT_END`），
 *   将容器宽度平滑收缩到等于自身高度（正方形）时，圆角轮廓自然过渡为圆形贴边图标，完整保留宿主原生的
 *   高斯模糊 / 材质 / 阴影，无任何替换 View 的闪烁或割裂感；
 * - 收缩时文字区在前 55% 进度内先淡出，再完成宽度收口；展开时先撑开宽度，后 70% 进度内淡入文字；
 * - 通过 `View.foreground` 叠加发丝级自适应明暗描边（约 0.85dp）与柔和淡阴影（展开 3.5dp / 退让图标 5dp），
 *   在不覆盖原生高斯模糊背景的前提下让胶囊与贴边圆标在任意浅/深色背景上清晰可定位。
 */
internal object CapsuleCollapseAnimator {

    private const val COLLAPSE_DURATION_MS = 250L
    private const val EXPAND_DURATION_MS = 270L

    private const val EXPANDED_ELEVATION_DP = 3.5f
    private const val COLLAPSED_ELEVATION_DP = 5.0f
    private const val STROKE_WIDTH_DP = 0.85f

    private val interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)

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
    )

    /**
     * 所有 View 引用统一用 [WeakReference]：避免 `WeakHashMap<ViewGroup, State>` 的 value
     * 反向强引用 key `pill` 导致整个胶囊 View 树在窗口关闭后无法被 GC 回收。
     */
    private class State(
        val pillRef: WeakReference<ViewGroup>,
        val anchorIconRef: WeakReference<View>,
        val collapsibleRefs: List<WeakReference<View>>,
        val expandedWidth: Int,
        val collapsedSize: Int,
        val origWidthParam: Int,
        val origPadStart: Int,
        val origPadTop: Int,
        val origPadEnd: Int,
        val origPadBottom: Int,
        val origIconMarginStart: Int,
        val origIconMarginEnd: Int,
        val origVisibilities: List<Pair<WeakReference<View>, Int>>,
        val origStartMargins: List<Pair<WeakReference<View>, Int>>,
        val detachListener: View.OnAttachStateChangeListener,
        var collapsed: Boolean = false,
        var progress: Float = 0f, // 0f = 展开态, 1f = 图标态
        var animator: ValueAnimator? = null,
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
                    st.animator?.cancel()
                    st.animator = null
                    pill.removeOnAttachStateChangeListener(st.detachListener)
                }
                edgeHints.remove(pill)?.let { hint ->
                    pill.removeOnLayoutChangeListener(hint.layoutListener)
                    pill.removeOnAttachStateChangeListener(hint.detachListener)
                }
            }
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

        val hint = edgeHints[pill] ?: run {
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
            ).also { edgeHints[pill] = it }
        }

        val p = collapsedProgress.coerceIn(0f, 1f)
        val strokePx = (STROKE_WIDTH_DP * density).roundToInt().coerceAtLeast(1)
        val strokeColor = if (night) {
            Color.argb((52 + 24 * p).roundToInt(), 255, 255, 255)
        } else {
            Color.argb((34 + 18 * p).roundToInt(), 0, 0, 0)
        }
        val radius = (pill.height.takeIf { it > 0 } ?: (44f * density).roundToInt()) / 2f
        hint.strokeDrawable.cornerRadius = radius
        hint.strokeDrawable.setStroke(strokePx, strokeColor)
        if (pill.foreground !== hint.strokeDrawable) {
            pill.foreground = hint.strokeDrawable
        }

        val targetElevation = (EXPANDED_ELEVATION_DP + (COLLAPSED_ELEVATION_DP - EXPANDED_ELEVATION_DP) * p) * density
        if (pill.elevation < targetElevation || p > 0f) {
            pill.elevation = maxOf(hint.origElevation, targetElevation)
        }
        val shadowAlpha = if (night) (78 + 26 * p).roundToInt() else (46 + 22 * p).roundToInt()
        val shadowColor = Color.argb(shadowAlpha, 0, 0, 0)
        pill.outlineAmbientShadowColor = shadowColor
        pill.outlineSpotShadowColor = shadowColor
        // 允许淡阴影在直接父容器边缘自然晕开，不被紧贴裁剪
        (pill.parent as? ViewGroup)?.let { parent ->
            if (parent.clipToPadding) parent.clipToPadding = false
            if (parent.clipChildren) parent.clipChildren = false
        }
        pill.invalidateOutline()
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
     * @return true 表示触发了收缩（或已在收缩态）；false 表示当前尺寸/结构不适合收缩。
     */
    fun collapse(targets: Targets): Boolean {
        val pill = targets.pill
        if (pill.visibility != View.VISIBLE) return false
        if (targets.anchorIcon.visibility != View.VISIBLE) return false

        val existing = states[pill]
        if (existing != null) {
            if (existing.collapsed) return false
            animateTo(existing, targetCollapsed = true)
            return true
        }

        val width = pill.width
        val height = pill.height
        if (width <= 0 || height <= 0 || width <= height + 8) return false

        val iconLp = targets.anchorIcon.layoutParams as? ViewGroup.MarginLayoutParams
        val detach = newDetachCleaner()
        pill.addOnAttachStateChangeListener(detach)
        val state = State(
            pillRef = WeakReference(pill),
            anchorIconRef = WeakReference(targets.anchorIcon),
            collapsibleRefs = targets.collapsibleViews.map { WeakReference(it) },
            expandedWidth = width,
            collapsedSize = height,
            origWidthParam = pill.layoutParams?.width ?: ViewGroup.LayoutParams.WRAP_CONTENT,
            origPadStart = pill.paddingStart,
            origPadTop = pill.paddingTop,
            origPadEnd = pill.paddingEnd,
            origPadBottom = pill.paddingBottom,
            origIconMarginStart = iconLp?.marginStart ?: 0,
            origIconMarginEnd = iconLp?.marginEnd ?: 0,
            origVisibilities = targets.collapsibleViews.map { WeakReference(it) to it.visibility },
            origStartMargins = targets.zeroStartMarginViews.map {
                WeakReference(it) to ((it.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart ?: 0)
            },
            detachListener = detach,
        )
        states[pill] = state
        animateTo(state, targetCollapsed = true)
        return true
    }

    /** 将已退让为图标的胶囊平滑展开回完整胶囊。 */
    fun expand(pill: ViewGroup): Boolean {
        val state = states[pill] ?: return false
        if (!state.collapsed && state.progress <= 0.01f) return false
        animateTo(state, targetCollapsed = false)
        return true
    }

    /** 立即还原单个胶囊状态（用于视图复用、关闭或模块卸载）。 */
    fun restoreImmediate(pill: ViewGroup) {
        val state = states.remove(pill) ?: return
        state.animator?.cancel()
        state.animator = null
        pill.removeOnAttachStateChangeListener(state.detachListener)
        applyFullRestored(state)
    }

    /** 立即还原当前进程中所有已跟踪的胶囊（用于模块热卸载）。 */
    fun restoreAllImmediate() {
        val snapshot = states.values.toList()
        states.clear()
        for (state in snapshot) {
            state.animator?.cancel()
            state.animator = null
            state.pillRef.get()?.removeOnAttachStateChangeListener(state.detachListener)
            applyFullRestored(state)
        }
        val hinted = edgeHints.keys.toList()
        for (pill in hinted) {
            clearEdgeHint(pill)
        }
    }

    private fun animateTo(state: State, targetCollapsed: Boolean) {
        state.animator?.cancel()
        state.collapsed = targetCollapsed
        val from = state.progress
        val to = if (targetCollapsed) 1f else 0f

        if (!targetCollapsed) {
            // 展开前先把原本可见的文字节点恢复为 VISIBLE（alpha=0 逐步淡入）
            state.origVisibilities.forEach { (viewRef, vis) ->
                val view = viewRef.get() ?: return@forEach
                if (vis == View.VISIBLE) {
                    view.visibility = View.VISIBLE
                    view.alpha = 0f
                }
            }
        }

        val anchorIcon = state.anchorIconRef.get()
        val iconW = anchorIcon?.width?.takeIf { it > 0 }
            ?: anchorIcon?.measuredWidth?.takeIf { it > 0 }
            ?: (state.collapsedSize / 2)
        val collapsedPad = ((state.collapsedSize - iconW) / 2).coerceAtLeast(0)

        val anim = ValueAnimator.ofFloat(from, to).apply {
            duration = if (targetCollapsed) COLLAPSE_DURATION_MS else EXPAND_DURATION_MS
            interpolator = this@CapsuleCollapseAnimator.interpolator
            addUpdateListener { va ->
                val p = va.animatedValue as Float
                state.progress = p
                applyProgress(state, p, collapsedPad)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false

                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    state.animator = null
                    val pill = state.pillRef.get() ?: return
                    if (state.collapsed) {
                        state.progress = 1f
                        applyProgress(state, 1f, collapsedPad)
                        state.collapsibleRefs.forEach { it.get()?.visibility = View.GONE }
                        pill.invalidateOutline()
                    } else {
                        states.remove(pill)
                        pill.removeOnAttachStateChangeListener(state.detachListener)
                        applyFullRestored(state)
                    }
                }
            })
        }
        state.animator = anim
        anim.start()
    }

    private fun applyProgress(state: State, p: Float, collapsedPad: Int) {
        val pill = state.pillRef.get() ?: return
        val lp = pill.layoutParams
        if (lp != null) {
            val w = (state.expandedWidth + (state.collapsedSize - state.expandedWidth) * p).roundToInt()
                .coerceAtLeast(state.collapsedSize)
            if (lp.width != w) {
                lp.width = w
                pill.layoutParams = lp
            }
        }

        val padStart = lerpInt(state.origPadStart, collapsedPad, p)
        val padEnd = lerpInt(state.origPadEnd, collapsedPad, p)
        pill.setPaddingRelative(padStart, state.origPadTop, padEnd, state.origPadBottom)

        val anchorIcon = state.anchorIconRef.get()
        val iconLp = anchorIcon?.layoutParams as? ViewGroup.MarginLayoutParams
        if (anchorIcon != null && iconLp != null) {
            iconLp.marginStart = lerpInt(state.origIconMarginStart, 0, p)
            iconLp.marginEnd = lerpInt(state.origIconMarginEnd, 0, p)
            anchorIcon.layoutParams = iconLp
        }

        state.origStartMargins.forEach { (viewRef, origMargin) ->
            val view = viewRef.get() ?: return@forEach
            val vlp = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return@forEach
            vlp.marginStart = lerpInt(origMargin, 0, p)
            view.layoutParams = vlp
        }

        // 收缩时前 55% 淡出文字；展开时后 70% 淡入文字，避免文字被挤压裁切
        val contentAlpha = if (state.collapsed) {
            (1f - p / 0.55f).coerceIn(0f, 1f)
        } else {
            ((1f - p - 0.30f) / 0.70f).coerceIn(0f, 1f)
        }
        state.origVisibilities.forEach { (viewRef, origVis) ->
            val view = viewRef.get() ?: return@forEach
            if (origVis == View.VISIBLE) {
                view.alpha = contentAlpha
            }
        }

        applyEdgeHint(pill, p)
        pill.requestLayout()
        pill.invalidateOutline()
    }

    private fun applyFullRestored(state: State) {
        val pill = state.pillRef.get() ?: return
        pill.layoutParams?.let { lp ->
            lp.width = state.origWidthParam
            pill.layoutParams = lp
        }
        pill.setPaddingRelative(state.origPadStart, state.origPadTop, state.origPadEnd, state.origPadBottom)
        val anchorIcon = state.anchorIconRef.get()
        (anchorIcon?.layoutParams as? ViewGroup.MarginLayoutParams)?.let { iconLp ->
            iconLp.marginStart = state.origIconMarginStart
            iconLp.marginEnd = state.origIconMarginEnd
            anchorIcon.layoutParams = iconLp
        }
        state.origStartMargins.forEach { (viewRef, origMargin) ->
            val view = viewRef.get() ?: return@forEach
            (view.layoutParams as? ViewGroup.MarginLayoutParams)?.let { vlp ->
                vlp.marginStart = origMargin
                view.layoutParams = vlp
            }
        }
        state.origVisibilities.forEach { (viewRef, origVis) ->
            val view = viewRef.get() ?: return@forEach
            view.visibility = origVis
            view.alpha = 1f
        }
        if (edgeHints.containsKey(pill)) {
            applyEdgeHint(pill, 0f)
        }
        pill.requestLayout()
        pill.invalidateOutline()
    }

    private fun lerpInt(from: Int, to: Int, fraction: Float): Int =
        (from + (to - from) * fraction).roundToInt()
}
