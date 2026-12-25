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
import io.github.kotoriinsky.tsuzuri.core.LineStripLayout
import io.github.kotoriinsky.tsuzuri.core.MetroQuiet
import io.github.kotoriinsky.tsuzuri.core.MetroRoutes
import io.github.kotoriinsky.tsuzuri.core.MetroStay
import io.github.kotoriinsky.tsuzuri.core.ScopeTarget
import io.github.kotoriinsky.tsuzuri.core.RideRecord
import io.github.kotoriinsky.tsuzuri.core.RideStationTrail
import io.github.kotoriinsky.tsuzuri.core.RideCapsule
import io.github.kotoriinsky.tsuzuri.core.RideEngine
import io.github.kotoriinsky.tsuzuri.core.RideTracker
import io.github.kotoriinsky.tsuzuri.core.TransitIsland
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.feature.island.IslandCapsuleMarquee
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
 *     支持一键直达支付宝/小米钱包/云闪付/微信乘车码，出站或 20 分钟后自动收起。
 */
internal object TransitIslandFeature : Feature(Catalog.require(Catalog.TRANSIT_ISLAND)) {

    private const val TAG = "FP-TransitIsland"
    /** 展开态线路条单行最大宽度（dp）。 */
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
    private const val MOD_PKG = "io.github.kotoriinsky.tsuzuri"
    private const val SEQ_ASSET = "transit/metro_sequences.json"
    /** 压着的报站到点后再多等一点，免得和 deferUntil 卡在同一毫秒。 */
    private const val DEFER_SLACK_MS = 300L
    private const val RIDE_LEFT_MAX_DP = 72f
    private const val RIDE_MARQUEE_DELAY_MS = 700L
    private const val DEFER_MAX_HELD = 3
    /** 只靠停站推算最多撑这么久：出站后换高铁 / 汽车，气压起伏也像列车，不能一直往后推。 */
    private const val METRO_PREDICT_MAX_MS = 30L * 60L * 1000L
    /** 到达目的地后 25 秒自动超时退出导航岛，避免地图通知滞留状态栏。 */
    private const val NAV_ARRIVED_EXPIRE_MS = 25_000L
    /** 导航通知连续 10 分钟无任何更新时的僵死兜底超时退出。 */
    private const val NAV_STALE_EXPIRE_MS = 10L * 60L * 1000L
    /** 走离站台后岛再留多久：够走到闸机；换乘站还要留出换乘步行和候车。 */
    private const val METRO_EXIT_KEEP_MS = 8L * 60L * 1000L
    private const val METRO_TRANSFER_KEEP_MS = 12L * 60L * 1000L
    /** 出站时点过亮码，留一会儿防扫码失败再点一次。 */
    private const val METRO_EXIT_AFTER_CODE_MS = 60_000L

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
    /** 本程已到站轨迹：丢掉小爱建议乘车中「回跳两站以前」的误报。停站序列没加载好时用。 */
    private val rideTrail = RideStationTrail()
    /** 停站序列（docs/109）：后台加载，加载好之前退回 [rideTrail]。 */
    @Volatile private var metroRoutes: MetroRoutes? = null
    @Volatile private var routesLoading = false
    /** 停站检测 + 站序匹配：拦误报、认停站、给出下一站。只在 [rideLock] 内访问。 */
    private var rideEngine: RideEngine? = null
    private val rideLock = Any()
    /** 岛收起 / 换一程就加一：作废已经排到主线程、还没执行的停站更新。 */
    @Volatile private var rideGen = 0

    /** 最近一次报站挂岛用的内容；停站 / 开动时拿它换文字重挂。只在主线程访问。 */
    private data class MetroPost(
        val station: String,
        val lines: String,
        val lineItems: List<TransitIsland.LineBadge>,
        val detail: String,
        val cityId: String,
        val cityName: String,
        val at: Long,
    )
    private var lastMetroPost: MetroPost? = null
    /** 岛上正显示的站（可能是停站推算出来的，还没有报站）。 */
    @Volatile private var shownMetroStation: String = ""
    /** 正让小爱建议的乘车码卡片跟着显示的站；null = 没在干预。 */
    @Volatile private var cardShown: Intent? = null

