package io.github.kotoriinsky.tsuzuri.hook.feature.pickupisland

import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.CoverAccent
import io.github.kotoriinsky.tsuzuri.core.PickupIsland
import io.github.kotoriinsky.tsuzuri.core.PickupReturn
import io.github.kotoriinsky.tsuzuri.core.PickupText
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.feature.smallwindow.FanShortcuts
import org.json.JSONObject

/**
 * 在 SystemUI 里代发取码岛（与口令上岛同理：以 SystemUI 身份发，不碰超级岛白名单）。
 *
 * 展开态固定用官方模版 11「强调图文 + 识别图形 1 + 按钮组件 2」（用户 2026-11-29 定）：
 *  - `highlightInfo`：码号大字 + 功能图标 = 品类（饮品 / 餐食 / 快递 / 票券，模块自绘矢量图）；
 *    不放 `content`（实测模板 11 的 `content` 与 `title` 同行水平排布，放门店名会把偏长码号挤省略）；
 *  - `picInfo` type 1：右上品牌图标（小程序取 Task 图标，原生 App 取应用图标）；
 *  - `hintInfo` type 2：底栏「品牌（· 门店）」+ 状态 + 唯一按钮「已取」。
 * 摘要态：小岛只放品牌图标；大岛 A 区品牌图标、B 区码号（窄字体，完整码，放不下就滚动，见 [PickupIslandMarquee]）。
 * 点卡片 = 用小窗拉起记下的原 Task（回到取码页）；原 Task 没了就请 system_server 重放上岛时记下的原页
 * （[PickupReturnServer]：微信小程序回小程序首页，支付宝小程序走 appId Scheme，原生 App 回那一页）；
 * 再不行才展示现场凭证（[PickupProof]），连凭证都没有就直接打开 App。
 */
internal object PickupIslandPresenter {

    private const val TAG = "FP-PickupIsland"
    private const val CHANNEL_ID = "tsuzuri_pickup_island"

    const val ACTION_OPEN = "io.github.kotoriinsky.tsuzuri.PICKUP_ISLAND_OPEN"
    const val ACTION_DONE = "io.github.kotoriinsky.tsuzuri.PICKUP_ISLAND_DONE"
    const val EXTRA_ID = "id"

    private const val EXTRA_FOCUS_PARAM = "miui.focus.param"
    private const val EXTRA_FOCUS_PICS = "miui.focus.pics"
    private const val EXTRA_FOCUS_ACTIONS = "miui.focus.actions"
    private const val KEY_ICON = "miui.focus.pic_pickup_brand"
    private const val KEY_GLYPH = "miui.focus.pic_pickup_glyph"
    private const val KEY_GLYPH_DARK = "miui.focus.pic_pickup_glyph_dark"
    private const val DONE_ACTION_KEY = "miui.focus.action_pickup_done"

    private const val ID_BASE = 0x5A1C_0000
    /** 岛只在点「已取」时消失；这里只是系统要求的上限，给足 24 小时。 */
    private const val ISLAND_TIMEOUT_S = 24 * 3600

    /**
     * 焦点插件按 `miui.targetPkg` 判断岛属于哪个 App，那个 App 进前台时岛会切到「应用态」藏起来
     * （`AppEventCoordinator` / `getSbnTargetPkg`，2026-11-29 实测：不给时记成 SystemUI，点磁贴那一下就被藏了）。
     * 填来源 App 又会在用户回到瑞幸 / 微信时藏岛 —— 所以填模块自己，只有打开 Tsuzuri 时才让位。
     */
    private const val EXTRA_TARGET_PKG = "miui.targetPkg"
    private const val MODULE_PACKAGE = "io.github.kotoriinsky.tsuzuri"
    /** system_server 里注册的接收器归属的包名。 */
    private const val SYSTEM_PACKAGE = "android"
    private const val DEFAULT_ACCENT = "#3482FF"

    /** 前台来源：发起识别那一刻记下的 Task。 */
    data class Source(val taskId: Int, val pkg: String, val brand: String, val icon: Bitmap?)

