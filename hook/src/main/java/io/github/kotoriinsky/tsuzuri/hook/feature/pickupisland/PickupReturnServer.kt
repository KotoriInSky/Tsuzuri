package io.github.kotoriinsky.tsuzuri.hook.feature.pickupisland

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.PickupReturn
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * 取码岛回源的 system_server 一半（docs/103 §11.1）：记下原页、原 Task 没了时回去。
 *
 * **为什么在 system_server**：SystemUI 拿到的 `TaskInfo.baseIntent` 不带参数，而回到小程序要的正是参数
 * （微信 `key_appbrand_init_config`、支付宝 `appId`）。这里直接读 `ActivityRecord.intent`。
 *
 * 三个广播（[PickupReturn]，发送方须持 [PickupReturn.SENDER_PERMISSION]，SystemUI 有、普通 App 没有）：
 *  - [PickupReturn.ACTION_RECORD]：岛挂上 / 原地更新时，记下该 Task 顶层页 Intent 的副本（只放内存，最多 [PickupReturn.MAX_RECORDS] 个）；
 *  - [PickupReturn.ACTION_REPLAY]（有序）：按 [PickupReturn.route] 重放或走支付宝 Scheme，结果码回给 SystemUI；
 *  - [PickupReturn.ACTION_FORGET]：岛撤了，丢掉记录。
 *
 * 重放以系统身份 `startActivityAsUser`，去掉授权类 / 「从历史拉起」类 flag，加 `NEW_TASK`；
 * 带上 SystemUI 给的 `ActivityOptions`（小窗），失败再不带重试。日志只记组件与选路，不记参数值。
 */
internal object PickupReturnServer : Feature(Catalog.require(Catalog.PICKUP_ISLAND)) {

    private const val TAG = "FP-PickupIsland"

    override val installId: String get() = "pickup_island:return"

    override fun supportsProcess(processName: String, isSystemServer: Boolean) = isSystemServer

    private var hookCtx: HookContext? = null
    private var context: Context? = null
    private var receiver: BroadcastReceiver? = null

    /** taskId → 顶层页 Intent 副本；按记录顺序，超了丢最早的。只在主线程读写。 */
    private val records = LinkedHashMap<Int, Intent>()

    private class Members(
        val atm: Any,
        val lock: Any,
        val root: Any,
        val anyTaskForId: Method,
        val forAllActivities: Method,
        val arIntent: Field,
        val arFinishing: Field?,
    )

    private var members: Members? = null

    override fun install(ctx: HookContext): InstallReport {
        val c = systemContext() ?: return InstallReport(0, notes = listOf("no_context"))
        val m = runCatching { resolve() }
            .onFailure { ctx.log(Log.WARN, "[$TAG] 回源：system_server 侧反射失败，只能回原 Task / 凭证页", it) }
            .getOrNull() ?: return InstallReport(0, missing = listOf("ActivityTaskManagerService/RootWindowContainer#anyTaskForId"))
        hookCtx = ctx
        context = c
        members = m
        val r = object : BroadcastReceiver() {
            override fun onReceive(rc: Context, intent: Intent) {
                try {
                    if (!HookRegistry.prefs().isEnabled(key)) return
                    val task = intent.getIntExtra(PickupReturn.EXTRA_TASK, -1)
                    if (task < 0) return
                    when (intent.action) {
                        PickupReturn.ACTION_RECORD -> record(task)
                        PickupReturn.ACTION_FORGET -> records.remove(task)
                        PickupReturn.ACTION_REPLAY -> if (isOrderedBroadcast) {
                            resultCode = replay(c, task, intent.getBundleExtra(PickupReturn.EXTRA_OPTIONS))
                        }
                    }
                } catch (t: Throwable) {
                    // system_server 里逃出去的异常 = 整机重启
                    ctx.log(Log.WARN, "[$TAG] 回源：处理 ${intent.action} 失败", t)
                }
            }
        }
        val f = IntentFilter().apply {
            addAction(PickupReturn.ACTION_RECORD)
            addAction(PickupReturn.ACTION_REPLAY)
            addAction(PickupReturn.ACTION_FORGET)
        }
        return try {
            c.registerReceiver(r, f, PickupReturn.SENDER_PERMISSION, Handler(Looper.getMainLooper()), Context.RECEIVER_EXPORTED)
            receiver = r
            ctx.log(Log.INFO, "[$TAG] 回源：system_server 侧已挂上 hooked=1")
            InstallReport(hooked = 1)
        } catch (t: Throwable) {
            ctx.log(Log.WARN, "[$TAG] 回源：注册接收器失败", t)
            InstallReport(0, listOf("receiver ${PickupReturn.ACTION_RECORD}"))
        }
    }

