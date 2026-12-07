package io.github.kotoriinsky.tsuzuri.hook.feature.pickupisland

import android.app.PendingIntent
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.notification.StatusBarNotification
import android.util.Log
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

/**
 * 取码岛在超级岛插件里的两处交互：点展开卡片、下拉开小窗。
 *
 * **点卡片**（2026-11-29 20:45 实测：点后岛消失、通知还在）：插件 `DynamicIslandContentView.handleOpenApp`
 * 一律把岛切进「应用态」（`[Expanded] -> [AppExpanded]`），等岛所属 App（`miui.targetPkg` = 模块包名）
 * 的关窗动画才放出来；我们拉起的是原 Task，Tsuzuri 没开，退出事件永远不来。
 * → 只对自己的岛改走插件「屏幕固定」时的分支（`setUserExpanded(false)` + `Collapse`），再自己发 contentIntent。
 *
 * **下拉**：`canExpandedViewSlide` 要求 contentIntent 是 Activity（日志 `can not Slide: contentIntent is not activity`），
 * 我们的是广播（回原 Task 只有 SystemUI 能做），下拉条直接不显示。
 * → 只在这次判定里，让我们那枚 PendingIntent 的 `isActivity()` 答 true、`getIntent()` 答 null
 *   （否则它拿广播 Intent 去解析 Activity，解析不到就把包名清空，后面「包不支持小窗」又判否）；其余条件照常判。
 * → 松手时插件调 `DynamicIslandEventCoordinator.openFreeForm` 让 SystemUI 按 contentIntent 开小窗，
 *   它会等「岛所属 App」的小窗出现 —— 同样等不到。所以对自己的岛不放行，改走插件自己「开小窗失败」的
 *   复原（`performOpenError`：`cancelExpandViewTrackingAnim` + `updateViewStateWhenCloseEnd(…, open_app_error)` + `collapse`），
 *   再发 contentIntent，由 [PickupIslandPresenter.open] 用小窗参数拉起原 Task。
 *
 * **下拉走系统原生动画**（2026-11-30 重做）：上面那套「假装开小窗失败 → 自己拉起」只有弹回动画，
 * 没有系统「岛变成窗口」的过渡。原生链路是：插件 `openFreeForm` → SystemUI `DynamicIslandController`
 * 收到 `onDynamicPluginCallback_openFreeform` → `DynamicIslandWindowAnimController.openFreeform` 拼好小窗参数和
 * 「岛 → 窗口」远程动画 → `PendingIntentSender.sendPendingIntent` 发 contentIntent。动画只认这次过渡里打开的窗口，
 * 失败只看返回码 < 0。
 * **动画按包名挑窗口**（2026-11-30 11:20 实测 `firstTarget is null`）：shell transition 路径
 * `DynamicIslandAnimationRunner.toRemoteTransition.startAnimation` 只收 `baseActivity` 包名 == `runner.packageName`
 * 的 change；runner 的包名是岛所属包（模块），拉起的却是原 Task（支付宝 / 微信）→ 一个都不收 → 走失败弹回、小窗跳出。
 * → 拉起前把这次 runner 的 `packageName` 换成原 Task 的包名（runner 每次开小窗新建，用完即弃，不用改回）。
 *
 * **上拉收回岛**：关小窗时 WM Shell（`MiuiFreeformModeAnimation`）用小窗所属包名问
 * `DynamicIslandFreeformAnimController.needDynamicIsland / needBottomCaptionReturnIsland`，回岛时再按
 * `MultiTaskingPackageUtils.getRunningTaskPackageName(task)` 找动画控制器 —— 都是原 Task 的包名，找不到我们的岛，
 * 小窗就按普通方式关掉。→ 对「从我们还挂着的岛拉出来的小窗」，这些按包名的入口一律换成岛所属的包名。
 * → 放行插件的 `openFreeForm`；SystemUI 判 `isActivity()` 时对我们的岛答 true；
 *   最后一步 `sendPendingIntent` 换成用**同一份参数** `startActivityFromRecents(原 taskId)`，结果码交回给它。
 * 这两个 SystemUI 侧方法任何一个没 hook 上，就退回上面的「复原 + 自己拉起」。
 *
 * 别人的岛、或任何一步反射失败，都照原样走。插件类加载器取法同口令岛长按。
 */
internal object PickupIslandClick {

