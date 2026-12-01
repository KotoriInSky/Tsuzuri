package io.github.kotoriinsky.tsuzuri.hook.feature.liveupdates

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.LiveUpdatesBridge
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
 * Android 16/17 官方 Live Updates（`PromotedOngoing` / `Notification.ProgressStyle` /
 * `shortCriticalText`）到 HyperOS 4 超级岛的通用桥接（SystemUI 侧，[Catalog.LIVE_UPDATES_ISLAND]）。
 *
 * - 挂钩 SystemUI 的 `MiuiNotificationListener`（兜底 AOSP `NotificationListener`）的
 *   `onNotificationPosted` 与 `onNotificationRemoved`；
 * - 绝不抢占已自带 `miui.focus.param` 的国内原生超级岛通知；
 * - 代发 `show_notification = false` 的纯超级岛通知，通知栏继续保留原 App 通知不变；
 * - `miui.targetPkg` 指向原 App 包名并直接透传 `contentIntent` 与最多 2 枚原生 `Action`，
 *   天然复刻原生点击、回前台切应用态、下拉小窗与上拉回岛动画。
 */
internal object LiveUpdatesIslandFeature : Feature(Catalog.require(Catalog.LIVE_UPDATES_ISLAND)) {

    private const val TAG = "FP-LiveUpdates"
    private const val LISTENER = "com.android.systemui.statusbar.notification.MiuiNotificationListener"
    private const val LISTENER_AOSP = "com.android.systemui.statusbar.NotificationListener"
    private const val CHANNEL = "tsuzuri_live_updates"
    private const val PIC_APP = "live_app_icon"
    private const val ACTION_PREFIX = "miui.focus.action_live_"
    private const val BASE_ISLAND_ID = 0x545400

    private val main = Handler(Looper.getMainLooper())
    private val nextId = AtomicInteger(BASE_ISLAND_ID)
    /** source sbn.key -> 已发的超级岛 notification id。 */
    private val activeIslands = ConcurrentHashMap<String, Int>()
    private val appIconCache = ConcurrentHashMap<String, Icon>()

