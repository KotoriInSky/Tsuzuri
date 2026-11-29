package io.github.kotoriinsky.tsuzuri.hook.feature.pickupisland

import android.service.notification.StatusBarNotification
import android.util.Log
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.libxposed.api.XposedInterface

/**
 * 点取码岛的展开卡片：岛收回大岛，不进「应用态」。
 *
 * 现象（2026-11-29 20:45 实测）：点卡片后岛消失、通知还在。日志是
 * `onDynamicPluginCallback_openApp` → `EnterApp` → `[Expanded] -> [AppExpanded]`，之后再没有退出事件。
 * 原因：插件 `DynamicIslandContentView.handleOpenApp` 一律把岛切进应用态，等「岛所属 App」
 * （`miui.targetPkg` = 模块包名）的关窗动画再放出来 —— 但我们拉起的是原 Task，Tsuzuri 根本没开，
 * 退出事件永远不来，岛就一直藏着。
 *
 * 做法：只对我们自己的取码岛，把 `handleOpenApp` 换成插件自己在「屏幕固定」时走的那条分支
 * （`setUserExpanded(false)` + `Collapse` 事件，见 `onIslandClick`），再自己发 contentIntent
 * （[PickupIslandPresenter.ACTION_OPEN] → 回原 Task）。别人的岛、或任何一步反射失败，都照原样走。
 *
 * 这个类在 MIUISystemUIPlugin 里，SystemUI 主 classpath 没有；拿插件类加载器的方式同口令岛长按。
 */
internal object PickupIslandClick {

    private const val TAG = "FP-PickupIsland"
    private const val PLUGIN_PKG = "miui.systemui.plugin"
    private const val INJECTOR = "com.miui.systemui.plugin.PluginInstanceInjector"
    private const val FACTORY = "com.android.systemui.shared.plugins.PluginInstance\$PluginFactory"
    private const val CONTENT_VIEW = "miui.systemui.dynamicisland.window.content.DynamicIslandContentView"
    private const val BASE_VIEW = "miui.systemui.dynamicisland.window.content.DynamicIslandBaseContentView"
    private const val COORDINATOR = "miui.systemui.dynamicisland.event.DynamicIslandEventCoordinator"
    private const val EVENT = "miui.systemui.dynamicisland.event.DynamicIslandEvent"
    private const val COLLAPSE = "$EVENT\$Collapse"

    private val handles = ArrayList<XposedInterface.HookHandle>(2)
    private var hooked = false
    private var hookCtx: HookContext? = null

    fun install(ctx: HookContext) {
        hookCtx = ctx
        pluginLoader(ctx.classLoader)?.let { hookOpenApp(ctx, it); return }
        try {
            val m = Class.forName(FACTORY, false, ctx.classLoader).getDeclaredMethod("createClassLoader")
            ctx.module.hook(m).intercept { chain ->
                val result = chain.proceed()
                try {
                    if (!hooked) pluginLoader(ctx.classLoader)?.let { hookOpenApp(ctx, it) }
                } catch (_: Throwable) {
                }
                result
            }.also { handles.add(it) }
            ctx.log(Log.INFO, "[$TAG] 点卡片：插件尚未加载，等它创建类加载器")
        } catch (t: Throwable) {
            ctx.log(Log.WARN, "[$TAG] 点卡片：找不到插件加载入口，点卡片仍会藏岛", t)
        }
    }

    fun uninstall() {
        for (h in handles) runCatching { h.unhook() }
        handles.clear()
        hooked = false
        hookCtx = null
    }

    private fun pluginLoader(host: ClassLoader): ClassLoader? = try {
        val map = Class.forName(INJECTOR, false, host).getDeclaredField("sClassLoaders")
            .apply { isAccessible = true }.get(null) as? Map<*, *>
        map?.get(PLUGIN_PKG) as? ClassLoader
    } catch (_: Throwable) {
        null
    }

    private fun hookOpenApp(ctx: HookContext, plugin: ClassLoader) {
        if (hooked) return
        try {
            val view = Class.forName(CONTENT_VIEW, false, plugin)
            val openApp = view.getDeclaredMethod("handleOpenApp", StatusBarNotification::class.java)
            val getCoordinator = Class.forName(BASE_VIEW, false, plugin).getDeclaredMethod("getDynamicIslandEventCoordinator")
            val coordinatorCls = Class.forName(COORDINATOR, false, plugin)
            val eventCls = Class.forName(EVENT, false, plugin)
            val setUserExpanded = coordinatorCls.getDeclaredMethod("setUserExpanded", Boolean::class.javaPrimitiveType)
            val dispatch = coordinatorCls.getDeclaredMethod("dispatchEvent", eventCls, view)
            val collapse = Class.forName(COLLAPSE, false, plugin).getDeclaredField("INSTANCE").get(null)
            ctx.module.hook(openApp).intercept { chain ->
                val sbn = chain.getArg(0) as? StatusBarNotification
                if (!ours(sbn)) return@intercept chain.proceed()
                try {
                    val coordinator = getCoordinator.invoke(chain.thisObject)
                        ?: return@intercept chain.proceed()
                    setUserExpanded.invoke(coordinator, false)
                    dispatch.invoke(coordinator, collapse, null)
                    sbn!!.notification.contentIntent?.send()
                    ctx.log(Log.INFO, "[$TAG] 点卡片：岛收回大岛，不进应用态 id=${sbn.id}")
                    null
                } catch (t: Throwable) {
                    ctx.log(Log.WARN, "[$TAG] 点卡片：收岛失败，照原样打开", t)
                    chain.proceed()
                }
            }.also { handles.add(it) }
            hooked = true
            ctx.log(Log.INFO, "[$TAG] 点卡片已装上：$CONTENT_VIEW#handleOpenApp hooked=1")
        } catch (t: Throwable) {
            ctx.log(Log.WARN, "[$TAG] 点卡片：插件签名对不上，点卡片仍会藏岛", t)
        }
    }

    private fun ours(sbn: StatusBarNotification?): Boolean =
        sbn != null && sbn.packageName == "com.android.systemui" &&
            PickupIslandPresenter.owns(sbn.id) &&
            runCatching { HookRegistry.prefs().isEnabled(PickupIslandTrigger.key) }.getOrDefault(false)
}