    private const val TAG = "FP-PickupIsland"
    private const val MODULE_PACKAGE = "io.github.kotoriinsky.tsuzuri"
    private const val PLUGIN_PKG = "miui.systemui.plugin"
    private const val INJECTOR = "com.miui.systemui.plugin.PluginInstanceInjector"
    private const val FACTORY = "com.android.systemui.shared.plugins.PluginInstance\$PluginFactory"
    private const val CONTENT_VIEW = "miui.systemui.dynamicisland.window.content.DynamicIslandContentView"
    private const val BASE_VIEW = "miui.systemui.dynamicisland.window.content.DynamicIslandBaseContentView"
    private const val WINDOW_VIEW = "miui.systemui.dynamicisland.window.DynamicIslandWindowView"
    private const val COORDINATOR = "miui.systemui.dynamicisland.event.DynamicIslandEventCoordinator"
    private const val EVENT = "miui.systemui.dynamicisland.event.DynamicIslandEvent"
    private const val COLLAPSE = "$EVENT\$Collapse"
    private const val OPEN_APP_ERROR = "open_app_error"
    private const val CONTROLLER = "com.android.systemui.statusbar.notification.DynamicIslandController"
    private const val SENDER = "com.android.systemui.statusbar.notification.utils.PendingIntentSender"
    private const val OPEN_FREEFORM_CALLBACK = "onDynamicPluginCallback_openFreeform"
    private const val SHELL_ISLAND_ANIM = "com.android.wm.shell.sysui.DynamicIslandFreeformAnimController"
    private const val PACKAGE_UTILS = "com.android.wm.shell.multitasking.common.MultiTaskingPackageUtils"

    /** WM Shell 侧按「包名 + 用户」问岛的入口：第一个参数是小窗所属包名。 */
    private val SHELL_PKG_METHODS = setOf(
        "needDynamicIsland", "needBottomCaptionReturnIsland", "getDynamicIslandFreeformAnimStatus",
        "isDynamicIslandFreeformAnimRunning", "interruptFreeformToDynamicAnim", "exitFreeformNoDynamicIsland",
    )

    private val main = Handler(Looper.getMainLooper())
    private val handles = ArrayList<XposedInterface.HookHandle>(8)
    private var pluginHooked = false
    private var hookCtx: HookContext? = null

    /** 只在 `canExpandedViewSlide` 执行期间为 true（插件判定都在主线程）。 */
    @Volatile private var inSlideCheck = false

    /** 只在 SystemUI 处理我们这枚岛的 `openFreeform` 回调期间为 true（同在主线程）。 */
    @Volatile private var inNativeOpen = false

    /** 正在为这个 taskId 回岛（`onFreeFormAnimBackToIsland` 期间），取包名时答岛所属的包。 */
    @Volatile private var backTask = -1

    /** SystemUI 侧两处都 hook 上了：下拉走原生动画，插件侧不再接管。 */
    @Volatile private var nativeReady = false

    fun install(ctx: HookContext) {
        hookCtx = ctx
        hookPendingIntent(ctx)
        hookNativeFreeform(ctx)
        hookBackToIsland(ctx)
        pluginLoader(ctx.classLoader)?.let { hookPlugin(ctx, it); return }
        try {
            val m = Class.forName(FACTORY, false, ctx.classLoader).getDeclaredMethod("createClassLoader")
            ctx.module.hook(m).intercept { chain ->
                val result = chain.proceed()
                try {
                    if (!pluginHooked) pluginLoader(ctx.classLoader)?.let { hookPlugin(ctx, it) }
                } catch (_: Throwable) {
                }
                result
            }.also { handles.add(it) }
            ctx.log(Log.INFO, "[$TAG] 岛交互：插件尚未加载，等它创建类加载器")
        } catch (t: Throwable) {
            ctx.log(Log.WARN, "[$TAG] 岛交互：找不到插件加载入口，点卡片仍会藏岛、不能下拉", t)
        }
    }

    fun uninstall() {
        main.removeCallbacksAndMessages(null)
        for (h in handles) runCatching { h.unhook() }
        handles.clear()
        pluginHooked = false
        PickupIslandMarquee.reset()
        inSlideCheck = false
        inNativeOpen = false
        backTask = -1
        nativeReady = false
        hookCtx = null
    }

    private fun pluginLoader(host: ClassLoader): ClassLoader? = try {
        val map = Class.forName(INJECTOR, false, host).getDeclaredField("sClassLoaders")
            .apply { isAccessible = true }.get(null) as? Map<*, *>
        map?.get(PLUGIN_PKG) as? ClassLoader
    } catch (_: Throwable) {
        null
    }

