package io.github.kotoriinsky.tsuzuri.hook.feature.portal

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import io.github.kotoriinsky.tsuzuri.core.CapsuleBehavior
import io.github.kotoriinsky.tsuzuri.core.CapsuleCollapseMotion
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.Prefs
import io.github.kotoriinsky.tsuzuri.core.ScopeTarget
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import io.github.kotoriinsky.tsuzuri.hook.compat.CapsuleCollapseAnimator
import io.github.kotoriinsky.tsuzuri.hook.compat.PortalCapsuleCompat
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 传送门胶囊超时退出与图标退让接管（对原生小卡与单行胶囊均生效）：
 * - 拦截 `TaplusSplashFloatView.dispatchTouchEvent` 的 `MotionEvent.ACTION_OUTSIDE`，点击外部不关闭，
 *   并按配置平滑退让收缩为贴边图标；
 * - 点击已退让的图标消费本次点击、只展开这一枚并重置停留时长，再次点击执行原动作；
 * - 展示结果后经 [PortalCapsuleTimer] 按统一停留时长自动收起，触摸期间暂停、松手重计。
 */
object PortalCapsuleTimeout : Feature(Catalog.require(Catalog.SUGGESTION_CAPSULE)) {

    override val installId: String get() = "suggestion_capsule:portal"

    override fun supportsProcess(processName: String, isSystemServer: Boolean) =
        !isSystemServer && processName == ScopeTarget.CONTENT_EXTENSION.packageName

    override fun wanted(prefs: Prefs) = prefs.isEnabled(Catalog.SUGGESTION_CAPSULE)

    @Volatile
    private var active = false

    private val main = Handler(Looper.getMainLooper())
    private val pendingExpandTouch = WeakHashMap<Any, WeakReference<ViewGroup>>()
    private val ghostOwners: MutableSet<Any> = Collections.newSetFromMap(WeakHashMap())
    private val activeGhosts = ArrayList<ActiveGhost>()

    /** 洗槽柔和向上轻浮退散参数：与右侧入场正交错开，柔和舒展且零重叠。 */
    private const val GHOST_EXIT_DURATION_MS = 220L
    private const val GHOST_EXIT_LIFT_DP = 18f
    private const val GHOST_EXIT_END_SCALE = 0.94f
    private val ghostEase = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    private class ActiveGhost(
        val window: PortalCapsuleCompat.GhostWindow,
        var animator: ValueAnimator? = null,
        var fallbackRemove: Runnable? = null,
        var removed: Boolean = false,
    )

    private class GhostCardMotion(
        val card: ViewGroup,
        val baseTy: Float,
        val baseAlpha: Float,
        val liftPx: Float,
    )

    /** 手指正按在图标上、等松手展开；这期间的移动不能漏给浮窗根视图，它会当成点空白把整组关掉。 */
    internal fun isPendingExpand(owner: Any): Boolean = pendingExpandTouch.containsKey(owner)

    /** 图标态起手横滑：这次按下不再算点击。 */
    internal fun dropPendingExpand(owner: Any) {
        pendingExpandTouch.remove(owner)
    }

    private fun disposeGhost(ghost: ActiveGhost) {
        if (ghost.removed) return
        ghost.removed = true
        ghost.fallbackRemove?.let(main::removeCallbacks)
        ghost.fallbackRemove = null
        ghost.animator?.let {
            it.removeAllListeners()
            it.cancel()
        }
        ghost.animator = null
        activeGhosts.remove(ghost)
        runCatching {
            if (ghost.window.mainView.isAttachedToWindow) {
                ghost.window.windowManager.removeViewImmediate(ghost.window.mainView)
            }
        }
    }

    private fun clearAllGhosts() {
        activeGhosts.toList().forEach(::disposeGhost)
        activeGhosts.clear()
        ghostOwners.clear()
    }

