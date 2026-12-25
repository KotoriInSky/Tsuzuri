package io.github.kotoriinsky.tsuzuri.hook.feature.transitisland

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.Keys
import io.github.kotoriinsky.tsuzuri.core.MetroLeaveWatch
import io.github.kotoriinsky.tsuzuri.core.MetroQuiet
import io.github.kotoriinsky.tsuzuri.core.OverseasMetroIndex
import io.github.kotoriinsky.tsuzuri.core.ScopeTarget
import io.github.kotoriinsky.tsuzuri.core.TransitIsland
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import java.util.concurrent.Executors

/**
 * system_server 侧海外地铁动态地理围栏引擎（零额外定位权限、零保活负担）。
 *
 * 工作方式：
 *  1. 懒加载模块 APK 内的离线 OSM+精修站点表 `assets/transit/overseas_metro.json`；
 *  2. 监听 `LocationManager.PASSIVE_PROVIDER`（仅蹭系统及其他 App 已有定位，零额外 GPS 耗电）；
 *  3. 当定位落入海外城市包围盒时，按当前位置动态为最近 16 个地铁站注册系统 `ProximityAlert` 地理围栏；
 *  4. 结合 [OverseasMetroIndex.GeofenceTracker] 的 180m 进站 / 360m 离站迟滞状态机，
 *     向 SystemUI 发送标准 [TransitIsland.ACTION_METRO_EVENT]（`topic = metro_overseas`），
 *     由 SystemUI 以纯提醒大岛 + 14sp 循环胶囊展示。
 */
internal object TransitOverseasGeoFeature : Feature(Catalog.require(Catalog.TRANSIT_ISLAND)) {

    private const val TAG = "FP-TransitOverseas"
    private const val ASSET_PATH = "transit/overseas_metro.json"
    private const val DOMESTIC_ASSET_PATH = "transit/domestic_metro.json"
    private const val MOD_PKG = "io.github.kotoriinsky.tsuzuri"
    private const val ACTION_PROXIMITY = "io.github.kotoriinsky.tsuzuri.OVERSEAS_METRO_PROXIMITY"
    private const val ACTION_DOMESTIC_EXIT_PROXIMITY = "io.github.kotoriinsky.tsuzuri.DOMESTIC_METRO_EXIT_PROXIMITY"
    private const val DOMESTIC_EXIT_REQ_CODE = 0x5478FF
    private const val EXTRA_ST_ID = "st_id"
    private const val EXTRA_ST_CITY = "st_city"
    private const val EXTRA_ST_CITY_NAME = "st_city_name"
    private const val EXTRA_ST_NAME = "st_name"
    private const val EXTRA_ST_LAT = "st_lat"
    private const val EXTRA_ST_LON = "st_lon"
    private const val EXTRA_ST_LINES = "st_lines"
    private const val EXTRA_ST_COLOR = "st_color"
    private const val EXTRA_ST_ITEMS = "st_items"

