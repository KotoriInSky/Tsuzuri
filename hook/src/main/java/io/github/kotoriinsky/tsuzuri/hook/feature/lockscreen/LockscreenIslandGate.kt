package io.github.kotoriinsky.tsuzuri.hook.feature.lockscreen

import android.os.SystemClock
import android.util.Log
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.libxposed.api.XposedInterface.HookHandle
import java.lang.reflect.Method

/**
 * 锁屏时把系统的「一次性提示岛」也收起来，锁屏顶部不再冒岛。
 *
 * 系统本来就会在锁屏时藏岛：插件的 `DynamicIslandWindowStateExtKt.isTempHiddenExt(state, property)` 按岛的
 * `islandProperty` 判断，普通岛（非 0）锁屏一律「临时隐藏」，唯独 0（几秒就走的系统提示）亮屏时永远不藏 ——
 * 锁屏上漏出来的就是它们。这里只在锁屏时把 0 当普通岛问一遍，其余全由系统自己的状态机处理：
 * 藏起、超时删除、解锁恢复都走原路，不碰窗口可见性（直接改 View 会被系统随后的 `setVisibility` 盖回去）。
 *
 * 「是否锁屏」也读插件自己的 `screenLocked`，与它派发隐藏 / 恢复事件的时刻一致。
 * 插件由 SystemUI 运行时加载，取类加载器的办法同口令岛长按。
 */
internal object LockscreenIslandGate {

    private const val TAG = "FP-NowBar"
    private const val PLUGIN_PKG = "miui.systemui.plugin"
    private const val INJECTOR = "com.miui.systemui.plugin.PluginInstanceInjector"
    private const val FACTORY = "com.android.systemui.shared.plugins.PluginInstance\$PluginFactory"
    private const val WINDOW_STATE = "miui.systemui.dynamicisland.window.DynamicIslandWindowState"
    private const val WINDOW_STATE_EXT = "miui.systemui.dynamicisland.window.ext.DynamicIslandWindowStateExtKt"

    /** `islandProperty`：0 = 一次性系统提示（锁屏豁免），1 = 普通岛。 */
    private const val PROPERTY_ONCE = 0
    private const val PROPERTY_NORMAL = 1
    private const val LOG_INTERVAL_MS = 5_000L

    private val handles = ArrayList<HookHandle>(2)
    private var lastLogAt = 0L

    /** 已接进系统的判断。没接上时由调用方退回直接藏窗口。 */
    @Volatile var ready = false
        private set

    /** [active]：此刻开关是否要求锁屏藏岛。只在遇到一次性岛时才会问。 */
    fun install(ctx: HookContext, active: () -> Boolean) {
        pluginLoader(ctx.classLoader)?.let { hookPlugin(ctx, it, active); return }
        try {
            val create = Class.forName(FACTORY, false, ctx.classLoader).getDeclaredMethod("createClassLoader")
            ctx.module.hook(create).intercept { chain ->
                val result = chain.proceed()
                try {
                    if (!ready) pluginLoader(ctx.classLoader)?.let { hookPlugin(ctx, it, active) }
                } catch (_: Throwable) {
                }
                result
            }.also { handles.add(it) }
            ctx.log(Log.INFO, "[$TAG] 锁屏藏岛：插件尚未加载，等它创建类加载器")
        } catch (t: Throwable) {
            ctx.log(Log.WARN, "[$TAG] 锁屏藏岛：找不到插件加载入口，退回直接藏窗口", t)
        }
    }

    fun uninstall() {
        for (h in handles) runCatching { h.unhook() }
        handles.clear()
        ready = false
        lastLogAt = 0L
    }

    private fun pluginLoader(host: ClassLoader): ClassLoader? = try {
        val map = Class.forName(INJECTOR, false, host).getDeclaredField("sClassLoaders")
            .apply { isAccessible = true }.get(null) as? Map<*, *>
        map?.get(PLUGIN_PKG) as? ClassLoader
    } catch (_: Throwable) {
        null
    }

    private fun hookPlugin(ctx: HookContext, plugin: ClassLoader, active: () -> Boolean) {
        if (ready) return
        try {
            val state = Class.forName(WINDOW_STATE, false, plugin)
            val integer = Int::class.javaObjectType
            val isTempHidden = Class.forName(WINDOW_STATE_EXT, false, plugin)
                .getDeclaredMethod("isTempHiddenExt", state, integer)
            val screenLocked = state.getMethod("getScreenLocked")
            val flowValue = screenLocked.returnType.getMethod("getValue").apply { isAccessible = true }

            ctx.module.hook(isTempHidden).intercept { chain ->
                if (chain.getArg(1) as? Int != PROPERTY_ONCE) return@intercept chain.proceed()
                val hide = try {
                    active() && isLocked(chain.getArg(0), screenLocked, flowValue)
                } catch (_: Throwable) {
                    false // SystemUI 的动画判定路径上不允许异常逃逸，问不出来就按系统原样
                }
                if (!hide) return@intercept chain.proceed()
                logHidden(ctx)
                chain.proceed(arrayOf(chain.getArg(0), PROPERTY_NORMAL))
            }.also { handles.add(it) }
            // 只有这一层转发，太短可能被内联进各处调用方，绕过上面的 hook
            runCatching { ctx.module.deoptimize(state.getDeclaredMethod("isTempHidden", integer)) }
            ready = true
            ctx.log(Log.INFO, "[$TAG] 锁屏藏岛：已接进系统判断 hooked=1")
        } catch (t: Throwable) {
            ctx.log(Log.WARN, "[$TAG] 锁屏藏岛：插件签名对不上，退回直接藏窗口", t)
        }
    }

    private fun isLocked(state: Any?, screenLocked: Method, flowValue: Method): Boolean =
        state != null && flowValue.invoke(screenLocked.invoke(state)) == true

    /** 一次动画会反复问，隔几秒记一条就够排障。 */
    private fun logHidden(ctx: HookContext) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastLogAt < LOG_INTERVAL_MS && lastLogAt != 0L) return
        lastLogAt = now
        ctx.log(Log.INFO, "[$TAG] 锁屏藏岛：收起一枚一次性提示岛")
    }
}
