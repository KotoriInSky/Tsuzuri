package io.github.kotoriinsky.tsuzuri.hook.feature.island

import android.animation.ValueAnimator
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.TextView
import io.github.kotoriinsky.tsuzuri.core.CapsuleMarqueePolicy

/**
 * 超级岛胶囊态文字「限宽 + 无缝循环滚动」，地铁岛与取码岛共用（原在 TransitIslandFeature 里，2026-12-07 抽出）。
 *
 * 为什么不用系统 MARQUEE：超级岛窗口是 FLAG_NOT_FOCUSABLE，`hasWindowFocus()==false`，
 * TextView.MARQUEE 永远不启动（2026-12-07 取码岛实测：开了 MARQUEE + selected 仍不滚）。
 * 这里改为双份文本拼接 + ValueAnimator 驱动 scrollTo，只作用于胶囊态的 TimerTextEffectView，
 * 按文字匹配（含系统截断后的前缀）认出要处理的那一个。
 *
 * 2026-12-19 修复：
 * - 右侧限宽改为 84dp，且布局完成后按控件实际宽度自适应：放得下就不滚，被父布局压窄才滚。
 * - 系统在 4.5 s 巡检后会重新 setText 把双份文本换回单份，动画还在滚就会滚到空白；
 *   每帧检查内容：还是同一段就补回双份（同一内容最多 3 次），换了别的就停动画回原位。
 * - 视图移出窗口时停动画，重新挂上时恢复滚动；监听器可移除、不重复注册。
 *
 * 2026-12-22 修复（乘车实录：胶囊停在上一站、长站名被切断）：
 * - 右侧的 maxWidth 固定为配置上限，不再写成当时的控件宽度。系统换文字时按控件测量结果定岛宽，
 *   写窄了就再也长不回去：「3号线」112px 锁死后，172px 的「九龙湖站」只剩一半。
 * - 系统换了文字就放手，绝不写回自己记着的旧文字。
 * - 每次发新岛先作废上一次还没跑完的巡检。
 *
 * 一个实例只管一座岛：[schedule] 会放掉本实例之前接管的文字。
 */
