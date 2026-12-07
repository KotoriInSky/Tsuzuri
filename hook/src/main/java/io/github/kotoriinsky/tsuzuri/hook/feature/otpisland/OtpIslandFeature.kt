package io.github.kotoriinsky.tsuzuri.hook.feature.otpisland

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import android.widget.Toast
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.Keys
import io.github.kotoriinsky.tsuzuri.core.OtpIsland
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import io.github.kotoriinsky.tsuzuri.hook.feature.gesture.SystemUiEnv
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 验证码超级岛（SystemUI 侧，[Catalog.OTP_ISLAND]）。
 *
 * - 复用 SystemUI 的 `MiuiNotificationListener` 监听短信/邮件/银行等全通知验证码，无需短信权限；
 * - 默认收到即自动复制（带 `EXTRA_IS_SENSITIVE` 敏感标记）并挂起纯超级岛展示；
 * - 锁屏态隐藏验证码明文，解锁态直接展示数字；
 * - 展开态提供「复制」「清除」两枚按钮，支持复制/清除后顺手划掉原通知；超时或原通知消失自动消亡。
 */
internal object OtpIslandFeature : Feature(Catalog.require(Catalog.OTP_ISLAND)) {

    private const val TAG = "FP-OtpIsland"
    private const val LISTENER = "com.android.systemui.statusbar.notification.MiuiNotificationListener"
    private const val LISTENER_AOSP = "com.android.systemui.statusbar.NotificationListener"
    private const val CHANNEL = "tsuzuri_otp_island"
    private const val PIC_APP = "otp_app_icon"
    private const val ACTION_COPY_KEY = "miui.focus.action_otp_copy"
    private const val ACTION_DISMISS_KEY = "miui.focus.action_otp_dismiss"
    private const val BROADCAST_ACTION = "io.github.kotoriinsky.tsuzuri.OTP_ISLAND_ACTION"
    private const val SENDER_PERMISSION = "android.permission.STATUS_BAR_SERVICE"
    private const val EXTRA_OP = "op"
    private const val EXTRA_CODE = "code"
    private const val EXTRA_SOURCE_KEY = "source_key"
    private const val EXTRA_ISLAND_ID = "island_id"
    private const val OP_COPY = "copy"
    private const val OP_DISMISS = "dismiss"
    private const val BASE_ISLAND_ID = 0x546400
    private const val DEDUPE_MS = 15_000L

    private val main = Handler(Looper.getMainLooper())
    private val nextId = AtomicInteger(BASE_ISLAND_ID)

    private data class ActiveEntry(
        val islandId: Int,
        val sourceKey: String,
        val code: String,
        val timeoutRunnable: Runnable,
    )

    /** source sbn.key -> 活跃岛记录。 */
    private val activeBySource = ConcurrentHashMap<String, ActiveEntry>()
    /** (pkg|code) -> 最近触发时间戳，15 秒去重。 */
    private val recentCodes = ConcurrentHashMap<String, Long>()
    private val appIconCache = ConcurrentHashMap<String, Icon>()

    @Volatile private var hostContext: Context? = null
    @Volatile private var hookCtx: HookContext? = null
    @Volatile private var listenerRef: Any? = null
    @Volatile private var receiver: BroadcastReceiver? = null

    override fun supportsProcess(processName: String, isSystemServer: Boolean): Boolean =
        !isSystemServer && processName == "com.android.systemui"

