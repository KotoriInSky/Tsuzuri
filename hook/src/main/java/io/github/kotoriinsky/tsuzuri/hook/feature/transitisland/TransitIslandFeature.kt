package io.github.kotoriinsky.tsuzuri.hook.feature.transitisland

import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.RemoteViews
import android.widget.TextView
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.Keys
import io.github.kotoriinsky.tsuzuri.core.ScopeTarget
import io.github.kotoriinsky.tsuzuri.core.RideRecord
import io.github.kotoriinsky.tsuzuri.core.RideStationTrail
import io.github.kotoriinsky.tsuzuri.core.TransitIsland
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
 * 出行上岛（SystemUI 侧，[Catalog.TRANSIT_ISLAND]）。
 *
 *  1. 地图/公交常驻通知转超级岛：接管高德、百度、腾讯、Google Maps 等未自带 `miui.focus.param`
 *     的常驻导航/公交通知（含 `RemoteViews` 文本提取兜底），透传 `miui.targetPkg` 与 `contentIntent`；
 *  2. 地铁进站乘车码超级岛：接收负一屏 `aireco` 转发的进出站围栏广播，挂出「地铁乘车码」超级岛，
 *     支持一键直达支付宝/小米钱包/云闪付/微信乘车码，离站或 20 分钟后自动收起。
 */
internal object TransitIslandFeature : Feature(Catalog.require(Catalog.TRANSIT_ISLAND)) {

    private const val TAG = "FP-TransitIsland"
    /** 展开态线路条单行最大宽度（dp）。 */
    private const val STRIP_ROW_MAX_DP = 296f
    private const val LISTENER = "com.android.systemui.statusbar.notification.MiuiNotificationListener"
    private const val LISTENER_AOSP = "com.android.systemui.statusbar.NotificationListener"
    private const val CHANNEL = "tsuzuri_transit_island"
    private const val PIC_NAV = "transit_nav_icon"
    private const val PIC_METRO = "transit_metro_icon"
    private const val ACTION_METRO_OPEN = "miui.focus.action_metro_open"
    private const val ACTION_METRO_CLOSE = "miui.focus.action_metro_close"
    private const val ACTION_NAV_CLOSE = "miui.focus.action_nav_close"
    private const val BROADCAST_BTN = "io.github.kotoriinsky.tsuzuri.TRANSIT_ISLAND_BTN"
    private const val SENDER_PERMISSION = "android.permission.STATUS_BAR_SERVICE"
    private const val EXTRA_OP = "op"
    private const val EXTRA_NAV_KEY = "nav_key"
    private const val OP_OPEN_METRO = "open_metro"
    private const val OP_CLOSE_METRO = "close_metro"
    private const val OP_CLOSE_NAV = "close_nav"
    private const val BASE_NAV_ID = 0x547400
    private const val METRO_ISLAND_ID = 0x5474FF
    private const val METRO_AUTO_EXPIRE_MS = 20L * 60L * 1000L
    /** 到达目的地后 25 秒自动超时退出导航岛，避免地图通知滞留状态栏。 */
    private const val NAV_ARRIVED_EXPIRE_MS = 25_000L
    /** 导航通知连续 10 分钟无任何更新时的僵死兜底超时退出。 */
    private const val NAV_STALE_EXPIRE_MS = 10L * 60L * 1000L
    /** 同站手动关闭/亮码后的屏蔽时长（仅限同一站，换到下一站立即放行）。 */
    private const val METRO_SAME_STATION_SUPPRESS_MS = 8L * 60L * 1000L
    private const val CAPSULE_TEXT_SIZE_SP = 14f
    private const val MARQUEE_GAP = "     "

    private data class NavSignature(
        val leftCapsule: String,
        val rightCapsule: String,
        val title: String,
        val subtitle: String,
        val arrived: Boolean,
        val maneuver: TransitIsland.NavManeuver,
    )

    private val main = Handler(Looper.getMainLooper())
    private val nextNavId = AtomicInteger(BASE_NAV_ID)
    private val activeNavIslands = ConcurrentHashMap<String, Int>()
    private val activeNavPkgs = ConcurrentHashMap<String, String>()
    private val lastNavSignatures = ConcurrentHashMap<String, NavSignature>()
    private val dismissedNavKeys = ConcurrentHashMap.newKeySet<String>()
    private val nativeFocusKeysByPkg = ConcurrentHashMap<String, MutableSet<String>>()
    private val navExpireTasks = ConcurrentHashMap<String, Runnable>()
    private val appIconCache = ConcurrentHashMap<String, Icon>()
    private val navManeuverIconCache = ConcurrentHashMap<TransitIsland.NavManeuver, Icon>()

    @Volatile private var hostContext: Context? = null
    @Volatile private var hookCtx: HookContext? = null
    @Volatile private var metroReceiver: BroadcastReceiver? = null
    @Volatile private var btnReceiver: BroadcastReceiver? = null
    @Volatile private var lastMetroIntentUri: String = ""
    @Volatile private var lastMetroNativePkg: String = ""
    @Volatile private var lastDomesticGeoCity: String = ""
    @Volatile private var activeMetroStation: String = ""
    @Volatile private var activeMetroRiding: Boolean = false
    /** 本程已到站轨迹：丢掉小爱建议乘车中「回跳两站以前」的误报。 */
    private val rideTrail = RideStationTrail()
    @Volatile private var dismissedMetroStation: String = ""
    @Volatile private var dismissedUntilMs: Long = 0L
    private val metroExpireRunnable = Runnable { cancelMetroIsland() }

    override val installId: String = "${Catalog.TRANSIT_ISLAND}.sysui"

    override fun supportsProcess(processName: String, isSystemServer: Boolean): Boolean =
        !isSystemServer && processName == ScopeTarget.SYSTEM_UI.packageName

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

        registerReceivers(host)

        var hooked = 0
        val missing = mutableListOf<String>()

        val onPosted = findMethod(
            listenerCls,
            "onNotificationPosted",
            StatusBarNotification::class.java,
            NotificationListenerService.RankingMap::class.java,
        ) ?: findMethod(listenerCls, "onNotificationPosted", StatusBarNotification::class.java)

        if (onPosted != null) {
            track(ctx.module.hook(onPosted).intercept { chain ->
                val res = chain.proceed()
                val sbn = chain.args.getOrNull(0) as? StatusBarNotification
                if (sbn != null) {
                    runCatching { onNotificationPosted(sbn) }
                        .onFailure { ctx.log(Log.WARN, "$TAG: 处理地图通知失败", it) }
                }
                res
            })
            hooked++
        } else {
            missing.add("onNotificationPosted")
        }

