package io.github.kotoriinsky.tsuzuri.hook.feature.pickupisland

import android.app.ActivityManager
import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.PickupIsland
import io.github.kotoriinsky.tsuzuri.core.ScopeTarget
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import io.github.kotoriinsky.tsuzuri.hook.feature.globalrecognition.GlobalRecognitionTrigger
import io.github.kotoriinsky.tsuzuri.hook.feature.gesture.SystemUiEnv

/**
 * 取码上岛的 SystemUI 一半：
 *  1. 受理磁贴 / 快捷方式（[PickupIsland.ACTION_TRIGGER]，只认本模块 uid）；
 *  2. 收起控制中心后记下主屏最上层可见 Task（taskId、包名、标题、图标）—— 这就是「原页」；
 *  3. 叫醒传送门截屏识别，等 [PickupIsland.ACTION_RESULT]（只认传送门 uid）；
 *  4. 交给 [PickupIslandPresenter] 上岛，并受理岛上「点卡片 / 已取」两个动作。
 *
 * 另由 [PickupIslandClick] hook 岛插件的点卡片，免得岛被藏进应用态；卸载时全部注销并撤掉挂着的岛。
 */
internal object PickupIslandTrigger : Feature(Catalog.require(Catalog.PICKUP_ISLAND)) {

    private const val TAG = "FP-PickupIsland"
    private const val MODULE_PACKAGE = "io.github.kotoriinsky.tsuzuri"

    override val installId: String get() = "pickup_island:systemui"

    override fun supportsProcess(processName: String, isSystemServer: Boolean) =
        !isSystemServer && processName == ScopeTarget.SYSTEM_UI.packageName

    private val main = Handler(Looper.getMainLooper())
    private val receivers = ArrayList<BroadcastReceiver>()
    private var hookCtx: HookContext? = null

    private var seq = 0
    private val pending = HashMap<Int, PickupIslandPresenter.Source>()

    override fun install(ctx: HookContext): InstallReport {
        val context = SystemUiEnv.context() ?: return InstallReport(0, notes = listOf("no_context"))
        hookCtx = ctx
        PickupIslandPresenter.hookCtx = ctx
        val pm = context.packageManager
        val moduleUid = runCatching { pm.getPackageUid(MODULE_PACKAGE, 0) }.getOrDefault(-1)
        val portalUid = runCatching { pm.getPackageUid(ScopeTarget.CONTENT_EXTENSION.packageName, 0) }.getOrDefault(-1)

        val trigger = guarded { c, intent, sender ->
            if (sender != moduleUid && sender != android.os.Process.SYSTEM_UID) {
                ctx.log(Log.WARN, "[$TAG] 拒绝触发来源 uid=$sender")
                return@guarded
            }
            val instant = intent.getBooleanExtra(PickupIsland.EXTRA_INSTANT, false)
            if (!instant) collapse(c)
            main.postDelayed({ capture(c) }, if (instant) PickupIsland.INSTANT_WAIT_MS else PickupIsland.COLLAPSE_WAIT_MS)
        }
        val result = guarded { c, intent, sender ->
            if (sender != portalUid) {
                ctx.log(Log.WARN, "[$TAG] 拒绝结果来源 uid=$sender")
                return@guarded
            }
            val req = intent.getIntExtra(PickupIsland.EXTRA_REQUEST, 0)
            val source = pending.remove(req) ?: return@guarded
            val code = intent.getStringExtra(PickupIsland.EXTRA_CODE)
            if (code.isNullOrBlank()) {
                toast(c, "没找到码")
                return@guarded
            }
            PickupIslandPresenter.post(
                c,
                source,
                PickupIsland.Result(
                    code,
                    PickupIsland.Kind.of(intent.getStringExtra(PickupIsland.EXTRA_KIND)),
                    PickupIsland.Status.of(intent.getStringExtra(PickupIsland.EXTRA_STATUS)),
                    PickupIsland.Glyph.of(intent.getStringExtra(PickupIsland.EXTRA_GLYPH)),
                    intent.getStringExtra(PickupIsland.EXTRA_PLACE)?.takeIf { it.isNotBlank() },
                ),
            )
        }
        val actions = guarded { c, intent, _ ->
            val id = intent.getIntExtra(PickupIslandPresenter.EXTRA_ID, 0)
            when (intent.action) {
                PickupIslandPresenter.ACTION_OPEN -> PickupIslandPresenter.open(c, id)
                PickupIslandPresenter.ACTION_DONE -> PickupIslandPresenter.done(c, id)
            }
        }
        return try {
            context.registerReceiver(trigger, IntentFilter(PickupIsland.ACTION_TRIGGER), null, main, Context.RECEIVER_EXPORTED)
            receivers += trigger
            context.registerReceiver(result, IntentFilter(PickupIsland.ACTION_RESULT), null, main, Context.RECEIVER_EXPORTED)
            receivers += result
            val f = IntentFilter().apply {
                addAction(PickupIslandPresenter.ACTION_OPEN)
                addAction(PickupIslandPresenter.ACTION_DONE)
            }
            context.registerReceiver(actions, f, null, main, Context.RECEIVER_NOT_EXPORTED)
            receivers += actions
            ctx.log(Log.INFO, "[$TAG] SystemUI 侧已挂上：moduleUid=$moduleUid portalUid=$portalUid")
            PickupIslandClick.install(ctx)
            InstallReport(hooked = receivers.size)
        } catch (t: Throwable) {
            ctx.log(Log.WARN, "[$TAG] 注册接收器失败", t)
            unregisterAll(context)
            InstallReport(0, listOf("receivers ${PickupIsland.ACTION_TRIGGER}"))
        }
    }

