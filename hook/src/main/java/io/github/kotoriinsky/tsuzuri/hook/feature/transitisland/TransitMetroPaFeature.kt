package io.github.kotoriinsky.tsuzuri.hook.feature.transitisland

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.Keys
import io.github.kotoriinsky.tsuzuri.core.ScopeTarget
import io.github.kotoriinsky.tsuzuri.core.TransitIsland
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport

/**
 * 负一屏（`com.miui.personalassistant`）侧地铁进出站围栏监听与原生乘车码拉起桥。
 *
 *  1. 复用小米负一屏原生 `aireco` 的 `ServiceDeliveryReceiver`（零额外定位/耗电），
 *     将 `metro_qr_code.*` 进站（含站名、线路、线路色、原生直达 Intent）与离站信号转发给 SystemUI；
 *  2. 接收 SystemUI 发回的 [TransitIsland.ACTION_METRO_LAUNCH]，代调负一屏原生
 *     `MetroCodeWidgetHelper`（支持通过小爱能力一键直达微信乘车码小程序）。
 */
internal object TransitMetroPaFeature : Feature(Catalog.require(Catalog.TRANSIT_ISLAND)) {

    private const val TAG = "FP-TransitMetroPA"
    private const val CLS_RECEIVER = "com.miui.miuiwidget.servicedelivery.ServiceDeliveryReceiver"
    private const val CLS_METRO_HELPER = "com.miui.personalassistant.service.aireco.metro_code.comm.f"

    override val installId: String = "${Catalog.TRANSIT_ISLAND}.pa"

    @Volatile private var launchReceiver: BroadcastReceiver? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var lastForwardedKey: String = ""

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

                val prefs = HookRegistry.prefs()
                if (!prefs.isEnabled(Catalog.TRANSIT_ISLAND)) return@runCatching
                val metroOn = prefs.rawBoolean(
                    Keys.pref(Catalog.TRANSIT_ISLAND, TransitIsland.PREF_METRO_GEOFENCE),
                    TransitIsland.DEFAULT_METRO_GEOFENCE,
                )
                if (!metroOn) return@runCatching

                val intent = chain.args.getOrNull(1) as? Intent ?: return@runCatching
                val entity = intent.getStringExtra("deliveryEntity")
                val instanceIds = intent.getStringArrayExtra("instanceIds")
                val event = TransitIsland.parseMetroDelivery(intent.action, entity, instanceIds) ?: return@runCatching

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

        // 进程已初始化时立即尝试注册亮码代理接收器
        resolveApplicationContext()?.let { ensureLaunchReceiverRegistered(it, ctx) }

        return InstallReport(1)
    }

    override fun uninstall() {
        val rcv = launchReceiver
        val ctx = appContext
        launchReceiver = null
        appContext = null
        lastForwardedKey = ""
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
                if (intent.action != TransitIsland.ACTION_METRO_LAUNCH) return
                val sender = runCatching { sentFromPackage }.getOrNull()
                if (sender != null && sender != ScopeTarget.SYSTEM_UI.packageName) return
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
            host.registerReceiver(rcv, IntentFilter(TransitIsland.ACTION_METRO_LAUNCH), Context.RECEIVER_EXPORTED)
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