    private fun systemContext(): Context? {
        val at = runCatching { Class.forName("android.app.ActivityThread") }.getOrNull() ?: return null
        runCatching { at.getMethod("currentApplication").invoke(null) as? Context }.getOrNull()?.let { return it }
        return runCatching { at.getMethod("getSystemContext").invoke(null) as? Context }.getOrNull()
    }

    /** 同进程里 `ServiceManager.getService("activity_task")` 拿到的就是 ATMS 本体。 */
    private fun resolve(): Members {
        val atm = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "activity_task") ?: error("activity_task 为 null")
        val lock = runCatching { field(atm.javaClass, "mGlobalLock").get(atm) }.getOrNull() ?: atm
        val root = field(atm.javaClass, "mRootWindowContainer").get(atm) ?: error("mRootWindowContainer 为 null")
        val anyTask = methods(root.javaClass)
            .filter { it.name == "anyTaskForId" && it.parameterTypes.firstOrNull() == Int::class.javaPrimitiveType }
            .minByOrNull { it.parameterTypes.size } ?: error("没有 anyTaskForId(int…)")
        val taskCls = Class.forName("com.android.server.wm.Task", false, root.javaClass.classLoader)
        val forAll = methods(taskCls).first {
            it.name == "forAllActivities" && it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == java.util.function.Consumer::class.java
        }
        val arCls = Class.forName("com.android.server.wm.ActivityRecord", false, root.javaClass.classLoader)
        return Members(
            atm, lock, root, anyTask, forAll,
            field(arCls, "intent"),
            runCatching { field(arCls, "finishing") }.getOrNull(),
        )
    }

    /** 该 Task 从顶往下第一个没在 finish 的页的 Intent 副本；Task 不在返回 null。 */
    private fun topIntent(m: Members, taskId: Int): Intent? = synchronized(m.lock) {
        val args = m.anyTaskForId.parameterTypes.mapIndexed<Class<*>, Any?> { i, t ->
            when {
                i == 0 -> taskId
                t == Int::class.javaPrimitiveType -> 0
                t == Boolean::class.javaPrimitiveType -> false
                else -> null
            }
        }
        val task = m.anyTaskForId.invoke(m.root, *args.toTypedArray()) ?: return null
        var top: Intent? = null
        // forAllActivities(Consumer) 从顶到底
        m.forAllActivities.invoke(
            task,
            java.util.function.Consumer<Any> { ar ->
                if (top == null && m.arFinishing?.getBoolean(ar) != true) {
                    (m.arIntent.get(ar) as? Intent)?.let { top = Intent(it) }
                }
            },
        )
        top
    }

    private fun record(taskId: Int) {
        val m = members ?: return
        val top = topIntent(m, taskId)
        if (top == null) {
            hookCtx?.log(Log.INFO, "[$TAG] 回源：task=$taskId 已不在，没记")
            return
        }
        records.remove(taskId)
        records[taskId] = top
        while (records.size > PickupReturn.MAX_RECORDS) records.remove(records.keys.first())
        hookCtx?.log(Log.INFO, "[$TAG] 回源：记下 task=$taskId ${top.component?.flattenToShortString()} → ${routeOf(top)}")
    }

    private fun routeOf(i: Intent): PickupReturn.Route =
        PickupReturn.route(i.component?.packageName, i.component?.className, appIdOf(i))

    private fun appIdOf(i: Intent): String? = runCatching { i.getStringExtra("appId") ?: i.getStringExtra("app_id") }.getOrNull()

    private fun replay(c: Context, taskId: Int, options: Bundle?): Int {
        val saved = records[taskId] ?: return PickupReturn.RESULT_NONE.also {
            hookCtx?.log(Log.INFO, "[$TAG] 回源：task=$taskId 没有记录")
        }
        return when (routeOf(saved)) {
            PickupReturn.Route.NONE -> PickupReturn.RESULT_NONE
            PickupReturn.Route.ALIPAY_SCHEME -> {
                val appId = PickupReturn.alipayAppId(appIdOf(saved)) ?: return PickupReturn.RESULT_NONE
                val view = Intent(Intent.ACTION_VIEW, Uri.parse(PickupReturn.alipayUri(appId)))
                    .setPackage(PickupReturn.ALIPAY_PACKAGE)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (start(c, view, options)) {
                    hookCtx?.log(Log.INFO, "[$TAG] 回源：task=$taskId 支付宝小程序 appId=$appId")
                    PickupReturn.RESULT_ALIPAY
                } else {
                    PickupReturn.RESULT_NONE
                }
            }
            PickupReturn.Route.REPLAY -> {
                val i = Intent(saved).apply {
                    flags = (flags and STRIP_FLAGS.inv()) or Intent.FLAG_ACTIVITY_NEW_TASK
                }
                if (start(c, i, options)) {
                    hookCtx?.log(Log.INFO, "[$TAG] 回源：task=$taskId 重放 ${i.component?.flattenToShortString()}")
                    PickupReturn.RESULT_REPLAYED
                } else {
                    PickupReturn.RESULT_NONE
                }
            }
        }
    }

    private val STRIP_FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION or
        Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY or Intent.FLAG_ACTIVITY_BROUGHT_TO_FRONT

    /** 先带小窗参数，失败再不带。`startActivityAsUser` 是隐藏接口，反射调。 */
    private fun start(c: Context, i: Intent, options: Bundle?): Boolean {
        val user = runCatching { UserHandle::class.java.getField("CURRENT").get(null) as UserHandle }.getOrNull() ?: return false
        val m = runCatching {
            Context::class.java.getMethod("startActivityAsUser", Intent::class.java, Bundle::class.java, UserHandle::class.java)
        }.getOrNull() ?: return false
        val attempts: List<Bundle?> = if (options != null) listOf(options, null) else listOf(null)
        for (o in attempts) {
            val ok = runCatching { m.invoke(c, i, o, user) }
                .onFailure { hookCtx?.log(Log.WARN, "[$TAG] 回源：拉起 ${i.component?.flattenToShortString() ?: i.data?.scheme} 失败 options=${o != null}", it) }
                .isSuccess
            if (ok) return true
        }
        return false
    }

    private fun methods(cls: Class<*>): List<Method> {
        val out = ArrayList<Method>()
        var c: Class<*>? = cls
        while (c != null) {
            c.declaredMethods.forEach { it.isAccessible = true; out += it }
            c = c.superclass
        }
        return out
    }

    private fun field(cls: Class<*>, name: String): Field {
        var c: Class<*>? = cls
        while (c != null) {
            runCatching { return c!!.getDeclaredField(name).apply { isAccessible = true } }
            c = c.superclass
        }
        throw NoSuchFieldException(name)
    }

    override fun uninstall() {
        receiver?.let { r -> runCatching { context?.unregisterReceiver(r) } }
        receiver = null
        records.clear()
        members = null
        context = null
        hookCtx = null
        super.uninstall()
    }
}