    private fun playSoftFloatUpGhostExit(window: PortalCapsuleCompat.GhostWindow) {
        // 全屏最多保留一个退场残影，连按触发时先清理前一个残影
        activeGhosts.toList().forEach(::disposeGhost)

        val ghost = ActiveGhost(window)
        activeGhosts.add(ghost)

        if (!ValueAnimator.areAnimatorsEnabled()) {
            disposeGhost(ghost)
            return
        }

        val density = window.mainView.resources.displayMetrics.density.coerceAtLeast(1f)
        val desiredLiftPx = GHOST_EXIT_LIFT_DP * density
        val cards = window.visibleCards.map { card ->
            card.pivotX = card.width.toFloat().coerceAtLeast(1f)
            card.pivotY = card.height * 0.5f
            val topRoom = run {
                val cardLoc = IntArray(2)
                val rootLoc = IntArray(2)
                card.getLocationInWindow(cardLoc)
                window.mainView.getLocationInWindow(rootLoc)
                (cardLoc[1] - rootLoc[1]).toFloat()
            }
            val liftPx = if (topRoom >= desiredLiftPx) {
                desiredLiftPx
            } else {
                topRoom.coerceAtLeast(6f * density)
            }
            GhostCardMotion(card, card.translationY, card.alpha, liftPx)
        }

        val fallback = Runnable { disposeGhost(ghost) }
        ghost.fallbackRemove = fallback
        main.postDelayed(fallback, GHOST_EXIT_DURATION_MS + 120L)

        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = GHOST_EXIT_DURATION_MS
            interpolator = ghostEase
            addUpdateListener { va ->
                if (ghost.removed) return@addUpdateListener
                val p = va.animatedValue as Float
                val scale = 1f - (1f - GHOST_EXIT_END_SCALE) * p
                // 透明度比位移稍早柔化淡净，尾段无硬边界残留
                val alphaFactor = (1f - p * 1.06f).coerceIn(0f, 1f)
                for (item in cards) {
                    item.card.translationY = item.baseTy - item.liftPx * p
                    item.card.scaleX = scale
                    item.card.scaleY = scale
                    item.card.alpha = item.baseAlpha * alphaFactor
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    disposeGhost(ghost)
                }

                override fun onAnimationCancel(animation: Animator) {
                    disposeGhost(ghost)
                }
            })
        }
        ghost.animator = anim
        anim.start()
    }

    override fun install(ctx: HookContext): InstallReport {
        if (installedHooks > 0) return InstallReport(installedHooks)
        val bridge = runCatching { PortalCapsuleCompat(ctx.classLoader) }.getOrElse {
            ctx.log(Log.WARN, "传送门超时退出符号降级：${it.message}")
            return InstallReport(0, notes = listOf("传送门浮窗符号不兼容"))
        }
        active = true

        fun armTimeout(owner: Any) {
            val prefs = HookRegistry.prefs()
            if (!CapsuleBehavior.isPortalTimeoutExitEnabled(prefs)) return
            val timeoutMs = CapsuleBehavior.effectivePortalTimeoutMs(prefs)
            PortalCapsuleTimer.arm(
                owner = owner,
                timeoutMs = timeoutMs,
                shouldExpire = { current ->
                    active && CapsuleBehavior.isPortalTimeoutExitEnabled(HookRegistry.prefs()) && !bridge.isFinishing(current)
                },
                onExpire = { current ->
                    ctx.log(Log.INFO, "传送门胶囊超时收起 expired=1 timeout=${timeoutMs / 1000}s")
                    runCatching { bridge.hideMethod.invoke(current, true) }
                },
            )
        }

        fun collapseTargetsFor(card: ViewGroup): CapsuleCollapseAnimator.Targets? {
            val parts = bridge.parts(card) ?: return null
            // 加载卡无文本节点，不参与退让
            if (parts.title == null && parts.description == null && parts.textGroup == null) return null
            val collapsible = buildList {
                if (parts.textGroup != null) {
                    add(parts.textGroup)
                } else {
                    if (parts.title != null) add(parts.title)
                    if (parts.description != null) add(parts.description)
                }
            }
            if (collapsible.isEmpty()) return null
            return CapsuleCollapseAnimator.Targets(
                pill = card,
                anchorIcon = parts.icon,
                collapsibleViews = collapsible,
                zeroStartMarginViews = listOfNotNull(parts.textGroup, parts.title),
            )
        }

        fun hitCollapsedCard(owner: Any, event: MotionEvent): ViewGroup? {
            val loc = IntArray(2)
            val rx = event.rawX
            val ry = event.rawY
            for (card in bridge.smallCards(owner)) {
                if (card.visibility != View.VISIBLE || !CapsuleCollapseAnimator.isCollapsed(card)) continue
                card.getLocationOnScreen(loc)
                if (rx >= loc[0] && rx <= loc[0] + card.width && ry >= loc[1] && ry <= loc[1] + card.height) {
                    return card
                }
            }
            return null
        }

        fun restoreCardsOf(owner: Any) {
            runCatching {
                bridge.smallCards(owner).forEach { CapsuleCollapseAnimator.restoreImmediate(it) }
            }
        }

        track(ctx.module.hook(bridge.touchMethod).intercept { chain ->
            val owner = chain.thisObject ?: return@intercept chain.proceed()
            val event = chain.args.firstOrNull() as? MotionEvent ?: return@intercept chain.proceed()
            val prefs = HookRegistry.prefs()
            if (active && CapsuleBehavior.isPortalTimeoutExitEnabled(prefs)) {
                if (event.actionMasked != MotionEvent.ACTION_OUTSIDE && PortalCapsuleSwipe.onTouch(owner, event)) {
                    if (event.actionMasked != MotionEvent.ACTION_MOVE) {
                        PortalCapsuleTimer.setTouching(owner, false)
                        if (PortalCapsuleTimer.hasResults(owner)) armTimeout(owner)
                    }
                    return@intercept true
                }
                when (event.actionMasked) {
                    MotionEvent.ACTION_OUTSIDE -> {
                        if (CapsuleBehavior.shouldCollapseOnOutsideTap(prefs)) {
                            runCatching {
                                var collapsed = 0
                                for (card in bridge.smallCards(owner)) {
                                    val targets = collapseTargetsFor(card) ?: continue
                                    if (CapsuleCollapseAnimator.collapse(
                                            targets,
                                            collapsed * CapsuleCollapseMotion.STAGGER_STEP_MS,
                                        )
                                    ) {
                                        collapsed++
                                    }
                                }
                                if (collapsed > 0) {
                                    ctx.log(Log.INFO, "传送门胶囊点击外部退让为图标 count=$collapsed")
                                }
                            }.onFailure {
                                ctx.log(Log.WARN, "传送门胶囊图标退让降级：${it.javaClass.simpleName}")
                            }
                        }
                        return@intercept false
                    }
                    MotionEvent.ACTION_DOWN -> {
                        PortalCapsuleTimer.setTouching(owner, true)
                        val hit = runCatching { hitCollapsedCard(owner, event) }.getOrNull()
                        if (hit != null) {
                            pendingExpandTouch[owner] = WeakReference(hit)
                            bridge.setPressed(hit, true)
                            return@intercept true
                        }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (pendingExpandTouch.containsKey(owner)) {
                            return@intercept true
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        PortalCapsuleTimer.setTouching(owner, false)
                        val pending = pendingExpandTouch.remove(owner)?.get()
                        if (pending != null) {
                            bridge.setPressed(pending, false)
                            if (CapsuleCollapseAnimator.expand(pending)) {
                                ctx.log(Log.INFO, "传送门图标点击重新展开 count=1")
                            }
                            if (PortalCapsuleTimer.hasResults(owner)) armTimeout(owner)
                            return@intercept true
                        }
                        if (PortalCapsuleTimer.hasResults(owner)) armTimeout(owner)
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        PortalCapsuleTimer.setTouching(owner, false)
                        val pending = pendingExpandTouch.remove(owner)
                        pending?.get()?.let { bridge.setPressed(it, false) }
                        val hadPending = pending != null
                        if (PortalCapsuleTimer.hasResults(owner)) armTimeout(owner)
                        if (hadPending) return@intercept true
                    }
                }
            }
            chain.proceed()
        })

        bridge.showMethods.forEach { method ->
            track(ctx.module.hook(method).intercept { chain ->
                val owner = chain.thisObject
                if (owner != null) restoreCardsOf(owner)
                val result = chain.proceed()
                if (active && owner != null && !bridge.isFinishing(owner) &&
                    CapsuleBehavior.isPortalTimeoutExitEnabled(HookRegistry.prefs())
                ) {
                    PortalCapsuleTimer.markResults(owner)
                    armTimeout(owner)
                }
                result
            })
        }

        track(ctx.module.hook(bridge.hideMethod).intercept { chain ->
            chain.thisObject?.let { owner ->
                pendingExpandTouch.remove(owner)
                PortalCapsuleTimer.cancel(owner)
            }
            chain.proceed()
        })

        track(ctx.module.hook(bridge.destroyMethod).intercept { chain ->
            val owner = chain.thisObject
            if (owner != null && bridge.isSplash(owner)) {
                pendingExpandTouch.remove(owner)
                // 已移交幽灵退场托管的旧浮窗不还原形态，保留圆标/胶囊当前外观柔和上浮淡出
                if (!ghostOwners.remove(owner)) {
                    restoreCardsOf(owner)
                }
                PortalCapsuleTimer.cancel(owner)
            }
            chain.proceed()
        })

        // 预备槽抢占（洗槽）：旧胶囊/退让圆标仍在停留时再次触发文字/图片识别或剪贴板胶囊，
        // 0ms 重置服务槽位并让旧浮窗脱离交互、柔和向上轻浮退散，新胶囊从右侧正交切入。
        val preempt = bridge.slotPreempt
        var preemptHooks = 0
        if (preempt != null) {
            fun runOnMainSync(action: () -> Unit) {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    action()
                    return
                }
                val latch = CountDownLatch(1)
                main.post {
                    try {
                        action()
                    } finally {
                        latch.countDown()
                    }
                }
                latch.await(400L, TimeUnit.MILLISECONDS)
            }

            fun preemptPreviousSlot(service: Any, source: String) {
                runOnMainSync {
                    runCatching {
                        var ghostWindow: PortalCapsuleCompat.GhostWindow? = null
                        preempt.splashFloatOf(service)?.let { oldSplash ->
                            pendingExpandTouch.remove(oldSplash)
                            PortalCapsuleTimer.cancel(oldSplash)
                            bridge.cancelSplashAnimators(oldSplash)
                            ghostWindow = runCatching { bridge.detachWindowForGhost(oldSplash) }.getOrNull()
                            if (ghostWindow != null) {
                                ghostOwners.add(oldSplash)
                                bridge.smallCards(oldSplash).forEach { CapsuleCollapseAnimator.freezeForGhostExit(it) }
                            } else {
                                restoreCardsOf(oldSplash)
                            }
                        }
                        try {
                            preempt.cancelTask(service)
                        } finally {
                            ghostWindow?.let { playSoftFloatUpGhostExit(it) }
                        }
                        ctx.log(Log.INFO, "传送门洗掉旧预备槽 source=$source ghost=${ghostWindow != null}")
                    }.onFailure {
                        ctx.log(Log.WARN, "传送门洗槽降级 source=$source err=${it.javaClass.simpleName}")
                    }
                }
            }

            track(ctx.module.hook(preempt.onContentReceivedMethod).intercept { chain ->
                val callback = chain.thisObject
                val result = chain.args.firstOrNull()
                if (active && callback != null && result != null) {
                    val shouldPreempt = runCatching {
                        CapsuleBehavior.shouldPreemptPortalPick(
                            portalTimeoutEnabled = CapsuleBehavior.isPortalTimeoutExitEnabled(HookRegistry.prefs()),
                            isTaskFinished = preempt.isTaskFinished(),
                            isMainFloatShowing = preempt.isMainFloatShowing(),
                            isKeyboardShowing = preempt.isKeyboardShowing(),
                            isControlEvent = preempt.isControlEvent(result),
                            hasPickPayload = preempt.hasPickPayload(result),
                        )
                    }.getOrDefault(false)
                    if (shouldPreempt) {
                        runCatching { preempt.serviceOf(callback) }.getOrNull()?.let { service ->
                            preemptPreviousSlot(service, "pick")
                        }
                    }
                }
                chain.proceed()
            })
            preemptHooks++

            preempt.startClipboardMethod?.let { clipMethod ->
                track(ctx.module.hook(clipMethod).intercept { chain ->
                    val service = chain.thisObject
                    if (active && service != null) {
                        val shouldPreempt = runCatching {
                            CapsuleBehavior.shouldPreemptPortalClipboard(
                                portalTimeoutEnabled = CapsuleBehavior.isPortalTimeoutExitEnabled(HookRegistry.prefs()),
                                isTaskFinished = preempt.isTaskFinished(),
                                isClipboardShowing = preempt.isClipboardShowing(),
                                isMainFloatShowing = preempt.isMainFloatShowing(),
                            )
                        }.getOrDefault(false)
                        if (shouldPreempt) {
                            preemptPreviousSlot(service, "clipboard")
                        }
                    }
                    chain.proceed()
                })
                preemptHooks++
            }
        } else {
            ctx.log(Log.WARN, "传送门预备槽洗槽符号降级，保持基础超时与退让能力")
        }

        ctx.log(Log.INFO, "传送门胶囊超时、图标退让与洗槽接入 hooked=$installedHooks preempt=$preemptHooks")
        return InstallReport(installedHooks, notes = listOf("contentextension=5.1.5", "preempt=$preemptHooks"))
    }

    override fun uninstall() {
        active = false
        pendingExpandTouch.clear()
        main.post {
            runCatching { clearAllGhosts() }
            runCatching { CapsuleCollapseAnimator.restoreAllImmediate() }
        }
        super.uninstall()
    }
}