    /** 下拉判定期间，只改我们那枚 PendingIntent 的两个答案；其余时刻、其余 PendingIntent 一律原样。 */
    private fun hookPendingIntent(ctx: HookContext) {
        try {
            val isActivity = PendingIntent::class.java.getDeclaredMethod("isActivity")
            ctx.module.hook(isActivity).intercept { chain ->
                if ((inSlideCheck || inNativeOpen) && PickupIslandPresenter.slidesIntent(chain.thisObject as? PendingIntent)) true
                else chain.proceed()
            }.also { handles.add(it) }
            val getIntent = PendingIntent::class.java.getDeclaredMethod("getIntent")
            ctx.module.hook(getIntent).intercept { chain ->
                if (inSlideCheck && PickupIslandPresenter.slidesIntent(chain.thisObject as? PendingIntent)) null
                else chain.proceed()
            }.also { handles.add(it) }
        } catch (t: Throwable) {
            ctx.log(Log.WARN, "[$TAG] 下拉：PendingIntent 方法签名对不上，不能下拉", t)
        }
    }

    /** SystemUI 侧：放行我们的岛走原生开小窗，只把最后「发 contentIntent」换成拉起原 Task。 */
    private fun hookNativeFreeform(ctx: HookContext) {
        try {
            val controller = Class.forName(CONTROLLER, false, ctx.classLoader)
            val sender = Class.forName(SENDER, false, ctx.classLoader)
            val handlerCls = Class.forName("$SENDER\$SendResultHandler", false, ctx.classLoader)
            val handleResult = handlerCls.getDeclaredMethod("handleResult", Int::class.javaPrimitiveType)
            val callback = controller.getDeclaredMethod("onDynamicPluginCallback", String::class.java, Bundle::class.java)
            val send = sender.getDeclaredMethod("sendPendingIntent", PendingIntent::class.java, Bundle::class.java, handlerCls)
            val context = sender.getDeclaredField("mContext").apply { isAccessible = true }

            val h1 = ctx.module.hook(callback).intercept { chain ->
                if (chain.getArg(0) != OPEN_FREEFORM_CALLBACK) return@intercept chain.proceed()
                val sbn = (chain.getArg(1) as? Bundle)
                    ?.let { runCatching { it.getParcelable("miui.sbn", StatusBarNotification::class.java) }.getOrNull() }
                if (!ours(sbn)) return@intercept chain.proceed()
                inNativeOpen = true
                try {
                    chain.proceed()
                } finally {
                    inNativeOpen = false
                }
            }
            val h2 = ctx.module.hook(send).intercept { chain ->
                val pi = chain.getArg(0) as? PendingIntent
                if (!PickupIslandPresenter.ownsIntent(pi)) return@intercept chain.proceed()
                val c = context.get(chain.thisObject) as Context
                PickupIslandPresenter.pkgOf(pi!!)?.let { pkg -> retargetRunner(ctx, chain.getArg(2), pkg) }
                val res = PickupIslandPresenter.openWithOptions(c, pi, chain.getArg(1) as? Bundle)
                ctx.log(Log.INFO, "[$TAG] 下拉：原生小窗动画拉起原 Task res=$res")
                runCatching { chain.getArg(2)?.let { handleResult.invoke(it, res) } }
                    .onFailure { ctx.log(Log.WARN, "[$TAG] 下拉：回报结果失败", it) }
                // 原 Task 不在了：动画按失败收回岛，再照点卡片的路子打开
                if (res < 0) main.post { PickupIslandPresenter.openFallback(c, pi) }
                0
            }
            handles.add(h1)
            handles.add(h2)
            nativeReady = true
            ctx.log(Log.INFO, "[$TAG] 下拉：走原生小窗动画 hooked=2")
        } catch (t: Throwable) {
            nativeReady = false
            ctx.log(Log.WARN, "[$TAG] 下拉：SystemUI 侧签名对不上，退回自己拉起", t)
        }
    }

