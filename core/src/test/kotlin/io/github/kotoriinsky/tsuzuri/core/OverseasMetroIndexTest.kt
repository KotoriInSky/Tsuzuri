package io.github.kotoriinsky.tsuzuri.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OverseasMetroIndexTest {

    private val sampleJson = """
        {
          "version": 1,
          "cities": [
            {
              "id": "hk",
              "name": "香港",
              "bounds": [22.15, 113.80, 22.56, 114.45],
              "stations": [
                {"n": "中环站", "lat": 22.28190, "lon": 114.15810, "l": [["荃湾线", "#E2231A"], ["港岛线", "#007DC5"]]},
                {"n": "金钟站", "lat": 22.27900, "lon": 114.16460, "l": [["荃湾线", "#E2231A"], ["港岛线", "#007DC5"], ["南港岛线", "#BAC429"], ["东铁线", "#53B7E8"]]}
              ]
            },
            {
              "id": "tokyo",
              "name": "东京",
              "bounds": [35.50, 139.55, 35.82, 139.95],
              "stations": [
                {"n": "新宿", "lat": 35.68960, "lon": 139.70057, "l": [["丸之内线", "#F62E36"], ["新宿线", "#6CBB5A"], ["大江户线", "#B6007A"]]}
              ]
            }
          ]
        }
    """.trimIndent()

    @Test
    fun parseAndBoundsFiltering() {
        val index = OverseasMetroIndex.parseJson(sampleJson)
        assertEquals(2, index.cities.size)
        assertEquals(3, index.stationCount)

        // 国内南京南站坐标应快速过滤返回 null
        assertNull(index.findCity(31.9690, 118.7980))
        assertNull(index.nearestStation(31.9690, 118.7980))

        // 香港中环命中
        val hk = index.findCity(22.2819, 114.1581)
        assertNotNull(hk)
        assertEquals("hk", hk!!.id)

        val (nearest, dist) = index.nearestStation(22.2820, 114.1582)!!
        assertEquals("中环站", nearest.name)
        assertTrue(dist < 30.0)
        assertEquals(2, nearest.lines.size)
        assertEquals("#E2231A", nearest.primaryColor)
    }

    @Test
    fun geofenceTrackerHysteresisAndSwitch() {
        val index = OverseasMetroIndex.parseJson(sampleJson)
        val tracker = OverseasMetroIndex.GeofenceTracker(index)

        // 1. 低精度漂移定位被忽略
        assertNull(tracker.onLocation(22.2819, 114.1581, accuracyM = 200f))
        assertNull(tracker.currentStation)

        // 2. 正常精度进入中环站 180m 内 -> Enter
        val enter1 = tracker.onLocation(22.2821, 114.1581, accuracyM = 20f)
        assertTrue(enter1 is OverseasMetroIndex.GeofenceTransition.Enter)
        assertEquals("中环站", (enter1 as OverseasMetroIndex.GeofenceTransition.Enter).station.name)

        // 3. 在 250m 处徘徊（大于进站 180m，但小于离站 360m）-> 保持不抖动
        assertNull(tracker.onLocation(22.2841, 114.1581, accuracyM = 15f))
        assertEquals("中环站", tracker.currentStation?.name)

        // 4. 坐车到金钟站 180m 内 -> 直接切换为金钟站 Enter
        val switchToAdmiralty = tracker.onLocation(22.2791, 114.1645, accuracyM = 15f)
        assertTrue(switchToAdmiralty is OverseasMetroIndex.GeofenceTransition.Enter)
        assertEquals("金钟站", (switchToAdmiralty as OverseasMetroIndex.GeofenceTransition.Enter).station.name)

        // 5. 离开金钟站超过 360m -> Exit
        val exit = tracker.onLocation(22.2740, 114.1646, accuracyM = 20f)
        assertTrue(exit is OverseasMetroIndex.GeofenceTransition.Exit)
        assertEquals("金钟站", (exit as OverseasMetroIndex.GeofenceTransition.Exit).previous.name)
        assertNull(tracker.currentStation)
    }

    @Test
    fun suppressesEnterWhileRidingAndDuringShortStopCooldown() {
        val index = OverseasMetroIndex.parseJson(sampleJson)
        val tracker = OverseasMetroIndex.GeofenceTracker(index)

        // 1. 乘车高速（12 m/s）路过中环站 -> 不弹 Enter
        assertNull(tracker.onLocation(22.2819, 114.1581, accuracyM = 15f, speedMps = 12f, nowMs = 10_000L))
        assertNull(tracker.currentStation)
        assertTrue(tracker.isRiding(50_000L))

        // 2. 40 秒后列车停靠金钟站（速度降为 0，仍在 90 秒乘车缓冲期内）-> 不弹 Enter
        assertNull(tracker.onLocation(22.2790, 114.1646, accuracyM = 15f, speedMps = 0f, nowMs = 50_000L))
        assertNull(tracker.currentStation)

        // 3. 超过 90 秒缓冲期后步行进入金钟站 -> 正常弹出 Enter
        val enter = tracker.onLocation(22.2790, 114.1646, accuracyM = 15f, speedMps = 1.2f, nowMs = 120_000L)
        assertTrue(enter is OverseasMetroIndex.GeofenceTransition.Enter)
        assertEquals("金钟站", (enter as OverseasMetroIndex.GeofenceTransition.Enter).station.name)
    }

    @Test
    fun entersRidingAlongLineCorridorUpdatesNextStationAndExitsOffCorridor() {
        val index = OverseasMetroIndex.parseJson(sampleJson)
        val tracker = OverseasMetroIndex.GeofenceTracker(index)

        // 1. 步行进入中环站 -> 首次 Enter(riding=false)
        val enter = tracker.onLocation(22.2819, 114.1581, accuracyM = 15f, speedMps = 1.0f, nowMs = 1_000L)
        assertTrue(enter is OverseasMetroIndex.GeofenceTransition.Enter)
        assertEquals(false, (enter as OverseasMetroIndex.GeofenceTransition.Enter).riding)

        // 2. 驶离中环站约 420m，仍落在「中环 ↔ 金钟」同一条线的走廊内 -> 切入 Riding，不撤岛
        val riding = tracker.onLocation(22.2804, 114.1614, accuracyM = 20f, speedMps = 8.0f, nowMs = 30_000L)
        assertTrue(riding is OverseasMetroIndex.GeofenceTransition.Riding)
        assertEquals("中环站", (riding as OverseasMetroIndex.GeofenceTransition.Riding).station.name)
        assertTrue(tracker.isInRideMode)

        // 3. 抵达金钟站 180m 内 -> 静默更新 Enter(riding=true)
        val nextStation = tracker.onLocation(22.2790, 114.1646, accuracyM = 20f, speedMps = 1.0f, nowMs = 90_000L)
        assertTrue(nextStation is OverseasMetroIndex.GeofenceTransition.Enter)
        val nextEnter = nextStation as OverseasMetroIndex.GeofenceTransition.Enter
        assertEquals("金钟站", nextEnter.station.name)
        assertTrue(nextEnter.riding)

        // 4. 下车后垂直偏离轨道走廊向南步行 > 500m -> 触发 Exit 撤岛
        val exit = tracker.onLocation(22.2735, 114.1646, accuracyM = 20f, speedMps = 1.2f, nowMs = 180_000L)
        assertTrue(exit is OverseasMetroIndex.GeofenceTransition.Exit)
        assertEquals("金钟站", (exit as OverseasMetroIndex.GeofenceTransition.Exit).previous.name)
        assertNull(tracker.currentStation)
    }

    @Test
    fun ridingUsesCoarseFixesButOnlyAlongCurrentLines() {
        // 两条线并行：A线 中环→金钟；B线 有一个离金钟很近的「旁线站」。乘车在 A 线上
        val json = """
            {"cities":[{"id":"hk","name":"香港","bounds":[22.15,113.80,22.56,114.45],"stations":[
              {"n":"中环站","lat":22.28190,"lon":114.15810,"l":[["A线","#E2231A"]]},
              {"n":"金钟站","lat":22.27900,"lon":114.16460,"l":[["A线","#E2231A"]]},
              {"n":"旁线站","lat":22.27950,"lon":114.16300,"l":[["B线","#007DC5"]]}
            ]}]}
        """.trimIndent()
        val index = OverseasMetroIndex.parseJson(json)
        val tracker = OverseasMetroIndex.GeofenceTracker(index)
        tracker.syncStation(index.findStationByName("hk", "中环")!!, riding = true)

        // 地下粗定位（精度 250m）落在旁线站与金钟站之间、离旁线站更近：只认 A 线 → 金钟站
        val hit = tracker.onLocation(22.27940, 114.16340, accuracyM = 250f, speedMps = 0f, nowMs = 10_000L)
        assertTrue(hit is OverseasMetroIndex.GeofenceTransition.Enter)
        assertEquals("金钟站", (hit as OverseasMetroIndex.GeofenceTransition.Enter).station.name)
        assertTrue(hit.riding)

        // 粗定位远离线路也不撤岛（精度不够判定离开）
        assertNull(tracker.onLocation(22.2700, 114.1646, accuracyM = 250f, speedMps = 0f, nowMs = 20_000L))
        assertEquals("金钟站", tracker.currentStation?.name)

        // 精度超过乘车上限的点直接忽略
        assertNull(tracker.onLocation(22.2819, 114.1581, accuracyM = 800f, nowMs = 30_000L))
        assertEquals("金钟站", tracker.currentStation?.name)
    }

    @Test
    fun findStationByNameIgnoresSuffixAndBrackets() {
        val index = OverseasMetroIndex.parseJson(sampleJson)
        assertEquals("中环站", index.findStationByName("hk", "中环")?.name)
        assertEquals("中环站", index.findStationByName("hk", "中环(地铁站)")?.name)
        assertEquals("中环站", index.findStationByName("", "中环地铁站")?.name)
        assertNull(index.findStationByName("hk", "不存在"))
    }

    @Test
    fun domesticLineNamesNormalizedAndDeduplicatedOnLoad() {
        val json = """
            {"cities":[{"id":"hz","name":"杭州","bounds":[29.0,119.0,31.0,121.0],"stations":[
              {"n":"测试站","lat":30.3,"lon":120.3,"l":[["杭海城际","#111111"],["杭海城际铁路","#111111"],["杭海城际铁路大站车","#111111"],["二号线","#222222"]]}
            ]}]}
        """.trimIndent()
        val st = OverseasMetroIndex.parseJson(json, normalizeLines = true).cities.single().stations.single()
        assertEquals(listOf("杭海城际", "2号线"), st.lines.map { it.name })
    }

    @Test
    fun hongKongStationsLiveInHongKongNotShenzhen() {
        val dom = OverseasMetroIndex.parseJson(
            java.io.File("../app/src/main/assets/transit/domestic_metro.json").readText(Charsets.UTF_8),
        )
        val sz = dom.cities.single { it.id == "shenzhen" }
        val hkLine = Regex("^(东铁线|港铁.*|輕铁.*|轻铁.*|屯马线)$")
        val leaked = sz.stations.filter { st -> st.lines.any { hkLine.matches(it.name) } }.map { it.name }
        assertTrue(leaked.isEmpty(), "深圳里混入了香港站：$leaked")

        val ovs = OverseasMetroIndex.parseJson(
            java.io.File("../app/src/main/assets/transit/overseas_metro.json").readText(Charsets.UTF_8),
        )
        val hk = ovs.cities.single { it.id == "hk" }
        val names = hk.stations.map { it.name }
        assertEquals(names.size, names.toSet().size, "香港站名重复：${names.groupBy { it }.filter { it.value.size > 1 }.keys}")
        assertTrue(hk.stations.any { st -> st.name == "天水围站" && st.lines.any { it.name.startsWith("轻铁") } })
    }

    @Test
    fun nearbyStationsOrderedByDistance() {
        val index = OverseasMetroIndex.parseJson(sampleJson)
        val nearby = index.nearbyStations(22.2819, 114.1581, maxRadiusM = 5000.0, limit = 10)
        assertEquals(2, nearby.size)
        assertEquals("中环站", nearby[0].first.name)
        assertEquals("金钟站", nearby[1].first.name)
    }

    @Test
    fun bundledOverseasAssetValidAndQueryable() {
        val assetFile = java.io.File("../app/src/main/assets/transit/overseas_metro.json")
        assertTrue(assetFile.isFile, "缺少离线资产文件: ${assetFile.absolutePath}")
        val index = OverseasMetroIndex.parseJson(assetFile.readText(Charsets.UTF_8))
        assertEquals(72, index.cities.size)
        assertTrue(index.stationCount >= 7000, "站点数量异常: ${index.stationCount}")

        assertEquals("中环站", index.nearestStation(22.2819, 114.1581)?.first?.name)
        assertEquals("香港", index.nearestStation(22.2819, 114.1581)?.first?.cityName)
        assertEquals("新宿", index.nearestStation(35.6896, 139.7006)?.first?.name)
        assertTrue(index.nearestStation(51.5308, -0.1238)?.first?.name?.contains("King's Cross") == true)
        assertEquals("berlin", index.nearestStation(52.5219, 13.4132)?.first?.cityId)
        assertEquals("柏林", index.nearestStation(52.5219, 13.4132)?.first?.cityName)
        assertEquals("sydney", index.nearestStation(-33.8688, 151.2093)?.first?.cityId)

        // 国内坐标严禁误命中（防与小米负一屏原生国内围栏重叠）
        assertNull(index.findCity(31.9690, 118.7980)) // 南京
        assertNull(index.findCity(39.9042, 116.4074)) // 北京
        // 深圳福田/市民中心不在任何港铁站 180m 进站围栏内
        val sz = index.nearestStation(22.5431, 114.0579)
        assertTrue(sz == null || sz.second > 500.0, "深圳福田不应命中海外站: $sz")

        // 全量数据合法性守卫
        val hexRe = Regex("^#[0-9A-Fa-f]{6}$")
        for (city in index.cities) {
            assertTrue(city.name.isNotBlank(), "城市中文名为空: ${city.id}")
            for (st in city.stations) {
                assertTrue(st.name.isNotBlank(), "站名为空: ${city.id}")
                assertTrue(st.lines.isNotEmpty(), "线路为空: ${city.id}/${st.name}")
                for (line in st.lines) {
                    assertTrue(line.name.isNotBlank(), "线路名为空: ${city.id}/${st.name}")
                    assertTrue(hexRe.matches(line.color), "非法线路色: ${city.id}/${st.name}/${line.color}")
                }
            }
        }
    }

    @Test
    fun bundledDomesticAssetValidAndSupportsSuzhouLine11Corridor() {
        val assetFile = java.io.File("../app/src/main/assets/transit/domestic_metro.json")
        assertTrue(assetFile.isFile, "缺少国内离线资产文件: ${assetFile.absolutePath}")
        val index = OverseasMetroIndex.parseJson(assetFile.readText(Charsets.UTF_8))
        assertEquals(45, index.cities.size)
        assertTrue(index.stationCount >= 6000, "国内站点数量异常: ${index.stationCount}")

        val jiangpu = index.findStationByName("suzhou", "江浦站")
        val yushan = index.findStationByName("suzhou", "玉山广场站")
        assertNotNull(jiangpu)
        assertNotNull(yushan)
        assertTrue(jiangpu!!.lines.any { it.name == "11号线" })
        assertTrue(yushan!!.lines.any { it.name == "11号线" })

        // 验证江浦站 -> 玉山广场站中点落在 11 号线轨道走廊内
        val midLat = (jiangpu.lat + yushan.lat) * 0.5
        val midLon = (jiangpu.lon + yushan.lon) * 0.5
        assertTrue(index.isInLineCorridor(jiangpu, midLat, midLon))
        // 验证向南偏离 11 号线 800m 不在走廊内
        assertTrue(!index.isInLineCorridor(jiangpu, midLat - 0.008, midLon))
    }
}
