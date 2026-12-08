package io.github.kotoriinsky.tsuzuri.hook.feature.smallwindow

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.FreeformEnhance
import io.github.kotoriinsky.tsuzuri.core.FreeformJumpPolicy
import io.github.kotoriinsky.tsuzuri.core.Keys
import io.github.kotoriinsky.tsuzuri.core.Prefs
import io.github.kotoriinsky.tsuzuri.core.geometry.FreeformNativeWidth
import io.github.kotoriinsky.tsuzuri.core.geometry.ScreenRect
import io.github.kotoriinsky.tsuzuri.core.geometry.WindowBounds
import io.github.kotoriinsky.tsuzuri.core.geometry.WindowCascade
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * Flyme 风格「小窗跳转」的 `system_server` 侧实现（[Catalog.FREEFORM_ENHANCE]）。
 *
 * ## 为什么挂在 `ActivityStarter#startActivityInner` 而不是 `addLaunchFreeformActivityOptionIfNeed`
 *
 * 实证 `services-android/ActivityStarter.java:2412-2439`：
 * `resolveReusableTask()` 与 `computeTargetTask()` 在 `addLaunchFreeformActivityOptionIfNeed()` 之前执行；
 * 若来源是全屏应用，等到 `addLaunchFreeformActivityOptionIfNeed()` 时目标 Task 已经被算成来源全屏 Task。
 * 在 `startActivityInner` 入口把 `options`（第 6 个参数）补成带 `WINDOWING_MODE_FREEFORM` + `setForceLaunchNewTask()`
 * 的 `ActivityOptions` 后，HyperOS 自己的：
 *  - `ActivityStarterImpl#resolveReusableTask`（不复用已有全屏 Task）
 *  - `ActivityStarterImpl#interceptComputeTargetTask`（不塞回来源全屏 Task）
 *  - `MiuiFreeFormManagerService#modifyPutIntoExistingTaskInGameOrVtb`
 * 三处会自动联动，同时**不篡改 `FLAG_ACTIVITY_NEW_TASK`**，从而保留 `resultTo`（`startActivityForResult`
 * 微信登录 / 支付宝支付等授权回跳不会被打断）。
 *
 * ## 位置跟随小窗页设置
 *
 * 开启 `follow_fan_placement` 时，读取 [Catalog.CORNER_SMALL_WINDOW] 的 `window_preset` 与四滑杆，
 * 用 [WindowBounds.resolvePreset] + [WindowCascade.avoidFlushOverlap] + `freeformScale` 补偿算出逻辑矩形。
 *
 * ## 崩溃面纪律
 *
 * `startActivityInner` 是全系统热路径：
 *  - 未开启开关直接 `chain.proceed()`，零分配；
 *  - 所有反射成员延迟解析并缓存，缺必需成员即置 `broken = true` 停用；
 *  - 全程 `try/catch (Throwable)`，任何异常一律原样 `chain.proceed()`，绝不外泄导致 system_server 软重启。
 */
internal object FreeformJumpFeature : Feature(Catalog.require(Catalog.FREEFORM_ENHANCE)) {

    private const val TAG = "FP-FreeformJump"

    private const val STARTER_CLS = "com.android.server.wm.ActivityStarter"
    private const val START_INNER_METHOD = "startActivityInner"
    private const val SUPERVISOR_CLS = "com.android.server.wm.ActivityTaskSupervisor"
    private const val FIND_TASK_MOVE_FRONT = "findTaskToMoveToFront"
    private const val FFMS_CLS = "com.android.server.wm.MiuiFreeFormManagerService"
    private const val FFMS_ON_START_ACTIVITY = "onStartActivity"
    private const val MULTI_WINDOW_UTILS = "android.util.MiuiMultiWindowUtils"
    private const val DESKTOP_UTILS = "android.util.MiuiDesktopModeUtils"
    private const val PROCESS_LIST_STUB = "com.android.server.am.ProcessListStub"

    private const val LAUNCHER_PACKAGES_CACHE_LIMIT = 512
    private const val LOG_LIMIT = 24

    override val installId: String get() = "freeform_enhance:jump"

    override fun supportsProcess(processName: String, isSystemServer: Boolean): Boolean = isSystemServer

    override fun wanted(prefs: Prefs): Boolean = prefs.isEnabled(Catalog.FREEFORM_ENHANCE)

    private val hits = AtomicInteger()
    private val placementOverrides = AtomicInteger()
    private val errors = AtomicInteger()

    @Volatile
    private var members: Members? = null

    @Volatile
    private var broken = false

    private data class PkgMeta(
        val isSystem: Boolean,
        val isGame: Boolean,
        val isLauncher: Boolean,
    )

    private val pkgMetaCache = ConcurrentHashMap<String, PkgMeta>()
    /** 最近一次从桌面全屏冷启的包名 -> elapsedRealtime，用于识别 Gemini 等链式跳板启动。 */
    private val recentLauncherLaunches = ConcurrentHashMap<String, Long>()

