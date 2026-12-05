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
        data class Enter(val station: OverseasStation, val distanceM: Double) : GeofenceTransition()
        data class Exit(val previous: OverseasStation) : GeofenceTransition()
    }

    /**
     * 带进出站迟滞（Enter 180m / Exit 360m）与乘车高速抑制的围栏状态机，
     * 避免在站口边缘反复抖动弹岛，也避免乘车高速路过/途经停站时弹出提示。
     */
    class GeofenceTracker(
        private val index: OverseasMetroIndex,
        private val enterRadiusM: Double = ENTER_RADIUS_M,
        private val exitRadiusM: Double = EXIT_RADIUS_M,
        private val maxAccuracyM: Float = MAX_ACCURACY_M,
        private val ridingSpeedMps: Float = RIDING_SPEED_MPS,
        private val ridingCooldownMs: Long = RIDING_COOLDOWN_MS,
    ) {
        var currentStation: OverseasStation? = null
            private set
        private var lastRidingMs: Long = 0L

        fun isRiding(nowMs: Long): Boolean {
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
            if (accuracyM > maxAccuracyM) return null
            val movingFast = speedMps >= ridingSpeedMps
            if (movingFast && nowMs > 0L) {
                lastRidingMs = nowMs
            }
            val riding = movingFast || isRiding(nowMs)

            val nearest = index.nearestStation(lat, lon)
            val active = currentStation

            if (nearest == null) {
                if (active != null) {
                    currentStation = null
                    return GeofenceTransition.Exit(active)
                }
                return null
            }

            val (station, distM) = nearest
            if (active == null) {
                if (!riding && distM <= enterRadiusM) {
                    currentStation = station
                    return GeofenceTransition.Enter(station, distM)
                }
                return null
            }

            // 已在站内：仅非乘车状态才切换到另一更近的新站（乘车经过途经站不重复弹提示）
            if (!riding && station.id != active.id && distM <= enterRadiusM) {
                currentStation = station
                return GeofenceTransition.Enter(station, distM)
            }

            // 检查是否已离开当前站超过迟滞离站半径
            val distToActive = haversineMeters(lat, lon, active.lat, active.lon)
            if (distToActive >= exitRadiusM) {
                currentStation = null
                return GeofenceTransition.Exit(active)
            }
            return null
        }

        fun reset() {
            currentStation = null
            lastRidingMs = 0L
        }
    }

    companion object {
        const val ENTER_RADIUS_M = 180.0
        const val EXIT_RADIUS_M = 360.0
        const val MAX_ACCURACY_M = 120f
        /** ≥ 5.0 m/s（18 km/h）判定为乘车行驶状态，抑制沿途站点弹岛。 */
        const val RIDING_SPEED_MPS = 5.0f
        /** 高速移动后 90 秒缓冲期内途经停站不弹提示，避免每站都弹。 */
        const val RIDING_COOLDOWN_MS = 90_000L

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

        /**
         * 零依赖解析 `overseas_metro.json`。
         */
        fun parseJson(raw: String): OverseasMetroIndex {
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
                        val ln = pair.getOrNull(0) as? String ?: return@mapNotNull null
                        val col = (pair.getOrNull(1) as? String).orEmpty()
                        TransitIsland.LineBadge(ln, TransitIsland.resolveAccentColor(col))
                    }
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