    /** WM Shell 侧：从我们的岛拉出来的小窗，关闭时按岛所属的包名去找岛，才能收回岛里。 */
    private fun hookBackToIsland(ctx: HookContext) {
        var n = 0
        try {
            val shell = Class.forName(SHELL_ISLAND_ANIM, false, ctx.classLoader)
            for (m in shell.declaredMethods) {
                if (m.name !in SHELL_PKG_METHODS || m.parameterTypes.firstOrNull() != String::class.java) continue
                ctx.module.hook(m).intercept { chain ->
                    val pkg = chain.getArg(0) as? String
                    if (!PickupIslandPresenter.aliasesPkg(pkg)) return@intercept chain.proceed()
                    val args = chain.args.toTypedArray()
                    args[0] = MODULE_PACKAGE
                    chain.proceed(args)
                }.also { handles.add(it); n++ }
            }
            val back = shell.declaredMethods.first { it.name == "onFreeFormAnimBackToIsland" }
            ctx.module.hook(back).intercept { chain ->
                val taskId = runCatching {
                    val info = chain.getArg(0) ?: return@runCatching -1
                    val ti = info.javaClass.getMethod("getTaskInfo").invoke(info) as? android.app.TaskInfo
                    ti?.taskId ?: -1
                }.getOrDefault(-1)
                if (taskId < 0 || !PickupIslandPresenter.aliasesTask(taskId)) return@intercept chain.proceed()
                ctx.log(Log.INFO, "[$TAG] 上拉：小窗收回取码岛 task=$taskId")
                backTask = taskId
                try {
                    chain.proceed()
                } finally {
                    backTask = -1
                }
            }.also { handles.add(it); n++ }
            val utils = Class.forName(PACKAGE_UTILS, false, ctx.classLoader)
            val pkgOf = utils.getDeclaredMethod("getRunningTaskPackageName", android.app.ActivityManager.RunningTaskInfo::class.java)
            ctx.module.hook(pkgOf).intercept { chain ->
                val t = backTask
                if (t >= 0 && (chain.getArg(0) as? android.app.TaskInfo)?.taskId == t) MODULE_PACKAGE else chain.proceed()
            }.also { handles.add(it); n++ }
            ctx.log(Log.INFO, "[$TAG] 上拉：收回岛已装上 hooked=$n")
        } catch (t: Throwable) {
            ctx.log(Log.WARN, "[$TAG] 上拉：WM Shell 签名对不上（已装 $n 个），小窗按普通方式关闭", t)
        }
    }

    /** 结果回调（`DynamicIslandWindowAnimController` 的匿名类）→ 控制器 → 本次 runner，把它认的包名换成原 Task 的。 */
    private fun retargetRunner(ctx: HookContext, handler: Any?, pkg: String) {
        try {
            handler ?: return
            val controller = handler.javaClass.getDeclaredField("this\$0").apply { isAccessible = true }.get(handler) ?: return
            val runner = controller.javaClass.getDeclaredField("dynamicIslandFreeformAnimationRunner")
                .apply { isAccessible = true }.get(controller) ?: return
            val field = runner.javaClass.getDeclaredField("packageName").apply { isAccessible = true }
            val before = field.get(runner)
            field.set(runner, pkg)
            ctx.log(Log.INFO, "[$TAG] 下拉：动画改认 $before → $pkg")
        } catch (t: Throwable) {
            ctx.log(Log.WARN, "[$TAG] 下拉：改不了动画认的包名，会退回弹回动画", t)
        }
    }