    override fun install(ctx: HookContext): InstallReport {
        val cls = try {
            ctx.classLoader.loadClass(STARTER_CLS)
        } catch (t: Throwable) {
            ctx.log(Log.WARN, "[$TAG] 找不到 $STARTER_CLS", t)
            return InstallReport(0, missing = listOf(STARTER_CLS))
        }
        val method = cls.declaredMethods.firstOrNull {
            it.name == START_INNER_METHOD && it.parameterTypes.size >= 11
        } ?: run {
            ctx.log(Log.WARN, "[$TAG] 找不到 $STARTER_CLS#$START_INNER_METHOD/11+")
            return InstallReport(0, missing = listOf("$STARTER_CLS#$START_INNER_METHOD"))
        }
        method.isAccessible = true

        track(
            ctx.module.hook(method).intercept { chain ->
                if (broken) return@intercept chain.proceed()
                val prefs = HookRegistry.prefs()
                if (!prefs.isEnabled(Catalog.FREEFORM_ENHANCE)) return@intercept chain.proceed()
                val cfg = FreeformEnhance.from(prefs)
                if (!cfg.needsJumpHooks && !cfg.followFanPlacement) return@intercept chain.proceed()

                val modified = try {
                    maybeBuildJumpOptions(ctx, cls, chain.thisObject, chain.args, prefs, cfg)
                } catch (t: Throwable) {
                    if (errors.incrementAndGet() <= LOG_LIMIT) {
                        ctx.log(Log.WARN, "[$TAG] 判定异常，按原启动放行", t)
                    }
                    null
                }
                if (modified != null) {
                    val newArgs = Array<Any?>(chain.args.size) { idx ->
                        if (idx == 5) modified else chain.args[idx]
                    }
                    chain.proceed(newArgs)
                } else {
                    chain.proceed()
                }
            },
        )
        ctx.log(Log.INFO, "[$TAG] 小窗跳转已挂上：$STARTER_CLS#$START_INNER_METHOD(${method.parameterTypes.size})")
        val moveFrontHooks = hookMoveTaskToFrontPlacement(ctx, cls)
        val reuseBoundsHooks = hookOnStartActivityReusedBounds(ctx, cls)
        val recentsHooks = FreeformLightweightRecents.install(ctx) { track(it) }
        ctx.log(
            Log.INFO,
            "[$TAG] 后台复用摆放与轻量卡片已挂上：moveFront=$moveFrontHooks reuseBounds=$reuseBoundsHooks recents=$recentsHooks",
        )
        return InstallReport(
            hooked = installedHooks,
            notes = listOf("jump=1", "moveFront=$moveFrontHooks", "reuseBounds=$reuseBoundsHooks", "recents=$recentsHooks"),
        )
    }

    override fun uninstall() {
        FreeformLightweightRecents.reset()
        super.uninstall()
        pkgMetaCache.clear()
        recentLauncherLaunches.clear()
        hits.set(0)
        placementOverrides.set(0)
        errors.set(0)
    }

    /**
     * 拦截 `ActivityTaskSupervisor#findTaskToMoveToFront(Task, int, ActivityOptions, String, boolean)`：
     * 后台已存在该应用全屏任务时，侧边栏 / 最近任务长按小窗 / 系统热启动复用旧任务会直接走这里切小窗，
     * 开启「沿用底角小窗摆放」后统一覆写为配置的位置与尺寸，避免落回 HyperOS 默认居中位置。
     */
    private fun hookMoveTaskToFrontPlacement(ctx: HookContext, starterCls: Class<*>): Int {
        val supCls = runCatching { ctx.classLoader.loadClass(SUPERVISOR_CLS) }.getOrNull() ?: return 0
        val moveMethod = supCls.declaredMethods.firstOrNull {
            it.name == FIND_TASK_MOVE_FRONT &&
                it.parameterTypes.size >= 4 &&
                it.parameterTypes[2] == ActivityOptions::class.java
        } ?: return 0
        moveMethod.isAccessible = true

        return runCatching {
            track(
                ctx.module.hook(moveMethod).intercept { chain ->
                    if (!broken) {
                        runCatching {
                            val prefs = HookRegistry.prefs()
                            if (prefs.isEnabled(Catalog.FREEFORM_ENHANCE)) {
                                val cfg = FreeformEnhance.from(prefs)
                                if (cfg.followFanPlacement) {
                                    val supervisor = chain.thisObject
                                    val task = chain.args.getOrNull(0)
                                    val options = chain.args.getOrNull(2) as? ActivityOptions
                                    if (supervisor != null && task != null && options != null) {
                                        maybeOverrideMoveFrontPlacement(ctx, starterCls, supervisor, task, options, prefs)
                                    }
                                }
                            }
                        }
                    }
                    chain.proceed()
                },
            )
            1
        }.onFailure {
            ctx.log(Log.WARN, "[$TAG] hook $SUPERVISOR_CLS#$FIND_TASK_MOVE_FRONT 失败", it)
        }.getOrDefault(0)
    }

    private fun maybeOverrideMoveFrontPlacement(
        ctx: HookContext,
        starterCls: Class<*>,
        supervisor: Any,
        task: Any,
        options: ActivityOptions,
        prefs: Prefs,
    ) {
        val m = members ?: resolve(ctx, starterCls) ?: return
        val launchWm = (m.getLaunchWindowingMode.invoke(options) as? Int) ?: 0
        if (launchWm != FreeformJumpPolicy.WINDOWING_MODE_FREEFORM) return
        if (m.isDesktopActive?.invoke(null) == true) return

        // 已经在屏幕上可见的小窗（例如用户拖过位置后再次激活）绝不强行挪回初始位
        val curWm = (m.taskGetWindowingMode.invoke(task) as? Int) ?: 0
        val visible = runCatching { m.taskIsVisible?.invoke(task) == true }.getOrDefault(false)
        if (curWm == FreeformJumpPolicy.WINDOWING_MODE_FREEFORM && visible) return

        val atm = m.taskAtmService?.get(task)
            ?: runCatching { findField(supervisor.javaClass, "mService").get(supervisor) }.getOrNull()
            ?: return
        val atmsContext = m.atmContext.get(atm) as? Context ?: return
        val displayContent = runCatching { m.taskGetDisplayContent?.invoke(task) }.getOrNull()
            ?: runCatching { m.atmRoot?.get(atm)?.let { m.rwcGetDefaultDisplay?.invoke(it) } }.getOrNull()
        val pkg = runCatching { m.taskGetBasePackageName?.invoke(task) as? String }.getOrNull()

        val applied = applyConfiguredPlacement(m, atmsContext, displayContent, options, prefs, pkg)
        if (applied != null && placementOverrides.incrementAndGet() <= LOG_LIMIT) {
            ctx.log(
                Log.INFO,
                "[$TAG] 后台已有任务切小窗统一摆放(moveFront)：pkg=$pkg curWm=$curWm bounds=$applied",
            )
        }
    }