    @Volatile private var hostContext: Context? = null
    @Volatile private var hookCtx: HookContext? = null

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
            return InstallReport(0, missing = listOf(LISTENER))
        }

        val missing = ArrayList<String>()
        val postedMethod = runCatching {
            listenerCls.getDeclaredMethod(
                "onNotificationPosted",
                StatusBarNotification::class.java,
                NotificationListenerService.RankingMap::class.java,
            )
        }.getOrNull()
        if (postedMethod == null) {
            missing.add("${listenerCls.name}#onNotificationPosted")
        } else {
            track(
                ctx.module.hook(postedMethod).intercept { chain ->
                    runCatching { onPosted(host, chain.getArg(0) as? StatusBarNotification) }
                        .onFailure { ctx.log(Log.WARN, "[$TAG] 处理实况通知失败", it) }
                    chain.proceed()
                },
            )
        }

        val removedMethod = listenerCls.declaredMethods.firstOrNull {
            it.name == "onNotificationRemoved" &&
                it.parameterTypes.size >= 2 &&
                it.parameterTypes[0] == StatusBarNotification::class.java
        }
        if (removedMethod == null) {
            missing.add("${listenerCls.name}#onNotificationRemoved")
        } else {
            track(
                ctx.module.hook(removedMethod).intercept { chain ->
                    runCatching { onRemoved(host, chain.getArg(0) as? StatusBarNotification) }
                        .onFailure { ctx.log(Log.WARN, "[$TAG] 移除实况超级岛失败", it) }
                    chain.proceed()
                },
            )
        }

        ctx.log(Log.INFO, "[$TAG] Live Updates 超级岛桥接已挂载：cls=${listenerCls.simpleName} hooked=$installedHooks missing=$missing")
        return InstallReport(installedHooks, missing = missing)
    }

    private fun onPosted(context: Context, sbn: StatusBarNotification?) {
        sbn ?: return
        if (!HookRegistry.prefs().isEnabled(key)) return
        val n = sbn.notification ?: return
        val extras = n.extras ?: Bundle.EMPTY
        val source = extractSource(context, sbn, n, extras)
        val spec = LiveUpdatesBridge.mapToIsland(source)
        if (spec == null) {
            // 原通知不再满足 Live Update 条件（例如已退化为普通完成通知）→ 同步撤掉旧岛
            if (activeIslands.containsKey(sbn.key)) {
                main.post { cancelByKey(context, sbn.key) }
            }
            return
        }
        main.post { postOrUpdateIsland(context, sbn, n, extras, spec) }
    }

    private fun onRemoved(context: Context, sbn: StatusBarNotification?) {
        sbn ?: return
        if (!activeIslands.containsKey(sbn.key)) return
        main.post { cancelByKey(context, sbn.key) }
    }

    private fun extractSource(
        context: Context,
        sbn: StatusBarNotification,
        n: Notification,
        extras: Bundle,
    ): LiveUpdatesBridge.SourceNotification {
        val pkg = sbn.packageName.orEmpty()
        val appLabel = runCatching {
            val info = context.packageManager.getApplicationInfo(pkg, 0)
            context.packageManager.getApplicationLabel(info).toString()
        }.getOrDefault(pkg)

        val progress = extras.getInt(LiveUpdatesBridge.EXTRA_PROGRESS, -1)
        var progressMax = extras.getInt(LiveUpdatesBridge.EXTRA_PROGRESS_MAX, 0)
        if (progressMax <= 0) {
            progressMax = sumSegmentLengths(extras)
        }
        val indeterminate = extras.getBoolean(LiveUpdatesBridge.EXTRA_PROGRESS_INDETERMINATE, false)
        val pointCount = countProgressPoints(extras)
        val usesChrono = extras.getBoolean(LiveUpdatesBridge.EXTRA_USES_CHRONOMETER, false)
        val chronoDown = extras.getBoolean(LiveUpdatesBridge.EXTRA_CHRONOMETER_COUNT_DOWN, false)

        return LiveUpdatesBridge.SourceNotification(
            key = sbn.key.orEmpty(),
            packageName = pkg,
            appLabel = appLabel,
            flags = n.flags,
            isOngoing = sbn.isOngoing,
            hasMiuiFocus = !extras.getString(LiveUpdatesBridge.EXTRA_MIUI_FOCUS_PARAM).isNullOrBlank(),
            requestPromotedOngoing = extras.getBoolean(LiveUpdatesBridge.EXTRA_REQUEST_PROMOTED_ONGOING, false),
            template = extras.getString(LiveUpdatesBridge.EXTRA_TEMPLATE),
            shortCriticalText = extras.getCharSequence(LiveUpdatesBridge.EXTRA_SHORT_CRITICAL_TEXT)?.toString(),
            title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
                ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
            subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString(),
            progress = progress,
            progressMax = progressMax,
            progressIndeterminate = indeterminate,
            progressPointCount = pointCount,
            usesChronometer = usesChrono,
            chronometerCountDown = chronoDown,
            whenTimeMs = n.`when`,
            color = n.color,
        )
    }

    /** Android 16+ `Notification.ProgressStyle` 的里程碑节点数（`android.progressPoints`）。 */
    @Suppress("DEPRECATION")
    private fun countProgressPoints(extras: Bundle): Int = runCatching {
        extras.getParcelableArrayList<Bundle>(LiveUpdatesBridge.EXTRA_PROGRESS_POINTS)?.size ?: 0
    }.getOrDefault(0)

    /** Android 16+ `Notification.ProgressStyle` 的总进度由 `android.progressSegments` 各段 length 求和得出。 */
    @Suppress("DEPRECATION")
    private fun sumSegmentLengths(extras: Bundle): Int = runCatching {
        val list = extras.getParcelableArrayList<Bundle>(LiveUpdatesBridge.EXTRA_PROGRESS_SEGMENTS)
            ?: return 0
        var total = 0
        for (seg in list) {
            val len = seg.getInt("length", 0)
            if (len > 0) total += len
        }
        total
    }.getOrDefault(0)

    private fun postOrUpdateIsland(
        context: Context,
        sbn: StatusBarNotification,
        orig: Notification,
        origExtras: Bundle,
        spec: LiveUpdatesBridge.IslandSpec,
    ) {
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Live Update 适配", NotificationManager.IMPORTANCE_LOW).apply {
                    setSound(null, null)
                    enableVibration(false)
                },
            )

            val islandId = activeIslands.computeIfAbsent(spec.sourceKey) { nextId.getAndIncrement() }
            val icon = resolveIslandIcon(context, spec.sourcePackage, orig, origExtras)
            val accentHex = formatHexColor(spec.accentColor)

            val picObj = JSONObject().put("type", 1).put("pic", PIC_APP).put("picDark", PIC_APP)
            val bigIsland = JSONObject()
                .put(
                    "imageTextInfoLeft",
                    JSONObject()
                        .put("type", 1)
                        .put("picInfo", picObj)
                        .put("textInfo", JSONObject().put("title", "")),
                )
            if (spec.timerType != null && spec.timerWhenMs > 0L && !spec.hasExplicitCriticalText) {
                bigIsland.put(
                    "sameWidthDigitInfo",
                    JSONObject()
                        .put("digit", "")
                        .put(
                            "timerInfo",
                            JSONObject()
                                .put("timerType", spec.timerType)
                                .put("timerWhen", spec.timerWhenMs)
                                .put("timerSystemCurrent", System.currentTimeMillis()),
                        ),
                )
            } else {
                bigIsland.put("textInfo", JSONObject().put("title", spec.capsuleText))
            }

            // 小岛：有确定进度时用 combinePicInfo（中心图标 + 外圈环形进度），否则静态图标
            val smallIsland = if (spec.progressPercent != null) {
                JSONObject().put(
                    "combinePicInfo",
                    JSONObject()
                        .put("picInfo", picObj)
                        .put(
                            "progressInfo",
                            JSONObject()
                                .put("progress", spec.progressPercent)
                                .put("colorReach", accentHex)
                                .put("colorUnReach", "#33FFFFFF")
                                .put("isCCW", false),
                        ),
                )
            } else {
                JSONObject().put("picInfo", picObj)
            }

            val param = JSONObject()
                .put("protocol", 1)
                .put("updatable", true)
                .put("enableFloat", true)
                .put("timeout", Int.MAX_VALUE)
                .put("isShowNotification", false)
                .put("islandFirstFloat", true)
                .put("business", "tsuzuri_live_${spec.sourcePackage}")
                .put("notifyId", "com.android.systemui.$CHANNEL.$islandId")
                .put("content", spec.title)
                .put("ticker", spec.capsuleText)
                .put("aodTitle", spec.capsuleText)
                .put("tickerPic", PIC_APP)
                .put("tickerPicDark", PIC_APP)
                .put("aodPic", PIC_APP)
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
                            JSONObject().put("type", 0).put("src", PIC_APP).put("srcDark", PIC_APP),
                        )
                        .put("title", spec.title)
                        .put("content", spec.content),
                )

            // 展开态 D 区（底栏）：有进度时优先多节点 multiProgressInfo，否则纯净 progressInfo
            if (spec.progressPercent != null) {
                if (spec.progressPoints > 0) {
                    param.put(
                        "multiProgressInfo",
                        JSONObject()
                            .put("title", spec.content.ifBlank { spec.capsuleText })
                            .put("progress", spec.progressPercent)
                            .put("color", accentHex)
                            .put("points", spec.progressPoints),
                    )
                } else {
                    param.put(
                        "progressInfo",
                        JSONObject()
                            .put("progress", spec.progressPercent)
                            .put("colorProgress", accentHex)
                            .put("colorProgressEnd", accentHex),
                    )
                }
            }

            // 展开态操作按钮：无进度条时放 D 区 textButton（最多 2 枚）；
            // 有进度条时挪到 C 区 actions（避免 TemplateFactoryV3 的 D 区 textButton 吞掉进度条）
            val actionBundle = Bundle()
            val rawActions = orig.actions?.filter { it.actionIntent != null && !it.title.isNullOrBlank() }?.take(2).orEmpty()
            if (rawActions.isNotEmpty()) {
                if (spec.useRightActions) {
                    // C 区文字按钮（type=2）官方仅允许 1 枚，取第一个主操作
                    val act = rawActions.first()
                    val actKey = "${ACTION_PREFIX}0"
                    actionBundle.putParcelable(actKey, act)
                    param.put(
                        "actions",
                        JSONArray().put(
                            JSONObject()
                                .put("type", 2)
                                .put("action", actKey)
                                .put("actionTitle", act.title.toString()),
                        ),
                    )
                } else {
                    val btnArr = JSONArray()
                    rawActions.forEachIndexed { idx, act ->
                        val actKey = "$ACTION_PREFIX$idx"
                        actionBundle.putParcelable(actKey, act)
                        btnArr.put(
                            JSONObject()
                                .put("type", 0)
                                .put("actionTitle", act.title.toString())
                                .put("action", actKey)
                                .put("actionBgColor", accentHex)
                                .put("actionTitleColor", "#FFFFFFFF"),
                        )
                    }
                    param.put("textButton", btnArr)
                }
            }

            val builder = Notification.Builder(context, CHANNEL)
                .setSmallIcon(icon)
                .setContentTitle(spec.title)
                .setContentText(spec.content)
                .setOngoing(true)
                .setAutoCancel(false)
            orig.contentIntent?.let { builder.setContentIntent(it) }

            builder.extras.putBoolean("show_notification", false)
            builder.extras.putString("miui.targetPkg", spec.sourcePackage)
            builder.extras.putString("miui.focus.param", JSONObject().put("param_v2", param).toString())
            builder.extras.putBundle("miui.focus.pics", Bundle().apply { putParcelable(PIC_APP, icon) })
            if (!actionBundle.isEmpty) {
                builder.extras.putBundle("miui.focus.actions", actionBundle)
            }

            manager.notify(islandId, builder.build())
            hookCtx?.log(
                Log.INFO,
                "[$TAG] 已同步实况超级岛：pkg=${spec.sourcePackage} id=$islandId flags=0x${Integer.toHexString(orig.flags)} capsule=${spec.capsuleText} progress=${spec.progressPercent}",
            )
        }.onFailure { t ->
            hookCtx?.log(Log.WARN, "[$TAG] 发布实况超级岛失败 pkg=${spec.sourcePackage}", t)
        }
    }

    private fun cancelByKey(context: Context, sourceKey: String) {
        val id = activeIslands.remove(sourceKey) ?: return
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.cancel(id)
            hookCtx?.log(Log.INFO, "[$TAG] 原实况通知已移除，撤岛 id=$id key=$sourceKey")
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveIslandIcon(
        context: Context,
        pkg: String,
        orig: Notification,
        origExtras: Bundle,
    ): Icon {
        val tracker = runCatching {
            origExtras.getParcelable(LiveUpdatesBridge.EXTRA_PROGRESS_TRACKER_ICON) as? Icon
        }.getOrNull()
        if (tracker != null) return tracker

        appIconCache[pkg]?.let { return it }
        val appIcon = runCatching {
            val d = context.packageManager.getApplicationIcon(pkg)
            val bmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            d.setBounds(0, 0, 96, 96)
            d.draw(canvas)
            Icon.createWithBitmap(bmp)
        }.getOrNull()
        if (appIcon != null) {
            if (appIconCache.size > 64) appIconCache.clear()
            appIconCache[pkg] = appIcon
            return appIcon
        }
        return orig.smallIcon ?: Icon.createWithBitmap(Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888))
    }

    private fun formatHexColor(argb: Int): String {
        val rgb = if (argb == 0) Color.rgb(47, 128, 237) else (argb or (0xFF shl 24))
        return String.format("#%08X", rgb)
    }

    override fun uninstall() {
        main.removeCallbacksAndMessages(null)
        val host = hostContext
        val ids = activeIslands.values.toList()
        activeIslands.clear()
        appIconCache.clear()
        if (host != null && ids.isNotEmpty()) {
            runCatching {
                val manager = host.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                for (id in ids) manager.cancel(id)
            }
        }
        hostContext = null
        hookCtx = null
        super.uninstall()
    }
}