    private val rideSensors = RideSensors(
        onPressure = { t, hpa -> feedRide { it.onPressure(t, hpa) } },
        onAccel = { t, x, y, z -> feedRide { it.onAccel(t, x, y, z) } },
        log = { p, m, e -> hookCtx?.let { c -> if (e != null) c.log(p, "$TAG: $m", e) else c.log(p, "$TAG: $m") } },
    )
    /**
     * 被站序压着（小爱报站太密）的报站，按到达顺序到点依次重送、各自再过站序；
     * 期间有新报站被接受就全部作废。只在主线程访问。
     */
    private val deferredMetroIntents = ArrayList<Intent>()
    private var deferredMetroRelease: Runnable? = null

    private data class Tracked(
        val verdict: RideTracker.Verdict,
        val capsule: RideCapsule.Text?,
        val shown: String,
        val onLines: Set<String>,
        val deferUntil: Long,
        val ride: RidePhase,
    )

    private enum class RidePhase { RIDING, EXITING, TRANSFERRING }

    private fun phaseOf(e: RideEngine): RidePhase = when {
        !e.alighted -> RidePhase.RIDING
        e.exiting -> RidePhase.EXITING
        else -> RidePhase.TRANSFERRING
    }
    private val DROP_VERDICTS = setOf(
        RideTracker.Verdict.REJECT_ORDER,
        RideTracker.Verdict.REJECT_SPEED,
        RideTracker.Verdict.SAME,
    )
    /** 收过岛的站，暂时不再弹。 */
    private val metroQuiet = MetroQuiet()
    /** 没上车时最晚什么时候收岛。只在主线程访问。 */
    private val metroStay = MetroStay()
    /** 岛上这一站所在的城市，撤岛时 system_server 靠它找站的坐标。 */
    private var shownMetroCity: String = ""
    private val metroExpireRunnable = Runnable { onMetroExpire() }
    /** 下车走离站台后最晚收岛时间；0 = 还在乘车。只在主线程访问。 */
    private var alightDeadline = 0L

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
        endRide()
        cardShown = null
        metroQuiet.clear()
        metroStay.reset()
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
        if (sbn.id == METRO_ISLAND_ID && sbn.packageName == hostContext?.packageName && activeMetroStation.isNotEmpty()) {
            // 岛被用户划掉：停站推算不再把它挂回来，等下一次报站
            rideSensors.stop()
        }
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
                navMarquee.schedule(host, spec.leftCapsule, spec.rightCapsule)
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
        /** 乘车中的文字（即将到站 / 到站 / 下一站）；说不出确切的站时为 null。 */
        capsule: RideCapsule.Text? = null,
        /** 岛上显示的站：停站推算会走在报站 [station] 前面。 */
        shown: String = station,
        /** 报站 [station] 自己的线路，交给定位围栏用；岛上写的是下一站时与 [lineItems] 不同。 */
        stationLines: String = lines,
        stationItems: List<TransitIsland.LineBadge> = lineItems,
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
        val ride = capsule?.takeIf { riding }
        val leftCapsule = ride?.left ?: if (riding) "乘坐中" else station
        val rightCapsule = ride?.right ?: if (riding) shown else TransitIsland.compactCapsuleLines(lines)
        val cardSubtitle = lines.ifBlank { detail }
        // 展开态标题只给一个站，和胶囊两段说同一句话
        val expandTitle = ride?.title ?: if (riding) "$leftCapsule $shown" else shown
        val shouldFloat = !riding && !silentUpdate