    /**
     * 兜底 `MiuiFreeFormManagerService#onStartActivity(Task, ActivityOptions, Intent, String)`：
     * 当后台已有全屏 Task 经 `ActivityStarter#recycleTask` 复用切进小窗时，原生只在 `newTask` 分支调用
     * `mTargetRootTask.setBounds(options.getLaunchBounds())`，复用分支容易落回 HyperOS 默认位置。
     * 这里在 `onStartActivity` 完成后若检测到 Task 原本不是屏上可见小窗且 `task.getBounds() != options.launchBounds`，
     * 立即同步 `task.setBounds(launchBounds)`。
     */
    private fun hookOnStartActivityReusedBounds(ctx: HookContext, starterCls: Class<*>): Int {
        val ffmsCls = runCatching { ctx.classLoader.loadClass(FFMS_CLS) }.getOrNull() ?: return 0
        val onStart = ffmsCls.declaredMethods.firstOrNull {
            it.name == FFMS_ON_START_ACTIVITY &&
                it.parameterTypes.size == 4 &&
                it.parameterTypes[1] == ActivityOptions::class.java
        } ?: return 0
        onStart.isAccessible = true

        return runCatching {
            track(
                ctx.module.hook(onStart).intercept { chain ->
                    val task = chain.args.getOrNull(0)
                    val options = chain.args.getOrNull(1) as? ActivityOptions
                    var wasVisibleFreeform = false
                    var m: Members? = null
                    val shouldCheck = !broken && task != null && options != null && runCatching {
                        val prefs = HookRegistry.prefs()
                        prefs.isEnabled(Catalog.FREEFORM_ENHANCE) &&
                            FreeformEnhance.from(prefs).followFanPlacement
                    }.getOrDefault(false)
                    if (shouldCheck && task != null) {
                        m = members ?: resolve(ctx, starterCls)
                        if (m != null) {
                            val curWm = runCatching { m.taskGetWindowingMode.invoke(task) as? Int }.getOrDefault(0)
                            val vis = runCatching { m.taskIsVisible?.invoke(task) == true }.getOrDefault(false)
                            wasVisibleFreeform = (curWm == FreeformJumpPolicy.WINDOWING_MODE_FREEFORM && vis)
                        }
                    }

                    val res = chain.proceed()

                    if (shouldCheck && !wasVisibleFreeform && m != null && task != null && options != null) {
                        runCatching {
                            if (m.isDesktopActive?.invoke(null) == true) return@runCatching
                            val launchWm = (m.getLaunchWindowingMode.invoke(options) as? Int) ?: 0
                            if (launchWm != FreeformJumpPolicy.WINDOWING_MODE_FREEFORM) return@runCatching
                            val nowWm = (m.taskGetWindowingMode.invoke(task) as? Int) ?: 0
                            if (nowWm != FreeformJumpPolicy.WINDOWING_MODE_FREEFORM) return@runCatching
                            val desired = options.launchBounds ?: return@runCatching
                            if (desired.isEmpty) return@runCatching
                            val current = m.taskGetBounds?.invoke(task) as? Rect
                            if (current != desired) {
                                m.taskSetBounds?.invoke(task, Rect(desired))
                                if (placementOverrides.incrementAndGet() <= LOG_LIMIT) {
                                    val pkg = runCatching { m.taskGetBasePackageName?.invoke(task) as? String }.getOrNull()
                                    ctx.log(
                                        Log.INFO,
                                        "[$TAG] 复用后台任务同步小窗摆放(onStartActivity)：pkg=$pkg $current -> $desired",
                                    )
                                }
                            }
                        }
                    }
                    res
                },
            )
            1
        }.onFailure {
            ctx.log(Log.WARN, "[$TAG] hook $FFMS_CLS#$FFMS_ON_START_ACTIVITY 失败", it)
        }.getOrDefault(0)
    }

