package io.github.kotoriinsky.tsuzuri.hook.feature.contextsuggestion

import android.util.Log
import android.view.MotionEvent
import io.github.kotoriinsky.tsuzuri.core.CapsuleBehavior
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.Prefs
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import io.github.kotoriinsky.tsuzuri.hook.compat.AiCapsuleTimeoutCompat

/**
 * 小爱建议胶囊（含原生建议、复制直达、场景建议）超时退出接管：
 * - 屏蔽 `BubbleContainerView` 空白处 `ACTION_DOWN` 触发的 `um0.e()`，保留 `MiuiInputManager.requestRedirect` 透传；
 * - 统一改写 `jt5.m(cueId)` 启用的 `CueData.aliveTime`，由原生超时、右滑、点击、切离来源应用控制退出。
 */
object AiCapsuleTimeout : Feature(Catalog.require(Catalog.SUGGESTION_CAPSULE)) {

    override val installId: String get() = "suggestion_capsule:ai"

    override fun supportsProcess(processName: String, isSystemServer: Boolean) =
        !isSystemServer && processName == "com.xiaomi.aicr:cognitionService"

    override fun wanted(prefs: Prefs) = prefs.isEnabled(Catalog.SUGGESTION_CAPSULE)

    override fun install(ctx: HookContext): InstallReport {
        if (installedHooks > 0) return InstallReport(installedHooks)
        val compat = runCatching { AiCapsuleTimeoutCompat.create(ctx.classLoader) }.getOrElse {
            ctx.log(Log.WARN, "小爱胶囊超时符号降级：${it.message}")
            return InstallReport(0, notes = listOf("小爱版本或符号不兼容"))
        }

        track(ctx.module.hook(compat.dispatchTouchMethod).intercept { chain ->
            val container = chain.thisObject ?: return@intercept chain.proceed()
            val event = chain.args.firstOrNull() as? MotionEvent ?: return@intercept chain.proceed()
            if (event.actionMasked != MotionEvent.ACTION_DOWN ||
                !CapsuleBehavior.isAiTimeoutExitEnabled(HookRegistry.prefs())
            ) {
                return@intercept chain.proceed()
            }
            val saved = runCatching { compat.getOutsideListener(container) }.getOrNull()
                ?: return@intercept chain.proceed()
            runCatching { compat.setOutsideListener(container, null) }
            try {
                chain.proceed()
            } finally {
                runCatching { compat.setOutsideListener(container, saved) }
            }
        })

        track(ctx.module.hook(compat.startTimerMethod).intercept { chain ->
            val timer = chain.thisObject
            val cueId = chain.args.firstOrNull() as? String
            if (cueId != null && compat.isCapsuleTimer(timer)) {
                val prefs = HookRegistry.prefs()
                if (CapsuleBehavior.isAiTimeoutExitEnabled(prefs)) {
                    val seconds = (CapsuleBehavior.effectiveAiTimeoutMs(prefs) / 1000L).toInt().coerceAtLeast(1)
                    runCatching {
                        if (compat.overrideAliveSeconds(timer!!, cueId, seconds)) {
                            ctx.log(Log.INFO, "小爱胶囊超时统一 seconds=$seconds")
                        }
                    }.onFailure {
                        ctx.log(Log.WARN, "小爱胶囊超时覆盖降级：${it.javaClass.simpleName}")
                    }
                }
            }
            chain.proceed()
        })

        ctx.log(Log.INFO, "小爱胶囊超时接入 hooked=$installedHooks")
        return InstallReport(installedHooks, notes = listOf("aicr=4.12.26"))
    }
}