    override fun install(ctx: HookContext): InstallReport {
        val host = SystemUiEnv.context() ?: return InstallReport(0, notes = listOf("系统界面尚未就绪"))
        hostContext = host
        hookCtx = ctx

        var listenerCls: Class<*>? = null
        for (name in listOf(LISTENER, LISTENER_AOSP)) {
            listenerCls = runCatching { Class.forName(name, false, ctx.classLoader) }.getOrNull()
            if (listenerCls != null) break
        }
        if (listenerCls == null) {
            return InstallReport(0, missing = listOf(LISTENER, LISTENER_AOSP))
        }

        registerActionReceiver(host)

        var hooked = 0
        val missing = mutableListOf<String>()

        // 局部变量别叫 onPosted：Kotlin 会把 onPosted(sbn) 解析成 Method.invoke(sbn)（Java 的 invoke
        // 可当 () 运算符），把私有 fun onPosted 遮住 —— 2026-12-01 起验证码岛因此从未生效
        val postedMethod = findMethod(
            listenerCls,
            "onNotificationPosted",
            StatusBarNotification::class.java,
            NotificationListenerService.RankingMap::class.java,
        ) ?: findMethod(listenerCls, "onNotificationPosted", StatusBarNotification::class.java)

        if (postedMethod != null) {
            track(ctx.module.hook(postedMethod).intercept { chain ->
                val res = chain.proceed()
                if (chain.thisObject != null) listenerRef = chain.thisObject
                val sbn = chain.args.getOrNull(0) as? StatusBarNotification
                if (sbn != null) {
                    runCatching { this.onPosted(sbn) }
                        .onFailure { ctx.log(Log.WARN, "$TAG: 处理验证码通知失败", it) }
                }
                res
            })
            hooked++
        } else {
            missing.add("onNotificationPosted")
        }

        val removedMethod = findMethod(
            listenerCls,
            "onNotificationRemoved",
            StatusBarNotification::class.java,
            NotificationListenerService.RankingMap::class.java,
            Int::class.javaPrimitiveType!!,
        ) ?: findMethod(
            listenerCls,
            "onNotificationRemoved",
            StatusBarNotification::class.java,
            NotificationListenerService.RankingMap::class.java,
        ) ?: findMethod(listenerCls, "onNotificationRemoved", StatusBarNotification::class.java)

        if (removedMethod != null) {
            track(ctx.module.hook(removedMethod).intercept { chain ->
                val res = chain.proceed()
                val sbn = chain.args.getOrNull(0) as? StatusBarNotification
                if (sbn != null) {
                    runCatching { dismissIslandBySource(sbn.key) }
                }
                res
            })
            hooked++
        } else {
            missing.add("onNotificationRemoved")
        }

        return InstallReport(hooked, missing)
    }

    override fun uninstall() {
        val ctx = hostContext
        val rcv = receiver
        receiver = null
        if (ctx != null && rcv != null) {
            runCatching { ctx.unregisterReceiver(rcv) }
        }
        val snapshot = activeBySource.values.toList()
        activeBySource.clear()
        recentCodes.clear()
        appIconCache.clear()
        main.post {
            val nm = ctx?.getSystemService(NotificationManager::class.java)
            for (entry in snapshot) {
                main.removeCallbacks(entry.timeoutRunnable)
                runCatching { nm?.cancel(entry.islandId) }
            }
        }
        listenerRef = null
        hookCtx = null
        super.uninstall()
    }

