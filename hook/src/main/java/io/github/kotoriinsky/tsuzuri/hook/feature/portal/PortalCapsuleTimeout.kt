package io.github.kotoriinsky.tsuzuri.hook.feature.portal

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import io.github.kotoriinsky.tsuzuri.core.CapsuleBehavior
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
import java.util.WeakHashMap

/**
 * 传送门胶囊超时退出与图标退让接管（对原生小卡与单行胶囊均生效）：
 * - 拦截 `TaplusSplashFloatView.dispatchTouchEvent` 的 `MotionEvent.ACTION_OUTSIDE`，点击外部不关闭，
 *   并按配置平滑退让收缩为贴边图标；
 * - 点击已退让的图标消费本次点击、重新展开胶囊并重置停留时长，再次点击执行原动作；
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
                zeroStartMarginViews = listOfNotNull(parts.textGroup),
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
                when (event.actionMasked) {
                    MotionEvent.ACTION_OUTSIDE -> {
                        if (CapsuleBehavior.shouldCollapseOnOutsideTap(prefs)) {
                            runCatching {
                                var collapsed = 0
                                for (card in bridge.smallCards(owner)) {
                                    val targets = collapseTargetsFor(card) ?: continue
                                    if (CapsuleCollapseAnimator.collapse(targets)) collapsed++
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
                            runCatching {
                                var expanded = 0
                                for (card in bridge.smallCards(owner)) {
                                    if (CapsuleCollapseAnimator.expand(card)) expanded++
                                }
                                if (expanded > 0) {
                                    ctx.log(Log.INFO, "传送门图标点击重新展开 count=$expanded")
                                }
                            }
                            if (PortalCapsuleTimer.hasResults(owner)) armTimeout(owner)
                            return@intercept true
                        }
                        if (PortalCapsuleTimer.hasResults(owner)) armTimeout(owner)
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        PortalCapsuleTimer.setTouching(owner, false)
                        val hadPending = pendingExpandTouch.remove(owner) != null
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
                restoreCardsOf(owner)
                PortalCapsuleTimer.cancel(owner)
            }
            chain.proceed()
        })

        ctx.log(Log.INFO, "传送门胶囊超时与图标退让接入 hooked=$installedHooks")
        return InstallReport(installedHooks, notes = listOf("contentextension=5.1.5"))
    }

    override fun uninstall() {
        active = false
        pendingExpandTouch.clear()
        main.post { runCatching { CapsuleCollapseAnimator.restoreAllImmediate() } }
        super.uninstall()
    }
}