    /** SystemUI 里逃出去的异常 = 黑屏：每个接收器都包一层，并且只在开关开着时干活。 */
    private fun guarded(body: (Context, Intent, Int) -> Unit) = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            try {
                if (!HookRegistry.prefs().isEnabled(key)) return
                val sender = if (Build.VERSION.SDK_INT >= 34) sentFromUid else -1
                body(c, intent, sender)
            } catch (t: Throwable) {
                hookCtx?.log(Log.WARN, "[$TAG] 处理 ${intent.action} 失败", t)
            }
        }
    }

    private fun capture(context: Context) {
        val task = topTask(context)
        if (task == null) {
            toast(context, "没找到码")
            return
        }
        val req = ++seq
        pending[req] = task
        main.postDelayed({
            if (pending.remove(req) != null) toast(context, "识别超时")
        }, PickupIsland.RESULT_TIMEOUT_MS)
        try {
            val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
            context.sendBroadcast(
                Intent(PickupIsland.ACTION_CAPTURE)
                    .setComponent(ComponentName(ScopeTarget.CONTENT_EXTENSION.packageName, GlobalRecognitionTrigger.RECEIVER_CLS))
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra(PickupIsland.EXTRA_REQUEST, req),
                null,
                options,
            )
            hookCtx?.log(Log.INFO, "[$TAG] 已叫醒传送门：req=$req task=${task.taskId} pkg=${task.pkg}")
        } catch (t: Throwable) {
            pending.remove(req)
            hookCtx?.log(Log.WARN, "[$TAG] 叫醒传送门失败", t)
        }
    }

    /** 主屏上最上层可见 Task。SystemUI 持有 REAL_GET_TASKS；背屏（displayId≠0）跳过。 */
    private fun topTask(context: Context): PickupIslandPresenter.Source? = try {
        val am = context.getSystemService(ActivityManager::class.java)
        @Suppress("DEPRECATION")
        val t = am.getRunningTasks(8).firstOrNull { it.isVisible && displayOf(it) == 0 }
        val top = t?.topActivity
        if (t == null || top == null) {
            null
        } else {
            val pkg = top.packageName
            val td = t.taskDescription
            val appLabel = runCatching {
                context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString()
            }.getOrDefault(pkg)
            val label = td?.label?.toString()?.takeIf { it.isNotBlank() } ?: appLabel
            val icon = taskIcon(td, t) ?: appIcon(context, pkg)
            PickupIslandPresenter.Source(t.taskId, pkg, label, icon)
        }
    } catch (t: Throwable) {
        hookCtx?.log(Log.WARN, "[$TAG] 查前台 Task 失败", t)
        null
    }

    /**
     * Task 图标：小程序就是它自己的 logo（2026-11-29 实测）。内存里没有时按文件名向系统要
     * （`/data/system_ce/<user>/recent_images/<taskId>_activity_icon_*.png`）。都是隐藏 API，反射取。
     */
    private fun taskIcon(td: ActivityManager.TaskDescription?, task: ActivityManager.RunningTaskInfo): Bitmap? {
        td ?: return null
        val cls = ActivityManager.TaskDescription::class.java
        runCatching { cls.getMethod("getInMemoryIcon").invoke(td) as? Bitmap }.getOrNull()?.let { return it }
        val file = runCatching { cls.getMethod("getIconFilename").invoke(td) as? String }.getOrNull() ?: return null
        return runCatching {
            val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
            val userId = runCatching { android.app.TaskInfo::class.java.getField("userId").getInt(task) }.getOrDefault(0)
            atm.javaClass.getMethod("getTaskDescriptionIcon", String::class.java, Int::class.javaPrimitiveType)
                .invoke(atm, file, userId) as? Bitmap
        }.getOrNull()
    }

    private fun appIcon(context: Context, pkg: String): Bitmap? = runCatching {
        val d = context.packageManager.getApplicationIcon(pkg)
        val side = 144
        Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).also {
            d.setBounds(0, 0, side, side)
            d.draw(Canvas(it))
        }
    }.getOrNull()

    private fun displayOf(task: ActivityManager.RunningTaskInfo): Int =
        runCatching { android.app.TaskInfo::class.java.getField("displayId").getInt(task) }.getOrDefault(0)

    private fun collapse(context: Context) {
        runCatching {
            val sbm = context.getSystemService("statusbar") ?: return
            sbm.javaClass.getMethod("collapsePanels").invoke(sbm)
        }
    }

    private fun toast(context: Context, msg: String) {
        main.post { runCatching { Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() } }
    }

    private fun unregisterAll(context: Context?) {
        for (r in receivers) runCatching { context?.unregisterReceiver(r) }
        receivers.clear()
    }

    override fun uninstall() {
        main.removeCallbacksAndMessages(null)
        val context = SystemUiEnv.context()
        PickupIslandClick.uninstall()
        unregisterAll(context)
        pending.clear()
        PickupIslandPresenter.clear(context)
        PickupIslandPresenter.hookCtx = null
        hookCtx = null
        super.uninstall()
    }
}