        val bigIsland = JSONObject()
            .put(
                "imageTextInfoLeft",
                JSONObject()
                    .put("type", 1)
                    .put("picInfo", picObj)
                    .put("textInfo", JSONObject().put("title", leftCapsule).put("narrowFont", false).put("turnAnim", riding)),
            )
            .put(
                "textInfo",
                JSONObject()
                    .put("title", rightCapsule)
                    .put("narrowFont", false).put("turnAnim", riding),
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
            .put("timeout", MetroStay.RIDE_MS.toInt())
            .put("isShowNotification", false)
            .put("islandFirstFloat", shouldFloat)
            .put("business", "tsuzuri_metro_qr")
            .put("notifyId", "com.android.systemui.$CHANNEL.$METRO_ISLAND_ID")
            .put("content", cardSubtitle)
            .put("ticker", "$leftCapsule · $rightCapsule")
            .put("aodTitle", expandTitle)
            .put("tickerPic", PIC_METRO)
            .put("tickerPicDark", PIC_METRO)
            .put("aodPic", PIC_METRO)
            .put(
                "param_island",
                JSONObject()
                    .put("islandPriority", 2)
                    .put("islandTimeout", MetroStay.RIDE_MS.toInt())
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
            .setContentTitle(expandTitle)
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
                shownMetroStation = shown
                if (!reminderOnly) syncMetroCard(host, if (riding) shown else "", lineItems)
                shownMetroCity = resolvedCityId
                if (!reminderOnly && (stationChanged || !riding)) {
                    notifyDomesticAnchor(
                        host = host,
                        active = true,
                        station = station,
                        lines = stationLines,
                        lineColor = stationItems.firstOrNull()?.color ?: primaryColorHex,
                        lineItems = TransitIsland.encodeLineItems(stationItems),
                        cityId = resolvedCityId,
                        riding = riding,
                    )
                }
                main.removeCallbacks(metroExpireRunnable)
                val now = SystemClock.elapsedRealtime()
                val keepMs = if (alightDeadline > 0L) {
                    alightDeadline - now
                } else {
                    metroStay.onShown(now, waiting = notBoarded(riding, reminderOnly), newStation = stationChanged)
                }
                main.postDelayed(metroExpireRunnable, keepMs.coerceAtLeast(0L))
                // 大岛弹出后与缩回胶囊后各巡检一次，对超长站名/线路 TextView 启用循环滚动并锁定 14sp 字号
                scheduleMetroMarquee(host, leftCapsule, rightCapsule, riding)
                hookCtx?.log(
                    Log.INFO,
                    "$TAG: 已挂出地铁岛 station=$station show=$expandTitle riding=$riding float=$shouldFloat badges=${lineItems.size} reminderOnly=$reminderOnly provider=$provider",
                )
            }
            .onFailure { hookCtx?.log(Log.WARN, "$TAG: 发送地铁岛失败", it) }
    }

    private val metroMarquee = IslandCapsuleMarquee(TAG) { p, m -> hookCtx?.log(p, m) }
    private val navMarquee = IslandCapsuleMarquee(TAG) { p, m -> hookCtx?.log(p, m) }

