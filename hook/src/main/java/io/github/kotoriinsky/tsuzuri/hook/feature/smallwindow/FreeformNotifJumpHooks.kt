package io.github.kotoriinsky.tsuzuri.hook.feature.smallwindow

import android.app.ActivityOptions
import android.content.Context
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.FreeformEnhance
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.feature.gesture.SystemUiEnv
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicInteger

/**
 * SystemUI 侧「通知 / 超级岛下拉小窗」增强（挂在 [FreeformEnhanceFeature] 内一并装卸）：
 *
 *  1. **全部通知支持下拉小窗**（`unlock_notif_freeform`）：
 *     hook `AppMiniWindowManagerImpl#canNotificationSlide(String, PendingIntent)`，在调用前将非黑名单包临时
 *     放行过 `mAllowNotificationSlide` 白名单，调用结束后立即还原（零残留），同时 100% 保留系统原生安全检查
 *     （小屏 / 分屏 / 桌面模式 / 微信支付页 / 同包顶层 / 无 Activity PendingIntent 等）；
 *  2. **超级岛下拉 & 通知下拉跟随小窗摆放设置**（`follow_fan_placement`）：
 *     通过 `ThreadLocal` 精准包裹 `DynamicIslandWindowAnimController#openFreeform` 与
 *     `AppMiniWindowManagerImpl$launchMiniWindowActivity$1#run`，在它们调用
 *     `MiuiMultiWindowUtils.getActivityOptions(Context, String, boolean, boolean)` 返回后立即应用
 *     [SystemUiEnv.applyFanPlacement]，使超级岛与通知下拉小窗的位置与尺寸完全沿用「底角小窗 → 小窗摆放」设置，
 *     且 `DynamicIslandAnimationRunner` 会自动按覆写后的 `sourceContainerBounds` 落位动画，无二次跳动。
 */
internal object FreeformNotifJumpHooks {

    private const val TAG = "FP-NotifJump"

    private const val MINI_WIN_MGR_CLS = "com.android.systemui.statusbar.notification.policy.AppMiniWindowManagerImpl"
    private const val MINI_WIN_LAUNCH_CLS = "com.android.systemui.statusbar.notification.policy.AppMiniWindowManagerImpl\$launchMiniWindowActivity\$1"
    private const val ISLAND_ANIM_CLS = "com.android.systemui.statusbar.notification.DynamicIslandWindowAnimController"
    private const val MULTI_WINDOW_UTILS_CLS = "android.util.MiuiMultiWindowUtils"

    private const val LOG_LIMIT = 20

    private val applyingFanPlacement = ThreadLocal<Boolean>()
    private val unlockHits = AtomicInteger()
    private val placementHits = AtomicInteger()

    @Volatile
    private var notifMgrField: Field? = null

    @Volatile
    private var disableCloudField: Field? = null

    @Volatile
    private var allowSlideField: Field? = null

    @Volatile
    private var allowSlideLocalField: Field? = null

    fun install(ctx: HookContext, track: (XposedInterface.HookHandle) -> Unit): Int {
        var count = 0
        count += hookCanNotificationSlide(ctx, track)
        count += hookPlacementBrackets(ctx, track)
        count += hookGetActivityOptions(ctx, track)
        count += DynamicIslandFreeformAnimPolish.install(ctx, track)
        return count
    }

    fun reset() {
        DynamicIslandFreeformAnimPolish.reset()
        applyingFanPlacement.remove()
        unlockHits.set(0)
        placementHits.set(0)
        notifMgrField = null
        disableCloudField = null
        allowSlideField = null
        allowSlideLocalField = null
    }

    private fun hookCanNotificationSlide(ctx: HookContext, track: (XposedInterface.HookHandle) -> Unit): Int {
        val cls = runCatching { ctx.classLoader.loadClass(MINI_WIN_MGR_CLS) }.getOrNull() ?: return 0
        val method = cls.declaredMethods.firstOrNull {
            it.name == "canNotificationSlide" && it.parameterTypes.size == 2
        } ?: return 0
        method.isAccessible = true

        return runCatching {
            track(
                ctx.module.hook(method).intercept { chain ->
                    val prefs = HookRegistry.prefs()
                    if (!prefs.isEnabled(Catalog.FREEFORM_ENHANCE)) return@intercept chain.proceed()
                    val cfg = FreeformEnhance.from(prefs)
                    if (!cfg.unlockNotifFreeform) return@intercept chain.proceed()

                    val self = chain.thisObject
                    val pkg = chain.args.firstOrNull() as? String
                    if (self == null || pkg.isNullOrBlank() ||
                        pkg in FreeformEnhance.PROTECTED_PACKAGES ||
                        pkg in cfg.jumpBlocklist
                    ) {
                        return@intercept chain.proceed()
                    }

                    val allowList = resolveAllowSlideList(self)
                    if (allowList == null) {
                        return@intercept chain.proceed()
                    }
                    var temporarilyAdded = false
                    try {
                        synchronized(allowList) {
                            if (!allowList.contains(pkg)) {
                                temporarilyAdded = runCatching { allowList.add(pkg) }.getOrDefault(false)
                            }
                        }
                        val allowed = chain.proceed()
                        if (temporarilyAdded && allowed == true && unlockHits.incrementAndGet() <= LOG_LIMIT) {
                            ctx.log(Log.INFO, "[$TAG] 放行非白名单通知下拉小窗：$pkg")
                        }
                        allowed
                    } finally {
                        if (temporarilyAdded) {
                            synchronized(allowList) {
                                runCatching { allowList.remove(pkg) }
                            }
                        }
                    }
                },
            )
            1
        }.onFailure {
            ctx.log(Log.WARN, "[$TAG] hook canNotificationSlide 失败", it)
        }.getOrDefault(0)
    }

