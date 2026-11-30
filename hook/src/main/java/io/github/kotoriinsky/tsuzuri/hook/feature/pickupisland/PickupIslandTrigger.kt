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
import io.github.kotoriinsky.tsuzuri.core.Keys
import io.github.kotoriinsky.tsuzuri.core.PickupAuto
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
 *  4. 交给 [PickupIslandPresenter] 上岛，并受理岛上「点卡片 / 已取」两个动作；
 *  5. 自动识别（子开关，docs/104）：[PickupIslandAuto] 报告「离开了某个 Task」→ 白名单品牌就让传送门读它的快照，
 *     结果过 [PickupAuto.Ledger]（订单页确认、当天已取、没变不动）再上岛；认不出不提示。
 *  6. 前台文字通道（docs/105）：白名单 Task 在前台时，每 [WATCH_POLL_MS] 用 [PageTextReader] 读一次页面文字，
 *     认出来就上岛（不截图、不 OCR）；这一趟认出过，离开时就不再跑快照 OCR。手动触发也先试它。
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

    /** [auto]：自动识别发起的，认不出 / 超时都不提示。 */
    private data class Pending(val source: PickupIslandPresenter.Source, val auto: Boolean)

    private val pending = HashMap<Int, Pending>()
    private val ledger = PickupAuto.Ledger()

    /**
     * 离开 Task 后稍等再读快照。快照在切换动画开始时就截好了，只是要等它进缓存；
     * 万一还没进，传送门会隔 600ms 自动重试一次（[TaskSnapshots]），所以这里不用等满动画。
     */
    private const val SNAPSHOT_WAIT_MS = 150L

    /** 预热节流：同一个 Task 来回切，30 秒内只叫醒一次传送门。 */
    private const val WARM_GAP_MS = 30_000L
    private var warmedTask = -1
    private var warmedAt = 0L

    /** 进页面后先等一下再读（新页面第一帧常常还在加载，docs/105 §5.4）。 */
    private const val WATCH_FIRST_MS = 600L
    private const val WATCH_POLL_MS = 1_500L

    /** 一次停留最多看这么久：之后只靠离开时的快照 OCR。 */
    private const val WATCH_MAX_MS = 90_000L

    /** 进入小程序后标题还没设好时的重认间隔（累计约 0.8s、2.8s）。 */
    private val ENTER_RETRY_MS = longArrayOf(800L, 2_000L)

    /** 微信 `AppBrandUI00…`、支付宝 `XRiverActivity$App01… / $XRiverLite1…`（manifest 里各自独立 taskAffinity）。 */
    private val MINI_CONTAINERS = listOf(".AppBrandUI", "xriver.activity.XRiverActivity")

    private var watchTask = -1
    private var watchStart = 0L
    private var watchSeq = 0

    /** 本次停留里文字通道已经读出过结论（含终态被拒）的 Task：离开时 OCR 也只会得出同样的结论，不必再跑。 */
    private val textHit = HashSet<Int>()

    /** 已经记过回源线索日志的 Task。 */
    private val hintsLogged = HashSet<Int>()

    /** 文字通道上次的结论（只在变化时打日志，免得每 1.5s 一行）。 */
    private var watchLast: String? = null

    override fun install(ctx: HookContext): InstallReport {
        val context = SystemUiEnv.context() ?: return InstallReport(0, notes = listOf("no_context"))
        hookCtx = ctx
        PickupIslandPresenter.hookCtx = ctx
        PickupProof.hookCtx = ctx
        val pm = context.packageManager
        val moduleUid = runCatching { pm.getPackageUid(MODULE_PACKAGE, 0) }.getOrDefault(-1)
        val portalUid = runCatching { pm.getPackageUid(ScopeTarget.CONTENT_EXTENSION.packageName, 0) }.getOrDefault(-1)

        val trigger = guarded { c, intent, sender ->
            if (sender != moduleUid && sender != android.os.Process.SYSTEM_UID) {
                ctx.log(Log.WARN, "[$TAG] 拒绝触发来源 uid=$sender")
                return@guarded
            }
            intent.getStringExtra(PickupIsland.EXTRA_CODE)?.takeIf { it.isNotBlank() }?.let { code ->
                debugPost(c, code, intent)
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
            val (source, auto) = pending.remove(req) ?: return@guarded
            val code = intent.getStringExtra(PickupIsland.EXTRA_CODE)
            if (code.isNullOrBlank()) {
                if (!auto) toast(c, "没找到码")
                return@guarded
            }
            val result = PickupIsland.Result(
                code,
                PickupIsland.Kind.of(intent.getStringExtra(PickupIsland.EXTRA_KIND)),
                PickupIsland.Status.of(intent.getStringExtra(PickupIsland.EXTRA_STATUS)),
                PickupIsland.Glyph.of(intent.getStringExtra(PickupIsland.EXTRA_GLYPH)),
                intent.getStringExtra(PickupIsland.EXTRA_PLACE)?.takeIf { it.isNotBlank() },
            )
            if (auto) {
                val decision = ledger.decide(source.brand, result, today(), PickupIslandPresenter.current(source.taskId))
                ctx.log(Log.INFO, "[$TAG] 自动识别：task=${source.taskId} ${result.kind.id}/${result.status.id} → $decision")
                if (decision != PickupAuto.Decision.POST) return@guarded
            }
            PickupIslandPresenter.post(c, source, result)
        }
        val actions = guarded { c, intent, _ ->
            val id = intent.getIntExtra(PickupIslandPresenter.EXTRA_ID, 0)
            when (intent.action) {
                PickupIslandPresenter.ACTION_OPEN -> PickupIslandPresenter.open(c, id)
                PickupIslandPresenter.ACTION_DONE -> {
                    PickupIslandPresenter.entryOf(id)?.let { (source, code) ->
                        ledger.markTaken(source.brand, code, today())
                        ledger.forget(source.taskId)
                    }
                    PickupIslandPresenter.done(c, id)
                }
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
            PickupIslandAuto.start(ctx, context) { left, front ->
                // 凭证卡自己垫的返回手势代理到前台：不是用户切走，什么都不做
                if (PickupProof.isBackProxy((front.topActivity ?: front.baseActivity)?.className)) return@start
                // 凭证卡盖在一切之上：任何 Task 切换（回桌面、打开别的 App）都收起
                PickupProof.dismiss()
                onLeave(context, left)
                onEnter(context, front)
            }
            // 装上（热重载 / SystemUI 重启）时用户可能已经停在订单页：不会再有「到前台」事件，补一次进入
            // （2026-11-30 11:07 实测：重载时 front=8653，之后一直没切换，文字通道没启动）
            PickupIslandAuto.front().takeIf { it >= 0 }?.let { id ->
                main.post { taskById(context, id)?.let { onEnter(context, it) } }
            }
            // 入口 B：短信识别（子开关默认关，关着时监听里直接放行）
            val sms = PickupSmsWatcher.install(ctx, context)
            InstallReport(
                hooked = receivers.size,
                notes = listOf("rules=${io.github.kotoriinsky.tsuzuri.core.PickupRules.summary}", "sms=$sms"),
            )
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

    /**
     * 调试上岛：不识别，按给定的码直接挂到给定 Task（没给就用前台 Task）上，用来测点卡片 / 下拉 / 已取。
     * 只经本模块的跳板 Activity 进来（不导出，root / 系统才能带参数拉起），走的是手动上岛的路子：不过 Ledger。
     */
    private fun debugPost(context: Context, code: String, intent: Intent) {
        val taskId = intent.getIntExtra(PickupIsland.EXTRA_TASK, -1)
        val source = (if (taskId >= 0) taskById(context, taskId)?.let { sourceOf(context, it) } else topTask(context))
            ?: return toast(context, "没找到 Task")
        val status = intent.getStringExtra(PickupIsland.EXTRA_STATUS)
            ?.let { PickupIsland.Status.of(it) } ?: PickupIsland.Status.READY
        val kind = PickupIsland.Kind.of(intent.getStringExtra(PickupIsland.EXTRA_KIND))
        hookCtx?.log(Log.INFO, "[$TAG] 调试上岛：task=${source.taskId} pkg=${source.pkg} ${kind.id}/${status.id}")
        PickupIslandPresenter.post(context, source, PickupIsland.Result(code, kind, status))
    }

    private fun capture(context: Context) {
        val task = topTask(context)
        if (task == null) {
            toast(context, "没找到码")
            return
        }
        // 先试前台文字通道（几十毫秒）；读不到（瑞幸 App 这类自绘界面）再截屏 OCR
        PageTextReader.read(task.taskId, { msg, t -> hookCtx?.log(Log.WARN, "[$TAG] 文字通道：$msg", t) }) { page ->
            main.post {
                page?.let { noteHints(task.taskId, it) }
                val r = page?.let { PickupIsland.extract(it.lines) }
                if (r != null) {
                    hookCtx?.log(Log.INFO, "[$TAG] 手动：文字通道认出 ${r.kind.id}/${r.status.id} ${page.elapsedMs}ms")
                    PickupIslandPresenter.post(context, task, r)
                } else {
                    request(context, task, auto = false)
                }
            }
        }
    }

    /** 离开了 [taskId]：自动识别开着、是白名单品牌、10 秒内没识别过，就等快照存好后去读。 */
    private fun onLeave(context: Context, taskId: Int) {
        if (watchTask == taskId) stopWatch()
        if (!HookRegistry.prefs().isEnabled(key) || !autoEnabled()) return
        if (textHit.remove(taskId)) {
            hookCtx?.log(Log.INFO, "[$TAG] 自动识别：task=$taskId 文字通道已有结论，离开时不再 OCR")
            return
        }
        main.postDelayed({
            try {
                val task = taskById(context, taskId) ?: return@postDelayed
                val (label, appLabel) = labelsOf(context, task)
                if (PickupAuto.brandOf(label, appLabel) == null) return@postDelayed
                if (!ledger.shouldScan(taskId, android.os.SystemClock.uptimeMillis())) return@postDelayed
                request(context, sourceOf(context, task), auto = true)
            } catch (t: Throwable) {
                hookCtx?.log(Log.WARN, "[$TAG] 自动识别：准备请求失败 task=$taskId", t)
            }
        }, SNAPSHOT_WAIT_MS)
    }

    /**
     * 进了白名单品牌的 Task：先把传送门进程叫醒，离开时就省掉约 0.5s 冷启动
     * （2026-11-30 实测：叫醒 → 传送门挂好 hook 约 0.45s）。只是预热，进程被回收了也不影响正确性。
     */
    private fun onEnter(context: Context, task: ActivityManager.RunningTaskInfo, retry: Int = 0) {
        if (!HookRegistry.prefs().isEnabled(key) || !autoEnabled()) return
        val now = android.os.SystemClock.uptimeMillis()
        try {
            val (label, appLabel) = labelsOf(context, task)
            if (PickupAuto.brandOf(label, appLabel) == null) {
                // 小程序的 Task 标题是容器自己异步设的（支付宝 AppRuntimeUtils：先加载图标再 setTaskDescription），
                // 刚到前台时常常还是「支付宝」「微信」。容器 Activity 就隔一会儿再认，最多两次。
                if (retry < ENTER_RETRY_MS.size && isMiniContainer(task)) {
                    val taskId = task.taskId
                    main.postDelayed({
                        if (PickupIslandAuto.front() != taskId || watchTask == taskId) return@postDelayed
                        taskById(context, taskId)?.let { onEnter(context, it, retry + 1) }
                    }, ENTER_RETRY_MS[retry])
                } else if (retry > 0) {
                    hookCtx?.log(Log.INFO, "[$TAG] 自动识别：小程序标题不在白名单 task=${task.taskId} label=$label")
                }
                return
            }
            if (retry > 0) hookCtx?.log(Log.INFO, "[$TAG] 自动识别：小程序标题晚到（第 $retry 次重认命中）task=${task.taskId} label=$label")
            startWatch(context, task.taskId)
            if (task.taskId == warmedTask && now - warmedAt in 0 until WARM_GAP_MS) return
            warmedTask = task.taskId
            warmedAt = now
            val intent = Intent(PickupIsland.ACTION_CAPTURE)
                .setComponent(ComponentName(ScopeTarget.CONTENT_EXTENSION.packageName, GlobalRecognitionTrigger.RECEIVER_CLS))
                .putExtra(PickupIsland.EXTRA_WARM, true)
            context.sendBroadcast(intent, null, BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle())
        } catch (t: Throwable) {
            hookCtx?.log(Log.WARN, "[$TAG] 自动识别：预热传送门失败", t)
        }
    }

    /** 微信 / 支付宝的小程序容器 Activity（各自独立 Task）。 */
    private fun isMiniContainer(task: ActivityManager.RunningTaskInfo): Boolean {
        val cls = (task.topActivity ?: task.baseActivity)?.className ?: return false
        return MINI_CONTAINERS.any { it in cls }
    }

    private fun startWatch(context: Context, taskId: Int) {
        watchTask = taskId
        watchStart = android.os.SystemClock.uptimeMillis()
        watchLast = null
        textHit.remove(taskId)
        val my = ++watchSeq
        main.postDelayed({ pollPage(context, taskId, my) }, WATCH_FIRST_MS)
    }

    private fun stopWatch() {
        watchTask = -1
        watchSeq++
    }

    /** 白名单 Task 还在前台就读一次页面；认出来按自动识别的规矩（订单页确认、当天已取、没变不动）上岛。 */
    private fun pollPage(context: Context, taskId: Int, my: Int) {
        if (my != watchSeq || watchTask != taskId) return
        if (!HookRegistry.prefs().isEnabled(key) || !autoEnabled()) return stopWatch()
        // 用户已经离开（回桌面也会报 onTaskMovedToFront）：被盖住的页面结构还能读到，但不能再用（docs/105 §5.3）
        if (PickupIslandAuto.front() != taskId) return stopWatch()
        if (android.os.SystemClock.uptimeMillis() - watchStart > WATCH_MAX_MS) return stopWatch()
        PageTextReader.read(taskId, { msg, t -> hookCtx?.log(Log.WARN, "[$TAG] 文字通道：$msg", t) }) { page ->
            main.post {
                if (my != watchSeq) return@post
                try {
                    onPage(context, taskId, page)
                } catch (t: Throwable) {
                    hookCtx?.log(Log.WARN, "[$TAG] 文字通道：处理失败 task=$taskId", t)
                }
                main.postDelayed({ pollPage(context, taskId, my) }, WATCH_POLL_MS)
            }
        }
    }

    private fun onPage(context: Context, taskId: Int, page: PageTextReader.Page?) {
        page?.let { noteHints(taskId, it) }
        val result = page?.let { PickupIsland.extract(it.lines) }
        val decision = result?.let { r ->
            val task = taskById(context, taskId) ?: return
            val source = sourceOf(context, task)
            ledger.decide(source.brand, r, today(), PickupIslandPresenter.current(taskId)).also { d ->
                if (d == PickupAuto.Decision.POST) PickupIslandPresenter.post(context, source, r)
                // 文字和快照看的是同一页，读出过结论（含终态 / 非订单页被拒）离开时就不必再 OCR
                textHit += taskId
            }
        }
        val summary = when {
            page == null -> "读不到页面"
            result == null -> "nodes=${page.nodes} web=${page.webViews} lines=${page.lines.size}：没有码 ${PickupIsland.diagnose(page.lines)}"
            decision == PickupAuto.Decision.REJECTED ->
                "nodes=${page.nodes} web=${page.webViews} lines=${page.lines.size}：${result.kind.id}/${result.status.id} → $decision ${PickupIsland.diagnose(page.lines)}"
            else -> "nodes=${page.nodes} web=${page.webViews} lines=${page.lines.size}：${result.kind.id}/${result.status.id} → $decision"
        }
        if (summary != watchLast) {
            watchLast = summary
            hookCtx?.log(Log.INFO, "[$TAG] 文字通道：task=$taskId $summary ${page?.elapsedMs ?: -1}ms")
        }
    }

    /** 每个 Task 的回源线索只记一次日志；认出支付宝小程序 appId 就交给 Presenter，Task 没了也能回去。 */
    private fun noteHints(taskId: Int, page: PageTextReader.Page) {
        if (hintsLogged.add(taskId)) hookCtx?.log(Log.INFO, "[$TAG] 回源线索：task=$taskId ${page.hints.summary}")
        page.hints.alipayAppId?.let { PickupIslandPresenter.noteAlipayAppId(taskId, it) }
    }

    private fun autoEnabled(): Boolean =
        hookCtx?.prefs?.rawBoolean(Keys.pref(Catalog.PICKUP_ISLAND, PickupAuto.PREF), false) ?: false

    private fun today(): Long {
        val now = System.currentTimeMillis()
        return PickupAuto.dayOf(now, java.util.TimeZone.getDefault().getOffset(now))
    }

    private fun request(context: Context, task: PickupIslandPresenter.Source, auto: Boolean) {
        val req = ++seq
        pending[req] = Pending(task, auto)
        main.postDelayed({
            if (pending.remove(req) != null && !auto) toast(context, "识别超时")
        }, PickupIsland.RESULT_TIMEOUT_MS)
        try {
            val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
            val intent = Intent(PickupIsland.ACTION_CAPTURE)
                .setComponent(ComponentName(ScopeTarget.CONTENT_EXTENSION.packageName, GlobalRecognitionTrigger.RECEIVER_CLS))
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(PickupIsland.EXTRA_REQUEST, req)
            if (auto) {
                intent.putExtra(PickupIsland.EXTRA_TASK, task.taskId)
                // 传送门没有 MANAGE_ACTIVITY_TASKS，拿不到快照服务：由 SystemUI 转交 Binder
                TaskSnapshots.managerBinder()?.let { b ->
                    intent.putExtras(android.os.Bundle().apply { putBinder(TaskSnapshots.EXTRA_SNAPSHOTS, b) })
                } ?: hookCtx?.log(Log.WARN, "[$TAG] 自动识别：SystemUI 也拿不到快照服务")
            }
            context.sendBroadcast(intent, null, options)
            hookCtx?.log(Log.INFO, "[$TAG] 已叫醒传送门：req=$req task=${task.taskId} pkg=${task.pkg} auto=$auto")
        } catch (t: Throwable) {
            pending.remove(req)
            hookCtx?.log(Log.WARN, "[$TAG] 叫醒传送门失败", t)
        }
    }

    /** 后台 Task 也在 getRunningTasks 里（SystemUI 持有 REAL_GET_TASKS）。 */
    private fun taskById(context: Context, taskId: Int): ActivityManager.RunningTaskInfo? = runCatching {
        @Suppress("DEPRECATION")
        context.getSystemService(ActivityManager::class.java).getRunningTasks(32).firstOrNull { it.taskId == taskId }
    }.getOrNull()

    /** 主屏上最上层可见 Task。SystemUI 持有 REAL_GET_TASKS；背屏（displayId≠0）跳过。 */
    private fun topTask(context: Context): PickupIslandPresenter.Source? = try {
        val am = context.getSystemService(ActivityManager::class.java)
        @Suppress("DEPRECATION")
        val t = am.getRunningTasks(8).firstOrNull { it.isVisible && displayOf(it) == 0 }
        if (t?.topActivity == null) null else sourceOf(context, t)
    } catch (t: Throwable) {
        hookCtx?.log(Log.WARN, "[$TAG] 查前台 Task 失败", t)
        null
    }

    /** (Task 标题, 应用名)：小程序的标题就是小程序名。 */
    private fun labelsOf(context: Context, t: ActivityManager.RunningTaskInfo): Pair<String?, String> {
        val pkg = (t.topActivity ?: t.baseActivity)?.packageName.orEmpty()
        val appLabel = runCatching {
            context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
        return t.taskDescription?.label?.toString()?.takeIf { it.isNotBlank() } to appLabel
    }

    private fun sourceOf(context: Context, t: ActivityManager.RunningTaskInfo): PickupIslandPresenter.Source {
        val pkg = (t.topActivity ?: t.baseActivity)?.packageName.orEmpty()
        val (label, appLabel) = labelsOf(context, t)
        val icon = taskIcon(t.taskDescription, t) ?: appIcon(context, pkg)
        return PickupIslandPresenter.Source(t.taskId, pkg, label ?: appLabel, icon)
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
        PickupSmsWatcher.uninstall()
        PickupIslandAuto.stop(hookCtx)
        stopWatch()
        textHit.clear()
        hintsLogged.clear()
        PageTextReader.stop()
        ledger.clear()
        unregisterAll(context)
        pending.clear()
        PickupIslandPresenter.clear(context)
        PickupIslandPresenter.hookCtx = null
        PickupProof.hookCtx = null
        hookCtx = null
        super.uninstall()
    }
}
