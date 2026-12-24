package io.github.kotoriinsky.tsuzuri.hook.feature.transitisland

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.Keys
import io.github.kotoriinsky.tsuzuri.core.ScopeTarget
import io.github.kotoriinsky.tsuzuri.core.TransitIsland
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import io.github.kotoriinsky.tsuzuri.hook.compat.ServiceDeliveryCompat

/**
 * 负一屏（`com.miui.personalassistant`）侧地铁进出站围栏监听与原生乘车码拉起桥。
 *
 *  1. 复用小米负一屏原生 `aireco` 的 `ServiceDeliveryReceiver`（零额外定位/耗电），
 *     将 `metro_qr_code.*` 进站（含站名、线路、线路色、原生直达 Intent）与离站信号转发给 SystemUI；
 *  2. 接收 SystemUI 发回的 [TransitIsland.ACTION_METRO_LAUNCH]，代调负一屏原生
 *     `MetroCodeWidgetHelper`（支持通过小爱能力一键直达微信乘车码小程序）；
 *  3. 乘车中把小爱建议「乘车码」卡片的站名改成岛上的站（[TransitIsland.ACTION_METRO_SHOWN]）：
 *     小爱在隧道里常报到几站之外，岛会拦掉，卡片不会。
 */
internal object TransitMetroPaFeature : Feature(Catalog.require(Catalog.TRANSIT_ISLAND)) {

    private const val TAG = "FP-TransitMetroPA"
    private const val CLS_RECEIVER = "com.miui.miuiwidget.servicedelivery.ServiceDeliveryReceiver"
    private const val CLS_METRO_HELPER = "com.miui.personalassistant.service.aireco.metro_code.comm.f"
    private const val ACTION_UPDATE_CARDS = "com.miui.servicedelivery.updateDataSet"
    private const val ACTION_DISLIKE_CARD = "com.miui.servicedelivery.dislikeFeedback"
    /** 我们自己发起的卡片刷新，不能再当成小爱报站转发回去。 */
    private const val EXTRA_OWN_REFRESH = "tsuzuri_refresh"
    /** 岛上的站最多信这么久，防止系统界面重启后没人来撤销。机场线一站可达十几分钟。 */
    private const val SHOWN_TTL_MS = 20L * 60L * 1000L

    override val installId: String = "${Catalog.TRANSIT_ISLAND}.pa"

    @Volatile private var launchReceiver: BroadcastReceiver? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var lastForwardedKey: String = ""
    @Volatile private var cards: ServiceDeliveryCompat? = null

    private data class Shown(val station: String, val items: List<TransitIsland.LineBadge>, val at: Long)
    /** 岛上现在的站；null = 不在乘车中，卡片照小爱的来。 */
    @Volatile private var shown: Shown? = null
    /** 桌面上现在有乘车码卡片。被划掉或结束后不能再刷新，否则会把它带回来。 */
    @Volatile private var cardLive = false

    override fun supportsProcess(processName: String, isSystemServer: Boolean): Boolean =
        !isSystemServer && processName == ScopeTarget.PERSONAL_ASSISTANT.packageName