    private val sources = java.util.concurrent.ConcurrentHashMap<Int, Source>()
    /** 每个岛的点卡片 PendingIntent，[PickupIslandClick] 靠它认出「这是我们的岛」。 */
    private val openIntents = java.util.concurrent.ConcurrentHashMap<Int, PendingIntent>()
    /** 每个岛现在显示的结果：自动识别靠它判断「没变就不动」，点「已取」时记下码。 */
    private val results = java.util.concurrent.ConcurrentHashMap<Int, PickupIsland.Result>()
    /** 每个岛码号那一行的原文（码 + 「+N」），[PickupIslandMarquee] 靠它认出要滚动的文字。 */
    private val codeLines = java.util.concurrent.ConcurrentHashMap<Int, String>()
    /** taskId → 支付宝小程序 appId（页面结构里认出来的，[PageTextReader.Hints]）。 */
    private val alipayIds = java.util.concurrent.ConcurrentHashMap<Int, String>()

    var hookCtx: HookContext? = null

    private val main = Handler(Looper.getMainLooper())

    /** 短信 / 通知来源的岛没有原 Task。 */
    private const val NO_TASK = -1
    private const val TEXT_ID_BASE = 0x5A1D_0000

    /** 短信来源的岛 → 同一条短信里的其余码（岛上的「+N」）。在这张表里的岛点开只弹凭证卡、不能下拉。 */
    private val textMore = java.util.concurrent.ConcurrentHashMap<Int, List<String>>()

    fun post(context: Context, source: Source, result: PickupIsland.Result) {
        val id = idOf(source.taskId)
        show(context, id, source, result, extra = 0)
        hookCtx?.log(Log.INFO, "[$TAG] 上岛：task=${source.taskId} pkg=${source.pkg} kind=${result.kind.id} status=${result.status.id}")
        // 认出码的这一刻页面就是订单页：留一张凭证。Task 还在前台就现拍（没监听时只有手动触发，也在前台）
        val front = PickupIslandAuto.front()
        PickupProof.capture(id, source.taskId, fresh = front < 0 || front == source.taskId) { owns(it) }
        // 同时让 system_server 记下原页的完整 Intent（原 Task 没了时靠它回去）
        tellServer(context, PickupReturn.ACTION_RECORD, source.taskId)
    }

    /**
     * 短信来源上岛（docs/107）：显示第一个码，其余算「+N」；点岛只弹凭证卡（没有原页可回，§12 第 2 条）。
     * 同一来源、同一首码的短信再来一次（通知更新）原地更新同一个岛。
     */
    fun postText(context: Context, hit: PickupText.Hit) {
        val id = TEXT_ID_BASE + ((hit.sourceId + "|" + hit.codes.first()).hashCode() and 0xFFFF)
        val status = if (hit.kind == PickupIsland.Kind.PARCEL) PickupIsland.Status.READY else PickupIsland.Status.UNKNOWN
        textMore[id] = hit.codes.drop(1)
        show(
            context, id,
            Source(NO_TASK, MODULE_PACKAGE, hit.name, null),
            PickupIsland.Result(hit.codes.first(), hit.kind, status, hit.glyph, hit.place),
            extra = hit.codes.size - 1,
        )
        hookCtx?.log(Log.INFO, "[$TAG] 短信上岛：source=${hit.sourceId} codes=${hit.codes.size} place=${hit.place != null}")
    }

    /** 这个岛是不是短信来源的（没有原 Task）。 */
    fun isText(id: Int): Boolean = textMore.containsKey(id)