    @Suppress("UNCHECKED_CAST")
    private fun resolveAllowSlideList(manager: Any): MutableList<String>? = runCatching {
        val nmf = notifMgrField ?: manager.javaClass.getDeclaredField("notificationSettingsManager")
            .apply { isAccessible = true }
            .also { notifMgrField = it }
        val settingsMgr = nmf.get(manager) ?: return null
        val dcf = disableCloudField ?: settingsMgr.javaClass.getDeclaredField("mDisableCloudData")
            .apply { isAccessible = true }
            .also { disableCloudField = it }
        val disableCloud = dcf.getBoolean(settingsMgr)
        val listField = if (disableCloud) {
            allowSlideLocalField ?: settingsMgr.javaClass.getDeclaredField("mAllowNotificationSlideLocal")
                .apply { isAccessible = true }
                .also { allowSlideLocalField = it }
        } else {
            allowSlideField ?: settingsMgr.javaClass.getDeclaredField("mAllowNotificationSlide")
                .apply { isAccessible = true }
                .also { allowSlideField = it }
        }
        listField.get(settingsMgr) as? MutableList<String>
    }.getOrNull()

    private fun hookPlacementBrackets(ctx: HookContext, track: (XposedInterface.HookHandle) -> Unit): Int {
        var count = 0
        // 1. 超级岛下拉进小窗：DynamicIslandWindowAnimController#openFreeform(String, PendingIntent)
        val islandCls = runCatching { ctx.classLoader.loadClass(ISLAND_ANIM_CLS) }.getOrNull()
        val openFreeform = islandCls?.declaredMethods?.firstOrNull {
            it.name == "openFreeform" && it.parameterTypes.size == 2
        }
        if (openFreeform != null) {
            openFreeform.isAccessible = true
            runCatching {
                track(
                    ctx.module.hook(openFreeform).intercept { chain ->
                        val prefs = HookRegistry.prefs()
                        val shouldApply = prefs.isEnabled(Catalog.FREEFORM_ENHANCE) &&
                            FreeformEnhance.from(prefs).followFanPlacement
                        if (!shouldApply) return@intercept chain.proceed()
                        val prev = applyingFanPlacement.get() == true
                        applyingFanPlacement.set(true)
                        try {
                            chain.proceed()
                        } finally {
                            if (prev) applyingFanPlacement.set(true) else applyingFanPlacement.remove()
                        }
                    },
                )
                count++
            }.onFailure { ctx.log(Log.WARN, "[$TAG] hook DynamicIslandWindowAnimController#openFreeform 失败", it) }
        }

        // 2. 通知下拉进小窗：AppMiniWindowManagerImpl$launchMiniWindowActivity$1#run()
        val notifLaunchCls = runCatching { ctx.classLoader.loadClass(MINI_WIN_LAUNCH_CLS) }.getOrNull()
        val runMethod = notifLaunchCls?.declaredMethods?.firstOrNull {
            it.name == "run" && it.parameterTypes.isEmpty()
        }
        if (runMethod != null) {
            runMethod.isAccessible = true
            runCatching {
                track(
                    ctx.module.hook(runMethod).intercept { chain ->
                        val prefs = HookRegistry.prefs()
                        val shouldApply = prefs.isEnabled(Catalog.FREEFORM_ENHANCE) &&
                            FreeformEnhance.from(prefs).followFanPlacement
                        if (!shouldApply) return@intercept chain.proceed()
                        val prev = applyingFanPlacement.get() == true
                        applyingFanPlacement.set(true)
                        try {
                            chain.proceed()
                        } finally {
                            if (prev) applyingFanPlacement.set(true) else applyingFanPlacement.remove()
                        }
                    },
                )
                count++
            }.onFailure { ctx.log(Log.WARN, "[$TAG] hook AppMiniWindowManagerImpl launch run 失败", it) }
        }
        return count
    }

    private fun hookGetActivityOptions(ctx: HookContext, track: (XposedInterface.HookHandle) -> Unit): Int {
        val cls = runCatching { ctx.classLoader.loadClass(MULTI_WINDOW_UTILS_CLS) }.getOrNull() ?: return 0
        val method = cls.declaredMethods.firstOrNull {
            it.name == "getActivityOptions" &&
                it.parameterTypes.size == 4 &&
                it.parameterTypes[0] == Context::class.java &&
                it.parameterTypes[1] == String::class.java &&
                it.parameterTypes[2] == Boolean::class.javaPrimitiveType &&
                it.parameterTypes[3] == Boolean::class.javaPrimitiveType
        } ?: return 0
        method.isAccessible = true

        return runCatching {
            track(
                ctx.module.hook(method).intercept { chain ->
                    val res = chain.proceed()
                    if (applyingFanPlacement.get() == true && res is ActivityOptions) {
                        val context = chain.args.getOrNull(0) as? Context
                        val pkg = chain.args.getOrNull(1) as? String
                        if (context != null) {
                            runCatching {
                                val applied = SystemUiEnv.applyFanPlacement(ctx, context, res)
                                if (applied != null && placementHits.incrementAndGet() <= LOG_LIMIT) {
                                    ctx.log(Log.INFO, "[$TAG] 超级岛/通知下拉小窗套用底角摆放：$pkg bounds=$applied")
                                }
                            }.onFailure {
                                ctx.log(Log.WARN, "[$TAG] 套用底角摆放失败，保留系统默认", it)
                            }
                        }
                    }
                    res
                },
            )
            1
        }.onFailure {
            ctx.log(Log.WARN, "[$TAG] hook MiuiMultiWindowUtils.getActivityOptions/4 失败", it)
        }.getOrDefault(0)
    }
}