    private fun scheduleMetroMarquee(host: Context, leftText: String, rightText: String, riding: Boolean = false) =
        if (riding) {
            // 「即将到站」正好 56dp，默认限宽会让它滚起来；换字动画放完再巡检
            metroMarquee.schedule(host, leftText, rightText, leftMaxDp = RIDE_LEFT_MAX_DP, firstDelayMs = RIDE_MARQUEE_DELAY_MS)
        } else {
            metroMarquee.schedule(host, leftText, rightText)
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

    /**
     * 展开态线路色块条（Canvas 矢量绘制）：一行放不下就换行，但总高不超过两行——
     * 再高会把展开卡底部的「亮码 / 关闭」挤出卡片。超出时先缩小色块，
     * 仍放不下末尾折成「+N」，排版规则见 [LineStripLayout]。
     */
    private fun renderLineBadgesStrip(density: Float, items: List<TransitIsland.LineBadge>): Bitmap {
        val d = density.coerceAtLeast(2f)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = LineStripLayout.TEXT_SP * d
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val plan = LineStripLayout.plan(
            textW = items.map { textPaint.measureText(it.name) / d },
            moreTextW = { n -> textPaint.measureText("+$n") / d },
        )
        val s = plan.scale
        val rowH = LineStripLayout.ROW_H * s * d
        val rowGap = LineStripLayout.ROW_GAP * s * d
        val padH = LineStripLayout.PAD_H * s * d
        val radius = 6f * s * d
        textPaint.textSize = LineStripLayout.TEXT_SP * s * d
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        val totalW = (plan.width * d + 2f * d).toInt().coerceAtLeast((60f * d).toInt())
        val totalH = (plan.height * d).toInt().coerceAtLeast(1)

        val bmp = Bitmap.createBitmap(totalW, totalH, Bitmap.Config.ARGB_8888)
        // 控件按位图原始尺寸显示（不缩放），密度必须与绘制时一致，否则会被按 160dpi 换算放大
        bmp.density = (d * 160f).toInt()
        val canvas = Canvas(bmp)
        val fm = textPaint.fontMetrics
        val rect = RectF()
        for (chip in plan.chips) {
            val px = chip.x * d
            val w = chip.w * d
            val top = chip.row * (rowH + rowGap)
            val label: String
            val hex: String
            if (chip.index >= 0) {
                val item = items[chip.index]
                label = item.name
                hex = TransitIsland.resolveAccentColor(item.color)
            } else {
                label = "+${plan.hidden}"
                hex = "#48484A"
            }
            bgPaint.color = runCatching { Color.parseColor(hex) }.getOrDefault(0xFF1677FF.toInt())
            rect.set(px, top + 1f * s * d, px + w, top + rowH - 1f * s * d)
            canvas.drawRoundRect(rect, radius, radius, bgPaint)
            textPaint.color = if (TransitIsland.isLightHexColor(hex)) 0xFF111111.toInt() else Color.WHITE
            val baseline = top + rowH / 2f - (fm.ascent + fm.descent) / 2f
            canvas.save()
            canvas.clipRect(rect)
            canvas.drawText(label, px + padH, baseline, textPaint)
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
                    if (intent.action == TransitIsland.ACTION_METRO_AWAY) {
                        if (sender != null && sender != "android") return
                        val away = intent.getStringExtra(TransitIsland.EXTRA_METRO_STATION).orEmpty()
                        metroQuiet.release(away)
                        hookCtx?.log(Log.INFO, "$TAG: 已走开，恢复提示 station=$away")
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
                    val left = !active && intent.getBooleanExtra(TransitIsland.EXTRA_METRO_LEFT, false)
                    markRide(
                        host,
                        if (active) "metro_in" else if (left) "metro_left" else "metro_out",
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
                        if (left) {
                            onLeftStation(exitStation)
                            return
                        }
                        if (keepOnTrain(host, exitStation)) return
                        if (intent.getBooleanExtra(TransitIsland.EXTRA_METRO_HUSH, false)) {
                            hideAndHush("离站")
                        } else {
                            cancelMetroIsland(notifyAnchor = false)
                        }
                        return
                    }
                    val station = intent.getStringExtra(TransitIsland.EXTRA_METRO_STATION)?.trim().orEmpty()
                    if (station.isEmpty()) return
                    // 负一屏可能刚重启、忘了岛上是哪一站：它一报站就再告诉它一次
                    if (intent.getStringExtra(TransitIsland.EXTRA_METRO_SOURCE) == TransitIsland.METRO_SOURCE_AICR) {
                        cardShown?.let { runCatching { host.sendBroadcast(it) } }
                    }
                    val incomingRiding = intent.getBooleanExtra(TransitIsland.EXTRA_METRO_RIDING, false)
                    // 已有活跃站又收到新站，自动切入「乘坐中」静默更新，不跳大卡打扰
                    // 已经在乘坐中时，起点站的重复报站也算乘车中，不能当成重新进站把站序清掉
                    val effectiveRiding = incomingRiding ||
                        (activeMetroStation.isNotEmpty() && (activeMetroRiding || station != activeMetroStation))
                    val now = SystemClock.elapsedRealtime()
                    if (station == activeMetroStation && effectiveRiding == activeMetroRiding) {
                        markRide(host, "metro_drop", mapOf("station" to station, "why" to "same"))
                        return
                    }
                    val topicEarly = intent.getStringExtra(TransitIsland.EXTRA_METRO_TOPIC).orEmpty().trim()
                    val tracked = if (topicEarly == TransitIsland.TOPIC_METRO_OVERSEAS) {
                        null
                    } else {
                        val city = TransitIsland.inferDomesticCityId(
                            intent.getStringExtra(TransitIsland.EXTRA_METRO_CITY).orEmpty().trim(),
                            station,
                            intent.getStringExtra(TransitIsland.EXTRA_METRO_LINES).orEmpty(),
                            lastMetroIntentUri,
                            lastDomesticGeoCity,
                        )
                        val gated = intent.getStringExtra(TransitIsland.EXTRA_METRO_SOURCE) == TransitIsland.METRO_SOURCE_AICR &&
                            !intent.getBooleanExtra(TransitIsland.EXTRA_METRO_RELEASED, false)
                        trackStation(station, effectiveRiding, now, city, gated)
                    }
                    if (tracked?.verdict == RideTracker.Verdict.DEFER) {
                        val delay = (tracked.deferUntil - now).coerceAtLeast(0L) + DEFER_SLACK_MS
                        hookCtx?.log(Log.INFO, "$TAG: 小爱报站太密，压 ${delay}ms 再判 station=$station current=$activeMetroStation")
                        markRide(host, "metro_drop", mapOf("station" to station, "why" to "DEFER", "current" to activeMetroStation))
                        deferredMetroIntents += Intent(intent).putExtra(TransitIsland.EXTRA_METRO_RELEASED, true)
                        while (deferredMetroIntents.size > DEFER_MAX_HELD) deferredMetroIntents.removeAt(0)
                        deferredMetroRelease?.let { main.removeCallbacks(it) }
                        val receiver = this
                        val release = Runnable {
                            val batch = deferredMetroIntents.toList()
                            deferredMetroIntents.clear()
                            deferredMetroRelease = null
                            for (held in batch) receiver.onReceive(context, held)
                        }
                        deferredMetroRelease = release
                        main.postDelayed(release, delay)
                        return
                    }
                    // 压着的那条只让「被接受的新报站」作废：被拒的误报不能把压着的真站顶掉
                    if (tracked != null && tracked.verdict !in DROP_VERDICTS) cancelDeferredMetro()
                    if (tracked == null) {
                        if (effectiveRiding && !rideTrail.accept(station)) {
                            hookCtx?.log(Log.INFO, "$TAG: 乘车中回跳到已过站，按误报丢弃 station=$station current=$activeMetroStation")
                            markRide(host, "metro_drop", mapOf("station" to station, "why" to "trail", "current" to activeMetroStation))
                            return
                        }
                    } else if (tracked.verdict == RideTracker.Verdict.REJECT_ORDER ||
                        tracked.verdict == RideTracker.Verdict.REJECT_SPEED ||
                        (effectiveRiding && tracked.verdict == RideTracker.Verdict.SAME)
                    ) {
                        hookCtx?.log(Log.INFO, "$TAG: 乘车中站序对不上，按误报丢弃 station=$station verdict=${tracked.verdict} current=$activeMetroStation")
                        markRide(host, "metro_drop", mapOf("station" to station, "why" to tracked.verdict.name, "current" to activeMetroStation))
                        return
                    }
                    // 仅屏蔽收过岛的站；到达别的站时正常触发，不跨站误杀
                    if (!effectiveRiding && metroQuiet.blocks(station, now)) {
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
                    if (tracked != null) setRidePhase(tracked.ride)
                    val shown = tracked?.shown ?: station
                    val items = badgesFor(shown, station, lineItems, tracked?.onLines.orEmpty())
                    postMetroIsland(
                        host = host,
                        station = station,
                        lines = if (items === lineItems) lines else items.joinToString(" · ") { it.name },
                        lineItems = items,
                        detail = detail,
                        reminderOnly = reminderOnly,
                        cityId = cityId,
                        cityName = cityName,
                        riding = effectiveRiding,
                        silentUpdate = effectiveRiding || activeMetroStation.isNotEmpty(),
                        capsule = tracked?.capsule,
                        shown = shown,
                        stationLines = lines,
                        stationItems = lineItems,
                    )
                    if (tracked != null) {
                        lastMetroPost = MetroPost(station, lines, lineItems, detail, cityId, cityName, now)
                        rideSensors.start(host)
                    }
                }
            }
            runCatching {
                val filter = IntentFilter().apply {
                    addAction(TransitIsland.ACTION_METRO_EVENT)
                    addAction(TransitIsland.ACTION_DOMESTIC_CITY_HINT)
                    addAction(TransitIsland.ACTION_METRO_AWAY)
                }
                host.registerReceiver(rcv, filter, Context.RECEIVER_EXPORTED)
                metroReceiver = rcv
                loadMetroRoutesAsync(host)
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
                            if (alightDeadline > 0L) {
                                // 已经下车：亮码就是出站
                                alightDeadline = minOf(alightDeadline, SystemClock.elapsedRealtime() + METRO_EXIT_AFTER_CODE_MS)
                                main.removeCallbacks(metroExpireRunnable)
                                main.postDelayed(metroExpireRunnable, METRO_EXIT_AFTER_CODE_MS)
                            } else {
                                metroStay.onCode(SystemClock.elapsedRealtime())?.let {
                                    main.removeCallbacks(metroExpireRunnable)
                                    main.postDelayed(metroExpireRunnable, it)
                                }
                            }
                        }
                        OP_CLOSE_METRO -> {
                            hideAndHush("手动关闭")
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

    private fun sameMetroStation(a: String, b: String): Boolean =
        a.isNotEmpty() && b.isNotEmpty() && MetroRoutes.norm(a) == MetroRoutes.norm(b)

    /** 色块条跟着岛上写的站走：不是刚报的那一站，就只留所乘线路，别把上一站的换乘线路带过去。 */
    private fun badgesFor(
        shown: String,
        reported: String,
        items: List<TransitIsland.LineBadge>,
        onLines: Set<String>,
    ): List<TransitIsland.LineBadge> =
        if (sameMetroStation(shown, reported)) items else RideCapsule.badgesOnLines(items, onLines)

    private fun setRidePhase(phase: RidePhase) {
        when (phase) {
            RidePhase.RIDING -> alightDeadline = 0L
            else -> if (alightDeadline == 0L) {
                alightDeadline = SystemClock.elapsedRealtime() +
                    if (phase == RidePhase.EXITING) METRO_EXIT_KEEP_MS else METRO_TRANSFER_KEEP_MS
            }
        }
    }

    /**
     * 离站围栏来了但人还在车上：隧道里的定位常停在几站之外，照着收岛会把整程站序丢掉。
     * 不收，并把定位围栏重新锚回当前站。
     */
    private fun keepOnTrain(host: Context, exitStation: String): Boolean {
        val last = lastMetroPost ?: return false
        if (activeMetroStation.isEmpty()) return false
        val current = synchronized(rideLock) {
            rideEngine?.takeIf { it.onTrain(SystemClock.elapsedRealtime()) }?.tracker?.display()?.current
        } ?: return false
        hookCtx?.log(Log.INFO, "$TAG: 还在车上，忽略离站 station=$exitStation current=$current")
        markRide(host, "metro_drop", mapOf("station" to exitStation, "why" to "on_train", "current" to current))
        notifyDomesticAnchor(
            host = host,
            active = true,
            station = current.ifEmpty { last.station },
            lines = last.lines,
            lineColor = last.lineItems.firstOrNull()?.color.orEmpty(),
            lineItems = TransitIsland.encodeLineItems(last.lineItems),
            cityId = TransitIsland.inferDomesticCityId(last.cityId, last.station, last.lines, lastMetroIntentUri, lastDomesticGeoCity),
            riding = true,
        )
        return true
    }

    /** 还没有上车的迹象。没有气压计时分辨不了，报到下一站就算上车。 */
    private fun notBoarded(riding: Boolean, reminderOnly: Boolean): Boolean = when {
        !riding -> true
        reminderOnly -> false
        else -> synchronized(rideLock) { rideEngine?.let { it.sensing && !it.boarded } ?: false }
    }

    private fun onMetroExpire() {
        if (alightDeadline > 0L) {
            hideAndHush("已出站")
            return
        }
        val waiting = metroStay.waitDeadline > 0L
        val running = synchronized(rideLock) { rideEngine?.running == true }
        val again = metroStay.onExpire(SystemClock.elapsedRealtime(), running)
        if (again > 0L) {
            hookCtx?.log(Log.INFO, "$TAG: 列车像是在开动，再等 ${again}ms station=$activeMetroStation")
            main.postDelayed(metroExpireRunnable, again)
            return
        }
        hideAndHush(if (waiting) "一直没上车" else "太久没有报站")
    }

    /**
     * 到过站边又走远了。沿着线路走和坐车走，只看定位分不出来（网络定位不带速度），
     * 由气压判断：没开动过就收岛；没有气压数据时不动，照走廊围栏的来。
     */
    private fun onLeftStation(station: String) {
        if (!sameMetroStation(station, activeMetroStation)) return
        val byTrain = synchronized(rideLock) {
            rideEngine?.let { !it.sensing || it.boarded || it.running } ?: true
        }
        if (byTrain) {
            hookCtx?.log(Log.INFO, "$TAG: 走远了，但像是坐车走的，不收岛 station=$station")
            return
        }
        hideAndHush("走远")
    }

    /** 收岛，并且暂时不再为这一站弹（见 [MetroQuiet]）。 */
    private fun hideAndHush(why: String) {
        val host = hostContext
        val station = shownMetroStation.ifEmpty { activeMetroStation }
        if (host == null || activeMetroStation.isEmpty()) {
            cancelMetroIsland()
            return
        }
        val afterRide = alightDeadline > 0L || !notBoarded(activeMetroRiding, reminderOnly = false)
        metroQuiet.hush(station, SystemClock.elapsedRealtime(), afterRide)
        hookCtx?.log(Log.INFO, "$TAG: 收起地铁岛 why=$why station=$station afterRide=$afterRide")
        markRide(host, "hide", mapOf("why" to why, "station" to station))
        notifyDomesticAnchor(
            host = host,
            active = false,
            station = "",
            cityId = shownMetroCity,
            quietStation = station,
            quietAfterRide = afterRide,
        )
        cancelMetroIsland(notifyAnchor = false)
    }

    /**
     * 站序匹配：进站（未上车）从这站起算；乘车中返回取舍结果与下一站。
     * 停站序列还没加载好返回 null，调用方退回 [rideTrail]。
     */
    private fun trackStation(station: String, riding: Boolean, now: Long, city: String, gated: Boolean): Tracked? {
        val routes = metroRoutes ?: return null
        return runCatching {
            synchronized(rideLock) {
                val engine = rideEngine ?: RideEngine(routes).also { rideEngine = it }
                if (!riding) {
                    engine.reset()
                    rideGen++
                }
                val out = engine.onStation(now, station, city, gated = riding && gated)
                val verdict = out.verdict ?: RideTracker.Verdict.UNKNOWN
                val d = out.display
                val capsule = if (riding) out.capsule else null
                hookCtx?.log(Log.INFO, "$TAG: 站序 station=$station city=$city gated=$gated verdict=$verdict show=${d.text()} cap=${capsule?.title} cands=${d.candidates}")
                val shown = if (riding) capsule?.station ?: d.current else station
                Tracked(verdict, capsule, shown, engine.tracker.currentLines(), engine.tracker.deferUntil, phaseOf(engine))
            }
        }.onFailure {
            synchronized(rideLock) { rideEngine = null }
            hookCtx?.log(Log.WARN, "$TAG: 站序匹配异常，本程退回站名轨迹", it)
        }.getOrNull()
    }

    /** 传感器线程：喂一个采样，判出停站 / 开动就转到主线程更新岛。 */
    private fun feedRide(feed: (RideEngine) -> RideEngine.Output?) {
        synchronized(rideLock) {
            val engine = rideEngine ?: return
            val out = feed(engine) ?: return
            val phase = phaseOf(engine)
            val onLines = engine.tracker.currentLines()
            val gen = rideGen
            main.post { if (gen == rideGen) onRideMove(out, onLines, phase) }
        }
    }

    /** 停站 / 开动 / 快到站：静默换掉岛上的文字，不弹卡、不震动。 */
    private fun onRideMove(out: RideEngine.Output, onLines: Set<String>, phase: RidePhase) {
        val host = hostContext ?: return
        val last = lastMetroPost ?: return
        if (activeMetroStation.isEmpty()) return
        if (SystemClock.elapsedRealtime() - last.at > METRO_PREDICT_MAX_MS) {
            hideAndHush("太久没有报站")
            return
        }
        setRidePhase(phase)
        val capsule = out.capsule
        val shown = capsule?.station ?: out.display.current
        val items = badgesFor(shown, last.station, last.lineItems, onLines)
        hookCtx?.log(Log.INFO, "$TAG: 乘车状态 ${out.kind} ${out.detail} phase=$phase show=${out.display.text()} cap=${capsule?.title}")
        markRide(host, "live", mapOf("kind" to out.kind, "show" to (capsule?.title ?: "乘坐中 $shown")))
        postMetroIsland(
            host = host,
            station = last.station,
            lines = if (items === last.lineItems) last.lines else items.joinToString(" · ") { it.name },
            lineItems = items,
            detail = last.detail,
            cityId = last.cityId,
            cityName = last.cityName,
            riding = true,
            silentUpdate = true,
            capsule = capsule,
            shown = shown,
        )
    }

    private fun endRide() {
        rideSensors.stop()
        synchronized(rideLock) {
            rideGen++
            rideEngine?.reset()
        }
        shownMetroStation = ""
        main.post { if (activeMetroStation.isEmpty()) alightDeadline = 0L }
        main.post { if (activeMetroStation.isEmpty()) lastMetroPost = null }
    }

    private fun loadMetroRoutesAsync(host: Context) {
        if (metroRoutes != null || routesLoading) return
        routesLoading = true
        Thread({
            runCatching {
                val mod = host.createPackageContext(MOD_PKG, Context.CONTEXT_IGNORE_SECURITY)
                val text = mod.assets.open(SEQ_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
                MetroRoutes.parseJson(text)
            }.onSuccess {
                metroRoutes = it
                hookCtx?.log(Log.INFO, "$TAG: 停站序列已加载 seqs=${it.sequences.size}")
            }.onFailure {
                hookCtx?.log(Log.WARN, "$TAG: 加载停站序列失败，乘车中只按站名轨迹拦回跳", it)
            }
            routesLoading = false
        }, "tsuzuri-metro-routes").start()
    }

    private fun cancelDeferredMetro() {
        deferredMetroRelease?.let { main.removeCallbacks(it) }
        deferredMetroRelease = null
        deferredMetroIntents.clear()
    }

    private fun cancelMetroIsland(notifyAnchor: Boolean = true) {
        main.post { cancelDeferredMetro() }
        activeMetroStation = ""
        activeMetroRiding = false
        rideTrail.reset()
        endRide()
        metroStay.reset()
        main.removeCallbacks(metroExpireRunnable)
        hostContext?.let { syncMetroCard(it, "", emptyList()) }
        if (notifyAnchor) {
            hostContext?.let { notifyDomesticAnchor(it, active = false, station = "") }
        }
        main.post {
            runCatching { hostContext?.getSystemService(NotificationManager::class.java)?.cancel(METRO_ISLAND_ID) }
        }
    }

    /** 乘车中让小爱建议的乘车码卡片跟岛显示同一站；[station] 为空则交还给小爱。 */
    private fun syncMetroCard(host: Context, station: String, items: List<TransitIsland.LineBadge>) {
        val last = cardShown
        if (station.isEmpty() && last == null) return
        val encoded = TransitIsland.encodeLineItems(items)
        if (last != null && last.getStringExtra(TransitIsland.EXTRA_METRO_STATION) == station &&
            last.getStringExtra(TransitIsland.EXTRA_METRO_LINE_ITEMS) == encoded
        ) {
            return
        }
        val intent = Intent(TransitIsland.ACTION_METRO_SHOWN)
            .setPackage(ScopeTarget.PERSONAL_ASSISTANT.packageName)
            .putExtra(TransitIsland.EXTRA_METRO_ACTIVE, station.isNotEmpty())
            .putExtra(TransitIsland.EXTRA_METRO_STATION, station)
            .putExtra(TransitIsland.EXTRA_METRO_LINE_ITEMS, encoded)
        cardShown = intent.takeIf { station.isNotEmpty() }
        runCatching { host.sendBroadcast(intent) }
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
        quietStation: String = "",
        quietAfterRide: Boolean = false,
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
        if (quietStation.isNotEmpty()) {
            intent.putExtra(TransitIsland.EXTRA_METRO_QUIET_STATION, quietStation)
                .putExtra(TransitIsland.EXTRA_METRO_QUIET_AFTER_RIDE, quietAfterRide)
        }
        runCatching { host.sendBroadcast(intent) }
    }

    /** 乘车录制打开时，把原始报站与取舍结果送给 system_server 的 [RideRecorder]。 */
    private fun markRide(host: Context, kind: String, fields: Map<String, String>) {
        val on = runCatching { Log.isLoggable(RideRecord.DEBUG_TAG, Log.DEBUG) }.getOrDefault(false)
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