    override fun install(ctx: HookContext): InstallReport {
        val cls = runCatching { Class.forName(CLS_RECEIVER, false, ctx.classLoader) }.getOrNull()
            ?: return InstallReport(0, missing = listOf(CLS_RECEIVER))

        val onReceive = runCatching {
            cls.getDeclaredMethod("onReceive", Context::class.java, Intent::class.java)
        }.getOrNull() ?: return InstallReport(0, missing = listOf("$CLS_RECEIVER#onReceive"))

        track(ctx.module.hook(onReceive).intercept { chain ->
            val res = chain.proceed()
            runCatching {
                val context = chain.args.getOrNull(0) as? Context ?: return@runCatching
                ensureLaunchReceiverRegistered(context.applicationContext ?: context, ctx)

                if (!metroOn()) return@runCatching

                val intent = chain.args.getOrNull(1) as? Intent ?: return@runCatching
                if (intent.getBooleanExtra(EXTRA_OWN_REFRESH, false)) return@runCatching
                val entity = intent.getStringExtra("deliveryEntity")
                val instanceIds = intent.getStringArrayExtra("instanceIds")
                val event = TransitIsland.parseMetroDelivery(intent.action, entity, instanceIds)
                when (intent.action) {
                    ACTION_UPDATE_CARDS -> cardLive = event != null
                    ACTION_DISLIKE_CARD -> cardLive = false
                    else -> if (event != null) cardLive = false
                }
                if (event == null) return@runCatching

                // 负一屏其它卡片刷新时会全量重发 updateDataSet，同站去重避免乘车过程中反复弹岛
                if (event.active) {
                    val key = "${event.station}|${event.lines}"
                    if (key == lastForwardedKey) return@runCatching
                    lastForwardedKey = key
                } else {
                    lastForwardedKey = ""
                }

                val forward = Intent(TransitIsland.ACTION_METRO_EVENT)
                    .setPackage(ScopeTarget.SYSTEM_UI.packageName)
                    .putExtra(TransitIsland.EXTRA_METRO_ACTIVE, event.active)
                    .putExtra(TransitIsland.EXTRA_METRO_STATION, event.station)
                    .putExtra(TransitIsland.EXTRA_METRO_LINES, event.lines)
                    .putExtra(TransitIsland.EXTRA_METRO_LINE_COLOR, event.lineColor)
                    .putExtra(TransitIsland.EXTRA_METRO_LINE_ITEMS, TransitIsland.encodeLineItems(event.lineItems))
                    .putExtra(TransitIsland.EXTRA_METRO_DETAIL, event.detail)
                    .putExtra(TransitIsland.EXTRA_METRO_TOPIC, event.topic)
                    .putExtra(TransitIsland.EXTRA_METRO_CITY, event.city)
                    .putExtra(TransitIsland.EXTRA_METRO_INTENT_URI, event.intentUri)
                    .putExtra(TransitIsland.EXTRA_METRO_NATIVE_PKG, event.nativePkg)
                    .putExtra(TransitIsland.EXTRA_METRO_SOURCE, TransitIsland.METRO_SOURCE_AICR)
                context.sendBroadcast(forward)
                ctx.log(
                    Log.INFO,
                    "$TAG: 转发地铁围栏事件 active=${event.active} station=${event.station} city=${event.city} lines=${event.lines}",
                )
            }.onFailure {
                ctx.log(Log.WARN, "$TAG: 解析地铁围栏广播失败", it)
            }
            res
        })

        val delivery = ServiceDeliveryCompat.of(ctx.classLoader)
        if (delivery != null) {
            cards = delivery
            track(ctx.module.hook(delivery.filter).intercept { chain ->
                val res = chain.proceed()
                runCatching { overrideCard(delivery, res) }
                    .onFailure { ctx.log(Log.WARN, "$TAG: 改乘车码卡片失败", it) }
                res
            })
        }

        // 进程已初始化时立即尝试注册亮码代理接收器
        resolveApplicationContext()?.let { ensureLaunchReceiverRegistered(it, ctx) }

        return if (delivery != null) {
            InstallReport(2)
        } else {
            InstallReport(1, missing = listOf("${ServiceDeliveryCompat.CLS_PROCESSOR}#filterForceStopIntent"))
        }
    }

    private fun metroOn(): Boolean {
        val prefs = HookRegistry.prefs()
        return prefs.isEnabled(Catalog.TRANSIT_ISLAND) && prefs.rawBoolean(
            Keys.pref(Catalog.TRANSIT_ISLAND, TransitIsland.PREF_METRO_GEOFENCE),
            TransitIsland.DEFAULT_METRO_GEOFENCE,
        )
    }