    private const val PASSIVE_MIN_TIME_MS = 15_000L
    private const val PASSIVE_MIN_DIST_M = 25f
    private const val TRACKING_MIN_TIME_MS = 15_000L
    private const val TRACKING_MIN_DIST_M = 50f
    private const val REBUILD_FENCE_DIST_M = 2_000.0
    private const val FENCE_SEARCH_RADIUS_M = 5_000.0
    private const val FENCE_MAX_STATIONS = 16
    private const val FENCE_RADIUS_M = 180f
    /** 弹岛那一下的定位还能用来判断「到过站边」的时限。 */
    private const val LAST_FIX_MAX_AGE_MS = 120_000L

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tsuzuri-overseas-metro").apply { isDaemon = true }
    }

    @Volatile private var hookCtx: HookContext? = null
    @Volatile private var sysContext: Context? = null
    @Volatile private var index: OverseasMetroIndex? = null
    @Volatile private var tracker: OverseasMetroIndex.GeofenceTracker? = null
    @Volatile private var domesticIndex: OverseasMetroIndex? = null
    @Volatile private var domesticTracker: OverseasMetroIndex.GeofenceTracker? = null
    @Volatile private var loading = false

    private var passiveListener: LocationListener? = null
    private var activeTrackingListener: LocationListener? = null
    private var proximityReceiver: BroadcastReceiver? = null
    private var domesticAnchorReceiver: BroadcastReceiver? = null
    private var testReceiver: BroadcastReceiver? = null
    private var reloadReceiver: BroadcastReceiver? = null
    private val activeFenceIntents = ArrayList<PendingIntent>()
    private var domesticExitIntent: PendingIntent? = null
    private var lastFenceBuildLat = Double.NaN
    private var lastFenceBuildLon = Double.NaN
    @Volatile private var lastDomesticCityId: String = ""
    @Volatile private var domesticAnchorStation: String = ""
    @Volatile private var domesticAnchorLines: String = ""
    @Volatile private var domesticAnchorColor: String = ""
    @Volatile private var domesticAnchorItems: String = ""
    @Volatile private var domesticAnchorCity: String = ""
    @Volatile private var domesticAnchorRiding: Boolean = false
    @Volatile private var domesticAnchorLat: Double = Double.NaN
    @Volatile private var domesticAnchorLon: Double = Double.NaN
    /** 岛挂着、还没上车时盯着人有没有走远；只在主线程访问。 */
    private var leaveWatch: MetroLeaveWatch? = null
    private var leaveStation: OverseasMetroIndex.OverseasStation? = null
    private class Fix(val lat: Double, val lon: Double, val accuracyM: Float, val at: Long)
    private var lastFix: Fix? = null
    /** 刚收过岛的站，人还在附近就不再报进站。 */
    private val quiet = MetroQuiet()

    override val installId: String = "${Catalog.TRANSIT_ISLAND}.overseas"

    override fun supportsProcess(processName: String, isSystemServer: Boolean): Boolean = isSystemServer

    override fun install(ctx: HookContext): InstallReport {
        val c = systemContext() ?: return InstallReport(0, notes = listOf("no_system_context"))
        hookCtx = ctx
        sysContext = c

        registerReceivers(c)
        registerPassiveLocation(c)
        ensureIndexLoaded(c)
        RideRecorder.install(c, ctx)
        return InstallReport(1)
    }

    override fun uninstall() {
        val c = sysContext
        val lm = c?.getSystemService(LocationManager::class.java)
        val token = Binder.clearCallingIdentity()
        try {
            passiveListener?.let { l -> runCatching { lm?.removeUpdates(l) } }
            passiveListener = null
            stopActiveTracking(lm)
            clearProximityAlerts(lm)
            clearDomesticAnchor(lm)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
        proximityReceiver?.let { r -> runCatching { c?.unregisterReceiver(r) } }
        proximityReceiver = null
        domesticAnchorReceiver?.let { r -> runCatching { c?.unregisterReceiver(r) } }
        domesticAnchorReceiver = null
        testReceiver?.let { r -> runCatching { c?.unregisterReceiver(r) } }
        testReceiver = null
        reloadReceiver?.let { r -> runCatching { c?.unregisterReceiver(r) } }
        reloadReceiver = null
        tracker?.reset()
        domesticTracker?.reset()
        quiet.clear()
        lastFix = null
        RideRecorder.uninstall()
        super.uninstall()
    }

    private fun isFeatureActive(): Boolean {
        val prefs = HookRegistry.prefs()
        if (!prefs.isEnabled(Catalog.TRANSIT_ISLAND)) return false
        return prefs.rawBoolean(
            Keys.pref(Catalog.TRANSIT_ISLAND, TransitIsland.PREF_METRO_GEOFENCE),
            TransitIsland.DEFAULT_METRO_GEOFENCE,
        )
    }

    private fun ensureIndexLoaded(c: Context, forceReload: Boolean = false, onReady: (() -> Unit)? = null) {
        if (!forceReload && index != null) {
            onReady?.invoke()
            return
        }
        if (loading) return
        loading = true
        io.execute {
            val loaded = runCatching { readMetroJson(c) }
                .onFailure { hookCtx?.log(Log.WARN, "$TAG: 加载海外地铁离线资产失败", it) }
                .getOrNull()
            val parsed = loaded?.first?.let { OverseasMetroIndex.parseJson(it) }
            val source = loaded?.second ?: "none"
            val domParsed = runCatching { readDomesticMetroJson(c) }
                .onFailure { hookCtx?.log(Log.WARN, "$TAG: 加载国内地铁离线资产失败", it) }
                .getOrNull()
                ?.let { OverseasMetroIndex.parseJson(it, normalizeLines = true) }
            loading = false
            if (parsed != null && parsed.stationCount > 0) {
                index = parsed
                tracker = OverseasMetroIndex.GeofenceTracker(parsed)
                hookCtx?.log(
                    Log.INFO,
                    "$TAG: 已加载海外地铁离线索引 source=$source cities=${parsed.cities.size} stations=${parsed.stationCount}",
                )
            }
            if (domParsed != null && domParsed.stationCount > 0) {
                domesticIndex = domParsed
                domesticTracker = OverseasMetroIndex.GeofenceTracker(domParsed)
                hookCtx?.log(
                    Log.INFO,
                    "$TAG: 已加载国内地铁离线索引 cities=${domParsed.cities.size} stations=${domParsed.stationCount}",
                )
            }
            if (onReady != null && (index != null || domesticIndex != null)) main.post(onReady)
        }
    }

    private fun readMetroJson(c: Context): Pair<String, String> {
        val token = Binder.clearCallingIdentity()
        val fromProvider = try {
            val uri = Uri.parse("content://${TransitIsland.OVERSEAS_PROVIDER_AUTHORITY}/overseas_metro.json")
            c.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            Binder.restoreCallingIdentity(token)
        }
        if (!fromProvider.isNullOrBlank()) {
            return fromProvider to "provider"
        }
        val modCtx = c.createPackageContext(MOD_PKG, Context.CONTEXT_IGNORE_SECURITY)
        val fromAsset = modCtx.assets.open(ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
        return fromAsset to "asset"
    }

    private fun readDomesticMetroJson(c: Context): String {
        val modCtx = c.createPackageContext(MOD_PKG, Context.CONTEXT_IGNORE_SECURITY)
        return modCtx.assets.open(DOMESTIC_ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private fun registerPassiveLocation(c: Context) {
        val lm = c.getSystemService(LocationManager::class.java) ?: return
        val listener = LocationListener { loc ->
            RideRecorder.onLocation(loc)
            val speedMps = if (loc.hasSpeed()) loc.speed else 0f
            handleLocation(c, loc.latitude, loc.longitude, loc.accuracy, speedMps = speedMps)
        }
        val token = Binder.clearCallingIdentity()
        try {
            if (lm.allProviders.contains(LocationManager.PASSIVE_PROVIDER)) {
                lm.requestLocationUpdates(
                    LocationManager.PASSIVE_PROVIDER,
                    PASSIVE_MIN_TIME_MS,
                    PASSIVE_MIN_DIST_M,
                    listener,
                    Looper.getMainLooper(),
                )
                passiveListener = listener
                hookCtx?.log(Log.INFO, "$TAG: 已注册被动定位监听")
                runCatching { lm.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER) }
                    .getOrNull()
                    ?.let { loc -> maybeSyncDomesticCityHint(c, loc.latitude, loc.longitude) }
            }
        } catch (t: Throwable) {
            hookCtx?.log(Log.WARN, "$TAG: 注册被动定位监听失败", t)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun registerReceivers(c: Context) {
        if (proximityReceiver == null) {
            val rcv = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action == ACTION_DOMESTIC_EXIT_PROXIMITY) {
                        val entering = intent.getBooleanExtra(LocationManager.KEY_PROXIMITY_ENTERING, true)
                        val st = intent.getStringExtra(EXTRA_ST_NAME).orEmpty()
                        if (!entering && st.isNotEmpty() && st == domesticAnchorStation) {
                            // 乘车中驶离本站同样会穿出这个 300m 圈：那不是「离站」，是车开了。
                            // 以前这里直接撤岛 + 清空追踪，表现为每出一站岛就消失、停到下一站才重新弹出
                            if (isDomesticRiding()) {
                                hookCtx?.log(Log.INFO, "$TAG: 乘车中驶出锚点围栏，忽略离站 station=$st")
                                return
                            }
                            clearDomesticAnchor(c.getSystemService(LocationManager::class.java))
                            sendMetroEvent(c, active = false, cityId = "", cityName = "", station = st, lines = "", color = "", items = "")
                            hookCtx?.log(Log.INFO, "$TAG: 国内锚点围栏触发离站 station=$st")
                        }
                        return
                    }
                    if (intent.action != ACTION_PROXIMITY) return
                    if (!isFeatureActive()) return
                    val entering = intent.getBooleanExtra(LocationManager.KEY_PROXIMITY_ENTERING, false)
                    val stName = intent.getStringExtra(EXTRA_ST_NAME).orEmpty()
                    if (stName.isBlank()) return
                    if (entering) {
                        if (tracker?.isRiding(SystemClock.elapsedRealtime()) == true) {
                            hookCtx?.log(Log.INFO, "$TAG: 乘车行驶中忽略系统围栏进站 station=$stName")
                            return
                        }
                        sendMetroEvent(
                            c = c,
                            active = true,
                            cityId = intent.getStringExtra(EXTRA_ST_CITY).orEmpty(),
                            cityName = intent.getStringExtra(EXTRA_ST_CITY_NAME).orEmpty(),
                            station = stName,
                            lines = intent.getStringExtra(EXTRA_ST_LINES).orEmpty(),
                            color = intent.getStringExtra(EXTRA_ST_COLOR).orEmpty(),
                            items = intent.getStringExtra(EXTRA_ST_ITEMS).orEmpty(),
                        )
                        hookCtx?.log(Log.INFO, "$TAG: 系统围栏触发进站 station=$stName")
                    } else {
                        // 离站时以当前位置二次校验或直接收起
                        val lat = intent.getDoubleExtra(EXTRA_ST_LAT, Double.NaN)
                        val lon = intent.getDoubleExtra(EXTRA_ST_LON, Double.NaN)
                        val cur = tracker?.currentStation
                        if (cur == null || cur.name == stName || lat.isNaN() || lon.isNaN()) {
                            tracker?.reset()
                            sendMetroEvent(c, active = false, cityId = "", cityName = "", station = stName, lines = "", color = "", items = "", hush = true)
                            hookCtx?.log(Log.INFO, "$TAG: 系统围栏触发离站 station=$stName")
                        }
                    }
                }
            }
            runCatching {
                val filter = IntentFilter().apply {
                    addAction(ACTION_PROXIMITY)
                    addAction(ACTION_DOMESTIC_EXIT_PROXIMITY)
                }
                c.registerReceiver(rcv, filter, Context.RECEIVER_NOT_EXPORTED)
                proximityReceiver = rcv
            }.onFailure { hookCtx?.log(Log.WARN, "$TAG: 注册围栏回调失败", it) }
        }

        if (domesticAnchorReceiver == null) {
            val rcv = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action != TransitIsland.ACTION_DOMESTIC_ANCHOR) return
                    val sender = runCatching { sentFromPackage }.getOrNull()
                    if (sender != null && sender != ScopeTarget.SYSTEM_UI.packageName && sender != "android") return
                    val lm = c.getSystemService(LocationManager::class.java)
                    val active = intent.getBooleanExtra(TransitIsland.EXTRA_METRO_ACTIVE, false)
                    RideRecorder.onAnchor(
                        active = active,
                        station = intent.getStringExtra(TransitIsland.EXTRA_METRO_STATION).orEmpty(),
                        riding = intent.getBooleanExtra(TransitIsland.EXTRA_METRO_RIDING, false),
                    )
                    if (!active) {
                        hushStation(intent)
                        clearDomesticAnchor(lm)
                        if (tracker?.currentStation == null) stopActiveTracking(lm)
                        return
                    }
                    val st = intent.getStringExtra(TransitIsland.EXTRA_METRO_STATION)?.trim().orEmpty()
                    if (st.isEmpty()) return
                    startDomesticAnchor(
                        c = c,
                        lm = lm,
                        station = st,
                        lines = intent.getStringExtra(TransitIsland.EXTRA_METRO_LINES).orEmpty(),
                        color = intent.getStringExtra(TransitIsland.EXTRA_METRO_LINE_COLOR).orEmpty(),
                        items = intent.getStringExtra(TransitIsland.EXTRA_METRO_LINE_ITEMS).orEmpty(),
                        city = intent.getStringExtra(TransitIsland.EXTRA_METRO_CITY).orEmpty(),
                        riding = intent.getBooleanExtra(TransitIsland.EXTRA_METRO_RIDING, false),
                    )
                }
            }
            runCatching {
                c.registerReceiver(rcv, IntentFilter(TransitIsland.ACTION_DOMESTIC_ANCHOR), Context.RECEIVER_EXPORTED)
                domesticAnchorReceiver = rcv
            }.onFailure { hookCtx?.log(Log.WARN, "$TAG: 注册国内离站锚点接收器失败", it) }
        }

        if (testReceiver == null) {
            val rcv = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action != TransitIsland.ACTION_OVERSEAS_TEST_LOC) return
                    if (intent.getBooleanExtra("reset", false)) {
                        tracker?.reset()
                        sendMetroEvent(c, active = false, cityId = "", cityName = "", station = "", lines = "", color = "", items = "")
                        return
                    }
                    val lat = intent.getFloatExtra("lat", Float.NaN).toDouble()
                    val lon = intent.getFloatExtra("lon", Float.NaN).toDouble()
                    if (lat.isNaN() || lon.isNaN()) return
                    ensureIndexLoaded(c) {
                        handleLocation(c, lat, lon, accuracyM = 10f, forceBypassEnableCheck = false)
                    }
                }
            }
            runCatching {
                c.registerReceiver(rcv, IntentFilter(TransitIsland.ACTION_OVERSEAS_TEST_LOC), Context.RECEIVER_EXPORTED)
                testReceiver = rcv
            }.onFailure { hookCtx?.log(Log.WARN, "$TAG: 注册测试定位接收器失败", it) }
        }

        if (reloadReceiver == null) {
            val rcv = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action != TransitIsland.ACTION_OVERSEAS_RELOAD) return
                    val sender = runCatching { sentFromPackage }.getOrNull()
                    if (sender != null && sender != MOD_PKG && sender != "android") return
                    val lm = c.getSystemService(LocationManager::class.java)
                    val token = Binder.clearCallingIdentity()
                    try {
                        clearProximityAlerts(lm)
                    } finally {
                        Binder.restoreCallingIdentity(token)
                    }
                    tracker?.reset()
                    ensureIndexLoaded(c, forceReload = true)
                    hookCtx?.log(Log.INFO, "$TAG: 收到热重载请求，正在刷新海外地铁离线索引")
                }
            }
            runCatching {
                c.registerReceiver(rcv, IntentFilter(TransitIsland.ACTION_OVERSEAS_RELOAD), Context.RECEIVER_EXPORTED)
                reloadReceiver = rcv
            }.onFailure { hookCtx?.log(Log.WARN, "$TAG: 注册热重载接收器失败", it) }
        }
    }

    private fun handleLocation(
        c: Context,
        lat: Double,
        lon: Double,
        accuracyM: Float,
        speedMps: Float = 0f,
        forceBypassEnableCheck: Boolean = false,
    ) {
        if (!forceBypassEnableCheck && !isFeatureActive()) return
        maybeSyncDomesticCityHint(c, lat, lon)
        val nowMs = SystemClock.elapsedRealtime()
        lastFix = Fix(lat, lon, accuracyM, nowMs)
        for (st in quiet.onFix(lat, lon, accuracyM, nowMs)) sendAway(c, st)
        watchLeave(c, lat, lon, accuracyM, nowMs)
        val domIdx = domesticIndex
        val domTr = domesticTracker
        if (domIdx != null && domTr != null && domIdx.findCity(lat, lon) != null) {
            handleDomesticCorridorLocation(c, domTr, lat, lon, accuracyM, speedMps, nowMs)
        } else {
            checkDomesticAnchorExit(c, lat, lon, accuracyM, speedMps)
        }
        val idx = index
        val tr = tracker
        if (idx == null || tr == null) {
            ensureIndexLoaded(c)
            return
        }

        // 1. 先检查是否处于海外城市包围盒内；若移出或位移超 2km，动态更新附近站点系统围栏
        val city = idx.findCity(lat, lon)
        if (city != null) {
            maybeRebuildProximityAlerts(c, idx, lat, lon)
        } else if (activeFenceIntents.isNotEmpty()) {
            clearProximityAlerts(c.getSystemService(LocationManager::class.java))
        }

        // 2. 迟滞围栏 + 轨道走廊状态机判定进出站与乘车中
        when (val transition = tr.onLocation(lat, lon, accuracyM, speedMps = speedMps, nowMs = nowMs)) {
            is OverseasMetroIndex.GeofenceTransition.Enter -> {
                val st = transition.station
                startActiveTracking(c)
                sendMetroEvent(
                    c = c,
                    active = true,
                    cityId = st.cityId,
                    cityName = st.cityName,
                    station = st.name,
                    lines = st.linesSummary,
                    color = st.primaryColor,
                    items = TransitIsland.encodeLineItems(st.lines),
                    riding = transition.riding,
                )
                hookCtx?.log(
                    Log.INFO,
                    "$TAG: 海外地铁${if (transition.riding) "途经刷新" else "进站"} city=${st.cityId}(${st.cityName}) station=${st.name} dist=${transition.distanceM.toInt()}m",
                )
            }
            is OverseasMetroIndex.GeofenceTransition.Riding -> {
                val st = transition.station
                sendMetroEvent(
                    c = c,
                    active = true,
                    cityId = st.cityId,
                    cityName = st.cityName,
                    station = st.name,
                    lines = st.linesSummary,
                    color = st.primaryColor,
                    items = TransitIsland.encodeLineItems(st.lines),
                    riding = true,
                )
                hookCtx?.log(Log.INFO, "$TAG: 海外地铁切入乘坐中 station=${st.name}")
            }
            is OverseasMetroIndex.GeofenceTransition.Exit -> {
                if (domesticAnchorStation.isEmpty()) {
                    stopActiveTracking(c.getSystemService(LocationManager::class.java))
                }
                sendMetroEvent(
                    c = c,
                    active = false,
                    cityId = transition.previous.cityId,
                    cityName = transition.previous.cityName,
                    station = transition.previous.name,
                    lines = "",
                    color = "",
                    items = "",
                    hush = true,
                )
                hookCtx?.log(Log.INFO, "$TAG: 海外地铁离站 station=${transition.previous.name}")
            }
            null -> Unit
        }
    }

    private fun maybeRebuildProximityAlerts(
        c: Context,
        idx: OverseasMetroIndex,
        lat: Double,
        lon: Double,
    ) {
        if (!lastFenceBuildLat.isNaN() && !lastFenceBuildLon.isNaN()) {
            val moved = OverseasMetroIndex.haversineMeters(lastFenceBuildLat, lastFenceBuildLon, lat, lon)
            if (moved < REBUILD_FENCE_DIST_M && activeFenceIntents.isNotEmpty()) return
        }
        val lm = c.getSystemService(LocationManager::class.java) ?: return
        clearProximityAlerts(lm)
        val nearby = idx.nearbyStations(lat, lon, maxRadiusM = FENCE_SEARCH_RADIUS_M, limit = FENCE_MAX_STATIONS)
        val token = Binder.clearCallingIdentity()
        try {
            for ((i, pair) in nearby.withIndex()) {
                val st = pair.first
                val intent = Intent(ACTION_PROXIMITY)
                    .setPackage(c.packageName)
                    .putExtra(EXTRA_ST_ID, st.id)
                    .putExtra(EXTRA_ST_CITY, st.cityId)
                    .putExtra(EXTRA_ST_CITY_NAME, st.cityName)
                    .putExtra(EXTRA_ST_NAME, st.name)
                    .putExtra(EXTRA_ST_LAT, st.lat)
                    .putExtra(EXTRA_ST_LON, st.lon)
                    .putExtra(EXTRA_ST_LINES, st.linesSummary)
                    .putExtra(EXTRA_ST_COLOR, st.primaryColor)
                    .putExtra(EXTRA_ST_ITEMS, TransitIsland.encodeLineItems(st.lines))
                val pi = PendingIntent.getBroadcast(
                    c,
                    0x547800 + i,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                runCatching {
                    lm.addProximityAlert(st.lat, st.lon, FENCE_RADIUS_M, -1L, pi)
                    activeFenceIntents.add(pi)
                }
            }
        } finally {
            Binder.restoreCallingIdentity(token)
        }
        lastFenceBuildLat = lat
        lastFenceBuildLon = lon
        if (activeFenceIntents.isNotEmpty()) {
            hookCtx?.log(Log.INFO, "$TAG: 已动态构建周边地铁围栏 count=${activeFenceIntents.size}")
        }
    }

    private fun clearProximityAlerts(lm: LocationManager?) {
        if (activeFenceIntents.isEmpty()) return
        for (pi in activeFenceIntents) {
            runCatching { lm?.removeProximityAlert(pi) }
        }
        activeFenceIntents.clear()
        lastFenceBuildLat = Double.NaN
        lastFenceBuildLon = Double.NaN
    }

    private fun startDomesticAnchor(
        c: Context,
        lm: LocationManager?,
        station: String,
        lines: String,
        color: String,
        items: String,
        city: String,
        riding: Boolean,
    ) {
        val keptWatch = leaveWatch
        val keptStation = leaveStation
        // 乘车中换站（SystemUI 每换一站都会回传锚点）：只换锚点，不清追踪状态，
        // 否则状态机丢了「正在乘车」，要等下一次低速停站才接得上
        clearDomesticAnchor(lm, resetTracker = !riding)
        domesticAnchorStation = station
        domesticAnchorLines = lines
        domesticAnchorColor = color
        domesticAnchorItems = items
        domesticAnchorCity = city
        domesticAnchorRiding = riding
        // 同步锚定国内轨道走廊状态机（优先匹配离线站点表，实现精准走廊跟随与沿途报站）
        val matched = domesticIndex?.findStationByName(city, station)
        if (matched != null) {
            domesticTracker?.syncStation(matched, riding = riding)
        } else {
            hookCtx?.log(Log.INFO, "$TAG: 进站站名未匹配到离线站点表 city=$city station=$station")
        }
        startActiveTracking(c)
        // 乘车中不再锁离站围栏：车一开就会穿出 300m 圈（见上面接收器里的说明）
        if (riding) return
        if (matched != null) {
            // 知道站的坐标就按站算；下面的围栏以弹岛时人的位置为圆心，往车站走也会穿出去
            leaveStation = matched
            leaveWatch = if (keptStation?.id == matched.id && keptWatch != null) {
                keptWatch
            } else {
                MetroLeaveWatch(matched.lat, matched.lon)
            }
            val now = SystemClock.elapsedRealtime()
            lastFix?.takeIf { now - it.at <= LAST_FIX_MAX_AGE_MS }?.let { watchLeave(c, it.lat, it.lon, it.accuracyM, now) }
            return
        }
        val token = Binder.clearCallingIdentity()
        val loc = try {
            runCatching { lm?.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER) }.getOrNull()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
        if (loc != null && loc.accuracy <= 150f && (System.currentTimeMillis() - loc.time) in 0L..180_000L) {
            lockDomesticAnchor(c, lm, station, loc.latitude, loc.longitude)
        } else {
            hookCtx?.log(Log.INFO, "$TAG: 已登记国内离站锚点（等待定位锁定）station=$station")
        }
    }

    private fun lockDomesticAnchor(c: Context, lm: LocationManager?, station: String, lat: Double, lon: Double) {
        domesticAnchorLat = lat
        domesticAnchorLon = lon
        val intent = Intent(ACTION_DOMESTIC_EXIT_PROXIMITY)
            .setPackage(c.packageName)
            .putExtra(EXTRA_ST_NAME, station)
        val pi = PendingIntent.getBroadcast(
            c,
            DOMESTIC_EXIT_REQ_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        val token = Binder.clearCallingIdentity()
        try {
            runCatching {
                lm?.addProximityAlert(lat, lon, TransitIsland.DOMESTIC_EXIT_RADIUS_M.toFloat(), -1L, pi)
                domesticExitIntent = pi
            }
        } finally {
            Binder.restoreCallingIdentity(token)
        }
        hookCtx?.log(Log.INFO, "$TAG: 已锁定国内离站围栏 station=$station r=${TransitIsland.DOMESTIC_EXIT_RADIUS_M.toInt()}m")
    }

    private fun checkDomesticAnchorExit(c: Context, lat: Double, lon: Double, accuracyM: Float, speedMps: Float) {
        val st = domesticAnchorStation
        if (st.isEmpty() || accuracyM > 150f) return
        val lm = c.getSystemService(LocationManager::class.java)
        if (domesticAnchorLat.isNaN() || domesticAnchorLon.isNaN()) {
            lockDomesticAnchor(c, lm, st, lat, lon)
            return
        }
        val dist = OverseasMetroIndex.haversineMeters(domesticAnchorLat, domesticAnchorLon, lat, lon)
        if (dist >= TransitIsland.DOMESTIC_EXIT_RADIUS_M) {
            if (speedMps >= OverseasMetroIndex.RIDING_SPEED_MPS) {
                if (!domesticAnchorRiding) {
                    domesticAnchorRiding = true
                    sendMetroEvent(
                        c = c,
                        active = true,
                        cityId = domesticAnchorCity,
                        cityName = "",
                        station = st,
                        lines = domesticAnchorLines,
                        color = domesticAnchorColor,
                        items = domesticAnchorItems,
                        topic = "metro_qr_code",
                        riding = true,
                    )
                    hookCtx?.log(Log.INFO, "$TAG: 高速驶离国内站，切入乘坐中 station=$st dist=${dist.toInt()}m speed=${speedMps.toInt()}")
                }
                return
            }
            clearDomesticAnchor(lm)
            if (tracker?.currentStation == null) stopActiveTracking(lm)
            sendMetroEvent(c, active = false, cityId = "", cityName = "", station = st, lines = "", color = "", items = "", topic = "metro_qr_code")
            hookCtx?.log(Log.INFO, "$TAG: 步行离开国内站，自动收起地铁岛 station=$st dist=${dist.toInt()}m")
        }
    }

    private fun handleDomesticCorridorLocation(
        c: Context,
        domTr: OverseasMetroIndex.GeofenceTracker,
        lat: Double,
        lon: Double,
        accuracyM: Float,
        speedMps: Float,
        nowMs: Long,
    ) {
        when (val tr = domTr.onLocation(lat, lon, accuracyM, speedMps = speedMps, nowMs = nowMs)) {
            is OverseasMetroIndex.GeofenceTransition.Enter -> {
                val st = tr.station
                if (!tr.riding && quiet.blocks(st.name, nowMs)) {
                    // 刚收过岛、人还在附近：不报，也不开追踪定位
                    val anchored = leaveStation
                    if (anchored != null) domTr.syncStation(anchored) else domTr.reset()
                    return
                }
                startActiveTracking(c)
                sendMetroEvent(
                    c = c,
                    active = true,
                    cityId = st.cityId,
                    cityName = st.cityName,
                    station = st.name,
                    lines = st.linesSummary,
                    color = st.primaryColor,
                    items = TransitIsland.encodeLineItems(st.lines),
                    topic = "metro_qr_code",
                    riding = tr.riding,
                )
                hookCtx?.log(
                    Log.INFO,
                    "$TAG: 国内轨交走廊${if (tr.riding) "途经刷新" else "进站"} city=${st.cityId} station=${st.name} dist=${tr.distanceM.toInt()}m",
                )
            }
            is OverseasMetroIndex.GeofenceTransition.Riding -> {
                val st = tr.station
                sendMetroEvent(
                    c = c,
                    active = true,
                    cityId = st.cityId,
                    cityName = st.cityName,
                    station = st.name,
                    lines = st.linesSummary,
                    color = st.primaryColor,
                    items = TransitIsland.encodeLineItems(st.lines),
                    topic = "metro_qr_code",
                    riding = true,
                )
                hookCtx?.log(Log.INFO, "$TAG: 国内轨交走廊切入乘坐中 city=${st.cityId} station=${st.name}")
            }
            is OverseasMetroIndex.GeofenceTransition.Exit -> {
                val lm = c.getSystemService(LocationManager::class.java)
                // 小爱弹岛时人可能还在几百米外，没到过站边就不屏蔽，走进站还要再弹
                val visited = domesticAnchorRiding || leaveWatch?.near == true
                clearDomesticAnchor(lm)
                if (tracker?.currentStation == null) stopActiveTracking(lm)
                sendMetroEvent(
                    c = c,
                    active = false,
                    cityId = tr.previous.cityId,
                    cityName = tr.previous.cityName,
                    station = tr.previous.name,
                    lines = "",
                    color = "",
                    items = "",
                    topic = "metro_qr_code",
                    hush = visited,
                )
                hookCtx?.log(Log.INFO, "$TAG: 偏离国内轨交走廊，自动收起地铁岛 station=${tr.previous.name}")
            }
            null -> Unit
        }
    }

    private fun watchLeave(c: Context, lat: Double, lon: Double, accuracyM: Float, nowMs: Long) {
        val watch = leaveWatch ?: return
        val station = leaveStation ?: return
        if (!watch.onFix(lat, lon, accuracyM, nowMs)) return
        main.postDelayed({
            if (leaveWatch !== watch || !watch.due(SystemClock.elapsedRealtime())) return@postDelayed
            hookCtx?.log(Log.INFO, "$TAG: 到过站边又走远 station=${station.name}")
            sendMetroEvent(
                c = c, active = false, cityId = station.cityId, cityName = station.cityName, station = station.name,
                lines = "", color = "", items = "", topic = "metro_qr_code", left = true,
            )
        }, MetroLeaveWatch.GRACE_MS)
    }

    /** SystemUI 收了岛：记下这一站，人走开之前不再报它进站。 */
    private fun hushStation(intent: Intent) {
        val name = intent.getStringExtra(TransitIsland.EXTRA_METRO_QUIET_STATION).orEmpty()
        if (name.isEmpty()) return
        val city = intent.getStringExtra(TransitIsland.EXTRA_METRO_CITY).orEmpty().ifEmpty { domesticAnchorCity }
        // 没有城市时重名站会找错地方，宁可只按时间解除
        val st = if (city.isEmpty()) null else domesticIndex?.findStationByName(city, name) ?: index?.findStationByName(city, name)
        quiet.hush(
            station = name,
            now = SystemClock.elapsedRealtime(),
            afterRide = intent.getBooleanExtra(TransitIsland.EXTRA_METRO_QUIET_AFTER_RIDE, false),
            lat = st?.lat ?: Double.NaN,
            lon = st?.lon ?: Double.NaN,
        )
        hookCtx?.log(Log.INFO, "$TAG: 暂不再提示 station=$name located=${st != null}")
    }

    private fun sendAway(c: Context, station: String) {
        val intent = Intent(TransitIsland.ACTION_METRO_AWAY)
            .setPackage(ScopeTarget.SYSTEM_UI.packageName)
            .putExtra(TransitIsland.EXTRA_METRO_STATION, station)
        val token = Binder.clearCallingIdentity()
        try {
            runCatching { c.sendBroadcast(intent) }
                .onFailure { hookCtx?.log(Log.WARN, "$TAG: 通知走开失败", it) }
        } finally {
            Binder.restoreCallingIdentity(token)
        }
        hookCtx?.log(Log.INFO, "$TAG: 已走开，恢复提示 station=$station")
    }

    private fun isDomesticRiding(): Boolean =
        domesticAnchorRiding || domesticTracker?.isInRideMode == true ||
            domesticTracker?.isRiding(SystemClock.elapsedRealtime()) == true

    private fun clearDomesticAnchor(lm: LocationManager?, resetTracker: Boolean = true) {
        val pi = domesticExitIntent
        domesticExitIntent = null
        domesticAnchorStation = ""
        domesticAnchorLines = ""
        domesticAnchorColor = ""
        domesticAnchorItems = ""
        domesticAnchorCity = ""
        domesticAnchorRiding = false
        domesticAnchorLat = Double.NaN
        domesticAnchorLon = Double.NaN
        leaveWatch = null
        leaveStation = null
        if (resetTracker) domesticTracker?.reset()
        if (pi != null) {
            val token = Binder.clearCallingIdentity()
            try {
                runCatching { lm?.removeProximityAlert(pi) }
            } finally {
                Binder.restoreCallingIdentity(token)
            }
        }
    }

    /** 挂岛期间按需启用低功耗基站/Wi-Fi 融合定位（不开 GPS，撤岛即停）。 */
    private fun startActiveTracking(c: Context) {
        if (activeTrackingListener != null) return
        val lm = c.getSystemService(LocationManager::class.java) ?: return
        val provider = when {
            lm.allProviders.contains(LocationManager.FUSED_PROVIDER) -> LocationManager.FUSED_PROVIDER
            lm.allProviders.contains(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            else -> return
        }
        val listener = LocationListener { loc ->
            RideRecorder.onLocation(loc)
            val speedMps = if (loc.hasSpeed()) loc.speed else 0f
            handleLocation(c, loc.latitude, loc.longitude, loc.accuracy, speedMps = speedMps)
        }
        val token = Binder.clearCallingIdentity()
        try {
            lm.requestLocationUpdates(
                provider,
                TRACKING_MIN_TIME_MS,
                TRACKING_MIN_DIST_M,
                listener,
                Looper.getMainLooper(),
            )
            activeTrackingListener = listener
            hookCtx?.log(Log.INFO, "$TAG: 已按需开启低功耗乘车追踪 provider=$provider")
        } catch (t: Throwable) {
            hookCtx?.log(Log.WARN, "$TAG: 开启低功耗乘车追踪失败 provider=$provider", t)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun stopActiveTracking(lm: LocationManager?) {
        val l = activeTrackingListener ?: return
        activeTrackingListener = null
        val token = Binder.clearCallingIdentity()
        try {
            runCatching { lm?.removeUpdates(l) }
        } finally {
            Binder.restoreCallingIdentity(token)
        }
        hookCtx?.log(Log.INFO, "$TAG: 已停止低功耗乘车追踪，恢复零耗电待机")
    }

    private fun sendMetroEvent(
        c: Context,
        active: Boolean,
        cityId: String,
        cityName: String,
        station: String,
        lines: String,
        color: String,
        items: String,
        topic: String = TransitIsland.TOPIC_METRO_OVERSEAS,
        riding: Boolean = false,
        left: Boolean = false,
        hush: Boolean = false,
    ) {
        val intent = Intent(TransitIsland.ACTION_METRO_EVENT)
            .setPackage(ScopeTarget.SYSTEM_UI.packageName)
            .putExtra(TransitIsland.EXTRA_METRO_ACTIVE, active)
            .putExtra(TransitIsland.EXTRA_METRO_CITY, cityId)
            .putExtra(TransitIsland.EXTRA_METRO_CITY_NAME, cityName)
            .putExtra(TransitIsland.EXTRA_METRO_STATION, station)
            .putExtra(TransitIsland.EXTRA_METRO_LINES, lines)
            .putExtra(TransitIsland.EXTRA_METRO_LINE_COLOR, color)
            .putExtra(TransitIsland.EXTRA_METRO_LINE_ITEMS, items)
            .putExtra(TransitIsland.EXTRA_METRO_DETAIL, if (topic == TransitIsland.TOPIC_METRO_OVERSEAS) "附近地铁站" else lines)
            .putExtra(TransitIsland.EXTRA_METRO_TOPIC, topic)
            .putExtra(TransitIsland.EXTRA_METRO_RIDING, riding)
            .putExtra(TransitIsland.EXTRA_METRO_LEFT, left)
            .putExtra(TransitIsland.EXTRA_METRO_HUSH, hush)
        RideRecorder.onEvent(
            "geo_send",
            mapOf("active" to active.toString(), "station" to station, "topic" to topic, "riding" to riding.toString()),
        )
        runCatching { c.sendBroadcast(intent) }
            .onFailure { hookCtx?.log(Log.WARN, "$TAG: 转发地铁事件失败", it) }
    }

    private fun maybeSyncDomesticCityHint(c: Context, lat: Double, lon: Double) {
        val city = TransitIsland.findDomesticCityByLocation(lat, lon)
        if (city.isEmpty() || city == lastDomesticCityId) return
        lastDomesticCityId = city
        val intent = Intent(TransitIsland.ACTION_DOMESTIC_CITY_HINT)
            .setPackage(ScopeTarget.SYSTEM_UI.packageName)
            .putExtra(TransitIsland.EXTRA_METRO_CITY, city)
        val token = Binder.clearCallingIdentity()
        try {
            runCatching { c.sendBroadcast(intent) }
                .onFailure { hookCtx?.log(Log.WARN, "$TAG: 同步内地城市提示失败", it) }
        } finally {
            Binder.restoreCallingIdentity(token)
        }
        hookCtx?.log(Log.INFO, "$TAG: 已同步内地地铁城市提示 city=$city")
    }

    private fun systemContext(): Context? = runCatching {
        val at = Class.forName("android.app.ActivityThread")
        val cur = at.getMethod("currentActivityThread").invoke(null) ?: return null
        at.getMethod("getSystemContext").invoke(cur) as? Context
    }.getOrNull()
}
