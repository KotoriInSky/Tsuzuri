package io.github.kotoriinsky.tsuzuri.hook.feature.pickupisland

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import io.github.kotoriinsky.tsuzuri.hook.HookContext

/**
 * 自动识别的触发源：「别的 Task 到了前台」= 用户刚离开上一个 Task（docs/104）。
 *
 * 为什么不用快照回调：A17 把 `onTaskSnapshotChanged` 从 `ITaskStackListener` 挪到了独立的
 * `ITaskSnapshotManager.registerTaskSnapshotListener(ITaskSnapshotListener)`（services `SnapshotController`），
 * 注册要真 Binder，动态代理给不出；SystemUI 自己那个 `TaskSnapshotListenerImpl` 也没注册。
 *
 * 所以挂在 SystemUI 已经注册好的 `TaskStackChangeListeners.INSTANCE` 上（它自己是真 Binder），
 * 我们只加一个 `TaskStackChangeListener` —— 那是 Java 接口，可以动态代理；回调在主线程。
 */
internal object PickupIslandAuto {

    private const val TAG = "FP-PickupIsland"
    private const val LISTENERS = "com.android.systemui.shared.system.TaskStackChangeListeners"
    private const val LISTENER = "com.android.systemui.shared.system.TaskStackChangeListener"

    private var proxy: Any? = null
    private var instance: Any? = null
    private var lastFront: Int = -1

    /** 当前在前台的 taskId（以 `onTaskMovedToFront` 为准，回桌面也会更新）；没注册时 -1。 */
    fun front(): Int = lastFront

    /** [onLeave]：(离开的 taskId, 新到前台的 Task)。 */
    fun start(ctx: HookContext, context: Context, onLeave: (Int, ActivityManager.RunningTaskInfo) -> Unit) {
        if (proxy != null) return
        try {
            val listenersCls = Class.forName(LISTENERS, false, ctx.classLoader)
            val listenerCls = Class.forName(LISTENER, false, ctx.classLoader)
            val inst = listenersCls.getField("INSTANCE").get(null)
            lastFront = runCatching {
                @Suppress("DEPRECATION")
                context.getSystemService(ActivityManager::class.java).getRunningTasks(1).firstOrNull()?.taskId
            }.getOrNull() ?: -1
            val p = java.lang.reflect.Proxy.newProxyInstance(listenerCls.classLoader, arrayOf(listenerCls)) { self, method, args ->
                when (method.name) {
                    "onTaskMovedToFront" -> {
                        val info = args?.firstOrNull() as? ActivityManager.RunningTaskInfo
                        if (info != null) {
                            try {
                                val prev = lastFront
                                lastFront = info.taskId
                                if (prev >= 0 && prev != info.taskId) onLeave(prev, info)
                            } catch (t: Throwable) {
                                ctx.log(Log.WARN, "[$TAG] 自动识别：处理切换失败", t)
                            }
                        }
                        null
                    }
                    "hashCode" -> System.identityHashCode(self)
                    "equals" -> self === args?.firstOrNull()
                    "toString" -> "PickupIslandAuto\$Listener"
                    else -> null
                }
            }
            listenersCls.getMethod("registerTaskStackListener", listenerCls).invoke(inst, p)
            proxy = p
            instance = inst
            ctx.log(Log.INFO, "[$TAG] 自动识别：Task 切换监听已注册 monitor=true front=$lastFront")
        } catch (t: Throwable) {
            ctx.log(Log.WARN, "[$TAG] 自动识别：注册 Task 切换监听失败，只剩手动", t)
        }
    }

    fun stop(ctx: HookContext?) {
        val p = proxy ?: return
        val inst = instance
        proxy = null
        instance = null
        lastFront = -1
        runCatching {
            val listenersCls = Class.forName(LISTENERS, false, ctx?.classLoader ?: p.javaClass.classLoader)
            val listenerCls = Class.forName(LISTENER, false, listenersCls.classLoader)
            listenersCls.getMethod("unregisterTaskStackListener", listenerCls).invoke(inst, p)
        }
    }
}
