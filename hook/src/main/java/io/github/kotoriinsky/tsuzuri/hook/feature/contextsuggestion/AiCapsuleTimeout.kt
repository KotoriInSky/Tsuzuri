package io.github.kotoriinsky.tsuzuri.hook.feature.contextsuggestion

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.ViewGroup
import io.github.kotoriinsky.tsuzuri.core.CapsuleBehavior
import io.github.kotoriinsky.tsuzuri.core.CapsuleCollapseMotion
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.Prefs
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import io.github.kotoriinsky.tsuzuri.hook.compat.AiCapsuleTimeoutCompat
import io.github.kotoriinsky.tsuzuri.hook.compat.CapsuleCollapseAnimator
import java.util.WeakHashMap

/**
 * 小爱建议胶囊（含原生建议、复制直达、场景建议）超时退出与图标退让接管：
 * - 屏蔽 `BubbleContainerView` 空白处 `ACTION_DOWN` 触发的 `um0.e()`，保留 `MiuiInputManager.requestRedirect` 透传；
 * - 点击周围区域时按配置将胶囊平滑退让收缩为贴边图标；点击图标重新展开胶囊并重置停留计时，再次点击执行动作；
 * - 统一改写 `jt5.m(cueId)` 启用的 `CueData.aliveTime`，由原生超时、右滑、切离来源应用控制退出。
 */
object AiCapsuleTimeout : Feature(Catalog.require(Catalog.SUGGESTION_CAPSULE)) {

    override val installId: String get() = "suggestion_capsule:ai"

    override fun supportsProcess(processName: String, isSystemServer: Boolean) =
        !isSystemServer && processName == "com.xiaomi.aicr:cognitionService"

    override fun wanted(prefs: Prefs) = prefs.isEnabled(Catalog.SUGGESTION_CAPSULE)

    private val main = Handler(Looper.getMainLooper())

    /** 每枚胶囊当前内容的出现（或重新展开）时刻，只在主线程读写。 */
    private class Shown(val cueId: String?, val at: Long)
    private val shown = WeakHashMap<ViewGroup, Shown>()

    override fun install(ctx: HookContext): InstallReport {
        if (installedHooks > 0) return InstallReport(installedHooks)
        val compat = runCatching { AiCapsuleTimeoutCompat.create(ctx.classLoader) }.getOrElse {
            ctx.log(Log.WARN, "小爱胶囊超时符号降级：${it.message}")
            return InstallReport(0, notes = listOf("小爱版本或符号不兼容"))
        }

        // 1. 点击周围区域：不关闭胶囊、保留底层事件透传，并按配置平滑退让为图标
        track(ctx.module.hook(compat.dispatchTouchMethod).intercept { chain ->
            val container = chain.thisObject as? ViewGroup ?: return@intercept chain.proceed()
            val event = chain.args.firstOrNull() as? MotionEvent ?: return@intercept chain.proceed()
            val prefs = HookRegistry.prefs()
            if (event.actionMasked != MotionEvent.ACTION_DOWN ||
                !CapsuleBehavior.isAiTimeoutExitEnabled(prefs)
            ) {
                return@intercept chain.proceed()
            }
            val saved = runCatching { compat.getOutsideListener(container) }.getOrNull()
                ?: return@intercept chain.proceed()
            runCatching { compat.setOutsideListener(container, null) }
            val handled = try {
                chain.proceed()
            } finally {
                runCatching { compat.setOutsideListener(container, saved) }
            }
            if (handled == false && CapsuleBehavior.shouldCollapseOnOutsideTap(prefs)) {
                runCatching {
                    var collapsed = 0
                    val now = SystemClock.uptimeMillis()
                    for (bubble in compat.bubbleViewsOf(container)) {
                        val since = shown[bubble]
                        if (since != null && !CapsuleBehavior.canCollapseOnOutsideTap(since.cueId, now - since.at)) continue
                        val targets = compat.collapseTargetsOf(bubble) ?: continue
                        if (CapsuleCollapseAnimator.collapse(targets, collapsed * CapsuleCollapseMotion.STAGGER_STEP_MS)) {
                            collapsed++
                        }
                    }
                    if (collapsed > 0) {
                        ctx.log(Log.INFO, "小爱胶囊点击外部退让为图标 count=$collapsed")
                    }
                }.onFailure {
                    ctx.log(Log.WARN, "小爱胶囊图标退让降级：${it.javaClass.simpleName}")
                }
            }
            handled
        })

        // 2. 点击已退让为图标的胶囊：消费本次点击，平滑重新展开并重置超时计时；再次点击再执行原动作
        track(ctx.module.hook(compat.bubbleClickMethod).intercept { chain ->
            val manager = chain.thisObject ?: return@intercept chain.proceed()
            val cueId = chain.args.firstOrNull() as? String ?: return@intercept chain.proceed()
            val prefs = HookRegistry.prefs()
            if (!CapsuleBehavior.isAiTimeoutExitEnabled(prefs)) {
                return@intercept chain.proceed()
            }
            val expanded = runCatching {
                val container = compat.getManagerContainer(manager) ?: return@runCatching false
                val targetBubble = compat.bubbleViewsOf(container).firstOrNull { compat.cueIdOf(it) == cueId }
                    ?: return@runCatching false
                val targets = compat.collapseTargetsOf(targetBubble) ?: return@runCatching false
                if (!CapsuleCollapseAnimator.isCollapsed(targets.pill)) return@runCatching false
                CapsuleCollapseAnimator.expand(targets.pill)
                shown[targetBubble] = Shown(cueId, SystemClock.uptimeMillis())
                compat.restartManagerTimer(manager, cueId)
                ctx.log(Log.INFO, "小爱图标点击重新展开 cueId=$cueId")
                true
            }.getOrDefault(false)
            if (expanded) null else chain.proceed()
        })

        // 3. 胶囊重新绑定新内容（如聚合更新）前先还原完整胶囊形态，绑定后同步加上轻描边与淡阴影位置提示
        track(ctx.module.hook(compat.bubbleBindMethod).intercept { chain ->
            val bubble = chain.thisObject as? ViewGroup
            if (bubble != null) {
                runCatching {
                    compat.collapseTargetsOf(bubble)?.let { CapsuleCollapseAnimator.restoreImmediate(it.pill) }
                }
            }
            val res = chain.proceed()
            if (bubble != null) {
                // 同一胶囊刷新内容不重新计时，否则持续更新会让它一直缩不回去。
                val cueId = compat.cueIdOf(bubble)
                if (shown[bubble]?.cueId != cueId || cueId == null) shown[bubble] = Shown(cueId, SystemClock.uptimeMillis())
            }
            if (bubble != null && CapsuleBehavior.isAiTimeoutExitEnabled(HookRegistry.prefs())) {
                runCatching {
                    compat.collapseTargetsOf(bubble)?.let { CapsuleCollapseAnimator.applyEdgeHint(it.pill, 0f) }
                }
            }
            res
        })

        // 4. 统一覆写小爱建议胶囊停留时长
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

        ctx.log(Log.INFO, "小爱胶囊超时与图标退让接入 hooked=$installedHooks")
        return InstallReport(installedHooks, notes = listOf("aicr=4.12.26"))
    }

    override fun uninstall() {
        main.post {
            shown.clear()
            runCatching { CapsuleCollapseAnimator.restoreAllImmediate() }
        }
        super.uninstall()
    }
}