internal class IslandCapsuleMarquee(
    private val tag: String,
    private val log: (Int, String) -> Unit,
) {

    private companion object {
        const val CAPSULE_TEXT_SIZE_SP = CapsuleMarqueePolicy.TEXT_SIZE_SP
        const val MARQUEE_GAP = CapsuleMarqueePolicy.GAP
    }

    private val main = Handler(Looper.getMainLooper())
    private val pending = ArrayList<Runnable>()

    private class MarqueeState(
        val owner: IslandCapsuleMarquee,
        val fullText: String,
        val targetSizePx: Float,
        val maxLimitPx: Int,
        val adaptiveToViewWidth: Boolean,
        val fadePx: Int,
        val enforceSize: Boolean,
        val originalGravity: Int,
    ) {
        var animator: ValueAnimator? = null
        var loopText: String = ""
        var cyclePx: Int = 0
        var limitPx: Int = 0
        var scrolling: Boolean = false
        /** 当前这段内容已经写过循环文本（之后每次补写都计入 [restoreCount]）。 */
        var loopWritten: Boolean = false
        var restoreCount: Int = 0
        /** 同一内容补写次数用尽：停动画、保持单份文本，直到文字换成新内容。 */
        var exhausted: Boolean = false
        var appliedViewWidth: Int = -1
        var layoutListener: View.OnLayoutChangeListener? = null
        var attachListener: View.OnAttachStateChangeListener? = null
    }

    private data class Target(
        val fullText: String,
        val maxLimitPx: Int,
        val adaptiveToViewWidth: Boolean,
    )

    /**
     * 大岛弹出后与缩回胶囊后分几次巡检：胶囊左 / 右文字超过限宽就无缝循环滚动。
     * [enforceSize] = 是否把字号钉在 14sp（地铁岛要，取码岛保留系统字号）。
     */
    fun schedule(
        host: Context,
        leftText: String,
        rightText: String,
        leftMaxDp: Float = CapsuleMarqueePolicy.DEFAULT_LEFT_MAX_DP,
        rightMaxDp: Float = CapsuleMarqueePolicy.DEFAULT_RIGHT_MAX_DP,
        enforceSize: Boolean = true,
        /** 第一次巡检的延迟：系统换字动画约 600 ms，期间改写文字会把动画打断。 */
        firstDelayMs: Long = 200L,
    ) {
        val density = host.resources.displayMetrics.density
        val leftMaxPx = (leftMaxDp * density).toInt()
        val rightMaxPx = (rightMaxDp * density).toInt()
        val fadePx = (8f * density).toInt()
        pending.forEach { main.removeCallbacks(it) }
        pending.clear()
        renewStates(leftText, rightText)
        val delays = longArrayOf(firstDelayMs, firstDelayMs + 600L, 2500L, 4500L)
        for (delay in delays) {
            val pass = Runnable { applyIslandMarquee(leftText, rightText, leftMaxPx, rightMaxPx, fadePx, enforceSize) }
            pending += pass
            main.postDelayed(pass, delay)
        }
    }

    /** 新岛的文字要来了：不再用的放手，还用的重新计补写次数。 */
    private fun renewStates(leftText: String, rightText: String) {
        for (root in getDynamicIslandRoots()) {
            walkTextViews(root) { tv ->
                val state = tv.tag as? MarqueeState ?: return@walkTextViews
                if (state.owner !== this) return@walkTextViews
                if (state.fullText == leftText || state.fullText == rightText) {
                    state.restoreCount = 0
                    state.exhausted = false
                } else {
                    release(tv, state)
                }
            }
        }
    }

    private fun applyIslandMarquee(
        leftText: String,
        rightText: String,
        leftMaxPx: Int,
        rightMaxPx: Int,
        fadePx: Int,
        enforceSize: Boolean,
    ) {
        val islandRoots = getDynamicIslandRoots()
        var matched = 0
        for (root in islandRoots) {
            walkTextViews(root) { tv ->
                // 只作用于小米胶囊态专用的 TimerTextEffectView，绝不压缩展开态大岛标题
                if (!tv.javaClass.name.contains("TimerTextEffectView")) return@walkTextViews
                val raw = tv.text?.toString()?.trim().orEmpty()
                if (raw.isEmpty()) return@walkTextViews
                val target = when {
                    showsText(raw, leftText) ->
                        Target(leftText, leftMaxPx, adaptiveToViewWidth = false)
                    showsText(raw, rightText) ->
                        Target(rightText, rightMaxPx, adaptiveToViewWidth = true)
                    else -> return@walkTextViews
                }

                val beforePx = tv.textSize
                val beforeGravity = tv.gravity
                val beforeFilters = tv.filters?.size ?: 0
                val targetPx = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP,
                    CAPSULE_TEXT_SIZE_SP,
                    tv.resources.displayMetrics,
                )
                // 系统官方模板的展开态大标题（~55px）也复用 TimerTextEffectView，高于胶囊字号 1.15 倍的一律跳过不压字号
                if (tv.textSize > targetPx * 1.15f) return@walkTextViews
                if (enforceSize) enforceCapsuleFontSize(tv, targetPx)

                val state = prepareState(tv, target, targetPx, fadePx, enforceSize)
                if (state.exhausted) {
                    // 同一内容补写次数用尽：保持单份，不再开滚动
                    stopAnimator(tv, state, resetScroll = true)
                    state.scrolling = false
                    removeListeners(tv, state)
                    writeSingle(tv, state)
                    return@walkTextViews
                }
                val singlePx = tv.paint.measureText(target.fullText)
                val cyclePx = tv.paint.measureText("${target.fullText}$MARQUEE_GAP").toInt().coerceAtLeast(1)
                val pxPerSec = CapsuleMarqueePolicy.SCROLL_SPEED_DP_PER_SEC * tv.resources.displayMetrics.density
                val plan = CapsuleMarqueePolicy.plan(
                    singlePx = singlePx,
                    cyclePx = cyclePx,
                    maxLimitPx = target.maxLimitPx,
                    viewWidthPx = visibleWidth(tv),
                    adaptiveToViewWidth = target.adaptiveToViewWidth,
                    pxPerSecond = pxPerSec,
                )
                val scrolling = applyPlan(tv, state, plan)
                if (scrolling) {
                    matched++
                    log(
                        Log.INFO,
                        "$tag: 胶囊循环滚动 text=${state.fullText} beforePx=${beforePx.toInt()} targetPx=${targetPx.toInt()} beforeGrav=$beforeGravity filters=$beforeFilters actualLen=${tv.text?.length}/${state.loopText.length} singlePx=${singlePx.toInt()} limitPx=${plan.limitPx} viewW=${tv.width} cyclePx=${plan.cyclePx}",
                    )
                }
            }
        }
        if (matched > 0) {
            log(Log.INFO, "$tag: 已启用胶囊循环滚动 matched=$matched left=$leftText right=$rightText")
        }
    }

    private fun prepareState(
        tv: TextView,
        target: Target,
        targetPx: Float,
        fadePx: Int,
        enforceSize: Boolean,
    ): MarqueeState {
        val existing = tv.tag as? MarqueeState
        if (existing != null &&
            existing.fullText == target.fullText &&
            existing.maxLimitPx == target.maxLimitPx &&
            existing.adaptiveToViewWidth == target.adaptiveToViewWidth &&
            existing.owner === this
        ) {
            return existing
        }
        if (existing != null) release(tv, existing)
        return MarqueeState(
            owner = this,
            fullText = target.fullText,
            targetSizePx = targetPx,
            maxLimitPx = target.maxLimitPx,
            adaptiveToViewWidth = target.adaptiveToViewWidth,
            fadePx = fadePx,
            enforceSize = enforceSize,
            originalGravity = tv.gravity,
        ).also { tv.tag = it }
    }

    /**
     * 应用一次判定结果。返回 true 表示当前处于循环滚动状态。
     * 布局宽度变化 / 重新挂上窗口时也会走这里。
     */
    private fun applyPlan(tv: TextView, state: MarqueeState, plan: CapsuleMarqueePolicy.Plan): Boolean {
        state.appliedViewWidth = tv.width
        // 固定为配置上限，不能写成 plan.limitPx：那是当前文字的宽度，会把下一个更长的文字锁窄
        if (tv.maxWidth != state.maxLimitPx) tv.maxWidth = state.maxLimitPx
        if (!plan.scroll) {
            stopAnimator(tv, state, resetScroll = true)
            state.scrolling = false
            state.loopWritten = false
            state.restoreCount = 0
            if (state.adaptiveToViewWidth) ensureListeners(tv, state) else removeListeners(tv, state)
            writeSingle(tv, state)
            return false
        }

        val cycleChanged = state.cyclePx != plan.cyclePx
        state.loopText = CapsuleMarqueePolicy.loopText(state.fullText)
        state.cyclePx = plan.cyclePx
        state.limitPx = plan.limitPx
        // 先清字数限制与右对齐，再开启单行水平滚动
        if (tv.filters.isNotEmpty()) tv.filters = emptyArray()
        if (tv.gravity != (Gravity.START or Gravity.CENTER_VERTICAL)) {
            tv.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }
        tv.isSingleLine = true
        tv.setHorizontallyScrolling(true)
        if (tv.ellipsize != null) tv.ellipsize = null
        tv.isHorizontalFadingEdgeEnabled = true
        tv.setFadingEdgeLength(state.fadePx)

        when (CapsuleMarqueePolicy.matchContent(tv.text, state.fullText)) {
            CapsuleMarqueePolicy.ContentMatch.LOOP -> Unit
            CapsuleMarqueePolicy.ContentMatch.SAME_CONTENT -> {
                if (!state.loopWritten) {
                    state.loopWritten = true
                    tv.text = state.loopText
                } else if (state.restoreCount >= CapsuleMarqueePolicy.MAX_RESTORE) {
                    state.exhausted = true
                    stopMarqueeAndRevertSingle(tv, state)
                    return false
                } else {
                    state.restoreCount++
                    tv.text = state.loopText
                }
            }
            CapsuleMarqueePolicy.ContentMatch.OTHER -> {
                if (!state.loopWritten) {
                    state.loopWritten = true
                    tv.text = state.loopText
                } else {
                    // 动画期间系统把文字换成了别的站名：只停动画，不覆盖新文字
                    release(tv, state)
                    return false
                }
            }
        }
        tv.requestLayout()
        state.scrolling = true
        ensureListeners(tv, state)
        startSeamlessLoopScroll(tv, state, state.targetSizePx.takeIf { state.enforceSize }, cycleChanged)
        return true
    }

    /** 控件里现在是不是这段文字（单份、双份、被系统截断的都算）。只看现在显示的，不看以前接管过什么。 */
    private fun showsText(raw: String, target: String): Boolean =
        target.isNotEmpty() && CapsuleMarqueePolicy.matchContent(raw, target) != CapsuleMarqueePolicy.ContentMatch.OTHER

    private fun enforceCapsuleFontSize(tv: TextView, targetPx: Float) {
        runCatching { tv.setAutoSizeTextTypeWithDefaults(TextView.AUTO_SIZE_TEXT_TYPE_NONE) }
        if (kotlin.math.abs(tv.textSize - targetPx) > 0.5f) {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, targetPx)
        }
        if (tv.textScaleX != 1f) tv.textScaleX = 1f
        if (tv.scaleX != 1f) tv.scaleX = 1f
        if (tv.scaleY != 1f) tv.scaleY = 1f
    }

    private fun ensureListeners(tv: TextView, state: MarqueeState) {
        if (state.adaptiveToViewWidth && state.layoutListener == null) {
            val l = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                if (tv.tag !== state || state.exhausted) return@OnLayoutChangeListener
                val w = (v as? View)?.width ?: return@OnLayoutChangeListener
                if (w <= 0 || w == state.appliedViewWidth) return@OnLayoutChangeListener
                // 布局过程中不改文字，等这一轮布局完
                main.post { if (tv.tag === state && !state.exhausted) reapplyFromView(tv, state) }
            }
            state.layoutListener = l
            tv.addOnLayoutChangeListener(l)
        }
        if (state.attachListener == null && (state.adaptiveToViewWidth || state.scrolling)) {
            val a = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    if (tv.tag !== state || state.exhausted) return
                    reapplyFromView(tv, state)
                }

                override fun onViewDetachedFromWindow(v: View) {
                    state.animator?.cancel()
                    state.animator = null
                }
            }
            state.attachListener = a
            tv.addOnAttachStateChangeListener(a)
        }
    }

    private fun removeListeners(tv: TextView, state: MarqueeState) {
        state.layoutListener?.let { tv.removeOnLayoutChangeListener(it) }
        state.layoutListener = null
        state.attachListener?.let { tv.removeOnAttachStateChangeListener(it) }
        state.attachListener = null
    }

    private fun reapplyFromView(tv: TextView, state: MarqueeState) {
        if (CapsuleMarqueePolicy.matchContent(tv.text, state.fullText) == CapsuleMarqueePolicy.ContentMatch.OTHER) {
            release(tv, state)
            return
        }
        val singlePx = tv.paint.measureText(state.fullText)
        val cyclePx = tv.paint.measureText("${state.fullText}$MARQUEE_GAP").toInt().coerceAtLeast(1)
        val density = tv.resources.displayMetrics.density
        val plan = CapsuleMarqueePolicy.plan(
            singlePx = singlePx,
            cyclePx = cyclePx,
            maxLimitPx = state.maxLimitPx,
            viewWidthPx = visibleWidth(tv),
            adaptiveToViewWidth = state.adaptiveToViewWidth,
            pxPerSecond = CapsuleMarqueePolicy.SCROLL_SPEED_DP_PER_SEC * density,
        )
        if (state.enforceSize) enforceCapsuleFontSize(tv, state.targetSizePx)
        applyPlan(tv, state, plan)
    }

    private fun stopAnimator(tv: TextView, state: MarqueeState, resetScroll: Boolean) {
        state.animator?.cancel()
        state.animator = null
        if (resetScroll && tv.scrollX != 0) tv.scrollTo(0, 0)
    }

    /** 不再管这个控件：停动画、回原位。双份文本收回单份，系统刚写入的新文字不碰。 */
    private fun release(tv: TextView, state: MarqueeState) {
        stopAnimator(tv, state, resetScroll = true)
        state.scrolling = false
        removeListeners(tv, state)
        if (tv.tag === state) tv.tag = null
        if (tv.gravity != state.originalGravity) tv.gravity = state.originalGravity
        if (CapsuleMarqueePolicy.matchContent(tv.text, state.fullText) == CapsuleMarqueePolicy.ContentMatch.LOOP) {
            tv.text = state.fullText
        }
    }

    /** 收回单份文本；控件里已经是别的文字就不碰。 */
    private fun writeSingle(tv: TextView, state: MarqueeState) {
        if (tv.text?.toString() == state.fullText) return
        if (CapsuleMarqueePolicy.matchContent(tv.text, state.fullText) != CapsuleMarqueePolicy.ContentMatch.OTHER) {
            tv.text = state.fullText
        }
    }

    /** 系统把控件设成整段文字的宽度，再由父布局裁掉放不下的部分：以两者里窄的为准。 */
    private fun visibleWidth(tv: TextView): Int {
        val p = tv.parent as? View ?: return tv.width
        val inner = p.width - p.paddingLeft - p.paddingRight
        return if (inner > 0) minOf(tv.width, inner) else tv.width
    }

    /** 同一内容补写次数用尽：停动画、回到单份文本。 */
    private fun stopMarqueeAndRevertSingle(tv: TextView, state: MarqueeState) {
        stopAnimator(tv, state, resetScroll = true)
        state.scrolling = false
        state.loopWritten = false
        state.restoreCount = 0
        removeListeners(tv, state)
        writeSingle(tv, state)
        if (tv.scrollX != 0) tv.scrollTo(0, 0)
    }

    /**
     * 超级岛窗口为 FLAG_NOT_FOCUSABLE，系统 TextView.MARQUEE 因 hasWindowFocus()==false 不会启动。
     * 改用「双份拼接 + ValueAnimator(RESTART) 驱动 scrollTo」实现不依赖窗口焦点的单向无缝循环滚动，
     * 每帧同时守护 14sp 字号与文本内容（系统会在巡检结束后把双份文本换回单份）。
     */
    private fun startSeamlessLoopScroll(
        tv: TextView,
        state: MarqueeState,
        targetPx: Float?,
        cycleChanged: Boolean,
    ) {
        if (state.cyclePx <= 4) return
        val existing = state.animator
        if (existing?.isRunning == true && !cycleChanged) {
            targetPx?.let { enforceCapsuleFontSize(tv, it) }
            return
        }
        existing?.cancel()
        state.animator = null
        tv.scrollTo(0, 0)

        val pxPerSec = CapsuleMarqueePolicy.SCROLL_SPEED_DP_PER_SEC * tv.resources.displayMetrics.density
        val moveMs = CapsuleMarqueePolicy.cycleMs(state.cyclePx, pxPerSec)
        val anim = ValueAnimator.ofInt(0, state.cyclePx).apply {
            duration = moveMs
            startDelay = 800L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            interpolator = LinearInterpolator()
            addUpdateListener { a ->
                if (!tv.isAttachedToWindow) {
                    a.cancel()
                    state.animator = null
                    tv.scrollTo(0, 0)
                    return@addUpdateListener
                }
                if (tv.tag !== state || !state.scrolling) {
                    a.cancel()
                    state.animator = null
                    return@addUpdateListener
                }
                targetPx?.let { enforceCapsuleFontSize(tv, it) }
                when (CapsuleMarqueePolicy.matchContent(tv.text, state.fullText)) {
                    CapsuleMarqueePolicy.ContentMatch.LOOP ->
                        tv.scrollTo(a.animatedValue as Int, 0)
                    CapsuleMarqueePolicy.ContentMatch.SAME_CONTENT -> {
                        if (state.restoreCount >= CapsuleMarqueePolicy.MAX_RESTORE) {
                            a.cancel()
                            state.exhausted = true
                            stopMarqueeAndRevertSingle(tv, state)
                        } else {
                            state.restoreCount++
                            tv.text = state.loopText
                            tv.scrollTo(a.animatedValue as Int, 0)
                        }
                    }
                    CapsuleMarqueePolicy.ContentMatch.OTHER -> {
                        a.cancel()
                        release(tv, state)
                    }
                }
            }
        }
        state.animator = anim
        anim.start()
    }

    private fun getDynamicIslandRoots(): List<View> = runCatching {
        val wmgCls = Class.forName("android.view.WindowManagerGlobal")
        val instance = wmgCls.getMethod("getInstance").invoke(null)
        val views = wmgCls.getDeclaredField("mViews").apply { isAccessible = true }.get(instance) as? List<*>
            ?: return emptyList()
        val params = wmgCls.getDeclaredField("mParams").apply { isAccessible = true }.get(instance) as? List<*>
            ?: return emptyList()
        buildList {
            for (i in views.indices) {
                val root = views[i] as? View ?: continue
                val lp = params.getOrNull(i) as? android.view.WindowManager.LayoutParams ?: continue
                val title = lp.title?.toString().orEmpty()
                if (title.contains("DynamicIsland", ignoreCase = true) ||
                    title.contains("Island", ignoreCase = true)
                ) {
                    add(root)
                }
            }
        }
    }.getOrDefault(emptyList())

    private fun walkTextViews(view: View, onTextView: (TextView) -> Unit) {
        if (view is TextView) {
            onTextView(view)
            return
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                walkTextViews(view.getChildAt(i), onTextView)
            }
        }
    }
}