    private fun hookPlugin(ctx: HookContext, plugin: ClassLoader) {
        if (pluginHooked) return
        // 长码滚动单独装：签名对不上只影响滚动，不连累下面的点卡片 / 下拉
        PickupIslandMarquee.install(ctx, plugin, handles)
        var n = 0
        try {
            val view = Class.forName(CONTENT_VIEW, false, plugin)
            val base = Class.forName(BASE_VIEW, false, plugin)
            val coordinatorCls = Class.forName(COORDINATOR, false, plugin)
            val windowCls = Class.forName(WINDOW_VIEW, false, plugin)
            val getCoordinator = base.getDeclaredMethod("getDynamicIslandEventCoordinator")
            val setUserExpanded = coordinatorCls.getDeclaredMethod("setUserExpanded", Boolean::class.javaPrimitiveType)
            val dispatch = coordinatorCls.getDeclaredMethod("dispatchEvent", Class.forName(EVENT, false, plugin), view)
            val collapseEvent = Class.forName(COLLAPSE, false, plugin).getDeclaredField("INSTANCE").get(null)

            // 点卡片
            ctx.module.hook(view.getDeclaredMethod("handleOpenApp", StatusBarNotification::class.java)).intercept { chain ->
                val sbn = chain.getArg(0) as? StatusBarNotification
                if (!ours(sbn)) return@intercept chain.proceed()
                try {
                    val coordinator = getCoordinator.invoke(chain.thisObject) ?: return@intercept chain.proceed()
                    setUserExpanded.invoke(coordinator, false)
                    dispatch.invoke(coordinator, collapseEvent, null)
                    sbn!!.notification.contentIntent?.send()
                    ctx.log(Log.INFO, "[$TAG] 点卡片：岛收回大岛，不进应用态 id=${sbn.id}")
                    null
                } catch (t: Throwable) {
                    ctx.log(Log.WARN, "[$TAG] 点卡片：收岛失败，照原样打开", t)
                    chain.proceed()
                }
            }.also { handles.add(it); n++ }

            // 下拉：判定
            ctx.module.hook(base.getDeclaredMethod("canExpandedViewSlide", view)).intercept { chain ->
                inSlideCheck = true
                try {
                    chain.proceed()
                } finally {
                    inSlideCheck = false
                }
            }.also { handles.add(it); n++ }

            // 下拉：松手
            val getWindowView = coordinatorCls.getDeclaredMethod("getWindowView")
            val setEnterMiniWindow = coordinatorCls.getDeclaredMethod("setEnterMiniWindow", Boolean::class.javaPrimitiveType)
            val requestHasIsland = windowCls.getDeclaredMethod("requestHasIsland", String::class.java)
            val cancelTracking = windowCls.getDeclaredMethod("cancelExpandViewTrackingAnim", view)
            val closeEnd = windowCls.getDeclaredMethod("updateViewStateWhenCloseEnd", view, Boolean::class.javaPrimitiveType, String::class.java)
            val collapse = windowCls.getDeclaredMethod("collapse", String::class.java)
            ctx.module.hook(coordinatorCls.getDeclaredMethod("openFreeForm", Bundle::class.java)).intercept { chain ->
                val sbn = (chain.getArg(0) as? Bundle)
                    ?.let { runCatching { it.getParcelable("miui.sbn", StatusBarNotification::class.java) }.getOrNull() }
                if (!ours(sbn) || nativeReady) return@intercept chain.proceed()
                val coordinator = chain.thisObject
                main.post {
                    restoreAfterDrop(coordinator, getWindowView, setEnterMiniWindow, requestHasIsland, cancelTracking, closeEnd, collapse)
                    runCatching { sbn!!.notification.contentIntent?.send() }
                        .onFailure { ctx.log(Log.WARN, "[$TAG] 下拉：回原 Task 失败", it) }
                }
                ctx.log(Log.INFO, "[$TAG] 下拉：接管开小窗 id=${sbn!!.id}")
                null
            }.also { handles.add(it); n++ }

            pluginHooked = true
            ctx.log(Log.INFO, "[$TAG] 岛交互已装上：handleOpenApp / canExpandedViewSlide / openFreeForm hooked=$n")
        } catch (t: Throwable) {
            ctx.log(Log.WARN, "[$TAG] 岛交互：插件签名对不上（已装 $n 个），其余照原样", t)
            pluginHooked = n > 0
        }
    }

    /** 同插件 `BaseViewAction.performOpenError(isFreeform = true, collapse = true)`：假视图弹回、岛收起。 */
    private fun restoreAfterDrop(
        coordinator: Any?,
        getWindowView: Method,
        setEnterMiniWindow: Method,
        requestHasIsland: Method,
        cancelTracking: Method,
        closeEnd: Method,
        collapse: Method,
    ) {
        try {
            val window = getWindowView.invoke(coordinator) ?: return
            val views = requestHasIsland.invoke(window, MODULE_PACKAGE) as? List<*>
            for (v in views.orEmpty()) {
                if (v == null) continue
                cancelTracking.invoke(window, v)
                closeEnd.invoke(window, v, true, OPEN_APP_ERROR)
            }
            setEnterMiniWindow.invoke(coordinator, false)
            collapse.invoke(window, "open error")
            hookCtx?.log(Log.INFO, "[$TAG] 下拉：岛已复原 views=${views?.size ?: 0}")
        } catch (t: Throwable) {
            hookCtx?.log(Log.WARN, "[$TAG] 下拉：复原岛失败", t)
        }
    }

    private fun ours(sbn: StatusBarNotification?): Boolean =
        sbn != null && sbn.packageName == "com.android.systemui" &&
            PickupIslandPresenter.owns(sbn.id) &&
            runCatching { HookRegistry.prefs().isEnabled(PickupIslandTrigger.key) }.getOrDefault(false)
}