    /** 乘车码卡片改成岛上的站；不在乘车中、开关关了、或本来就一致时不动。 */
    private fun overrideCard(delivery: ServiceDeliveryCompat, entity: Any?): Boolean {
        val now = shown?.takeIf { SystemClock.elapsedRealtime() - it.at < SHOWN_TTL_MS } ?: return false
        if (!metroOn()) return false
        return delivery.patch(entity) { topic, slot -> TransitIsland.metroCardPatch(topic, slot, now.station, now.items) }
    }

    private fun onShown(context: Context, intent: Intent, ctx: HookContext) {
        val station = intent.getStringExtra(TransitIsland.EXTRA_METRO_STATION).orEmpty().trim().take(16)
        if (!intent.getBooleanExtra(TransitIsland.EXTRA_METRO_ACTIVE, false) || station.isEmpty()) {
            shown = null
            return
        }
        shown = Shown(
            station,
            TransitIsland.decodeLineItems(intent.getStringExtra(TransitIsland.EXTRA_METRO_LINE_ITEMS)),
            SystemClock.elapsedRealtime(),
        )
        val delivery = cards ?: return
        if (!cardLive) return
        Thread({
            runCatching {
                val copy = delivery.copyOfCurrent() ?: return@runCatching
                if (!overrideCard(delivery, copy)) return@runCatching
                // 与系统推送卡片同一条广播，桌面和负一屏都会收到
                context.sendBroadcast(
                    Intent(ACTION_UPDATE_CARDS)
                        .putExtra("deliveryEntity", delivery.json(copy))
                        .putExtra(EXTRA_OWN_REFRESH, true),
                )
                ctx.log(Log.INFO, "$TAG: 乘车码卡片改为岛上的站 station=$station")
            }.onFailure { ctx.log(Log.WARN, "$TAG: 刷新乘车码卡片失败", it) }
        }, "tsuzuri-metro-card").start()
    }

    override fun uninstall() {
        val rcv = launchReceiver
        val ctx = appContext
        launchReceiver = null
        appContext = null
        lastForwardedKey = ""
        shown = null
        cardLive = false
        cards = null
        if (rcv != null && ctx != null) {
            runCatching { ctx.unregisterReceiver(rcv) }
        }
        super.uninstall()
    }

    private fun ensureLaunchReceiverRegistered(host: Context, ctx: HookContext) {
        if (launchReceiver != null) return
        appContext = host
        val rcv = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val sender = runCatching { sentFromPackage }.getOrNull()
                if (sender != null && sender != ScopeTarget.SYSTEM_UI.packageName) return
                if (intent.action == TransitIsland.ACTION_METRO_SHOWN) {
                    onShown(context, intent, ctx)
                    return
                }
                if (intent.action != TransitIsland.ACTION_METRO_LAUNCH) return
                val pkg = intent.getStringExtra(TransitIsland.EXTRA_METRO_NATIVE_PKG).orEmpty()
                if (pkg.isBlank()) return
                val ok = runCatching {
                    val helper = Class.forName(CLS_METRO_HELPER, false, ctx.classLoader)
                    val m = helper.getDeclaredMethod("b", Context::class.java, String::class.java)
                    m.isAccessible = true
                    m.invoke(null, context, pkg)
                    true
                }.getOrDefault(false)
                ctx.log(Log.INFO, "$TAG: 代理拉起原生乘车码 pkg=$pkg ok=$ok")
            }
        }
        runCatching {
            val filter = IntentFilter(TransitIsland.ACTION_METRO_LAUNCH).apply { addAction(TransitIsland.ACTION_METRO_SHOWN) }
            host.registerReceiver(rcv, filter, Context.RECEIVER_EXPORTED)
            launchReceiver = rcv
        }.onFailure {
            ctx.log(Log.WARN, "$TAG: 注册亮码代理接收器失败", it)
        }
    }

    private fun resolveApplicationContext(): Context? = runCatching {
        val at = Class.forName("android.app.ActivityThread")
        at.getMethod("currentApplication").invoke(null) as? Context
    }.getOrNull()
}