    private fun onPosted(sbn: StatusBarNotification) {
        val prefs = HookRegistry.prefs()
        if (!prefs.isEnabled(Catalog.OTP_ISLAND)) return
        val host = hostContext ?: return

        val n = sbn.notification ?: return
        val extras = n.extras ?: Bundle.EMPTY
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val text = bigText?.takeIf { it.isNotBlank() }
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()
        val appLabel = resolveAppLabel(host, sbn.packageName)

        val match = OtpIsland.extract(
            packageName = sbn.packageName,
            title = title,
            text = text,
            subText = subText,
            appLabel = appLabel,
            isOngoing = sbn.isOngoing || (n.flags and Notification.FLAG_ONGOING_EVENT) != 0,
            isGroupSummary = (n.flags and Notification.FLAG_GROUP_SUMMARY) != 0,
            hasExistingFocus = extras.containsKey("miui.focus.param"),
        ) ?: return

        val now = SystemClock.elapsedRealtime()
        val dedupeKey = "${match.packageName}|${match.code}"
        val prev = recentCodes[dedupeKey]
        if (prev != null && now - prev < DEDUPE_MS) return
        recentCodes[dedupeKey] = now
        if (recentCodes.size > 32) {
            recentCodes.entries.removeIf { now - it.value > DEDUPE_MS * 2 }
        }

        val autoCopy = prefs.rawBoolean(Keys.pref(Catalog.OTP_ISLAND, OtpIsland.PREF_AUTO_COPY), OtpIsland.DEFAULT_AUTO_COPY)
        val timeoutSec = (prefs.rawFloatOrNull(Keys.pref(Catalog.OTP_ISLAND, OtpIsland.PREF_TIMEOUT_SEC))
            ?: OtpIsland.DEFAULT_TIMEOUT_SEC)
            .toLong().coerceIn(OtpIsland.MIN_TIMEOUT_SEC.toLong(), OtpIsland.MAX_TIMEOUT_SEC.toLong())

        val sourceKey = sbn.key
        main.post {
            if (autoCopy) {
                copySensitiveToClipboard(host, match.code)
            }
            postOtpIsland(host, sourceKey, match, autoCopy, timeoutSec)
        }
    }

    private fun postOtpIsland(
        host: Context,
        sourceKey: String,
        match: OtpIsland.OtpMatch,
        autoCopied: Boolean,
        timeoutSec: Long,
    ) {
        val nm = host.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(nm)

        // 若同一源通知已有岛，复用其 islandId 并重置超时
        val old = activeBySource.remove(sourceKey)
        if (old != null) main.removeCallbacks(old.timeoutRunnable)
        val islandId = old?.islandId ?: nextId.getAndIncrement()

        val km = host.getSystemService(KeyguardManager::class.java)
        val locked = km?.isKeyguardLocked == true
        val visibleCode = if (locked) "收到验证码" else match.code
        val subLine = when {
            locked -> "${match.sender} · 解锁后查看"
            autoCopied -> "${match.sender} · 已自动复制"
            else -> "${match.sender} · 验证码"
        }

        val appIcon = resolveAppIcon(host, match.packageName)
        val picObj = JSONObject().put("type", 1).put("pic", PIC_APP).put("picDark", PIC_APP)

        val bigIsland = JSONObject()
            .put(
                "imageTextInfoLeft",
                JSONObject()
                    .put("type", 1)
                    .put("picInfo", picObj)
                    .put("textInfo", JSONObject().put("title", "")),
            )
            .put(
                "textInfo",
                JSONObject()
                    .put("title", visibleCode)
                    .put("narrowFont", false),
            )

        val smallIsland = JSONObject().put("picInfo", picObj)

        val copyPi = buildActionPendingIntent(host, islandId * 2, OP_COPY, match.code, sourceKey, islandId)
        val dismissPi = buildActionPendingIntent(host, islandId * 2 + 1, OP_DISMISS, match.code, sourceKey, islandId)

        val copyAction = Notification.Action.Builder(null, "复制", copyPi).build()
        val dismissAction = Notification.Action.Builder(null, "清除", dismissPi).build()

        val actionBundle = Bundle().apply {
            putParcelable(ACTION_COPY_KEY, copyAction)
            putParcelable(ACTION_DISMISS_KEY, dismissAction)
        }

        val btnArr = JSONArray()
            .put(
                JSONObject()
                    .put("type", 0)
                    .put("action", ACTION_COPY_KEY)
                    .put("actionTitle", "复制")
                    .put("actionBgColor", "#1677FF")
                    .put("actionBgColorDark", "#1677FF")
                    .put("actionTitleColor", "#FFFFFF")
                    .put("actionTitleColorDark", "#FFFFFF"),
            )
            .put(
                JSONObject()
                    .put("type", 0)
                    .put("action", ACTION_DISMISS_KEY)
                    .put("actionTitle", "清除"),
            )

        val param = JSONObject()
            .put("protocol", 1)
            .put("updatable", true)
            .put("enableFloat", true)
            .put("timeout", (timeoutSec * 1000L).toInt())
            .put("isShowNotification", false)
            .put("islandFirstFloat", true)
            .put("business", "tsuzuri_otp")
            .put("notifyId", "com.android.systemui.$CHANNEL.$islandId")
            .put("content", subLine)
            .put("ticker", "${match.sender} $visibleCode")
            .put("aodTitle", visibleCode)
            .put("tickerPic", PIC_APP)
            .put("tickerPicDark", PIC_APP)
            .put("aodPic", PIC_APP)
            .put(
                "param_island",
                JSONObject()
                    .put("islandPriority", 2)
                    .put("islandTimeout", (timeoutSec * 1000L).toInt())
                    .put("islandProperty", 1)
                    .put("bigIslandArea", bigIsland)
                    .put("smallIslandArea", smallIsland),
            )
            .put(
                "iconTextInfo",
                JSONObject()
                    .put(
                        "animIconInfo",
                        JSONObject().put("type", 0).put("src", PIC_APP).put("srcDark", PIC_APP),
                    )
                    .put("title", visibleCode)
                    .put("content", subLine),
            )
            .put("textButton", btnArr)

        val pics = Bundle().apply { putParcelable(PIC_APP, appIcon) }
        val focusExtras = Bundle().apply {
            putBoolean("show_notification", false)
            putString("miui.focus.param", JSONObject().put("param_v2", param).toString())
            putBundle("miui.focus.pics", pics)
            putBundle("miui.focus.actions", actionBundle)
            putString("miui.targetPkg", match.packageName)
        }

        val notif = Notification.Builder(host, CHANNEL)
            .setSmallIcon(appIcon)
            .setContentTitle(visibleCode)
            .setContentText(subLine)
            .setContentIntent(copyPi)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setExtras(focusExtras)
            .build()

        runCatching { nm.notify(islandId, notif) }
            .onSuccess {
                val timeoutTask = Runnable { dismissIslandBySource(sourceKey) }
                activeBySource[sourceKey] = ActiveEntry(islandId, sourceKey, match.code, timeoutTask)
                main.postDelayed(timeoutTask, timeoutSec * 1000L)
                hookCtx?.log(
                    Log.INFO,
                    "$TAG: 验证码上岛 sender=${match.sender} len=${match.code.length} autoCopy=$autoCopied locked=$locked",
                )
            }
            .onFailure {
                hookCtx?.log(Log.WARN, "$TAG: 发送验证码超级岛失败", it)
            }
    }

