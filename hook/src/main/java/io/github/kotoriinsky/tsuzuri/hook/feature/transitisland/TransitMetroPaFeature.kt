package io.github.kotoriinsky.tsuzuri.hook.feature.transitisland

import android.content.Context
import android.content.Intent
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
 * 负一屏（`com.miui.personalassistant`）侧地铁进出站围栏监听。
 *
 * 复用小米负一屏原生 `aireco` 的 `ServiceDeliveryReceiver`（零额外定位/耗电），
 * 将 `metro_qr_code.*` 进站与 `completeService` 离站事件定向转发给 SystemUI 挂乘车码超级岛。
 */
internal object TransitMetroPaFeature : Feature(Catalog.require(Catalog.TRANSIT_ISLAND)) {

    private const val TAG = "FP-TransitMetroPA"
    private const val CLS_RECEIVER = "com.miui.miuiwidget.servicedelivery.ServiceDeliveryReceiver"

    override val installId: String = "${Catalog.TRANSIT_ISLAND}.pa"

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
                val prefs = HookRegistry.prefs()
                if (!prefs.isEnabled(Catalog.TRANSIT_ISLAND)) return@runCatching
                val metroOn = prefs.rawBoolean(
                    Keys.pref(Catalog.TRANSIT_ISLAND, TransitIsland.PREF_METRO_GEOFENCE),
                    TransitIsland.DEFAULT_METRO_GEOFENCE,
                )
                if (!metroOn) return@runCatching

                val context = chain.args.getOrNull(0) as? Context ?: return@runCatching
                val intent = chain.args.getOrNull(1) as? Intent ?: return@runCatching
                val entity = intent.getStringExtra("deliveryEntity")
                val event = TransitIsland.parseMetroDelivery(intent.action, entity) ?: return@runCatching

                val forward = Intent(TransitIsland.ACTION_METRO_EVENT)
                    .setPackage(ScopeTarget.SYSTEM_UI.packageName)
                    .putExtra(TransitIsland.EXTRA_METRO_ACTIVE, event.active)
                    .putExtra(TransitIsland.EXTRA_METRO_STATION, event.station)
                    .putExtra(TransitIsland.EXTRA_METRO_DETAIL, event.detail)
                    .putExtra(TransitIsland.EXTRA_METRO_TOPIC, event.topic)
                context.sendBroadcast(forward)
                ctx.log(
                    Log.INFO,
                    "$TAG: 转发地铁围栏事件 active=${event.active} station=${event.station} topic=${event.topic}",
                )
            }.onFailure {
                ctx.log(Log.WARN, "$TAG: 解析地铁围栏广播失败", it)
            }
            res
        })

        return InstallReport(1)
    }
}