    private fun maybeBuildJumpOptions(
        ctx: HookContext,
        starterCls: Class<*>,
        starter: Any?,
        args: List<Any?>,
        prefs: Prefs,
        cfg: FreeformEnhance.Config,
    ): ActivityOptions? {
        if (starter == null) return null
        val m = members ?: resolve(ctx, starterCls) ?: return null

        val r = args.getOrNull(0) ?: return null
        val sourceRecord = args.getOrNull(1)
        val rawOptions = args.getOrNull(5) as? ActivityOptions
        val inTask = args.getOrNull(6)
        val realCallingUid = args.getOrNull(10) as? Int ?: -1

        if (inTask != null) return null
        val existingWm = rawOptions?.let { m.getLaunchWindowingMode.invoke(it) as? Int } ?: 0
        val targetPkg = m.arPackageName.get(r) as? String ?: return null
        if (targetPkg.isEmpty()) return null

        val atm = m.starterService.get(starter) ?: return null
        val atmsContext = m.atmContext.get(atm) as? Context ?: return null
        val sourceTask = sourceRecord?.let { m.arGetTask.invoke(it) }
        val sourceWm = sourceTask?.let { m.taskGetWindowingMode.invoke(it) as? Int } ?: 0
        val isDesktopMode = m.isDesktopActive?.invoke(null) == true
        val displayContent = m.arGetDisplayContent.invoke(r)
            ?: sourceRecord?.let { m.arGetDisplayContent.invoke(it) }
            ?: m.starterRoot.get(starter)?.let { m.rwcGetDefaultDisplay?.invoke(it) }

        if (existingWm != 0) {
            // 外部已显式以小窗打开（如侧边栏/系统入口/后台任务复用）：开启「沿用小窗摆放」时统一覆写 bounds；
            // 跳过 SystemUI 侧已自算过 bounds 的入口（底角/口令/超级岛，保留各自预设）、小窗内自跳（交跳板）
            // 以及目标包已在屏上可见的小窗（不挪动用户已摆好的窗口）。
            val callerPkgEarly = runCatching { m.arLaunchedFromPackage.get(r) as? String }.getOrNull()
            val alreadyFromSysUi = callerPkgEarly == "com.android.systemui" &&
                rawOptions?.launchBounds?.isEmpty == false
            if (existingWm == FreeformJumpPolicy.WINDOWING_MODE_FREEFORM &&
                rawOptions != null &&
                !alreadyFromSysUi &&
                cfg.followFanPlacement &&
                !isDesktopMode &&
                sourceWm != FreeformJumpPolicy.WINDOWING_MODE_FREEFORM &&
                !isPackageVisibleFreeform(m, displayContent, targetPkg)
            ) {
                val applied = applyConfiguredPlacement(m, atmsContext, displayContent, rawOptions, prefs, targetPkg)
                if (applied != null && placementOverrides.incrementAndGet() <= LOG_LIMIT) {
                    ctx.log(
                        Log.INFO,
                        "[$TAG] 统一已有小窗入口摆放(startInner)：pkg=$targetPkg bounds=$applied",
                    )
                }
            }
            return null
        }

        if (!cfg.needsJumpHooks) return null

        val intent = m.arIntent.get(r) as? Intent
        val component = m.arComponent.get(r) as? ComponentName ?: intent?.component
        val targetCls = component?.className
        val action = intent?.action

        val callerPkg = m.arLaunchedFromPackage.get(r) as? String
        val callerUid = if (realCallingUid > 0) {
            realCallingUid
        } else {
            runCatching { m.arLaunchedFromUid.getInt(r) }.getOrDefault(-1)
        }
        val sourcePkg = sourceRecord?.let { m.arPackageName.get(it) as? String }
        val sourceIsHome = (sourceRecord != null && m.arIsActivityTypeHome.invoke(sourceRecord) == true) ||
            (sourceTask != null && m.taskIsActivityTypeHome.invoke(sourceTask) == true)
        val targetIsHome = m.arIsActivityTypeHome.invoke(r) == true
        val inSplitScreen = sourceTask != null && m.taskInSplitScreen?.invoke(sourceTask) == true
        val isKeyguardLocked = displayContent != null && m.dcIsKeyguardLocked?.invoke(displayContent) == true
        val underFullPkg = displayContent?.let { topFullscreenPackage(m, it) }

        val effectiveCaller = sourcePkg?.takeIf { it.isNotBlank() } ?: callerPkg
        val callerMeta = effectiveCaller?.let { metaOf(atmsContext, m, it) }
        val targetMeta = metaOf(atmsContext, m, targetPkg)

        val callerIsSystem = (callerUid in 0 until 10_000) || (callerMeta?.isSystem == true)
        val callerIsLauncher = callerMeta?.isLauncher == true
        val isGameCaller = (callerMeta?.isGame == true) ||
            (effectiveCaller != null && isMiuiGameMode(m) && effectiveCaller == underFullPkg)

        val nowMs = SystemClock.elapsedRealtime()
        // 系统进程以启动入口（MAIN + LAUNCHER）拉起的也算「从桌面冷启」：SystemUI 的最近任务 / 系统入口
        // 拉起 Gemini 时调用方不是桌面（2026-12-08 真机：callerUid=10225 = SystemUI），
        // 不记的话下一跳 Gemini 壳 → Google 被当成应用间跳转套进小窗。
        val launcherEntryFromSystem = callerIsSystem &&
            intent?.action == Intent.ACTION_MAIN &&
            intent.hasCategory(Intent.CATEGORY_LAUNCHER)
        if ((sourceIsHome || callerIsLauncher || launcherEntryFromSystem) &&
            !targetIsHome &&
            sourceWm != FreeformJumpPolicy.WINDOWING_MODE_FREEFORM
        ) {
            recordLauncherLaunch(targetPkg, nowMs)
        }
        val sourceIsLauncherTrampoline = if (
            !sourceIsHome &&
            !callerIsLauncher &&
            sourceWm != FreeformJumpPolicy.WINDOWING_MODE_FREEFORM &&
            effectiveCaller != null &&
            effectiveCaller != targetPkg
        ) {
            val launchedAt = recentLauncherLaunches[effectiveCaller]
            if (launchedAt != null) {
                val elapsed = nowMs - launchedAt
                val sourceFinishing = sourceRecord != null &&
                    runCatching { m.arFinishing?.getBoolean(sourceRecord) == true }.getOrDefault(false)
                val sourceTransparent = sourceRecord != null &&
                    runCatching { m.arOccludesParent?.invoke(sourceRecord) == false }.getOrDefault(false)
                FreeformJumpPolicy.isLauncherTrampoline(elapsed, sourceFinishing, sourceTransparent).also { hit ->
                    if (hit) {
                        // 传递时间窗以覆盖多级链式跳板（A -> B -> C）
                        recordLauncherLaunch(targetPkg, nowMs)
                    }
                }
            } else {
                false
            }
        } else {
            false
        }

        // 对话框 / 半透明主题的界面（安装器、Play 更新提示、各种授权弹框、自绘底部面板）
        // 本来就悬浮在原界面上，再套一层小窗只剩一块灰底，照系统原样弹出。
        // 必须放在桌面冷启记录与链式跳板传递之后：Gemini 的桌面入口 BardEntryPointActivity
        // 就是半透明壳，先返回会漏记这次冷启，下一跳 Gemini → Google 就被当成应用间跳转套进小窗。
        // 代价（用户 2026-12-08 选定）：先经半透明中转页再开正常页面的跳转
        // （微信 / 支付宝 SDK 入口等）也不再进小窗。
        if (!fillsScreenByStyle(r)) {
            if (floatingSkips.incrementAndGet() <= LOG_LIMIT) {
                ctx.log(Log.INFO, "[$TAG] 对话框 / 半透明界面不走小窗：$targetPkg/${targetCls ?: "?"}")
            }
            return null
        }

        val req = FreeformJumpPolicy.Request(
            targetPackage = targetPkg,
            targetClassName = targetCls,
            action = action,
            callerPackage = callerPkg,
            sourcePackage = sourcePkg,
            sourceWindowingMode = sourceWm,
            sourceIsHome = sourceIsHome,
            targetIsHome = targetIsHome,
            targetIsSystem = targetMeta.isSystem,
            callerIsSystem = callerIsSystem,
            callerIsLauncher = callerIsLauncher,
            isGameCaller = isGameCaller,
            underFullPackage = underFullPkg,
            hasExplicitWindowingMode = false,
            isKeyguardLocked = isKeyguardLocked,
            isDesktopMode = isDesktopMode,
            inSplitScreen = inSplitScreen,
            sourceIsLauncherTrampoline = sourceIsLauncherTrampoline,
        )

        val decision = FreeformJumpPolicy.decide(cfg, req)
        if (decision !is FreeformJumpPolicy.Decision.OpenFreeform) return null

        val freeformOpts = createFreeformOptions(m, atmsContext, targetPkg) ?: return null
        val finalOpts = if (rawOptions != null) {
            mergeFreeformInto(m, rawOptions, freeformOpts)
            rawOptions
        } else {
            freeformOpts
        }

        if (cfg.followFanPlacement) {
            applyConfiguredPlacement(m, atmsContext, displayContent, finalOpts, prefs, targetPkg)
        }

        if (decision.forceNewTask) {
            runCatching { m.setForceLaunchNewTask?.invoke(finalOpts) }
        }

        val n = hits.incrementAndGet()
        if (n <= LOG_LIMIT) {
            val bounds = runCatching { finalOpts.launchBounds }.getOrNull()
            ctx.log(
                Log.INFO,
                "[$TAG] #$n [${decision.reason}] ${effectiveCaller ?: "?"} -> $targetPkg " +
                    "(action=$action, bounds=$bounds, followFan=${cfg.followFanPlacement})",
            )
        }
        return finalOpts
    }

