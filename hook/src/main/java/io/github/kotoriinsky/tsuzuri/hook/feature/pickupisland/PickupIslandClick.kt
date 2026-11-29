package io.github.kotoriinsky.tsuzuri.hook.feature.pickupisland

import android.app.PendingIntent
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

    private val main = Handler(Looper.getMainLooper())
    private val handles = ArrayList<XposedInterface.HookHandle>(8)
    private var pluginHooked = false
    private var hookCtx: HookContext? = null

    /** 只在 `canExpandedViewSlide` 执行期间为 true（插件判定都在主线程）。 */
    @Volatile private var inSlideCheck = false

    fun install(ctx: HookContext) {
        hookCtx = ctx
        hookPendingIntent(ctx)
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
        inSlideCheck = false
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
                if (inSlideCheck && PickupIslandPresenter.ownsIntent(chain.thisObject as? PendingIntent)) true
                else chain.proceed()
            }.also { handles.add(it) }
            val getIntent = PendingIntent::class.java.getDeclaredMethod("getIntent")
            ctx.module.hook(getIntent).intercept { chain ->
                if (inSlideCheck && PickupIslandPresenter.ownsIntent(chain.thisObject as? PendingIntent)) null
                else chain.proceed()
            }.also { handles.add(it) }
        } catch (t: Throwable) {
            ctx.log(Log.WARN, "[$TAG] 下拉：PendingIntent 方法签名对不上，不能下拉", t)
        }
    }

    private fun hookPlugin(ctx: HookContext, plugin: ClassLoader) {
        if (pluginHooked) return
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
                if (!ours(sbn)) return@intercept chain.proceed()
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
