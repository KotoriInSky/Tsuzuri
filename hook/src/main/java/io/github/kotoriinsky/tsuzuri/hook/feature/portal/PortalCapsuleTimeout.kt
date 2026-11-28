package io.github.kotoriinsky.tsuzuri.hook.feature.portal

import android.util.Log
import android.view.MotionEvent
import io.github.kotoriinsky.tsuzuri.core.CapsuleBehavior
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.Prefs
import io.github.kotoriinsky.tsuzuri.core.ScopeTarget
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import io.github.kotoriinsky.tsuzuri.hook.compat.PortalCapsuleCompat

/**
 * 传送门胶囊超时退出接管（对原生小卡与单行胶囊均生效）：
 * - 拦截 `TaplusSplashFloatView.dispatchTouchEvent` 的 `MotionEvent.ACTION_OUTSIDE`，点击外部不关闭；
 * - 展示结果后经 [PortalCapsuleTimer] 按统一停留时长自动收起，触摸期间暂停、松手重计。
 */
object PortalCapsuleTimeout : Feature(Catalog.require(Catalog.SUGGESTION_CAPSULE)) {

    override val installId: String get() = "suggestion_capsule:portal"

    override fun supportsProcess(processName: String, isSystemServer: Boolean) =
        !isSystemServer && processName == ScopeTarget.CONTENT_EXTENSION.packageName

    override fun wanted(prefs: Prefs) = prefs.isEnabled(Catalog.SUGGESTION_CAPSULE)

    @Volatile
    private var active = false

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

        track(ctx.module.hook(bridge.touchMethod).intercept { chain ->
            val owner = chain.thisObject ?: return@intercept chain.proceed()
            val event = chain.args.firstOrNull() as? MotionEvent ?: return@intercept chain.proceed()
            if (active && CapsuleBehavior.isPortalTimeoutExitEnabled(HookRegistry.prefs())) {
                when (event.actionMasked) {
                    // 屏蔽原生点外部立即退出，保留点击胶囊 / 返回键 / 超时退出。
                    MotionEvent.ACTION_OUTSIDE -> return@intercept false
                    MotionEvent.ACTION_DOWN -> PortalCapsuleTimer.setTouching(owner, true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        PortalCapsuleTimer.setTouching(owner, false)
                        if (PortalCapsuleTimer.hasResults(owner)) armTimeout(owner)
                    }
                }
            }
            chain.proceed()
        })

        bridge.showMethods.forEach { method ->
            track(ctx.module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val owner = chain.thisObject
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
            chain.thisObject?.let(PortalCapsuleTimer::cancel)
            chain.proceed()
        })

        track(ctx.module.hook(bridge.destroyMethod).intercept { chain ->
            val owner = chain.thisObject
            if (owner != null && bridge.isSplash(owner)) {
                PortalCapsuleTimer.cancel(owner)
            }
            chain.proceed()
        })

        ctx.log(Log.INFO, "传送门胶囊超时接入 hooked=$installedHooks")
        return InstallReport(installedHooks, notes = listOf("contentextension=5.1.5"))
    }

    override fun uninstall() {
        active = false
        super.uninstall()
    }
}