    private fun recordLauncherLaunch(pkg: String, nowMs: Long) {
        if (recentLauncherLaunches.size >= 64) {
            val cutoff = nowMs - FreeformJumpPolicy.LAUNCHER_TRAMPOLINE_WINDOW_MS
            recentLauncherLaunches.entries.removeIf { it.value < cutoff }
        }
        recentLauncherLaunches[pkg] = nowMs
    }

    private fun createFreeformOptions(m: Members, context: Context, targetPkg: String): ActivityOptions? {
        val miui = runCatching {
            m.getMiuiActivityOptions?.invoke(null, context, targetPkg, true, false) as? ActivityOptions
        }.getOrNull()
        if (miui != null) return miui
        return runCatching {
            ActivityOptions.makeBasic().also { opts ->
                m.setLaunchWindowingMode.invoke(opts, FreeformJumpPolicy.WINDOWING_MODE_FREEFORM)
            }
        }.getOrNull()
    }

    private fun mergeFreeformInto(m: Members, target: ActivityOptions, source: ActivityOptions) {
        runCatching {
            m.setLaunchWindowingMode.invoke(target, FreeformJumpPolicy.WINDOWING_MODE_FREEFORM)
            if (target.launchBounds == null) {
                source.launchBounds?.let { target.setLaunchBounds(Rect(it)) }
            }
            val srcInj = m.getInjector?.invoke(source)
            val dstInj = m.getInjector?.invoke(target)
            if (srcInj != null && dstInj != null) {
                val scale = m.getFreeformScale?.invoke(srcInj) as? Float
                if (scale != null && scale > 0f) {
                    m.setFreeformScale?.invoke(dstInj, scale)
                }
                val normal = m.isNormalFreeForm?.invoke(srcInj) as? Boolean
                if (normal != null) {
                    m.setNormalFreeForm?.invoke(dstInj, normal)
                }
            }
        }
    }

    /**
     * 沿用「底角小窗 → 小窗摆放」的预设 / 自定义位置与尺寸（含 `freeformScale` 补偿与防重合阶梯错位）。
     */
    private val floatingSkips = AtomicInteger()

    @Volatile
    private var styleFillsParentField: Field? = null

    @Volatile
    private var styleFillsParentLooked = false

    /**
     * `ActivityRecord.mStyleFillsParent`：系统建记录时按主题算好 ——
     * `!(translucent || floating) || showWallpaper`（ActivityRecord 构造）。
     * 读不到一律当「铺满」，走原来的判定。
     */
    private fun fillsScreenByStyle(record: Any): Boolean = runCatching {
        if (!styleFillsParentLooked) {
            var c: Class<*>? = record.javaClass
            while (c != null && styleFillsParentField == null) {
                styleFillsParentField = runCatching {
                    c.getDeclaredField("mStyleFillsParent").apply { isAccessible = true }
                }.getOrNull()
                c = c.superclass
            }
            styleFillsParentLooked = true
        }
        val f = styleFillsParentField ?: return true
        f.getBoolean(record)
    }.getOrDefault(true)