        val onRemoved = findMethod(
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

        if (onRemoved != null) {
            track(ctx.module.hook(onRemoved).intercept { chain ->
                val res = chain.proceed()
                val sbn = chain.args.getOrNull(0) as? StatusBarNotification
                if (sbn != null) {
                    runCatching { onNotificationRemoved(sbn) }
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
        metroReceiver?.let { r -> runCatching { ctx?.unregisterReceiver(r) } }
        btnReceiver?.let { r -> runCatching { ctx?.unregisterReceiver(r) } }
        metroReceiver = null
        btnReceiver = null
        main.removeCallbacks(metroExpireRunnable)
        for (task in navExpireTasks.values) main.removeCallbacks(task)
        navExpireTasks.clear()

        val ids = activeNavIslands.values.toList()
        activeNavIslands.clear()
        activeNavPkgs.clear()
        lastNavSignatures.clear()
        dismissedNavKeys.clear()
        nativeFocusKeysByPkg.clear()
        appIconCache.clear()
        navManeuverIconCache.clear()
        activeMetroStation = ""
        activeMetroRiding = false
        rideTrail.reset()
        dismissedMetroStation = ""
        dismissedUntilMs = 0L
        main.post {
            val nm = ctx?.getSystemService(NotificationManager::class.java)
            for (id in ids) runCatching { nm?.cancel(id) }
            runCatching { nm?.cancel(METRO_ISLAND_ID) }
        }
        hookCtx = null
        super.uninstall()
    }

    private fun onNotificationPosted(sbn: StatusBarNotification) {
        val prefs = HookRegistry.prefs()
        if (!prefs.isEnabled(Catalog.TRANSIT_ISLAND)) return
        val navOn = prefs.rawBoolean(
            Keys.pref(Catalog.TRANSIT_ISLAND, TransitIsland.PREF_NAV_NOTIFY),
            TransitIsland.DEFAULT_NAV_NOTIFY,
        )
        if (!navOn) return
        if (sbn.packageName !in TransitIsland.MAP_PACKAGES) return

        val n = sbn.notification ?: return
        val extras = n.extras ?: Bundle.EMPTY
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val text = bigText?.takeIf { it.isNotBlank() }
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()

        // 高德/百度手动导航常将真正转向/距离/站数藏在自定义 RemoteViews 中，始终补抽合并
        val extraLines = buildList {
            for (line in extractRemoteViewsTexts(n.bigContentView)) {
                if (line !in this) add(line)
            }
            for (line in extractRemoteViewsTexts(n.contentView)) {
                if (line !in this) add(line)
            }
        }

        val isOngoing = sbn.isOngoing || (n.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val hasFocus = extras.containsKey("miui.focus.param")
        val pkg = sbn.packageName
        if (hasFocus) {
            nativeFocusKeysByPkg.computeIfAbsent(pkg) { ConcurrentHashMap.newKeySet() }.add(sbn.key)
            // 同包名地图 App 已启用系统原生焦点岛，立即撤掉我们补发的手动导航岛，彻底防止双岛并存
            cancelNavIslandsForPackage(pkg)
            return
        } else {
            removeNativeFocusKey(pkg, sbn.key)
            if (hasActiveNativeFocus(pkg)) {
                cancelNavIsland(sbn.key)
                return
            }
        }
        if (sbn.key in dismissedNavKeys) return

        if (isOngoing) {
            hookCtx?.log(
                Log.DEBUG,
                "$TAG: 地图常驻通知 pkg=$pkg hasFocus=$hasFocus title=${title?.take(24)} text=${text?.take(32)} rv=${extraLines.size}",
            )
        }
        val spec = TransitIsland.parseMapNotification(
            packageName = pkg,
            title = title,
            text = text,
            subText = subText,
            extraLines = extraLines,
            isOngoing = isOngoing,
            isGroupSummary = (n.flags and Notification.FLAG_GROUP_SUMMARY) != 0,
            hasExistingFocus = false,
        ) ?: run {
            cancelNavIsland(sbn.key)
            return
        }

        val host = hostContext ?: return
        val sourceKey = sbn.key
        main.post { postNavIsland(host, sourceKey, n, spec) }
    }

    private fun onNotificationRemoved(sbn: StatusBarNotification) {
        removeNativeFocusKey(sbn.packageName, sbn.key)
        dismissedNavKeys.remove(sbn.key)
        cancelNavIsland(sbn.key)
    }

    private fun removeNativeFocusKey(pkg: String, key: String) {
        val set = nativeFocusKeysByPkg[pkg] ?: return
        set.remove(key)
        if (set.isEmpty()) nativeFocusKeysByPkg.remove(pkg, set)
    }

    private fun hasActiveNativeFocus(pkg: String): Boolean =
        nativeFocusKeysByPkg[pkg]?.isNotEmpty() == true

    private fun cancelNavIslandsForPackage(pkg: String) {
        val toCancel = activeNavPkgs.entries.filter { it.value == pkg }.map { it.key }
        for (key in toCancel) {
            cancelNavIsland(key)
        }
    }

    private fun resolveNavManeuverIcon(maneuver: TransitIsland.NavManeuver): Icon =
        navManeuverIconCache.computeIfAbsent(maneuver) {
            Icon.createWithBitmap(NavManeuverIcons.render(it))
        }

    private fun postNavIsland(
        host: Context,
        sourceKey: String,
        orig: Notification,
        spec: TransitIsland.NavIslandSpec,
    ) {
        val nm = host.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(nm)

        val isNew = !activeNavIslands.containsKey(sourceKey)
        val sig = NavSignature(
            leftCapsule = spec.leftCapsule,
            rightCapsule = spec.rightCapsule,
            title = spec.title,
            subtitle = spec.subtitle,
            arrived = spec.arrived,
            maneuver = spec.maneuver,
        )
        // 内容完全未变时跳过重复 notify，避免胶囊跑马灯动画每隔一秒被重置闪烁
        if (!isNew && lastNavSignatures[sourceKey] == sig) {
            scheduleNavExpire(sourceKey, if (spec.arrived) NAV_ARRIVED_EXPIRE_MS else NAV_STALE_EXPIRE_MS, spec.arrived)
            return
        }

        val islandId = activeNavIslands.computeIfAbsent(sourceKey) { nextNavId.getAndIncrement() }
        activeNavPkgs[sourceKey] = spec.packageName
        lastNavSignatures[sourceKey] = sig

        val icon = resolveNavManeuverIcon(spec.maneuver)
        val picObj = JSONObject().put("type", 1).put("pic", PIC_NAV).put("picDark", PIC_NAV)
        val closePi = buildNavClosePendingIntent(host, islandId, sourceKey)
        val actionBundle = Bundle().apply {
            putParcelable(ACTION_NAV_CLOSE, Notification.Action.Builder(null, "关闭", closePi).build())
        }
        val btnArr = JSONArray().put(
            JSONObject()
                .put("type", 0)
                .put("action", ACTION_NAV_CLOSE)
                .put("actionTitle", "关闭"),
        )

        val bigIsland = JSONObject()
            .put(
                "imageTextInfoLeft",
                JSONObject()
                    .put("type", 1)
                    .put("picInfo", picObj)
                    .put("textInfo", JSONObject().put("title", spec.leftCapsule).put("narrowFont", false)),
            )
            .put(
                "textInfo",
                JSONObject()
                    .put("title", spec.rightCapsule)
                    .put("narrowFont", false),
            )

        val smallIsland = JSONObject().put("picInfo", picObj)
        val tickerText = if (spec.leftCapsule.isNotEmpty()) "${spec.leftCapsule} · ${spec.rightCapsule}" else spec.rightCapsule

        val param = JSONObject()
            .put("protocol", 1)
            .put("updatable", true)
            // 仅首次上岛允许浮出，乘车/导航途中后续进度刷新静默更新胶囊，不反复弹窗提示
            .put("enableFloat", isNew)
            .put("timeout", Int.MAX_VALUE)
            .put("isShowNotification", false)
            .put("islandFirstFloat", isNew)
            .put("business", "tsuzuri_nav_${spec.packageName}")
            .put("notifyId", "com.android.systemui.$CHANNEL.$islandId")
            .put("content", spec.subtitle)
            .put("ticker", tickerText)
            .put("aodTitle", tickerText)
            .put("tickerPic", PIC_NAV)
            .put("tickerPicDark", PIC_NAV)
            .put("aodPic", PIC_NAV)
            .put(
                "param_island",
                JSONObject()
                    .put("islandPriority", 2)
                    .put("islandTimeout", Int.MAX_VALUE)
                    .put("islandProperty", 1)
                    .put("bigIslandArea", bigIsland)
                    .put("smallIslandArea", smallIsland),
            )
            .put(
                "iconTextInfo",
                JSONObject()
                    .put(
                        "animIconInfo",
                        JSONObject().put("type", 0).put("src", PIC_NAV).put("srcDark", PIC_NAV),
                    )
                    .put("title", spec.title)
                    .put("content", spec.subtitle),
            )
            .put("textButton", btnArr)

        val pics = Bundle().apply { putParcelable(PIC_NAV, icon) }
        val focusExtras = Bundle().apply {
            putBoolean("show_notification", false)
            putString("miui.focus.param", JSONObject().put("param_v2", param).toString())
            putBundle("miui.focus.pics", pics)
            putBundle("miui.focus.actions", actionBundle)
            putString("miui.targetPkg", spec.packageName)
        }

        val notif = Notification.Builder(host, CHANNEL)
            .setSmallIcon(icon)
            .setContentTitle(spec.title)
            .setContentText(spec.subtitle)
            .setContentIntent(orig.contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setExtras(focusExtras)
            .build()

        runCatching { nm.notify(islandId, notif) }
            .onSuccess {
                scheduleCapsuleMarquee(host, spec.leftCapsule, spec.rightCapsule)
                scheduleNavExpire(sourceKey, if (spec.arrived) NAV_ARRIVED_EXPIRE_MS else NAV_STALE_EXPIRE_MS, spec.arrived)
                hookCtx?.log(
                    Log.INFO,
                    "$TAG: 已挂出导航岛 mode=${spec.mode} maneuver=${spec.maneuver} left=${spec.leftCapsule} right=${spec.rightCapsule} arrived=${spec.arrived} float=$isNew",
                )
            }
            .onFailure { hookCtx?.log(Log.WARN, "$TAG: 发送导航超级岛失败", it) }
    }

    private fun scheduleNavExpire(sourceKey: String, delayMs: Long, arrived: Boolean) {
        navExpireTasks.remove(sourceKey)?.let { main.removeCallbacks(it) }
        val task = Runnable {
            navExpireTasks.remove(sourceKey)
            hookCtx?.log(Log.INFO, "$TAG: 导航岛超时自动退出 arrived=$arrived key=$sourceKey")
            cancelNavIsland(sourceKey)
        }
        navExpireTasks[sourceKey] = task
        main.postDelayed(task, delayMs)
    }

    private fun postMetroIsland(
        host: Context,
        station: String,
        lines: String,
        lineItems: List<TransitIsland.LineBadge>,
        detail: String,
        reminderOnly: Boolean = false,
        cityId: String = "",
        cityName: String = "",
        riding: Boolean = false,
        silentUpdate: Boolean = false,
    ) {
        val nm = host.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(nm)

        val provider = HookRegistry.prefs().rawString(
            Keys.pref(Catalog.TRANSIT_ISLAND, TransitIsland.PREF_METRO_PROVIDER),
            TransitIsland.DEFAULT_PROVIDER,
        ) ?: TransitIsland.DEFAULT_PROVIDER
        val providerPkg = if (reminderOnly) host.packageName else TransitIsland.metroProviderPackage(provider, lastMetroNativePkg)
        val iconPkg = TransitIsland.metroProviderIconPackage(provider, lastMetroNativePkg)
        val firstLine = lineItems.firstOrNull()
        val primaryColorHex = firstLine?.color ?: "#1677FF"
        val resolvedCityId = if (reminderOnly) {
            cityId
        } else {
            TransitIsland.inferDomesticCityId(cityId, station, lines, lastMetroIntentUri, lastDomesticGeoCity)
        }
        // 右上角与胶囊左侧统一展示城市地铁徽章：优先加载官方裁切资产，缺失时回退矢量绘制
        val badgeBitmap = loadBadgeAssetBitmap(host, resolvedCityId) ?: OverseasMetroBadges.render(
            density = host.resources.displayMetrics.density,
            cityId = resolvedCityId,
            firstLineName = firstLine?.name.orEmpty(),
            colorHex = primaryColorHex,
        )
        val providerAppBitmap = if (reminderOnly) null else resolveAppBitmap(host, iconPkg)
        val icon = Icon.createWithBitmap(badgeBitmap)
        val picObj = JSONObject().put("type", 1).put("pic", PIC_METRO).put("picDark", PIC_METRO)
        val leftCapsule = if (riding) "乘坐中" else station
        val rightCapsule = if (riding) station else TransitIsland.compactCapsuleLines(lines)
        val cardSubtitle = lines.ifBlank { detail }
        // 展开态标题只给当前站点，保持极简聚焦
        val expandTitle = station
        val shouldFloat = !riding && !silentUpdate

        val bigIsland = JSONObject()
            .put(
                "imageTextInfoLeft",
                JSONObject()
                    .put("type", 1)
                    .put("picInfo", picObj)
                    .put("textInfo", JSONObject().put("title", leftCapsule).put("narrowFont", false)),
            )
            .put(
                "textInfo",
                JSONObject()
                    .put("title", rightCapsule)
                    .put("narrowFont", false),
            )

        val smallIsland = JSONObject().put("picInfo", picObj)

        val openPi = buildBtnPendingIntent(host, METRO_ISLAND_ID * 2, OP_OPEN_METRO)
        val closePi = buildBtnPendingIntent(host, METRO_ISLAND_ID * 2 + 1, OP_CLOSE_METRO)

        val actionBundle = Bundle().apply {
            if (!reminderOnly) {
                putParcelable(ACTION_METRO_OPEN, Notification.Action.Builder(null, "亮码", openPi).build())
            }
            putParcelable(ACTION_METRO_CLOSE, Notification.Action.Builder(null, "关闭", closePi).build())
        }
        val btnArr = JSONArray().apply {
            if (!reminderOnly) {
                put(
                    JSONObject()
                        .put("type", 0)
                        .put("action", ACTION_METRO_OPEN)
                        .put("actionTitle", "亮码")
                        .put("actionBgColor", "#1677FF")
                        .put("actionBgColorDark", "#1677FF")
                        .put("actionTitleColor", "#FFFFFF")
                        .put("actionTitleColorDark", "#FFFFFF"),
                )
            }
            put(
                JSONObject()
                    .put("type", 0)
                    .put("action", ACTION_METRO_CLOSE)
                    .put("actionTitle", "关闭"),
            )
        }

        val param = JSONObject()
            .put("protocol", 1)
            .put("updatable", true)
            .put("enableFloat", shouldFloat)
            .put("timeout", METRO_AUTO_EXPIRE_MS.toInt())
            .put("isShowNotification", false)
            .put("islandFirstFloat", shouldFloat)
            .put("business", "tsuzuri_metro_qr")
            .put("notifyId", "com.android.systemui.$CHANNEL.$METRO_ISLAND_ID")
            .put("content", cardSubtitle)
            .put("ticker", "$leftCapsule · $rightCapsule")
            .put("aodTitle", station)
            .put("tickerPic", PIC_METRO)
            .put("tickerPicDark", PIC_METRO)
            .put("aodPic", PIC_METRO)
            .put(
                "param_island",
                JSONObject()
                    .put("islandPriority", 2)
                    .put("islandTimeout", METRO_AUTO_EXPIRE_MS.toInt())
                    .put("islandProperty", 1)
                    .put("bigIslandArea", bigIsland)
                    .put("smallIslandArea", smallIsland),
            )
            .put(
                "iconTextInfo",
                JSONObject()
                    .put("animIconInfo", JSONObject().put("type", 0).put("src", PIC_METRO).put("srcDark", PIC_METRO))
                    .put("title", expandTitle)
                    .put("content", cardSubtitle),
            )
            .put("textButton", btnArr)

        val customExpandRv = buildMetroExpandRemoteViews(
            host = host,
            station = expandTitle,
            lineItems = lineItems,
            badgeBitmap = badgeBitmap,
            providerAppBitmap = providerAppBitmap,
            openPi = openPi,
            closePi = closePi,
            reminderOnly = reminderOnly,
        )

        val pics = Bundle().apply { putParcelable(PIC_METRO, icon) }
        val focusExtras = Bundle().apply {
            putBoolean("show_notification", false)
            putString("miui.focus.param", JSONObject().put("param_v2", param).toString())
            putBundle("miui.focus.pics", pics)
            putBundle("miui.focus.actions", actionBundle)
            putString("miui.targetPkg", providerPkg)
            if (customExpandRv != null) {
                // DynamicIslandUtils:437 — 带 miui.focus.rv 时缩小态改读扁平的 miui.focus.param.custom
                putString("miui.focus.param.custom", param.toString())
                putParcelable("miui.focus.rv", customExpandRv)
                putParcelable("miui.focus.rv.island.expand", customExpandRv)
            }
        }

        val notif = Notification.Builder(host, CHANNEL)
            .setSmallIcon(icon)
            .setContentTitle(station)
            .setContentText(cardSubtitle)
            .setContentIntent(if (reminderOnly) closePi else openPi)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setExtras(focusExtras)
            .build()

        runCatching { nm.notify(METRO_ISLAND_ID, notif) }
            .onSuccess {
                val stationChanged = activeMetroStation != station
                activeMetroStation = station
                activeMetroRiding = riding
                if (dismissedMetroStation != station) {
                    dismissedMetroStation = ""
                    dismissedUntilMs = 0L
                }
                if (!reminderOnly && (stationChanged || !riding)) {
                    notifyDomesticAnchor(
                        host = host,
                        active = true,
                        station = station,
                        lines = lines,
                        lineColor = primaryColorHex,
                        lineItems = TransitIsland.encodeLineItems(lineItems),
                        cityId = resolvedCityId,
                        riding = riding,
                    )
                }
                main.removeCallbacks(metroExpireRunnable)
                main.postDelayed(metroExpireRunnable, METRO_AUTO_EXPIRE_MS)
                // 大岛弹出后与缩回胶囊后各巡检一次，对超长站名/线路 TextView 启用循环滚动并锁定 14sp 字号
                scheduleCapsuleMarquee(host, leftCapsule, rightCapsule)
                hookCtx?.log(
                    Log.INFO,
                    "$TAG: 已挂出地铁岛 station=$station riding=$riding float=$shouldFloat badges=${lineItems.size} reminderOnly=$reminderOnly provider=$provider",
                )
            }
            .onFailure { hookCtx?.log(Log.WARN, "$TAG: 发送地铁岛失败", it) }
    }

    private data class MarqueeState(
        val fullText: String,
        val targetSizePx: Float,
        val animator: ValueAnimator?,
    )

    private fun scheduleCapsuleMarquee(host: Context, leftText: String, rightText: String) {
        val density = host.resources.displayMetrics.density
        val leftMaxPx = (56f * density).toInt()
        val rightMaxPx = (64f * density).toInt()
        val fadePx = (8f * density).toInt()
        val delays = longArrayOf(200L, 800L, 2500L, 4500L)
        for (delay in delays) {
            main.postDelayed({
                applyIslandMarquee(leftText, rightText, leftMaxPx, rightMaxPx, fadePx)
            }, delay)
        }
    }

    private fun applyIslandMarquee(
        leftText: String,
        rightText: String,
        leftMaxPx: Int,
        rightMaxPx: Int,
        fadePx: Int,
    ) {
        val islandRoots = getDynamicIslandRoots()
        var matched = 0
        for (root in islandRoots) {
            walkTextViews(root) { tv ->
                // 只作用于小米胶囊态专用的 TimerTextEffectView，绝不压缩展开态大岛标题
                if (!tv.javaClass.name.contains("TimerTextEffectView")) return@walkTextViews
                val raw = tv.text?.toString()?.trim().orEmpty()
                if (raw.isEmpty()) return@walkTextViews
                val cleanRaw = raw.trimEnd('…', '.')
                val prevState = tv.tag as? MarqueeState
                val (fullText, limitPx) = when {
                    leftText.isNotEmpty() && matchesCapsuleText(raw, cleanRaw, prevState?.fullText, leftText) ->
                        leftText to leftMaxPx
                    rightText.isNotEmpty() && matchesCapsuleText(raw, cleanRaw, prevState?.fullText, rightText) ->
                        rightText to rightMaxPx
                    else -> return@walkTextViews
                }

                val beforePx = tv.textSize
                val beforeGravity = tv.gravity
                val beforeFilters = tv.filters?.size ?: 0
                val targetPx = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP,
                    CAPSULE_TEXT_SIZE_SP,
                    tv.resources.displayMetrics,
                )
                // 系统官方模板的展开态大标题（~55px）也复用 TimerTextEffectView，高于胶囊字号 1.15 倍的一律跳过不压字号
                if (tv.textSize > targetPx * 1.15f) return@walkTextViews
                enforceCapsuleFontSize(tv, targetPx)

                val singlePx = tv.paint.measureText(fullText)
                if (singlePx > limitPx) {
                    val loopText = "$fullText$MARQUEE_GAP$fullText"
                    val cyclePx = tv.paint.measureText("$fullText$MARQUEE_GAP").toInt().coerceAtLeast(1)
                    // 先清字数限制与右对齐，再开启单行水平滚动并写入双份循环文本，避免被截断或右对齐偏移
                    if (tv.filters.isNotEmpty()) tv.filters = emptyArray()
                    tv.maxWidth = limitPx
                    tv.maxEms = Int.MAX_VALUE
                    tv.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    tv.isSingleLine = true
                    tv.setHorizontallyScrolling(true)
                    tv.ellipsize = null
                    tv.isHorizontalFadingEdgeEnabled = true
                    tv.setFadingEdgeLength(fadePx)
                    if (tv.text?.toString() != loopText || tv.text !is String) {
                        tv.text = loopText
                    }
                    tv.requestLayout()
                    startSeamlessLoopScroll(tv, fullText, cyclePx, targetPx)
                    matched++
                    hookCtx?.log(
                        Log.INFO,
                        "$TAG: 胶囊循环滚动 text=$fullText beforePx=${beforePx.toInt()} targetPx=${targetPx.toInt()} beforeGrav=$beforeGravity filters=$beforeFilters actualLen=${tv.text?.length}/${loopText.length} singlePx=${singlePx.toInt()} limitPx=$limitPx cyclePx=$cyclePx",
                    )
                } else {
                    prevState?.animator?.cancel()
                    if (tv.scrollX != 0) tv.scrollTo(0, 0)
                    if (tv.text?.toString() != fullText || tv.text !is String) {
                        tv.text = fullText
                    }
                    tv.tag = MarqueeState(fullText, targetPx, null)
                }
            }
        }
        if (matched > 0) {
            hookCtx?.log(Log.INFO, "$TAG: 已启用胶囊循环滚动 matched=$matched left=$leftText right=$rightText")
        }
    }

    private fun matchesCapsuleText(
        raw: String,
        cleanRaw: String,
        prevFullText: String?,
        target: String,
    ): Boolean =
        raw == target ||
            prevFullText == target ||
            raw.startsWith("$target$MARQUEE_GAP") ||
            (cleanRaw.length >= 2 && target.startsWith(cleanRaw))

    private fun enforceCapsuleFontSize(tv: TextView, targetPx: Float) {
        runCatching { tv.setAutoSizeTextTypeWithDefaults(TextView.AUTO_SIZE_TEXT_TYPE_NONE) }
        if (kotlin.math.abs(tv.textSize - targetPx) > 0.5f) {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, targetPx)
        }
        if (tv.textScaleX != 1f) tv.textScaleX = 1f
        if (tv.scaleX != 1f) tv.scaleX = 1f
        if (tv.scaleY != 1f) tv.scaleY = 1f
    }

    /**
     * 超级岛窗口为 FLAG_NOT_FOCUSABLE，系统 TextView.MARQUEE 因 hasWindowFocus()==false 不会启动。
     * 改用「双份拼接 + ValueAnimator(RESTART) 驱动 scrollTo」实现不依赖窗口焦点的单向无缝循环滚动，
     * 每帧同时守护 14sp 字号不被系统缩回小号，视图脱离时自动停止。
     */
    private fun startSeamlessLoopScroll(
        tv: TextView,
        fullText: String,
        cyclePx: Int,
        targetPx: Float,
    ) {
        if (cyclePx <= 4) return
        val existing = tv.tag as? MarqueeState
        if (existing != null && existing.fullText == fullText && existing.animator?.isRunning == true) {
            enforceCapsuleFontSize(tv, targetPx)
            return
        }
        existing?.animator?.cancel()
        tv.scrollTo(0, 0)

        val pxPerSec = 32f * tv.resources.displayMetrics.density
        val moveMs = ((cyclePx / pxPerSec) * 1000f).toLong().coerceIn(1800L, 9000L)
        val anim = ValueAnimator.ofInt(0, cyclePx).apply {
            duration = moveMs
            startDelay = 800L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            interpolator = LinearInterpolator()
            addUpdateListener { a ->
                if (!tv.isAttachedToWindow) {
                    a.cancel()
                    tv.scrollTo(0, 0)
                    return@addUpdateListener
                }
                enforceCapsuleFontSize(tv, targetPx)
                tv.scrollTo(a.animatedValue as Int, 0)
            }
        }
        tv.tag = MarqueeState(fullText, targetPx, anim)
        anim.start()
    }

    private fun getDynamicIslandRoots(): List<View> = runCatching {
        val wmgCls = Class.forName("android.view.WindowManagerGlobal")
        val instance = wmgCls.getMethod("getInstance").invoke(null)
        val views = wmgCls.getDeclaredField("mViews").apply { isAccessible = true }.get(instance) as? List<*>
            ?: return emptyList()
        val params = wmgCls.getDeclaredField("mParams").apply { isAccessible = true }.get(instance) as? List<*>
            ?: return emptyList()
        buildList {
            for (i in views.indices) {
                val root = views[i] as? View ?: continue
                val lp = params.getOrNull(i) as? android.view.WindowManager.LayoutParams ?: continue
                val title = lp.title?.toString().orEmpty()
                if (title.contains("DynamicIsland", ignoreCase = true) ||
                    title.contains("Island", ignoreCase = true)
                ) {
                    add(root)
                }
            }
        }
    }.getOrDefault(emptyList())

    private fun walkTextViews(view: View, onTextView: (TextView) -> Unit) {
        if (view is TextView) {
            onTextView(view)
            return
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                walkTextViews(view.getChildAt(i), onTextView)
            }
        }
    }

    private fun buildMetroExpandRemoteViews(
        host: Context,
        station: String,
        lineItems: List<TransitIsland.LineBadge>,
        badgeBitmap: Bitmap?,
        providerAppBitmap: Bitmap?,
        openPi: PendingIntent,
        closePi: PendingIntent,
        reminderOnly: Boolean = false,
    ): RemoteViews? = runCatching {
        val modPkg = "io.github.kotoriinsky.tsuzuri"
        val modCtx = host.createPackageContext(modPkg, Context.CONTEXT_IGNORE_SECURITY)
        val res = modCtx.resources
        val layoutId = res.getIdentifier("tsuzuri_metro_island_expand", "layout", modPkg)
        if (layoutId == 0) return null

        val stationId = res.getIdentifier("tsuzuri_metro_station", "id", modPkg)
        val iconId = res.getIdentifier("tsuzuri_metro_app_icon", "id", modPkg)
        val stripId = res.getIdentifier("tsuzuri_metro_lines_strip", "id", modPkg)
        val btnOpenId = res.getIdentifier("tsuzuri_metro_btn_open", "id", modPkg)
        val btnOpenIconId = res.getIdentifier("tsuzuri_metro_btn_open_icon", "id", modPkg)
        val btnCloseId = res.getIdentifier("tsuzuri_metro_btn_close", "id", modPkg)

        val rv = RemoteViews(modPkg, layoutId)
        rv.setTextViewText(stationId, station)
        if (badgeBitmap != null) {
            rv.setImageViewBitmap(iconId, badgeBitmap)
        }
        if (lineItems.isNotEmpty()) {
            val strip = renderLineBadgesStrip(host.resources.displayMetrics.density, lineItems)
            rv.setImageViewBitmap(stripId, strip)
            rv.setViewVisibility(stripId, View.VISIBLE)
        } else {
            rv.setViewVisibility(stripId, View.GONE)
        }
        if (reminderOnly) {
            rv.setViewVisibility(btnOpenId, View.GONE)
        } else {
            rv.setViewVisibility(btnOpenId, View.VISIBLE)
            if (btnOpenIconId != 0 && providerAppBitmap != null) {
                rv.setImageViewBitmap(btnOpenIconId, providerAppBitmap)
                rv.setViewVisibility(btnOpenIconId, View.VISIBLE)
            } else if (btnOpenIconId != 0) {
                rv.setViewVisibility(btnOpenIconId, View.GONE)
            }
            rv.setOnClickPendingIntent(btnOpenId, openPi)
        }
        rv.setOnClickPendingIntent(btnCloseId, closePi)
        rv
    }.onFailure {
        hookCtx?.log(Log.WARN, "$TAG: 构造方案 B 展开态 RemoteViews 失败，退回官方模板", it)
    }.getOrNull()

    /** 用 Canvas 矢量高清绘制横排多色地铁线路圆角胶囊条。 */
    /**
     * 展开态线路色块条：**不限条数**，一行放不下就换行（以前超过 320dp 的后几条直接丢掉，
     * 用户看不出少了线路）。行宽按展开卡内容区留余量取 [STRIP_ROW_MAX_DP]。
     */
    private fun renderLineBadgesStrip(density: Float, items: List<TransitIsland.LineBadge>): Bitmap {
        val d = density.coerceAtLeast(2f)
        val rowH = 26f * d
        val rowGap = 6f * d
        val padH = 8f * d
        val gap = 6f * d
        val radius = 6f * d
        val maxRowW = STRIP_ROW_MAX_DP * d
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 12f * d
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        // 先排版：每块的 (行, x, 宽)
        val widths = items.map { (textPaint.measureText(it.name) + padH * 2f).coerceAtMost(maxRowW) }
        val placed = ArrayList<Triple<Int, Float, Float>>(items.size)
        var row = 0
        var x = 0f
        var usedW = 0f
        for (w in widths) {
            if (x > 0f && x + w > maxRowW) {
                row++
                x = 0f
            }
            placed += Triple(row, x, w)
            x += w + gap
            usedW = maxOf(usedW, x - gap)
        }
        val rows = row + 1
        val totalW = (usedW + 2f * d).toInt().coerceAtLeast((60f * d).toInt())
        val totalH = (rows * rowH + (rows - 1) * rowGap).toInt()

        val bmp = Bitmap.createBitmap(totalW, totalH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val fm = textPaint.fontMetrics
        val rect = RectF()
        for (i in items.indices) {
            val item = items[i]
            val (r, px, w) = placed[i]
            val top = r * (rowH + rowGap)
            val hex = TransitIsland.resolveAccentColor(item.color)
            bgPaint.color = runCatching { Color.parseColor(hex) }.getOrDefault(0xFF1677FF.toInt())
            rect.set(px, top + 1f * d, px + w, top + rowH - 1f * d)
            canvas.drawRoundRect(rect, radius, radius, bgPaint)
            textPaint.color = if (TransitIsland.isLightHexColor(hex)) 0xFF111111.toInt() else Color.WHITE
            val baseline = top + rowH / 2f - (fm.ascent + fm.descent) / 2f
            canvas.save()
            canvas.clipRect(rect)
            canvas.drawText(item.name, px + padH, baseline, textPaint)
            canvas.restore()
        }
        return bmp
    }

    private fun registerReceivers(host: Context) {
        if (metroReceiver == null) {
            val rcv = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val sender = runCatching { sentFromPackage }.getOrNull()
                    if (intent.action == TransitIsland.ACTION_DOMESTIC_CITY_HINT) {
                        if (sender != null && sender != "android" && sender != ScopeTarget.SYSTEM_UI.packageName) return
                        val hinted = intent.getStringExtra(TransitIsland.EXTRA_METRO_CITY).orEmpty().trim()
                        if (hinted.isNotEmpty()) {
                            lastDomesticGeoCity = hinted
                        }
                        return
                    }
                    if (intent.action != TransitIsland.ACTION_METRO_EVENT) return
                    if (sender != null && sender != ScopeTarget.PERSONAL_ASSISTANT.packageName &&
                        sender != ScopeTarget.SYSTEM_UI.packageName &&
                        sender != "android"
                    ) {
                        return
                    }
                    val prefs = HookRegistry.prefs()
                    if (!prefs.isEnabled(Catalog.TRANSIT_ISLAND)) return
                    val metroOn = prefs.rawBoolean(
                        Keys.pref(Catalog.TRANSIT_ISLAND, TransitIsland.PREF_METRO_GEOFENCE),
                        TransitIsland.DEFAULT_METRO_GEOFENCE,
                    )
                    if (!metroOn) return

                    val active = intent.getBooleanExtra(TransitIsland.EXTRA_METRO_ACTIVE, false)
                    markRide(
                        host,
                        if (active) "metro_in" else "metro_out",
                        mapOf(
                            "sender" to sender.orEmpty(),
                            "station" to intent.getStringExtra(TransitIsland.EXTRA_METRO_STATION).orEmpty(),
                            "lines" to intent.getStringExtra(TransitIsland.EXTRA_METRO_LINES).orEmpty(),
                            "topic" to intent.getStringExtra(TransitIsland.EXTRA_METRO_TOPIC).orEmpty(),
                            "city" to intent.getStringExtra(TransitIsland.EXTRA_METRO_CITY).orEmpty()
                                .ifEmpty { lastDomesticGeoCity },
                            "riding" to intent.getBooleanExtra(TransitIsland.EXTRA_METRO_RIDING, false).toString(),
                            "current" to activeMetroStation,
                        ),
                    )
                    if (!active) {
                        val exitStation = intent.getStringExtra(TransitIsland.EXTRA_METRO_STATION)?.trim().orEmpty()
                        // 离站围栏触发：收起当前岛，并解除该站的同站屏蔽
                        if (exitStation.isNotEmpty() && exitStation == dismissedMetroStation) {
                            dismissedMetroStation = ""
                            dismissedUntilMs = 0L
                        }
                        cancelMetroIsland(notifyAnchor = false)
                        return
                    }
                    val station = intent.getStringExtra(TransitIsland.EXTRA_METRO_STATION)?.trim().orEmpty()
                    if (station.isEmpty()) return
                    val incomingRiding = intent.getBooleanExtra(TransitIsland.EXTRA_METRO_RIDING, false)
                    // 已有活跃站又收到新站，自动切入「乘坐中」静默更新，不跳大卡打扰
                    val effectiveRiding = incomingRiding || (activeMetroStation.isNotEmpty() && station != activeMetroStation)
                    val now = SystemClock.elapsedRealtime()
                    if (station == activeMetroStation && effectiveRiding == activeMetroRiding) {
                        markRide(host, "metro_drop", mapOf("station" to station, "why" to "same"))
                        return
                    }
                    if (effectiveRiding && !rideTrail.accept(station)) {
                        hookCtx?.log(Log.INFO, "$TAG: 乘车中回跳到已过站，按误报丢弃 station=$station current=$activeMetroStation")
                        markRide(host, "metro_drop", mapOf("station" to station, "why" to "trail", "current" to activeMetroStation))
                        return
                    }
                    // 仅屏蔽同一站（离开本站前不重复弹出）；到达新站时正常触发，不跨站误杀
                    if (!effectiveRiding && station == dismissedMetroStation && now < dismissedUntilMs) {
                        hookCtx?.log(
                            Log.INFO,
                            "$TAG: 同站屏蔽期内跳过重复提示 station=$station",
                        )
                        return
                    }
                    val lines = intent.getStringExtra(TransitIsland.EXTRA_METRO_LINES).orEmpty().trim()
                    val lineColor = intent.getStringExtra(TransitIsland.EXTRA_METRO_LINE_COLOR).orEmpty().trim()
                    val lineItems = TransitIsland.decodeLineItems(
                        encoded = intent.getStringExtra(TransitIsland.EXTRA_METRO_LINE_ITEMS),
                        fallbackLines = lines,
                        fallbackColor = lineColor,
                    )
                    val topic = intent.getStringExtra(TransitIsland.EXTRA_METRO_TOPIC).orEmpty().trim()
                    val cityId = intent.getStringExtra(TransitIsland.EXTRA_METRO_CITY).orEmpty().trim()
                    val cityName = intent.getStringExtra(TransitIsland.EXTRA_METRO_CITY_NAME).orEmpty().trim()
                    val reminderOnly = topic == TransitIsland.TOPIC_METRO_OVERSEAS
                    val detail = intent.getStringExtra(TransitIsland.EXTRA_METRO_DETAIL)
                        ?.takeIf { it.isNotBlank() } ?: if (reminderOnly) "附近地铁站" else "点击快速亮码进出站"
                    val nextIntentUri = intent.getStringExtra(TransitIsland.EXTRA_METRO_INTENT_URI).orEmpty().trim()
                    val nextNativePkg = intent.getStringExtra(TransitIsland.EXTRA_METRO_NATIVE_PKG).orEmpty().trim()
                    if (nextIntentUri.isNotEmpty()) lastMetroIntentUri = nextIntentUri
                    if (nextNativePkg.isNotEmpty()) lastMetroNativePkg = nextNativePkg
                    if (!effectiveRiding) rideTrail.reset(station)
                    postMetroIsland(
                        host = host,
                        station = station,
                        lines = lines,
                        lineItems = lineItems,
                        detail = detail,
                        reminderOnly = reminderOnly,
                        cityId = cityId,
                        cityName = cityName,
                        riding = effectiveRiding,
                        silentUpdate = effectiveRiding || activeMetroStation.isNotEmpty(),
                    )
                }
            }
            runCatching {
                val filter = IntentFilter().apply {
                    addAction(TransitIsland.ACTION_METRO_EVENT)
                    addAction(TransitIsland.ACTION_DOMESTIC_CITY_HINT)
                }
                host.registerReceiver(rcv, filter, Context.RECEIVER_EXPORTED)
                metroReceiver = rcv
            }.onFailure { hookCtx?.log(Log.WARN, "$TAG: 注册地铁围栏接收器失败", it) }
        }

        if (btnReceiver == null) {
            val rcv = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action != BROADCAST_BTN) return
                    when (intent.getStringExtra(EXTRA_OP)) {
                        OP_OPEN_METRO -> {
                            // 保持当前站名缩成胶囊，等实际驶离本站 > 300m 时再切为「乘坐中 | 当前站」
                            openMetroProvider(host)
                        }
                        OP_CLOSE_METRO -> {
                            markMetroActionHandled()
                            cancelMetroIsland()
                        }
                        OP_CLOSE_NAV -> {
                            val navKey = intent.getStringExtra(EXTRA_NAV_KEY).orEmpty()
                            if (navKey.isNotEmpty()) {
                                dismissedNavKeys.add(navKey)
                                cancelNavIsland(navKey)
                                hookCtx?.log(Log.INFO, "$TAG: 用户手动关闭导航岛 key=$navKey")
                            }
                        }
                    }
                }
            }
            runCatching {
                host.registerReceiver(rcv, IntentFilter(BROADCAST_BTN), SENDER_PERMISSION, main, Context.RECEIVER_NOT_EXPORTED)
                btnReceiver = rcv
            }.onFailure { hookCtx?.log(Log.WARN, "$TAG: 注册按钮接收器失败", it) }
        }
    }

    private fun openMetroProvider(host: Context) {
        val provider = HookRegistry.prefs().rawString(
            Keys.pref(Catalog.TRANSIT_ISLAND, TransitIsland.PREF_METRO_PROVIDER),
            TransitIsland.DEFAULT_PROVIDER,
        ) ?: TransitIsland.DEFAULT_PROVIDER

        // 1. 跟随小爱建议：优先直接拉起原生 intentContent；原生推荐微信时走负一屏小爱小程序能力
        if (provider == TransitIsland.PROVIDER_AUTO) {
            if (lastMetroIntentUri.isNotEmpty() && startIntentUri(host, lastMetroIntentUri)) return
            if (lastMetroNativePkg == "com.tencent.mm") {
                sendPaMetroLaunch(host, "com.tencent.mm")
                return
            }
            if (lastMetroNativePkg == "com.miui.tsmclient" &&
                startIntentUri(host, TransitIsland.metroProviderUri(TransitIsland.PROVIDER_WALLET)!!)
            ) {
                return
            }
            // 兜底支付宝乘车码
            if (startIntentUri(host, TransitIsland.metroProviderUri(TransitIsland.PROVIDER_ALIPAY)!!)) return
        }

        // 2. 指定微信乘车码：通过负一屏原生 VoiceAssistantAbility 直达微信乘车码小程序
        if (provider == TransitIsland.PROVIDER_WECHAT) {
            sendPaMetroLaunch(host, "com.tencent.mm")
            return
        }

        // 3. 其余提供方：优先 URI（含 intent:// 与 scheme://），失败回退包名启动
        val uri = TransitIsland.metroProviderUri(provider)
        if (uri != null && startIntentUri(host, uri)) return

        val pkg = TransitIsland.metroProviderPackage(provider, lastMetroNativePkg)
        runCatching {
            val launch = host.packageManager.getLaunchIntentForPackage(pkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (launch != null) host.startActivity(launch)
        }.onFailure { hookCtx?.log(Log.WARN, "$TAG: 打开乘车码应用失败 pkg=$pkg", it) }
    }

    private fun startIntentUri(host: Context, uriStr: String): Boolean = runCatching {
        val intent = if (uriStr.startsWith("intent:", ignoreCase = true)) {
            Intent.parseUri(uriStr, Intent.URI_INTENT_SCHEME)
        } else {
            Intent(Intent.ACTION_VIEW, Uri.parse(uriStr))
        }.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        host.startActivity(intent)
        true
    }.getOrDefault(false)

    private fun sendPaMetroLaunch(host: Context, pkg: String) {
        val intent = Intent(TransitIsland.ACTION_METRO_LAUNCH)
            .setPackage(ScopeTarget.PERSONAL_ASSISTANT.packageName)
            .putExtra(TransitIsland.EXTRA_METRO_NATIVE_PKG, pkg)
        host.sendBroadcast(intent)
        hookCtx?.log(Log.INFO, "$TAG: 已委托负一屏拉起乘车码 pkg=$pkg")
    }

    private fun buildBtnPendingIntent(host: Context, requestCode: Int, op: String): PendingIntent {
        val intent = Intent(BROADCAST_BTN)
            .setPackage(host.packageName)
            .putExtra(EXTRA_OP, op)
        return PendingIntent.getBroadcast(
            host,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildNavClosePendingIntent(host: Context, requestCode: Int, sourceKey: String): PendingIntent {
        val intent = Intent(BROADCAST_BTN)
            .setPackage(host.packageName)
            .putExtra(EXTRA_OP, OP_CLOSE_NAV)
            .putExtra(EXTRA_NAV_KEY, sourceKey)
        return PendingIntent.getBroadcast(
            host,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun cancelNavIsland(sourceKey: String) {
        navExpireTasks.remove(sourceKey)?.let { main.removeCallbacks(it) }
        activeNavPkgs.remove(sourceKey)
        lastNavSignatures.remove(sourceKey)
        val id = activeNavIslands.remove(sourceKey) ?: return
        main.post {
            runCatching { hostContext?.getSystemService(NotificationManager::class.java)?.cancel(id) }
        }
    }

    private fun markMetroActionHandled() {
        val current = activeMetroStation
        if (current.isNotEmpty()) {
            dismissedMetroStation = current
            dismissedUntilMs = SystemClock.elapsedRealtime() + METRO_SAME_STATION_SUPPRESS_MS
        }
    }

    private fun cancelMetroIsland(notifyAnchor: Boolean = true) {
        activeMetroStation = ""
        activeMetroRiding = false
        rideTrail.reset()
        main.removeCallbacks(metroExpireRunnable)
        if (notifyAnchor) {
            hostContext?.let { notifyDomesticAnchor(it, active = false, station = "") }
        }
        main.post {
            runCatching { hostContext?.getSystemService(NotificationManager::class.java)?.cancel(METRO_ISLAND_ID) }
        }
    }

    private fun notifyDomesticAnchor(
        host: Context,
        active: Boolean,
        station: String,
        lines: String = "",
        lineColor: String = "",
        lineItems: String = "",
        cityId: String = "",
        riding: Boolean = false,
    ) {
        val intent = Intent(TransitIsland.ACTION_DOMESTIC_ANCHOR)
            .setPackage("android")
            .putExtra(TransitIsland.EXTRA_METRO_ACTIVE, active)
            .putExtra(TransitIsland.EXTRA_METRO_STATION, station)
            .putExtra(TransitIsland.EXTRA_METRO_LINES, lines)
            .putExtra(TransitIsland.EXTRA_METRO_LINE_COLOR, lineColor)
            .putExtra(TransitIsland.EXTRA_METRO_LINE_ITEMS, lineItems)
            .putExtra(TransitIsland.EXTRA_METRO_CITY, cityId)
            .putExtra(TransitIsland.EXTRA_METRO_RIDING, riding)
        runCatching { host.sendBroadcast(intent) }
    }

    /** 乘车录制打开时，把原始报站与取舍结果送给 system_server 的 [RideRecorder]。 */
    private fun markRide(host: Context, kind: String, fields: Map<String, String>) {
        val prefs = HookRegistry.prefs()
        val on = prefs.rawBoolean(
            Keys.pref(Catalog.TRANSIT_ISLAND, TransitIsland.PREF_RIDE_RECORD),
            TransitIsland.DEFAULT_RIDE_RECORD,
        )
        if (!on) return
        val intent = Intent(RideRecord.ACTION_MARK)
            .setPackage("android")
            .putExtra(RideRecord.EXTRA_KIND, kind)
            .putExtra(RideRecord.EXTRA_FIELDS, RideRecord.encodeFields(fields))
        runCatching { host.sendBroadcast(intent) }
    }

    /** 优先从模块 assets/transit/badges/<cityId>.webp|.png 加载官方裁切地铁徽章。 */
    private fun loadBadgeAssetBitmap(host: Context, cityId: String): Bitmap? {
        val id = cityId.trim().lowercase()
        if (id.isEmpty()) return null
        return runCatching {
            val modCtx = host.createPackageContext("io.github.kotoriinsky.tsuzuri", Context.CONTEXT_IGNORE_SECURITY)
            val am = modCtx.assets
            for (ext in arrayOf("webp", "png")) {
                val path = "transit/badges/$id.$ext"
                val bmp = runCatching {
                    am.open(path).use { android.graphics.BitmapFactory.decodeStream(it) }
                }.getOrNull()
                if (bmp != null) return@runCatching bmp
            }
            null
        }.getOrNull()
    }

    private fun extractRemoteViewsTexts(rv: RemoteViews?): List<String> {
        if (rv == null) return emptyList()
        val out = mutableListOf<String>()
        runCatching {
            val actionsField = RemoteViews::class.java.getDeclaredField("mActions").apply { isAccessible = true }
            val actions = actionsField.get(rv) as? List<*> ?: return emptyList()
            for (action in actions) {
                if (action == null) continue
                val cls = action.javaClass
                val methodName = runCatching {
                    cls.getDeclaredField("methodName").apply { isAccessible = true }.get(action) as? String
                }.getOrNull() ?: continue
                if (methodName != "setText") continue
                val value = runCatching {
                    cls.getDeclaredField("value").apply { isAccessible = true }.get(action) as? CharSequence
                }.getOrNull()?.toString()?.trim()
                if (!value.isNullOrEmpty() && value !in out) {
                    out.add(value)
                    if (out.size >= 6) break
                }
            }
        }
        return out
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (nm.getNotificationChannel(CHANNEL) != null) return
        val ch = NotificationChannel(CHANNEL, "出行超级岛", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun resolveAppBitmap(host: Context, pkg: String): Bitmap? = runCatching {
        val d = host.packageManager.getApplicationIcon(pkg)
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        d.setBounds(0, 0, size, size)
        d.draw(canvas)
        bmp
    }.getOrNull()

    private fun resolveAppIcon(host: Context, pkg: String): Icon {
        appIconCache[pkg]?.let { return it }
        val icon = resolveAppBitmap(host, pkg)?.let { Icon.createWithBitmap(it) }
            ?: Icon.createWithResource(host, android.R.drawable.ic_menu_directions)
        if (appIconCache.size > 16) appIconCache.clear()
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