    private fun show(context: Context, id: Int, source: Source, result: PickupIsland.Result, extra: Int) {
        ensureChannel(context)
        val nm = context.getSystemService(NotificationManager::class.java)
        sources[id] = source
        results[id] = result
        codeLines[id] = codeLine(result.code, extra)

        val icon = source.icon ?: glyphBitmap(PickupIsland.brandName(source.brand).take(1).ifEmpty { "码" }, Color.DKGRAY)
        val accent = accentOf(icon)
        val islandAccent = PickupIsland.islandAccent(accent) ?: DEFAULT_ACCENT
        val ready = result.status == PickupIsland.Status.READY
        val status = PickupIsland.statusLabel(result.kind, result.status)
        val brand = PickupIsland.brandName(source.brand)

        val openPi = PendingIntent.getBroadcast(
            context, id,
            Intent(ACTION_OPEN).setPackage(context.packageName).putExtra(EXTRA_ID, id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        openIntents[id] = openPi
        val doneIntent = Intent(ACTION_DONE).setPackage(context.packageName).putExtra(EXTRA_ID, id)
        val donePi = PendingIntent.getBroadcast(
            context, id + 1, doneIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(Icon.createWithBitmap(icon))
            .setLargeIcon(icon)
            .setContentTitle(result.code)
            .setContentText(brand)
            .setContentIntent(openPi)
            .setOngoing(true)
            .setAutoCancel(false)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_STATUS)
        builder.extras.putCharSequence(EXTRA_TARGET_PKG, MODULE_PACKAGE)
        builder.extras.putBundle(
            EXTRA_FOCUS_PICS,
            Bundle().apply {
                putParcelable(KEY_ICON, Icon.createWithBitmap(icon))
                putParcelable(KEY_GLYPH, Icon.createWithBitmap(categoryBitmap(context, result.glyph, GLYPH_LIGHT)))
                putParcelable(KEY_GLYPH_DARK, Icon.createWithBitmap(categoryBitmap(context, result.glyph, Color.WHITE)))
            },
        )
        builder.extras.putBundle(
            EXTRA_FOCUS_ACTIONS,
            Bundle().apply { putParcelable(DONE_ACTION_KEY, Notification.Action.Builder(null, "已取", donePi).build()) },
        )
        builder.extras.putString(
            EXTRA_FOCUS_PARAM,
            focusParam(result.code, result.place?.let { PickupIsland.placeLabel(it, brand) }, brand, status, ready, accent, islandAccent, doneIntent, extra),
        )
        val notification = builder.build()
        runCatching {
            Notification::class.java.getDeclaredMethod("setPromotedOngoing", Boolean::class.javaPrimitiveType)
                .invoke(notification, true)
        }
        nm.notify(id, notification)
    }

    /** 发给 system_server 的回源广播（[PickupReturnServer] 只收持签名权限的发送方，SystemUI 有）。 */
    private fun tellServer(context: Context, action: String, taskId: Int) {
        runCatching {
            context.sendBroadcast(Intent(action).setPackage(SYSTEM_PACKAGE).putExtra(PickupReturn.EXTRA_TASK, taskId))
        }.onFailure { hookCtx?.log(Log.WARN, "[$TAG] 回源：通知 system_server 失败 $action", it) }
    }

    /** 页面结构里认出了支付宝小程序 appId：Task 没了也能回到小程序。 */
    fun noteAlipayAppId(taskId: Int, appId: String) {
        if (alipayIds.put(taskId, appId) != appId) hookCtx?.log(Log.INFO, "[$TAG] 回源：task=$taskId 支付宝小程序 appId=$appId")
    }

    /** 点卡片：小窗拉起原 Task；失败再打开 App。 */
    fun open(context: Context, id: Int) {
        val s = sources[id] ?: return
        collapse(context)
        // 短信来源：没有原页，直接弹凭证卡（码 + 其余码 + 地点，只有「已取」）
        if (isText(id)) {
            PickupProof.show(
                context, id, cardOf(context, id, s),
                onAction = {},
                onDone = { context.sendBroadcast(Intent(ACTION_DONE).setPackage(context.packageName).putExtra(EXTRA_ID, id)) },
            )
            return
        }
        if (startFromRecents(context, s)) return
        hookCtx?.log(Log.INFO, "[$TAG] 原 Task 已不在 task=${s.taskId}")
        replayOnServer(context, s) { ok ->
            if (ok) return@replayOnServer
            val shown = PickupProof.show(
                context, id, cardOf(context, id, s),
                onAction = { openSource(context, s) },
                // 「已取」与岛上的按钮走同一条广播：记当天已取、撤岛
                onDone = { context.sendBroadcast(Intent(ACTION_DONE).setPackage(context.packageName).putExtra(EXTRA_ID, id)) },
            )
            if (!shown) openSource(context, s)
        }
    }

    /** 凭证卡的内容：品牌、「状态 · 门店」、码号与码的种类、主按钮文字。 */
    private fun cardOf(context: Context, id: Int, s: Source): PickupProof.Card {
        val r = results[id]
        val brand = PickupIsland.brandName(s.brand)
        val summary = listOfNotNull(
            r?.let { PickupIsland.statusLabel(it.kind, it.status) },
            r?.place?.let { PickupIsland.placeLabel(it, brand) }?.takeIf { it.isNotBlank() },
        ).joinToString(" · ")
        return PickupProof.Card(
            icon = s.icon,
            brand = brand,
            summary = summary,
            code = r?.code.orEmpty(),
            codeLabel = (r?.kind ?: PickupIsland.Kind.MEAL).label,
            action = if (isText(id)) null else actionLabel(context, s),
            more = textMore[id].orEmpty(),
        )
    }

    /**
     * 请 system_server 按记录回去（有序广播，结果码见 [PickupReturn]）。[done] 在主线程回调一次：
     * 回去了给 true；没记录、拉不起来、system_server 侧没装上或 [PickupReturn.REPLAY_TIMEOUT_MS] 内没回话都给 false。
     */
    private fun replayOnServer(context: Context, s: Source, done: (Boolean) -> Unit) {
        var finished = false
        val finish = { ok: Boolean ->
            if (!finished) {
                finished = true
                done(ok)
            }
        }
        val options = runCatching { FanShortcuts.miuiOptions(context, s.pkg)?.toBundle() }.getOrNull()
        val intent = Intent(PickupReturn.ACTION_REPLAY)
            .setPackage(SYSTEM_PACKAGE)
            .putExtra(PickupReturn.EXTRA_TASK, s.taskId)
        options?.let { intent.putExtra(PickupReturn.EXTRA_OPTIONS, it) }
        val result = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val code = resultCode
                hookCtx?.log(Log.INFO, "[$TAG] 回源：system_server 回话 task=${s.taskId} result=$code")
                finish(code == PickupReturn.RESULT_REPLAYED || code == PickupReturn.RESULT_ALIPAY)
            }
        }
        try {
            context.sendOrderedBroadcast(intent, null, result, main, PickupReturn.RESULT_NONE, null, null)
            main.postDelayed({ finish(false) }, PickupReturn.REPLAY_TIMEOUT_MS)
        } catch (t: Throwable) {
            hookCtx?.log(Log.WARN, "[$TAG] 回源：请 system_server 回去失败", t)
            finish(false)
        }
    }

