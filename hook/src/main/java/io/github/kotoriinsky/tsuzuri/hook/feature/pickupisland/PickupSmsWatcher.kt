package io.github.kotoriinsky.tsuzuri.hook.feature.pickupisland

import android.app.Notification
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.service.notification.StatusBarNotification
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.Keys
import io.github.kotoriinsky.tsuzuri.core.PickupRules
import io.github.kotoriinsky.tsuzuri.core.PickupText
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.libxposed.api.XposedInterface

/**
 * 取码入口 B：收到取件短信时上岛（docs/107）。
 *
 * 挂在 SystemUI 自己的通知监听 `MiuiNotificationListener.onNotificationPosted` 上 —— SystemUI 本来就收全部通知，
 * 不用另申请通知使用权，也不读短信库（不要 READ_SMS）。只看短信 App 的通知，文字交给 [PickupText]，
 * 认出来源和码才上岛；认不出来源的一律放行（§12 第 4 条：没有通用兜底）。
 *
 * - 子开关「短信识别」默认关；关着时这里只做一次布尔判断就放行。每条通知现读开关，改完立刻生效。
 * - 只认 [FRESH_MS] 内发出的通知：SystemUI 重启时监听会把通知栏里的旧短信再报一遍，不能让点过「已取」的码再冒出来。
 * - 同一条短信的通知更新（已读、合并）会再报一次：按「来源 + 码」只上一次岛。
 * - 终态短信（「已被取出」）不新上岛，已有的岛也不动（只有点「已取」才销岛，§12 第 3 条）。
 * - 日志不带短信原文和码，只记来源 id、码的个数。
 *
 * **待验证**（docs/107 §13）：澎湃的「通知类短信」会不会被折叠成不发通知；短信通知的正文是不是完整原文。
 */
internal object PickupSmsWatcher {

    private const val TAG = "FP-PickupIsland"
    private const val LISTENER = "com.android.systemui.statusbar.notification.MiuiNotificationListener"
    private const val LISTENER_AOSP = "com.android.systemui.statusbar.NotificationListener"
    private const val FRESH_MS = 10 * 60_000L
    private const val MAX_SEEN = 64

    private val handles = ArrayList<XposedInterface.HookHandle>(1)
    private val main = Handler(Looper.getMainLooper())

    /** 已经上过岛的「来源 | 码」，只在主线程读写。 */
    private val seen = LinkedHashSet<String>()

    private var hookCtx: HookContext? = null
    private var smsPackages: Set<String> = emptySet()

    /** 返回装上的 hook 数（0 = 没找到监听方法，短信识别不可用）。 */
    fun install(ctx: HookContext, context: Context): Int {
        hookCtx = ctx
        smsPackages = buildSet {
            add("com.android.mms")
            runCatching { Telephony.Sms.getDefaultSmsPackage(context) }.getOrNull()?.let(::add)
        }
        for (name in listOf(LISTENER, LISTENER_AOSP)) {
            val method = runCatching {
                Class.forName(name, false, ctx.classLoader).getDeclaredMethod(
                    "onNotificationPosted",
                    StatusBarNotification::class.java,
                    android.service.notification.NotificationListenerService.RankingMap::class.java,
                )
            }.getOrNull() ?: continue
            val h = ctx.module.hook(method).intercept { chain ->
                runCatching { onPosted(context, chain.getArg(0) as? StatusBarNotification) }
                    .onFailure { ctx.log(Log.WARN, "[$TAG] 短信：处理通知失败", it) }
                chain.proceed()
            }
            handles.add(h)
            ctx.log(Log.INFO, "[$TAG] 短信：通知监听已挂上 $name sms=$smsPackages")
            return 1
        }
        ctx.log(Log.WARN, "[$TAG] 短信：找不到 onNotificationPosted，短信识别不可用")
        return 0
    }

    fun uninstall() {
        for (h in handles) runCatching { h.unhook() }
        handles.clear()
        main.post { seen.clear() }
        hookCtx = null
    }

    /** 在通知监听的线程上调：先做便宜的判断，认出来再切主线程上岛。 */
    private fun onPosted(context: Context, sbn: StatusBarNotification?) {
        sbn ?: return
        val pkg = sbn.packageName
        val watched = pkg in smsPackages || PickupRules.builtin.sources.any { pkg in it.packages }
        if (!watched || !enabled()) return
        if (System.currentTimeMillis() - sbn.postTime > FRESH_MS) return
        val (title, body) = textOf(sbn.notification) ?: return
        val hit = PickupText.extract(body, pkg)
            ?: title?.takeIf { PickupText.signOf(body) == null }?.let { PickupText.extract("【$it】$body", pkg) }
        if (hit == null) {
            hookCtx?.log(Log.DEBUG, "[$TAG] 短信：pkg=$pkg 不认（sign=${PickupText.signOf(body) != null}）")
            return
        }
        main.post { onHit(context, hit) }
    }

    private fun onHit(context: Context, hit: PickupText.Hit) {
        if (hit.final) {
            hookCtx?.log(Log.INFO, "[$TAG] 短信：source=${hit.sourceId} 是终态，不上岛")
            return
        }
        val key = hit.sourceId + "|" + hit.codes.joinToString(",")
        if (!seen.add(key)) return
        while (seen.size > MAX_SEEN) seen.remove(seen.first())
        PickupIslandPresenter.postText(context, hit)
    }

    private fun enabled(): Boolean =
        HookRegistry.prefs().isEnabled(Catalog.PICKUP_ISLAND) &&
            (hookCtx?.prefs?.rawBoolean(Keys.pref(Catalog.PICKUP_ISLAND, PickupText.PREF), false) ?: false)

    /** （标题, 正文）：正文优先长文本，其次普通正文，再其次 MessagingStyle 的最后一条。 */
    private fun textOf(n: Notification): Pair<String?, String>? {
        val ex = n.extras ?: return null
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val body = ex.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: ex.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            ?: runCatching {
                ex.getParcelableArray(Notification.EXTRA_MESSAGES, Bundle::class.java)?.lastOrNull()?.getCharSequence("text")?.toString()
            }.getOrNull()
        return body?.takeIf { it.isNotBlank() }?.let { title to it }
    }
}
