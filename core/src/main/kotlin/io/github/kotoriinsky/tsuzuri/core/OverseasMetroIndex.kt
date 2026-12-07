package io.github.kotoriinsky.tsuzuri.core

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 海外地铁离线站点索引与迟滞地理围栏状态机（纯 Kotlin，零 Android 依赖）。
 *
 * 数据源自 OpenStreetMap (Overpass) 预构建并精修的 `assets/transit/overseas_metro.json`。
 * 查询分两级：先按城市经纬度包围盒 O(1) 过滤（国内坐标秒退，零额外计算），
 * 命中海外城市后再计算精确球面距离，用于动态构建附近站点围栏与进出站判定。
 */
class OverseasMetroIndex(
    val cities: List<OverseasCity>,
) {

    data class CityBounds(
        val south: Double,
        val west: Double,
        val north: Double,
        val east: Double,
    ) {
        fun contains(lat: Double, lon: Double): Boolean =
            lat in south..north && lon in west..east
    }

    data class OverseasStation(
        val cityId: String,
        val cityName: String,
        val name: String,
        val lat: Double,
        val lon: Double,
        val lines: List<TransitIsland.LineBadge>,
    ) {
        val id: String get() = "$cityId:$name:${(lat * 10000).toInt()},${(lon * 10000).toInt()}"
        val linesSummary: String get() = lines.joinToString("·") { it.name }
        val primaryColor: String get() = lines.firstOrNull()?.color ?: "#1677FF"
    }

    data class OverseasCity(
        val id: String,
        val name: String,
        val bounds: CityBounds,
        val stations: List<OverseasStation>,
    )

    val stationCount: Int = cities.sumOf { it.stations.size }

    /** 1°×1° 经纬度空间网格分桶索引，支撑全球万级站点 O(1) 近邻查询。 */
    private val grid: Map<Long, List<OverseasStation>> = buildMap {
        val buckets = HashMap<Long, ArrayList<OverseasStation>>()
        for (city in cities) {
            for (st in city.stations) {
                val key = cellKey(floor(st.lat).toInt(), floor(st.lon).toInt())
                buckets.getOrPut(key) { ArrayList() }.add(st)
            }
        }
        putAll(buckets)
    }

    private fun candidatesAround(lat: Double, lon: Double): List<OverseasStation> {
        val baseLat = floor(lat).toInt()
        val baseLon = floor(lon).toInt()
        var out: ArrayList<OverseasStation>? = null
        for (dLat in -1..1) {
            for (dLon in -1..1) {
                val list = grid[cellKey(baseLat + dLat, baseLon + dLon)] ?: continue
                if (out == null) out = ArrayList(list.size)
                out.addAll(list)
            }
        }
        return out ?: emptyList()
    }

    fun findCity(lat: Double, lon: Double): OverseasCity? {
        val nearest = nearestStation(lat, lon) ?: return null
        if (nearest.second > 30_000.0) return null
        return cities.firstOrNull { it.id == nearest.first.cityId }
    }

    /**
     * 按城市 ID（可选）与站名匹配离线站点，用于将小米负一屏进站事件锚定到轨道走廊。
     * 两边写法常不一致（`西直门` / `西直门站` / `西直门(地铁站)`），按 [stationKey] 归一后比较。
     */
    fun findStationByName(cityId: String, stationName: String): OverseasStation? {
        val key = stationKey(stationName)
        if (key.isEmpty()) return null
        val scoped = if (cityId.isNotBlank()) cities.filter { it.id.equals(cityId, ignoreCase = true) } else cities
        for (city in scoped) {
            city.stations.firstOrNull { stationKey(it.name) == key }?.let { return it }
        }
        return null
    }

    /** 半径内、且与 [lineNames] 有共同线路的最近站（乘车中只沿当前线路找下一站）。 */
    fun nearestStationOnLines(lat: Double, lon: Double, lineNames: Set<String>): Pair<OverseasStation, Double>? {
        if (lineNames.isEmpty()) return null
        var best: OverseasStation? = null
        var bestDist = Double.MAX_VALUE
        for (st in candidatesAround(lat, lon)) {
            if (st.lines.none { it.name in lineNames }) continue
            val d = haversineMeters(lat, lon, st.lat, st.lon)
            if (d < bestDist) {
                bestDist = d
                best = st
            }
        }
        return best?.let { it to bestDist }
    }

    fun nearestStation(lat: Double, lon: Double): Pair<OverseasStation, Double>? {
        val candidates = candidatesAround(lat, lon)
        if (candidates.isEmpty()) return null
        var best: OverseasStation? = null
        var bestDist = Double.MAX_VALUE
        for (st in candidates) {
            val d = haversineMeters(lat, lon, st.lat, st.lon)
            if (d < bestDist) {
                bestDist = d
                best = st
            }
        }
        return best?.let { it to bestDist }
    }

    /**
     * 找出半径 [maxRadiusM] 内最近的 [limit] 个地铁站，用于动态向系统注册地理围栏。
     */
    fun nearbyStations(
        lat: Double,
        lon: Double,
        maxRadiusM: Double = 5_000.0,
        limit: Int = 20,
    ): List<Pair<OverseasStation, Double>> {
        val candidates = candidatesAround(lat, lon)
        if (candidates.isEmpty()) return emptyList()
        return candidates
            .mapNotNull { st ->
                val d = haversineMeters(lat, lon, st.lat, st.lon)
                if (d <= maxRadiusM) st to d else null
            }
            .sortedBy { it.second }
            .take(limit)
    }

    sealed class GeofenceTransition {
        data class Enter(val station: OverseasStation, val distanceM: Double, val riding: Boolean = false) : GeofenceTransition()
        data class Riding(val station: OverseasStation) : GeofenceTransition()
        data class Exit(val previous: OverseasStation) : GeofenceTransition()
    }

    /**
     * 判断点 `(lat, lon)` 是否位于 [station] 所属线路的轨道走廊内（到同城同线相邻站连线的垂直距离 ≤ [corridorWidthM]）。
     */
    fun isInLineCorridor(
        station: OverseasStation,
        lat: Double,
        lon: Double,
        corridorWidthM: Double = CORRIDOR_WIDTH_M,
    ): Boolean {
        val lineNames = station.lines.map { it.name }.toSet()
        if (lineNames.isEmpty()) return false
        val candidates = candidatesAround(station.lat, station.lon)
        for (other in candidates) {
            if (other.id == station.id || other.cityId != station.cityId) continue
            if (other.lines.none { it.name in lineNames }) continue
            val segLen = haversineMeters(station.lat, station.lon, other.lat, other.lon)
            if (segLen < 250.0 || segLen > 4_500.0) continue
            val d = pointToSegmentMeters(lat, lon, station.lat, station.lon, other.lat, other.lon)
            if (d <= corridorWidthM) return true
        }
        return false
    }

    /**
     * 带进出站迟滞（Enter 180m / Exit 360m）、停留防抖与轨道走廊匹配的状态机：
     *  - 路过不误弹：高速（≥ 5 m/s）经过站点不触发 Enter；
     *  - 驶离本站时：若仍在所属线路走廊内或高速行驶，切入 [GeofenceTransition.Riding]（保留胶囊并显示「乘坐中 | 当前站」）；
     *  - 乘车中命中下一站：触发 `Enter(riding = true)` 静默刷新站点名；
     *  - 偏离轨道走廊且低速离站：触发 [GeofenceTransition.Exit] 撤岛。
     */
    class GeofenceTracker(
        private val index: OverseasMetroIndex,
        private val enterRadiusM: Double = ENTER_RADIUS_M,
        private val exitRadiusM: Double = EXIT_RADIUS_M,
        private val maxAccuracyM: Float = MAX_ACCURACY_M,
        private val ridingSpeedMps: Float = RIDING_SPEED_MPS,
        private val ridingCooldownMs: Long = RIDING_COOLDOWN_MS,
        private val corridorWidthM: Double = CORRIDOR_WIDTH_M,
    ) {
        var currentStation: OverseasStation? = null
            private set
        var isInRideMode: Boolean = false
            private set
        private var lastRidingMs: Long = 0L

        fun isRiding(nowMs: Long): Boolean {
            if (isInRideMode) return true
            if (nowMs <= 0L || lastRidingMs <= 0L) return false
            val elapsed = nowMs - lastRidingMs
            return elapsed in 0L..ridingCooldownMs
        }

        fun onLocation(
            lat: Double,
            lon: Double,
            accuracyM: Float = 0f,
            speedMps: Float = 0f,
            nowMs: Long = 0L,
        ): GeofenceTransition? {
            val activeRide = currentStation?.takeIf { isInRideMode }
            if (activeRide != null) return onRidingLocation(activeRide, lat, lon, accuracyM, speedMps, nowMs)
            if (accuracyM > maxAccuracyM) return null
            val movingFast = speedMps >= ridingSpeedMps
            if (movingFast && nowMs > 0L) {
                lastRidingMs = nowMs
            }
            val fastRecently = movingFast || (nowMs > 0L && lastRidingMs > 0L && (nowMs - lastRidingMs) in 0L..ridingCooldownMs)

            val nearest = index.nearestStation(lat, lon)
            val active = currentStation

            if (nearest == null) {
                if (active != null) {
                    currentStation = null
                    isInRideMode = false
                    return GeofenceTransition.Exit(active)
                }
                return null
            }

            val (station, distM) = nearest
            if (active == null) {
                if (!fastRecently && distM <= enterRadiusM) {
                    currentStation = station
                    isInRideMode = false
                    return GeofenceTransition.Enter(station, distM, riding = false)
                }
                return null
            }

            // 已在站内/乘车中：命中另一更近的新站
            if (station.id != active.id && distM <= enterRadiusM) {
                if (isInRideMode) {
                    currentStation = station
                    return GeofenceTransition.Enter(station, distM, riding = true)
                }
                if (!fastRecently) {
                    currentStation = station
                    return GeofenceTransition.Enter(station, distM, riding = false)
                }
                return null
            }

            // 检查是否已离开当前站超过迟滞离站半径
            val distToActive = haversineMeters(lat, lon, active.lat, active.lon)
            if (distToActive >= exitRadiusM) {
                val onCorridor = index.isInLineCorridor(active, lat, lon, corridorWidthM)
                if (onCorridor || movingFast) {
                    if (!isInRideMode) {
                        isInRideMode = true
                        return GeofenceTransition.Riding(active)
                    }
                    return null
                }
                currentStation = null
                isInRideMode = false
                return GeofenceTransition.Exit(active)
            }
            return null
        }

        /**
         * 乘车中的定位：地下多是 WiFi / 基站定位，精度常在 120m 开外 —— 以前一律丢弃，
         * 于是整段地下「瞎着」，站名迟迟不动。现在：
         *  - 精度放宽到 [RIDING_MAX_ACCURACY_M]，但只在**当前线路**（含换乘站的各条线）的站里找下一站，
         *    放宽精度也不会跳到旁边别的线路；
         *  - 命中半径放宽到 [RIDING_ENTER_RADIUS_M]；
         *  - 只有**精度达标**（≤ [maxAccuracyM]）的点才允许判定离开线路走廊，粗定位不撤岛。
         */
        private fun onRidingLocation(
            active: OverseasStation,
            lat: Double,
            lon: Double,
            accuracyM: Float,
            speedMps: Float,
            nowMs: Long,
        ): GeofenceTransition? {
            if (accuracyM > RIDING_MAX_ACCURACY_M) return null
            val movingFast = speedMps >= ridingSpeedMps
            if (movingFast && nowMs > 0L) lastRidingMs = nowMs
            val lineNames = active.lines.map { it.name }.toSet()
            val hit = index.nearestStationOnLines(lat, lon, lineNames)
            if (hit != null && hit.first.id != active.id && hit.second <= RIDING_ENTER_RADIUS_M) {
                currentStation = hit.first
                return GeofenceTransition.Enter(hit.first, hit.second, riding = true)
            }
            if (accuracyM > maxAccuracyM) return null
            val distToActive = haversineMeters(lat, lon, active.lat, active.lon)
            if (distToActive >= exitRadiusM &&
                !movingFast &&
                !index.isInLineCorridor(active, lat, lon, corridorWidthM)
            ) {
                currentStation = null
                isInRideMode = false
                return GeofenceTransition.Exit(active)
            }
            return null
        }

        /** 由外部进站信号（如小米负一屏围栏）同步当前锚定站点，接管后续轨道走廊与沿途刷新。 */
        fun syncStation(station: OverseasStation, riding: Boolean = false) {
            currentStation = station
            isInRideMode = riding
        }

        fun reset() {
            currentStation = null
            isInRideMode = false
            lastRidingMs = 0L
        }
    }

    companion object {
        const val ENTER_RADIUS_M = 180.0
        const val EXIT_RADIUS_M = 360.0
        const val MAX_ACCURACY_M = 120f
        /** ≥ 5.0 m/s（18 km/h）判定为乘车行驶状态。 */
        const val RIDING_SPEED_MPS = 5.0f
        /** 高速移动后 90 秒缓冲期内路过停站不误弹首次进站。 */
        const val RIDING_COOLDOWN_MS = 90_000L
        /** 轨道走廊半宽（米）：距离相邻站连线在此范围内判定为仍在轨交线上。 */
        const val CORRIDOR_WIDTH_M = 250.0
        /** 乘车中可用的最差定位精度（地下 WiFi / 基站定位）。只用来找同线下一站，不用来撤岛。 */
        const val RIDING_MAX_ACCURACY_M = 300f
        /** 乘车中命中下一站的半径（同线约束下放宽）。 */
        const val RIDING_ENTER_RADIUS_M = 250.0

        private val STATION_BRACKETS = Regex("[(（][^)）]*[)）]")

        /** 站名比较键：去括号注释、空白，以及尾部的「地铁站 / 站」。 */
        fun stationKey(name: String): String {
            var s = STATION_BRACKETS.replace(name, "").filterNot { it.isWhitespace() }
            s = s.removeSuffix("地铁站").removeSuffix("站")
            return s
        }

        private fun cellKey(latBucket: Int, lonBucket: Int): Long =
            (latBucket.toLong() shl 32) or (lonBucket.toLong() and 0xffffffffL)

        fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r = 6_371_000.0
            val p1 = Math.toRadians(lat1)
            val p2 = Math.toRadians(lat2)
            val dp = Math.toRadians(lat2 - lat1)
            val dl = Math.toRadians(lon2 - lon1)
            val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
            return 2.0 * r * asin(sqrt(a.coerceIn(0.0, 1.0)))
        }

        /** 计算点 P 到线段 AB 的平面近似最短距离（米，局部数公里内误差 < 1m）。 */
        fun pointToSegmentMeters(
            pLat: Double,
            pLon: Double,
            aLat: Double,
            aLon: Double,
            bLat: Double,
            bLon: Double,
        ): Double {
            val refLatRad = Math.toRadians((aLat + bLat) * 0.5)
            val mPerLat = 111_132.92
            val mPerLon = 111_412.84 * cos(refLatRad)
            val ax = 0.0
            val ay = 0.0
            val bx = (bLon - aLon) * mPerLon
            val by = (bLat - aLat) * mPerLat
            val px = (pLon - aLon) * mPerLon
            val py = (pLat - aLat) * mPerLat
            val dx = bx - ax
            val dy = by - ay
            val lenSq = dx * dx + dy * dy
            if (lenSq <= 1e-6) return sqrt(px * px + py * py)
            val t = ((px * dx + py * dy) / lenSq).coerceIn(0.0, 1.0)
            val cx = t * dx
            val cy = t * dy
            return sqrt((px - cx) * (px - cx) + (py - cy) * (py - cy))
        }

        /**
         * 零依赖解析 `overseas_metro.json`。
         */
        fun parseJson(raw: String, normalizeLines: Boolean = false): OverseasMetroIndex {
            val root = MiniJson.parse(raw, maxLen = 8 shl 20) as? Map<*, *> ?: return OverseasMetroIndex(emptyList())
            val citiesList = root["cities"] as? List<*> ?: return OverseasMetroIndex(emptyList())
            val cities = ArrayList<OverseasCity>(citiesList.size)
            for (cObj in citiesList) {
                val cMap = cObj as? Map<*, *> ?: continue
                val id = cMap["id"] as? String ?: continue
                val name = cMap["name"] as? String ?: id
                val bList = cMap["bounds"] as? List<*> ?: continue
                if (bList.size < 4) continue
                val bounds = CityBounds(
                    south = (bList[0] as? Number)?.toDouble() ?: continue,
                    west = (bList[1] as? Number)?.toDouble() ?: continue,
                    north = (bList[2] as? Number)?.toDouble() ?: continue,
                    east = (bList[3] as? Number)?.toDouble() ?: continue,
                )
                val sList = cMap["stations"] as? List<*> ?: emptyList<Any>()
                val stations = ArrayList<OverseasStation>(sList.size)
                for (sObj in sList) {
                    val sMap = sObj as? Map<*, *> ?: continue
                    val stName = sMap["n"] as? String ?: continue
                    val lat = (sMap["lat"] as? Number)?.toDouble() ?: continue
                    val lon = (sMap["lon"] as? Number)?.toDouble() ?: continue
                    val lList = sMap["l"] as? List<*> ?: emptyList<Any>()
                    val lines = lList.mapNotNull { pairObj ->
                        val pair = pairObj as? List<*> ?: return@mapNotNull null
                        val rawName = pair.getOrNull(0) as? String ?: return@mapNotNull null
                        val ln = if (normalizeLines) TransitIsland.normalizeLineName(rawName) else rawName
                        if (ln.isEmpty()) return@mapNotNull null
                        val col = (pair.getOrNull(1) as? String).orEmpty()
                        TransitIsland.LineBadge(ln, TransitIsland.resolveAccentColor(col))
                    }.distinctBy { it.name }
                    if (lines.isNotEmpty()) {
                        stations.add(OverseasStation(id, name, stName, lat, lon, lines))
                    }
                }
                if (stations.isNotEmpty()) {
                    cities.add(OverseasCity(id, name, bounds, stations))
                }
            }
            return OverseasMetroIndex(cities)
        }
    }
}