    private fun applyConfiguredPlacement(
        m: Members,
        context: Context,
        displayContent: Any?,
        options: ActivityOptions,
        prefs: Prefs,
        targetPkg: String? = null,
    ): Rect? {
        val f = Catalog.CORNER_SMALL_WINDOW
        val preset = prefs.rawString(Keys.pref(f, "window_preset"), WindowBounds.DEFAULT_PRESET)
        if (preset == WindowBounds.PRESET_SYSTEM) return null

        val (screenW, screenH, density) = screenMetricsOf(m, context, displayContent)
        if (screenW <= 0f || screenH <= 0f) return null

        val rect = if (preset == WindowBounds.PRESET_FLYME) {
            WindowBounds.resolvePreset(
                preset,
                screenW,
                screenH,
                WindowBounds.DEFAULT_WIDTH_PERCENT,
                WindowBounds.DEFAULT_HEIGHT_PERCENT,
                WindowBounds.DEFAULT_X_PERCENT,
                WindowBounds.DEFAULT_Y_PERCENT,
            )
        } else {
            WindowBounds.resolvePreset(
                preset,
                screenW,
                screenH,
                prefs.rawFloatOrNull(Keys.pref(f, "window_width_percent")) ?: WindowBounds.DEFAULT_WIDTH_PERCENT,
                prefs.rawFloatOrNull(Keys.pref(f, "window_height_percent")) ?: WindowBounds.DEFAULT_HEIGHT_PERCENT,
                prefs.rawFloatOrNull(Keys.pref(f, "window_x_percent")) ?: WindowBounds.DEFAULT_X_PERCENT,
                prefs.rawFloatOrNull(Keys.pref(f, "window_y_percent")) ?: WindowBounds.DEFAULT_Y_PERCENT,
            )
        }
        if (rect == null || !WindowBounds.isUsable(rect)) return null

        val occupied = visibleFreeformBounds(m, displayContent)
        val finalVisual = if (occupied.isEmpty()) {
            rect
        } else {
            WindowCascade.avoidFlushOverlap(rect, occupied, screenW, screenH, WindowCascade.DEFAULT_STEP_DP * density)
        }

        // 与全屏同宽（Flyme 口径）：逻辑宽 = 屏宽，可见大小交给 freeformScale。
        // 原来的「可见 ÷ MIUI 默认缩放」把逻辑宽撑到 1394 > 屏宽，App 按 sw429dp 排版（2026-12-08 真机）。
        // 缩放写不进去就走下面原来的补偿：只改 bounds 不改缩放，屏上大小会变。
        if (prefs.isEnabled(Catalog.FREEFORM_ENHANCE)) {
            val native = FreeformNativeWidth.fromVisual(finalVisual, minOf(screenW, screenH).roundToInt())
            val setter = m.setFreeformScale
            val inj = runCatching { m.getInjector?.invoke(options) }.getOrNull()
            if (native != null && setter != null && inj != null &&
                runCatching { setter.invoke(inj, native.scale) }.isSuccess
            ) {
                val l = native.logical
                val logical = Rect(l.left.roundToInt(), l.top.roundToInt(), l.right.roundToInt(), l.bottom.roundToInt())
                return if (runCatching { options.setLaunchBounds(logical) }.isSuccess) logical else null
            }
        }

        var scale = runCatching {
            val inj = m.getInjector?.invoke(options)
            (m.getFreeformScale?.invoke(inj) as? Float)?.takeIf { it > 0.05f && it < 2f }
        }.getOrNull()
        if (scale == null && !targetPkg.isNullOrEmpty()) {
            val refOpts = runCatching {
                m.getMiuiActivityOptions?.invoke(null, context, targetPkg, true, false) as? ActivityOptions
            }.getOrNull()
            val refScale = refOpts?.let {
                runCatching {
                    val inj = m.getInjector?.invoke(it)
                    (m.getFreeformScale?.invoke(inj) as? Float)?.takeIf { s -> s > 0.05f && s < 2f }
                }.getOrNull()
            }
            if (refScale != null) {
                scale = refScale
                runCatching {
                    m.getInjector?.invoke(options)?.let { m.setFreeformScale?.invoke(it, refScale) }
                }
            }
        }
        val effectiveScale = scale ?: 1f

        val logicalW = (finalVisual.width / effectiveScale).roundToInt().coerceAtLeast(1)
        val logicalH = (finalVisual.height / effectiveScale).roundToInt().coerceAtLeast(1)
        val left = finalVisual.left.roundToInt()
        val top = finalVisual.top.roundToInt()
        val logical = Rect(left, top, left + logicalW, top + logicalH)
        return if (runCatching { options.setLaunchBounds(logical) }.isSuccess) logical else null
    }

    private fun isPackageVisibleFreeform(m: Members, displayContent: Any?, pkg: String): Boolean {
        val tda = runCatching { displayContent?.let { m.dcGetDefaultTda?.invoke(it) } }.getOrNull() ?: return false
        val top = runCatching { m.tdaGetTopRootTaskInMode?.invoke(tda, FreeformJumpPolicy.WINDOWING_MODE_FREEFORM) }.getOrNull()
            ?: return false
        val visible = runCatching { m.taskIsVisible?.invoke(top) == true }.getOrDefault(false)
        if (!visible) return false
        val topPkg = runCatching { m.taskGetBasePackageName?.invoke(top) as? String }.getOrNull()
        return topPkg == pkg
    }

    private fun screenMetricsOf(m: Members, context: Context, displayContent: Any?): Triple<Float, Float, Float> {
        val density = runCatching { context.resources.displayMetrics.density }.getOrDefault(3f).coerceAtLeast(1f)
        val info = runCatching {
            displayContent?.let { m.dcGetDisplayInfo?.invoke(it) }
        }.getOrNull()
        if (info != null && m.diLogicalWidth != null && m.diLogicalHeight != null) {
            val lw = runCatching { m.diLogicalWidth.getInt(info) }.getOrDefault(0)
            val lh = runCatching { m.diLogicalHeight.getInt(info) }.getOrDefault(0)
            if (lw > 0 && lh > 0) {
                return Triple(lw.toFloat(), lh.toFloat(), density)
            }
        }
        val dm = runCatching { context.resources.displayMetrics }.getOrNull()
        return if (dm != null && dm.widthPixels > 0 && dm.heightPixels > 0) {
            Triple(dm.widthPixels.toFloat(), dm.heightPixels.toFloat(), density)
        } else {
            Triple(0f, 0f, density)
        }
    }

    private fun visibleFreeformBounds(m: Members, displayContent: Any?): List<ScreenRect> {
        val tda = runCatching { displayContent?.let { m.dcGetDefaultTda?.invoke(it) } }.getOrNull() ?: return emptyList()
        val top = runCatching { m.tdaGetTopRootTaskInMode?.invoke(tda, FreeformJumpPolicy.WINDOWING_MODE_FREEFORM) }.getOrNull()
            ?: return emptyList()
        val visible = runCatching { m.taskIsVisible?.invoke(top) == true }.getOrDefault(false)
        if (!visible) return emptyList()
        val bounds = runCatching { m.taskGetBounds?.invoke(top) as? Rect }.getOrNull() ?: return emptyList()
        if (bounds.isEmpty) return emptyList()
        val rootTaskId = runCatching { m.taskGetRootTaskId?.invoke(top) as? Int }.getOrNull()
        val scale = if (rootTaskId != null) {
            runCatching {
                val atm = m.taskAtmService?.get(top)
                val ffms = atm?.let { m.atmFfms?.get(it) }
                (ffms?.let { m.ffmsGetScale?.invoke(it, rootTaskId) } as? Float)?.takeIf { it > 0.05f && it < 2f }
            }.getOrNull() ?: 1f
        } else {
            1f
        }
        val visW = bounds.width() * scale
        val visH = bounds.height() * scale
        return listOf(ScreenRect(bounds.left.toFloat(), bounds.top.toFloat(), bounds.left + visW, bounds.top + visH))
    }