    /** 凭证页按钮的字：能回小程序就说「打开小程序」，否则「打开 + 应用名」。 */
    private fun actionLabel(context: Context, s: Source): String {
        if (alipayIds.containsKey(s.taskId)) return "打开小程序"
        val app = runCatching {
            context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(s.pkg, 0)).toString()
        }.getOrNull()?.takeIf { it.isNotBlank() && it.length <= 8 }
        return if (app != null) "打开$app" else "打开应用"
    }

    /** 回到来源：支付宝小程序走 Scheme，其余打开 App 首页。 */
    private fun openSource(context: Context, s: Source) {
        alipayIds[s.taskId]?.let { appId ->
            val ok = runCatching {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(PickupReturn.alipayUri(appId)))
                        .setPackage(PickupReturn.ALIPAY_PACKAGE)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.onFailure { hookCtx?.log(Log.WARN, "[$TAG] 回源：拉起支付宝小程序失败 appId=$appId", it) }.isSuccess
            if (ok) {
                hookCtx?.log(Log.INFO, "[$TAG] 回源：支付宝小程序 appId=$appId")
                return
            }
        }
        runCatching {
            context.packageManager.getLaunchIntentForPackage(s.pkg)
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ?.let(context::startActivity)
            hookCtx?.log(Log.INFO, "[$TAG] 回源：打开 ${s.pkg}")
        }.onFailure { hookCtx?.log(Log.WARN, "[$TAG] 打开 ${s.pkg} 失败", it) }
    }

    /**
     * 下拉松手：用 SystemUI 原生开小窗拼好的参数（小窗 + 「岛 → 窗口」远程动画）拉起原 Task。
     * 返回 `startActivityFromRecents` 的结果码；找不到岛 / 调用失败返回负数，SystemUI 会按开小窗失败收回岛。
     */
    fun openWithOptions(context: Context, pi: PendingIntent, options: Bundle?): Int {
        val id = openIntents.entries.firstOrNull { it.value == pi }?.key ?: return -1
        val s = sources[id] ?: return -1
        val res = runCatching {
            val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
            atm.javaClass.getMethod("startActivityFromRecents", Int::class.javaPrimitiveType, Bundle::class.java)
                .invoke(atm, s.taskId, options) as Int
        }.onFailure { hookCtx?.log(Log.WARN, "[$TAG] 下拉：拉起原 Task 失败 task=${s.taskId}", it) }
            .getOrDefault(-1)
        if (res >= 0) fromIsland[s.taskId] = s.pkg
        return res
    }

    /**
     * 从我们的岛下拉出来的小窗（taskId → 包名）。上拉关小窗时 WM Shell 按**小窗所属包名**问「有没有它的岛」，
     * 要把这些包名映射成岛所属的包（模块）才能收回岛里（[PickupIslandClick]）。岛撤掉就不再映射。
     * WM Shell 在自己的线程上问，用并发表。
     */
    private val fromIsland = java.util.concurrent.ConcurrentHashMap<Int, String>()

    /** 这个包名有没有「从我们的岛拉出来、岛还挂着」的小窗。 */
    fun aliasesPkg(pkg: String?): Boolean =
        pkg != null && fromIsland.entries.any { (task, p) -> p == pkg && sources.values.any { it.taskId == task } }

    /** 这个 Task 是不是从我们还挂着的岛拉出来的小窗。 */
    fun aliasesTask(taskId: Int): Boolean = fromIsland.containsKey(taskId) && sources.values.any { it.taskId == taskId }

    /** 这枚岛对应原 Task 的包名（下拉动画要按它认窗口）。 */
    fun pkgOf(pi: PendingIntent): String? =
        openIntents.entries.firstOrNull { it.value == pi }?.key?.let { sources[it]?.pkg }

    /** [openWithOptions] 失败后的兜底：照点卡片的路子（小窗回原 Task，再不行打开 App）。 */
    fun openFallback(context: Context, pi: PendingIntent) {
        val id = openIntents.entries.firstOrNull { it.value == pi }?.key ?: return
        open(context, id)
    }

    /** 这条通知是不是我们挂着的取码岛（[PickupIslandClick] 只接管自己的岛）。 */
    fun owns(id: Int): Boolean = sources.containsKey(id)

    /** 这段文字是不是某个取码岛的码号行（胶囊态 B 区）。 */
    fun isCodeLine(text: CharSequence?): Boolean {
        if (text.isNullOrEmpty() || codeLines.isEmpty()) return false
        val t = text.toString()
        return codeLines.values.any { it == t }
    }

    /** 码号行的原文：码 + 「+N」。胶囊和展开态都显示完整码，放不下由 [PickupIslandMarquee] 滚动。 */
    private fun codeLine(code: String, extra: Int): String = if (extra > 0) "$code +$extra" else code

    /** 通知 id 由 taskId 生成：同一个 Task 再识别会原地更新同一个岛。 */
    fun idOf(taskId: Int): Int = ID_BASE + (taskId and 0xFFFF)

    /** 这个 Task 当前挂着的岛显示的（码, 状态）；没有岛返回 null。 */
    fun current(taskId: Int): Pair<String, PickupIsland.Status>? =
        results[idOf(taskId)]?.let { it.code to it.status }

    /** 岛的来源与码（点「已取」前取，用来记「当天已取」）。 */
    fun entryOf(id: Int): Pair<Source, String>? {
        val s = sources[id] ?: return null
        val r = results[id] ?: return null
        return s to r.code
    }

    /** PendingIntent 按目标 binder 比较，系统反序列化出来的副本也认得。 */
    fun ownsIntent(pi: PendingIntent?): Boolean = pi != null && openIntents.values.any { it == pi }

    /** 能下拉开小窗的岛：有原 Task 的。短信来源的岛没有可开的窗口，下拉条不给。 */
    fun slidesIntent(pi: PendingIntent?): Boolean =
        pi != null && openIntents.entries.any { (id, p) -> p == pi && !isText(id) }

    fun done(context: Context, id: Int) {
        sources[id]?.takeIf { it.taskId != NO_TASK }?.let {
            fromIsland.remove(it.taskId)
            alipayIds.remove(it.taskId)
            tellServer(context, PickupReturn.ACTION_FORGET, it.taskId)
        }
        textMore.remove(id)
        PickupProof.forget(id)
        sources.remove(id)
        openIntents.remove(id)
        results.remove(id)
        codeLines.remove(id)
        context.getSystemService(NotificationManager::class.java).cancel(id)
        hookCtx?.log(Log.INFO, "[$TAG] 已取：id=$id")
    }

    fun clear(context: Context?) {
        val nm = context?.getSystemService(NotificationManager::class.java)
        for (id in sources.keys) runCatching { nm?.cancel(id) }
        if (context != null) for (s in sources.values) if (s.taskId != NO_TASK) tellServer(context, PickupReturn.ACTION_FORGET, s.taskId)
        sources.clear()
        textMore.clear()
        codeLines.clear()
        fromIsland.clear()
        openIntents.clear()
        results.clear()
        alipayIds.clear()
        PickupProof.clear()
    }

    private fun startFromRecents(context: Context, s: Source): Boolean {
        val options = listOfNotNull(
            FanShortcuts.miuiOptions(context, s.pkg),
            FanShortcuts.publicOptions(context, withBounds = false),
            ActivityOptions.makeBasic(),
        )
        val atm = runCatching {
            Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
        }.getOrNull() ?: return false
        val m = runCatching {
            atm.javaClass.getMethod("startActivityFromRecents", Int::class.javaPrimitiveType, Bundle::class.java)
        }.getOrNull() ?: return false
        for (o in options) {
            val res = runCatching { m.invoke(atm, s.taskId, o.toBundle()) as Int }
                .onFailure { hookCtx?.log(Log.WARN, "[$TAG] 回原 Task 失败 task=${s.taskId}", it) }
                .getOrNull() ?: continue
            hookCtx?.log(Log.INFO, "[$TAG] 回原 Task：task=${s.taskId} res=$res")
            if (res >= 0) return true
        }
        return false
    }

    private fun focusParam(
        code: String,
        place: String?,
        brand: String,
        status: String,
        ready: Boolean,
        accent: String,
        islandAccent: String,
        doneIntent: Intent,
        /** 同一条短信里其余码的个数：岛上写成「+N」。 */
        extra: Int = 0,
    ): String {
        val plus = if (extra > 0) "+$extra" else ""
        val iconPic = JSONObject().put("type", 1).put("pic", KEY_ICON).put("picDark", KEY_ICON)
        val island = JSONObject()
            .put("islandProperty", 2)
            .put("islandPriority", 1)
            .put("islandTimeout", ISLAND_TIMEOUT_S)
            .put("dismissIsland", false)
            .put("highlightColor", islandAccent)
            .put(
                "bigIslandArea",
                JSONObject()
                    .put("imageTextInfoLeft", JSONObject().put("type", 1).put("picInfo", iconPic))
                    .put(
                        "textInfo",
                        JSONObject()
                            .put("title", codeLine(code, extra))
                            .put("narrowFont", true)
                            .put("showHighlightColor", ready),
                    ),
            )
            .put("smallIslandArea", JSONObject().put("picInfo", iconPic))
        val footer = if (place.isNullOrBlank()) brand else "$brand · $place"
        val v2 = JSONObject()
            .put("protocol", 1)
            .put("business", "tsuzuri_pickup")
            .put("updatable", true)
            .put("enableFloat", true)
            .put("islandFirstFloat", true)
            .put("isShowNotification", true)
            .put("ticker", code + plus)
            .put("tickerPic", KEY_ICON)
            .put("aodTitle", code + plus)
            .put("aodPic", KEY_ICON)
            .put("param_island", island)
            // ── 展开态：模版 11 ──
            // highlightInfo.title 与 content 同行水平排布，不塞门店名以免把偏长码号挤省略
            .put(
                "highlightInfo",
                JSONObject()
                    .put("title", codeLine(code, extra))
                    .put("picFunction", KEY_GLYPH)
                    .put("picFunctionDark", KEY_GLYPH_DARK),
            )
            .put("picInfo", iconPic)
            .put(
                "hintInfo",
                JSONObject()
                    .put("type", 2)
                    .put("content", footer)
                    .put("title", status)
                    .put(
                        "actionInfo",
                        JSONObject()
                            .put("action", DONE_ACTION_KEY)
                            .put("actionTitle", "已取")
                            .put("actionTitleColor", "#FFFFFF")
                            .put("actionTitleColorDark", "#FFFFFF")
                            .put("actionBgColor", accent)
                            .put("actionBgColorDark", accent)
                            .put("actionIntentType", 2)
                            .put("actionIntent", doneIntent.toUri(Intent.URI_INTENT_SCHEME)),
                    ),
            )
        return JSONObject().put("param_v2", v2).toString()
    }

    /**
     * 品类图标：模块自绘的线条图（`ic_pickup_glyph_*`，按名字从模块 APK 取，与聚合支付取快捷方式图标同法），
     * 透明底、铺满图标位 —— 2026-11-29 真机：加了深灰底块再内缩一圈后线条只剩六成大，用户嫌小。
     * 深浅两套（插件深色读 `picFunctionDark`，浅色读 `picFunction`），各自着色。取不到资源时退回单字。
     */
    private fun categoryBitmap(context: Context, glyph: PickupIsland.Glyph, tint: Int): Bitmap {
        val side = 96
        val drawable = runCatching {
            val res = context.packageManager.getResourcesForApplication(MODULE_PACKAGE)
            val id = res.getIdentifier("ic_pickup_glyph_${glyph.id}", "drawable", MODULE_PACKAGE)
            if (id != 0) res.getDrawable(id, null) else null
        }.getOrNull() ?: return glyphBitmap(
            when (glyph) {
                PickupIsland.Glyph.DRINK -> "饮"
                PickupIsland.Glyph.FOOD -> "餐"
                PickupIsland.Glyph.PARCEL -> "件"
                PickupIsland.Glyph.TICKET -> "号"
            },
            TILE_COLOR,
        )
        val bmp = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        drawable.mutate().setTint(tint)
        // 矢量图自己四周留了约 15% 空白（线条在 24 格里的 3.5～20.5），往外扩把它裁掉，线条撑满图标位
        val bleed = (side * 0.15f).toInt()
        drawable.setBounds(-bleed, -bleed, side + bleed, side + bleed)
        drawable.draw(Canvas(bmp))
        return bmp
    }

    private const val TILE_COLOR = 0xFF2C2C2A.toInt()
    private const val GLYPH_LIGHT = 0xFF1F1F1F.toInt()

    /** 单字图标：深色圆角底 + 白色单字，用作无图兜底。 */
    private fun glyphBitmap(text: String, bg: Int): Bitmap {
        val side = 96
        val bmp = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bg }
        c.drawRoundRect(RectF(0f, 0f, side.toFloat(), side.toFloat()), side / 4f, side / 4f, p)
        p.color = Color.WHITE
        p.textSize = side * 0.5f
        p.typeface = Typeface.DEFAULT_BOLD
        p.textAlign = Paint.Align.CENTER
        val y = side / 2f - (p.descent() + p.ascent()) / 2f
        c.drawText(text, side / 2f, y, p)
        return bmp
    }

    private fun accentOf(bmp: Bitmap): String = try {
        val n = 24
        val small = Bitmap.createScaledBitmap(bmp, n, n, true)
        val px = IntArray(n * n)
        small.getPixels(px, 0, n, 0, 0, n, n)
        if (small !== bmp) small.recycle()
        CoverAccent.pick(px) ?: DEFAULT_ACCENT
    } catch (_: Throwable) {
        DEFAULT_ACCENT
    }

    private fun collapse(context: Context) {
        runCatching {
            val sbm = context.getSystemService("statusbar") ?: return
            sbm.javaClass.getMethod("collapsePanels").invoke(sbm)
        }
    }

    private fun ensureChannel(context: Context) {
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "取码上岛", NotificationManager.IMPORTANCE_DEFAULT).apply {
                        setSound(null, null)
                        enableVibration(false)
                    },
                )
            }
        }
    }
}