    private fun registerActionReceiver(host: Context) {
        if (receiver != null) return
        val rcv = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != BROADCAST_ACTION) return
                val op = intent.getStringExtra(EXTRA_OP) ?: return
                val code = intent.getStringExtra(EXTRA_CODE) ?: ""
                val sourceKey = intent.getStringExtra(EXTRA_SOURCE_KEY) ?: ""
                val islandId = intent.getIntExtra(EXTRA_ISLAND_ID, -1)

                val dismissOrigin = HookRegistry.prefs().rawBoolean(
                    Keys.pref(Catalog.OTP_ISLAND, OtpIsland.PREF_DISMISS_ORIGIN),
                    OtpIsland.DEFAULT_DISMISS_ORIGIN,
                )

                when (op) {
                    OP_COPY -> {
                        if (code.isNotEmpty()) {
                            copySensitiveToClipboard(host, code)
                            Toast.makeText(host, "已复制验证码 $code", Toast.LENGTH_SHORT).show()
                        }
                        dismissIsland(sourceKey, islandId)
                        if (dismissOrigin && sourceKey.isNotEmpty()) {
                            cancelSourceNotification(sourceKey)
                        }
                    }
                    OP_DISMISS -> {
                        dismissIsland(sourceKey, islandId)
                        if (sourceKey.isNotEmpty()) {
                            cancelSourceNotification(sourceKey)
                        }
                    }
                }
            }
        }
        val filter = IntentFilter(BROADCAST_ACTION)
        runCatching {
            host.registerReceiver(rcv, filter, SENDER_PERMISSION, main, Context.RECEIVER_NOT_EXPORTED)
            receiver = rcv
        }.onFailure {
            hookCtx?.log(Log.WARN, "$TAG: 注册按钮广播接收器失败", it)
        }
    }

    private fun buildActionPendingIntent(
        host: Context,
        requestCode: Int,
        op: String,
        code: String,
        sourceKey: String,
        islandId: Int,
    ): PendingIntent {
        val intent = Intent(BROADCAST_ACTION)
            .setPackage(host.packageName)
            .putExtra(EXTRA_OP, op)
            .putExtra(EXTRA_CODE, code)
            .putExtra(EXTRA_SOURCE_KEY, sourceKey)
            .putExtra(EXTRA_ISLAND_ID, islandId)
        return PendingIntent.getBroadcast(
            host,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun copySensitiveToClipboard(host: Context, code: String) {
        runCatching {
            val cm = host.getSystemService(ClipboardManager::class.java) ?: return
            val clip = ClipData.newPlainText("验证码", code).apply {
                description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
            cm.setPrimaryClip(clip)
        }.onFailure {
            hookCtx?.log(Log.WARN, "$TAG: 写入剪贴板失败", it)
        }
    }

    private fun cancelSourceNotification(sourceKey: String) {
        val listener = listenerRef ?: return
        runCatching {
            listener.javaClass.getMethod("cancelNotification", String::class.java).invoke(listener, sourceKey)
        }.onFailure {
            hookCtx?.log(Log.WARN, "$TAG: 划掉原通知失败 key=$sourceKey", it)
        }
    }

    private fun dismissIslandBySource(sourceKey: String) {
        val entry = activeBySource.remove(sourceKey) ?: return
        main.removeCallbacks(entry.timeoutRunnable)
        main.post {
            runCatching {
                hostContext?.getSystemService(NotificationManager::class.java)?.cancel(entry.islandId)
            }
        }
    }

    private fun dismissIsland(sourceKey: String, fallbackIslandId: Int) {
        val entry = if (sourceKey.isNotEmpty()) activeBySource.remove(sourceKey) else null
        if (entry != null) main.removeCallbacks(entry.timeoutRunnable)
        val id = entry?.islandId ?: fallbackIslandId
        if (id >= BASE_ISLAND_ID) {
            main.post {
                runCatching {
                    hostContext?.getSystemService(NotificationManager::class.java)?.cancel(id)
                }
            }
        }
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (nm.getNotificationChannel(CHANNEL) != null) return
        val ch = NotificationChannel(CHANNEL, "验证码超级岛", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun resolveAppLabel(host: Context, pkg: String): String? = runCatching {
        val pm = host.packageManager
        val ai = pm.getApplicationInfo(pkg, 0)
        pm.getApplicationLabel(ai)?.toString()
    }.getOrNull()

    private fun resolveAppIcon(host: Context, pkg: String): Icon {
        appIconCache[pkg]?.let { return it }
        val icon = runCatching {
            val d = host.packageManager.getApplicationIcon(pkg)
            val size = 96
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            d.setBounds(0, 0, size, size)
            d.draw(canvas)
            Icon.createWithBitmap(bmp)
        }.getOrElse {
            Icon.createWithResource(host, android.R.drawable.ic_dialog_email)
        }
        if (appIconCache.size > 24) appIconCache.clear()
        appIconCache[pkg] = icon
        return icon
    }

    private fun findMethod(cls: Class<*>, name: String, vararg params: Class<*>): java.lang.reflect.Method? {
        var c: Class<*>? = cls
        while (c != null) {
            try {
                return c.getDeclaredMethod(name, *params).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                c = c.superclass
            }
        }
        return null
    }
}