    private fun topFullscreenPackage(m: Members, displayContent: Any): String? = runCatching {
        val tda = m.dcGetDefaultTda?.invoke(displayContent) ?: return null
        val topFull = m.tdaGetTopRootTaskInMode?.invoke(tda, FreeformJumpPolicy.WINDOWING_MODE_FULLSCREEN) ?: return null
        if (m.taskIsActivityTypeHome.invoke(topFull) == true) return null
        if (m.taskIsVisible?.invoke(topFull) == false) return null
        m.taskGetBasePackageName?.invoke(topFull) as? String
    }.getOrNull()

    private fun isMiuiGameMode(m: Members): Boolean = runCatching {
        val stub = m.processListStubGet?.invoke(null) ?: return false
        m.processListIsGameMode?.invoke(stub) == true
    }.getOrDefault(false)

    private fun metaOf(context: Context, m: Members, pkg: String): PkgMeta {
        pkgMetaCache[pkg]?.let { return it }
        if (pkgMetaCache.size >= LAUNCHER_PACKAGES_CACHE_LIMIT) {
            pkgMetaCache.clear()
        }
        val ai = runCatching { context.packageManager.getApplicationInfo(pkg, 0) }.getOrNull()
        val isSystem = if (ai != null) {
            (ai.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
        } else {
            false
        }
        val isGame = (ai != null && ai.category == ApplicationInfo.CATEGORY_GAME) ||
            runCatching { m.isLandscapeGameApp?.invoke(null, pkg, context) == true }.getOrDefault(false)
        val isLauncher = pkg == "com.miui.home" ||
            pkg == "com.mi.android.globallauncher" ||
            pkg == "com.miui.fliphome" ||
            runCatching {
                val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(pkg)
                context.packageManager.resolveActivity(homeIntent, 0) != null
            }.getOrDefault(false)
        return PkgMeta(isSystem = isSystem, isGame = isGame, isLauncher = isLauncher).also {
            pkgMetaCache[pkg] = it
        }
    }

    private fun resolve(ctx: HookContext, starterCls: Class<*>): Members? = synchronized(this) {
        members?.let { return it }
        if (broken) return null
        val loader = starterCls.classLoader
        return try {
            val arCls = Class.forName("com.android.server.wm.ActivityRecord", false, loader)
            val taskCls = Class.forName("com.android.server.wm.Task", false, loader)
            val atmCls = Class.forName("com.android.server.wm.ActivityTaskManagerService", false, loader)
            val rwcCls = Class.forName("com.android.server.wm.RootWindowContainer", false, loader)
            val dcCls = Class.forName("com.android.server.wm.DisplayContent", false, loader)
            val tdaCls = Class.forName("com.android.server.wm.TaskDisplayArea", false, loader)

            val mwUtilsCls = runCatching { Class.forName(MULTI_WINDOW_UTILS, false, loader) }.getOrNull()
            val injectorMethod = runCatching { ActivityOptions::class.java.getMethod("getActivityOptionsInjector") }.getOrNull()
            val injType = injectorMethod?.returnType
            val plsCls = runCatching { Class.forName(PROCESS_LIST_STUB, false, loader) }.getOrNull()
            val ffmsField = runCatching { findField(atmCls, "mMiuiFreeFormManagerService") }.getOrNull()
            val dcGetDisplayInfo = runCatching { findMethod(dcCls, "getDisplayInfo") }.getOrNull()
            val diCls = dcGetDisplayInfo?.returnType

            Members(
                starterService = findField(starterCls, "mService"),
                starterRoot = findField(starterCls, "mRootWindowContainer"),
                atmContext = findField(atmCls, "mContext"),
                atmRoot = runCatching { findField(atmCls, "mRootWindowContainer") }.getOrNull(),
                atmFfms = ffmsField,
                ffmsGetScale = ffmsField?.type?.let { t ->
                    runCatching { findMethod(t, "getFreeformScale", Int::class.javaPrimitiveType!!) }.getOrNull()
                },
                arPackageName = findField(arCls, "packageName"),
                arIntent = findField(arCls, "intent"),
                arComponent = findField(arCls, "mActivityComponent"),
                arLaunchedFromPackage = findField(arCls, "launchedFromPackage"),
                arLaunchedFromUid = findField(arCls, "launchedFromUid"),
                arGetTask = findMethod(arCls, "getTask"),
                arIsActivityTypeHome = findMethod(arCls, "isActivityTypeHome"),
                arGetDisplayContent = findMethod(arCls, "getDisplayContent"),
                arFinishing = runCatching { findField(arCls, "finishing") }.getOrNull(),
                arOccludesParent = runCatching { findMethod(arCls, "occludesParent") }.getOrNull(),
                taskGetWindowingMode = findMethod(taskCls, "getWindowingMode"),
                taskIsActivityTypeHome = findMethod(taskCls, "isActivityTypeHome"),
                taskInSplitScreen = runCatching { findMethod(taskCls, "inSplitScreenWindowingMode") }.getOrNull(),
                taskIsVisible = runCatching { findMethod(taskCls, "isVisible") }.getOrNull(),
                taskGetBounds = runCatching { findMethod(taskCls, "getBounds") }.getOrNull(),
                taskSetBounds = runCatching { findMethod(taskCls, "setBounds", Rect::class.java) }.getOrNull(),
                taskGetRootTaskId = runCatching { findMethod(taskCls, "getRootTaskId") }.getOrNull(),
                taskAtmService = runCatching { findField(taskCls, "mAtmService") }.getOrNull(),
                taskGetBasePackageName = runCatching { findMethod(taskCls, "getBasePackageName") }.getOrNull(),
                taskGetDisplayContent = runCatching { findMethod(taskCls, "getDisplayContent") }.getOrNull(),
                rwcGetDefaultDisplay = runCatching { findMethod(rwcCls, "getDefaultDisplay") }.getOrNull(),
                dcIsKeyguardLocked = runCatching { findMethod(dcCls, "isKeyguardLocked") }.getOrNull(),
                dcGetDisplayInfo = dcGetDisplayInfo,
                diLogicalWidth = diCls?.let { runCatching { findField(it, "logicalWidth") }.getOrNull() },
                diLogicalHeight = diCls?.let { runCatching { findField(it, "logicalHeight") }.getOrNull() },
                dcGetDefaultTda = runCatching { findMethod(dcCls, "getDefaultTaskDisplayArea") }.getOrNull(),
                tdaGetTopRootTaskInMode = runCatching {
                    findMethod(tdaCls, "getTopRootTaskInWindowingMode", Int::class.javaPrimitiveType!!)
                }.getOrNull(),
                getLaunchWindowingMode = ActivityOptions::class.java.getMethod("getLaunchWindowingMode"),
                setLaunchWindowingMode = ActivityOptions::class.java.getMethod(
                    "setLaunchWindowingMode",
                    Int::class.javaPrimitiveType!!,
                ),
                setForceLaunchNewTask = runCatching {
                    ActivityOptions::class.java.getMethod("setForceLaunchNewTask")
                }.getOrNull(),
                getInjector = injectorMethod,
                getFreeformScale = injType?.let { runCatching { it.getMethod("getFreeformScale") }.getOrNull() },
                setFreeformScale = injType?.let {
                    runCatching { it.getMethod("setFreeformScale", Float::class.javaPrimitiveType!!) }.getOrNull()
                },
                isNormalFreeForm = injType?.let { runCatching { it.getMethod("isNormalFreeForm") }.getOrNull() },
                setNormalFreeForm = injType?.let {
                    runCatching { it.getMethod("setNormalFreeForm", Boolean::class.javaPrimitiveType!!) }.getOrNull()
                },
                getMiuiActivityOptions = mwUtilsCls?.let {
                    runCatching {
                        it.getMethod(
                            "getActivityOptions",
                            Context::class.java,
                            String::class.java,
                            Boolean::class.javaPrimitiveType!!,
                            Boolean::class.javaPrimitiveType!!,
                        )
                    }.getOrNull()
                },
                isLandscapeGameApp = mwUtilsCls?.let {
                    runCatching {
                        it.getMethod("isLandscapeGameApp", String::class.java, Context::class.java)
                    }.getOrNull()
                },
                isDesktopActive = runCatching {
                    Class.forName(DESKTOP_UTILS, false, loader).getMethod("isDesktopActive")
                }.getOrNull(),
                processListStubGet = plsCls?.let { runCatching { it.getMethod("get") }.getOrNull() },
                processListIsGameMode = plsCls?.let { runCatching { it.getMethod("isGameMode") }.getOrNull() },
            ).also {
                members = it
                ctx.log(
                    Log.INFO,
                    "[$TAG] 反射成员已就绪 (miuiOpts=${it.getMiuiActivityOptions != null}, " +
                        "forceNewTask=${it.setForceLaunchNewTask != null}, gameMode=${it.processListIsGameMode != null})",
                )
            }
        } catch (t: Throwable) {
            broken = true
            ctx.log(Log.WARN, "[$TAG] 反射成员解析失败，小窗跳转停用", t)
            null
        }
    }

    private fun findMethod(start: Class<*>, name: String, vararg params: Class<*>): Method {
        var c: Class<*>? = start
        while (c != null) {
            runCatching { return c.getDeclaredMethod(name, *params).apply { isAccessible = true } }
            c = c.superclass
        }
        throw NoSuchMethodException("${start.name}#$name")
    }

    private fun findField(start: Class<*>, name: String): Field {
        var c: Class<*>? = start
        while (c != null) {
            runCatching { return c.getDeclaredField(name).apply { isAccessible = true } }
            c = c.superclass
        }
        throw NoSuchFieldException("${start.name}#$name")
    }

    private class Members(
        val starterService: Field,
        val starterRoot: Field,
        val atmContext: Field,
        val atmRoot: Field?,
        val atmFfms: Field?,
        val ffmsGetScale: Method?,
        val arPackageName: Field,
        val arIntent: Field,
        val arComponent: Field,
        val arLaunchedFromPackage: Field,
        val arLaunchedFromUid: Field,
        val arGetTask: Method,
        val arIsActivityTypeHome: Method,
        val arGetDisplayContent: Method,
        val arFinishing: Field?,
        val arOccludesParent: Method?,
        val taskGetWindowingMode: Method,
        val taskIsActivityTypeHome: Method,
        val taskInSplitScreen: Method?,
        val taskIsVisible: Method?,
        val taskGetBounds: Method?,
        val taskSetBounds: Method?,
        val taskGetRootTaskId: Method?,
        val taskAtmService: Field?,
        val taskGetBasePackageName: Method?,
        val taskGetDisplayContent: Method?,
        val rwcGetDefaultDisplay: Method?,
        val dcIsKeyguardLocked: Method?,
        val dcGetDisplayInfo: Method?,
        val diLogicalWidth: Field?,
        val diLogicalHeight: Field?,
        val dcGetDefaultTda: Method?,
        val tdaGetTopRootTaskInMode: Method?,
        val getLaunchWindowingMode: Method,
        val setLaunchWindowingMode: Method,
        val setForceLaunchNewTask: Method?,
        val getInjector: Method?,
        val getFreeformScale: Method?,
        val setFreeformScale: Method?,
        val isNormalFreeForm: Method?,
        val setNormalFreeForm: Method?,
        val getMiuiActivityOptions: Method?,
        val isLandscapeGameApp: Method?,
        val isDesktopActive: Method?,
        val processListStubGet: Method?,
        val processListIsGameMode: Method?,
    )
}
