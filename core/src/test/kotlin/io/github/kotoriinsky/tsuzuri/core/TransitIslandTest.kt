package io.github.kotoriinsky.tsuzuri.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TransitIslandTest {

    @Test
    fun parsesAmapTransitNotificationWithStopsLeft() {
        val spec = TransitIsland.parseMapNotification(
            packageName = "com.autonavi.minimap",
            title = "地铁10号线 · 还有2站下车",
            text = "下一站：国贸站，预计5分钟到达",
            isOngoing = true,
        )
        assertNotNull(spec)
        assertTrue(spec.isTransit)
        assertEquals(TransitIsland.NavMode.TRANSIT, spec.mode)
        assertEquals("还剩2站", spec.leftCapsule)
        assertEquals("国贸站", spec.rightCapsule)
        assertEquals("地铁10号线 · 还有2站下车", spec.title)
        assertFalse(spec.arrived)
    }

    @Test
    fun parsesBaiduWalkingNavigationWithDistance() {
        val spec = TransitIsland.parseMapNotification(
            packageName = "com.baidu.BaiduMap",
            title = "前方 150米 左转",
            text = "进入建国门外大街 · 剩余 6分钟",
            isOngoing = true,
        )
        assertNotNull(spec)
        assertEquals(TransitIsland.NavManeuver.LEFT, spec.maneuver)
        assertEquals("左转", spec.leftCapsule)
        assertEquals("150米", spec.rightCapsule)
        assertEquals("150米", spec.capsuleText)
    }

    @Test
    fun parsesMultiModeManualNavAndArrivalTimeout() {
        // 1. 高德手动导航把 App 名放 title，真正转向藏在 RemoteViews extraLines
        val drive = TransitIsland.parseMapNotification(
            packageName = "com.autonavi.minimap",
            title = "高德地图",
            text = "正在为您导航",
            extraLines = listOf("500米后 右前方进匝道", "剩余 12公里 · 预计 18分钟"),
            isOngoing = true,
        )
        assertNotNull(drive)
        assertEquals(TransitIsland.NavMode.DRIVE, drive.mode)
        assertEquals(TransitIsland.NavManeuver.SLIGHT_RIGHT, drive.maneuver)
        assertEquals("靠右", drive.leftCapsule)
        assertEquals("500米", drive.rightCapsule)
        assertEquals("500米后 右前方进匝道", drive.title)

        // 2. 骑行导航
        val ride = TransitIsland.parseMapNotification(
            packageName = "com.baidu.BaiduMap",
            title = "骑行导航中",
            text = "320米后 右转进入人民路 · 剩余 8分钟",
            isOngoing = true,
        )
        assertNotNull(ride)
        assertEquals(TransitIsland.NavMode.RIDE, ride.mode)
        assertEquals(TransitIsland.NavManeuver.RIGHT, ride.maneuver)
        assertEquals("右转", ride.leftCapsule)
        assertEquals("320米", ride.rightCapsule)

        // 3. 公交导航「还剩X站 + 目的站」
        val bus = TransitIsland.parseMapNotification(
            packageName = "com.autonavi.minimap",
            title = "118路公交 · 还剩3站",
            text = "在玉山广场站下车 · 预计7分钟",
            isOngoing = true,
        )
        assertNotNull(bus)
        assertEquals(TransitIsland.NavMode.TRANSIT, bus.mode)
        assertEquals(TransitIsland.NavManeuver.TRANSIT, bus.maneuver)
        assertEquals("还剩3站", bus.leftCapsule)
        assertEquals("玉山广场站", bus.rightCapsule)

        // 4. 到达目的地触发 arrived=true（供 SystemUI 25 秒超时自动退出）
        val arrived = TransitIsland.parseMapNotification(
            packageName = "com.autonavi.minimap",
            title = "已到达目的地",
            text = "到达 玉山广场站，导航结束",
            isOngoing = true,
        )
        assertNotNull(arrived)
        assertTrue(arrived.arrived)
        assertEquals(TransitIsland.NavManeuver.ARRIVED, arrived.maneuver)
        assertEquals("已到达", arrived.leftCapsule)
        assertEquals("玉山广场站", arrived.rightCapsule)

        // 5. 掉头 / 环岛 / 匝道 转向识别
        val uturn = TransitIsland.parseMapNotification(
            packageName = "com.autonavi.minimap",
            title = "200米后 掉头",
            text = "剩余 3分钟",
            isOngoing = true,
        )
        assertNotNull(uturn)
        assertEquals(TransitIsland.NavManeuver.UTURN, uturn.maneuver)
        assertEquals("掉头", uturn.leftCapsule)

        val roundabout = TransitIsland.parseMapNotification(
            packageName = "com.autonavi.minimap",
            title = "前方 120米 进入环岛",
            text = "第2出口驶出",
            isOngoing = true,
        )
        assertNotNull(roundabout)
        assertEquals(TransitIsland.NavManeuver.ROUNDABOUT, roundabout.maneuver)
        assertEquals("环岛", roundabout.leftCapsule)

        // 6. 高德纯保活空壳通知（无转向/距离/耗时/站数）不应挂出空岛
        assertNull(
            TransitIsland.parseMapNotification(
                packageName = "com.autonavi.minimap",
                title = "骑行导航中",
                text = "高德地图持续为您导航",
                isOngoing = true,
            ),
        )
    }

    @Test
    fun skipsNonOngoingOrExistingFocusOrNonMapApp() {
        assertNull(
            TransitIsland.parseMapNotification(
                packageName = "com.autonavi.minimap",
                title = "前方 150米 左转",
                text = "导航中",
                isOngoing = false,
            ),
        )
        assertNull(
            TransitIsland.parseMapNotification(
                packageName = "com.autonavi.minimap",
                title = "前方 150米 左转",
                text = "导航中",
                isOngoing = true,
                hasExistingFocus = true,
            ),
        )
        assertNull(
            TransitIsland.parseMapNotification(
                packageName = "com.tencent.mm",
                title = "还有2站下车",
                text = "马上到",
                isOngoing = true,
            ),
        )
    }

    @Test
    fun parsesMetroGeofenceWithLineDataColorAndNativeIntent() {
        // 小米负一屏真实 lineData 格式为 KV JsonObject：{"2号线":"#0052A5","4号线":"#008C95"}
        val enterKv = TransitIsland.parseMetroDelivery(
            action = "com.miui.servicedelivery.updateDataSet",
            deliveryEntityJson = """{"topicName":"metro_qr_code.enter_station","locationName":"西直门站","pkgName":"com.tencent.mm","intentContent":"alipays://test","lineData":"{\"2号线\":\"#0052A5\",\"4号线\":\"#008C95\",\"13号线\":\"#F4DA40\"}"}""",
        )
        assertNotNull(enterKv)
        assertTrue(enterKv.active)
        assertEquals("西直门站", enterKv.station)
        assertEquals("2号线 · 4号线 · 13号线", enterKv.lines)
        assertEquals("#0052A5", enterKv.lineColor)
        assertEquals("com.tencent.mm", enterKv.nativePkg)
        assertEquals("2/4/13号线", TransitIsland.compactCapsuleLines(enterKv.lines))

        val enter = TransitIsland.parseMetroDelivery(
            action = "com.miui.servicedelivery.updateDataSet",
            deliveryEntityJson = """{"topicName":"metro_qr_code.enter_station","locationName":"西直门站","pkgName":"com.tencent.mm","intentContent":"alipays://test","lineData":"[{\"line\":\"2号线\",\"color\":\"#0052A5\"},{\"line\":\"4号线\",\"color\":\"#008C95\"},{\"line\":\"13号线\",\"color\":\"#F4DA40\"}]"}""",
        )
        assertNotNull(enter)
        assertTrue(enter.active)
        assertEquals("西直门站", enter.station)
        assertEquals("2号线 · 4号线 · 13号线", enter.lines)
        assertEquals("#0052A5", enter.lineColor)
        assertEquals("com.tencent.mm", enter.nativePkg)
        assertEquals("2/4/13号线", TransitIsland.compactCapsuleLines(enter.lines))

        assertNull(
            TransitIsland.parseMetroDelivery(
                action = "com.miui.servicedelivery.updateDataSet",
                deliveryEntityJson = """{"topicName":"metro_qr_code.metro_qr_code_education.metro_education"}""",
            ),
        )

        val exit = TransitIsland.parseMetroDelivery(
            action = "com.miui.servicedelivery.completeService",
            deliveryEntityJson = """{"topicName":"metro_qr_code.enter_station"}""",
        )
        assertNotNull(exit)
        assertFalse(exit.active)
    }

    @Test
    fun domesticCityTableAndLocationResolutionCoverAll45Cities() {
        assertEquals(45, TransitIsland.DOMESTIC_CITIES.size)
        assertEquals(45, TransitIsland.DOMESTIC_CITIES.map { it.id }.toSet().size)

        // 每个城市的中心坐标必须命中自身
        for (city in TransitIsland.DOMESTIC_CITIES) {
            assertEquals(city.id, TransitIsland.findDomesticCityByLocation(city.lat, city.lon))
            assertEquals(city.id, TransitIsland.matchDomesticCityName("${city.zhName}市"))
            assertEquals(city.id, TransitIsland.matchDomesticCityName(city.id))
        }

        // 邻近都市圈精确裁决（广佛、深莞、沪苏、杭绍、锡常）
        assertEquals("guangzhou", TransitIsland.findDomesticCityByLocation(23.1064, 113.3245)) // 广州塔
        assertEquals("foshan", TransitIsland.findDomesticCityByLocation(23.0300, 113.1120)) // 佛山祖庙
        assertEquals("shenzhen", TransitIsland.findDomesticCityByLocation(22.5362, 114.0289)) // 深圳车公庙
        assertEquals("dongguan", TransitIsland.findDomesticCityByLocation(23.0147, 113.7463)) // 东莞鸿福路
        assertEquals("shanghai", TransitIsland.findDomesticCityByLocation(31.2397, 121.4998)) // 上海陆家嘴
        assertEquals("suzhou", TransitIsland.findDomesticCityByLocation(31.3179, 120.6805)) // 苏州东方之门
        assertEquals("hangzhou", TransitIsland.findDomesticCityByLocation(30.2640, 120.1636)) // 杭州凤起路
        assertEquals("shaoxing", TransitIsland.findDomesticCityByLocation(30.0020, 120.5820)) // 绍兴鲁迅故里
        assertEquals("", TransitIsland.findDomesticCityByLocation(35.6812, 139.7671)) // 东京站不应命中内地

        // 普通站（无城市名、无特色线）靠被动定位缓存兜底命中
        assertEquals(
            "beijing",
            TransitIsland.inferDomesticCityId(
                explicitCity = "",
                station = "国贸站",
                lines = "1号线 / 10号线",
                cachedGeoCity = "beijing",
            ),
        )
        assertEquals(
            "shenyang",
            TransitIsland.inferDomesticCityId(
                explicitCity = "",
                station = "沈阳站",
                lines = "1号线",
                cachedGeoCity = "",
            ),
        )

        // parseMetroDelivery 正确提取并归一化 cityName
        val withCity = TransitIsland.parseMetroDelivery(
            action = "com.miui.servicedelivery.updateDataSet",
            deliveryEntityJson = """{"topicName":"metro_qr_code.enter_station","locationName":"国贸站","cityName":"北京市","lineData":"{\"1号线\":\"#C23A30\"}"}""",
        )
        assertNotNull(withCity)
        assertEquals("beijing", withCity.city)
    }

    @Test
    fun isolatesMetroItemFromMultiCardDeliveryAndRejectsLowFallback() {
        // 真实小米负一屏多卡片 intentServiceInfoList：同包夹带应用商店活动卡「商店12月」+ 蛇形字段地铁卡
        val multiCardJson = """
            {
              "intentServiceInfoList": [
                {
                  "instanceId": "store.promo.december",
                  "extraInfo": {"topicName": "store.promo"},
                  "title": "商店12月福利活动",
                  "slots": {"title": "商店12月福利活动"}
                },
                {
                  "instanceId": "metro_code.subway.enter",
                  "extraInfo": {"topicName": "metro_qr_code.metro_qr_code.open_metro_code"},
                  "slots": {
                    "location_name": "新街口站",
                    "city_name": "南京市",
                    "line_info": "{\"1号线\":\"#00A2E8\",\"2号线\":\"#C8102E\"}",
                    "intent_content": "alipays://metro",
                    "package_name": "com.eg.android.AlipayGphone",
                    "default_flag": "0"
                  }
                }
              ]
            }
        """.trimIndent()
        val parsed = TransitIsland.parseMetroDelivery("com.miui.servicedelivery.updateDataSet", multiCardJson)
        assertNotNull(parsed)
        assertEquals("新街口站", parsed.station)
        assertEquals("nanjing", parsed.city)
        assertEquals("1号线 · 2号线", parsed.lines)
        assertEquals("#00A2E8", parsed.lineColor)
        assertEquals("com.eg.android.AlipayGphone", parsed.nativePkg)

        // 低优兜底卡（open_metro_code_low / default_flag=1，无站名）同包夹带「商店12月」绝不可串台弹岛
        val lowFallbackJson = """
            {
              "intentServiceInfoList": [
                {
                  "instanceId": "store.promo.december",
                  "title": "商店12月",
                  "slots": {"title": "商店12月"}
                },
                {
                  "instanceId": "metro_code.subway.enter",
                  "extraInfo": {"topicName": "metro_qr_code.metro_qr_code.open_metro_code_low"},
                  "slots": {
                    "default_flag": "1",
                    "package_name": "com.eg.android.AlipayGphone"
                  }
                }
              ]
            }
        """.trimIndent()
        assertNull(TransitIsland.parseMetroDelivery("com.miui.servicedelivery.updateDataSet", lowFallbackJson))

        // completeService 仅在 instanceIds 含地铁实例时撤岛，避免其它卡片结束误撤
        assertNull(
            TransitIsland.parseMetroDelivery(
                action = "com.miui.servicedelivery.completeService",
                deliveryEntityJson = null,
                instanceIds = arrayOf("store.promo.december"),
            ),
        )
        val metroComplete = TransitIsland.parseMetroDelivery(
            action = "com.miui.servicedelivery.completeService",
            deliveryEntityJson = null,
            instanceIds = arrayOf("metro_code.subway.enter"),
        )
        assertNotNull(metroComplete)
        assertFalse(metroComplete.active)

        // 非导航活动常驻通知不应被误识别为导航岛
        assertNull(
            TransitIsland.parseMapNotification(
                packageName = "com.autonavi.minimap",
                title = "商店12月特惠",
                text = "点击进入附近好店领券",
                isOngoing = true,
            ),
        )
    }

    @Test
    fun lineNameNormalization() {
        assertEquals("2号线", TransitIsland.normalizeLineName("二号线"))
        assertEquals("13号线", TransitIsland.normalizeLineName("十三号线"))
        assertEquals("轻铁610线", TransitIsland.normalizeLineName("輕铁610线"))
        assertEquals("东铁线", TransitIsland.normalizeLineName("港铁东铁线"))
        assertEquals("江跳线", TransitIsland.normalizeLineName("重庆市郊铁路江跳线"))
        assertEquals("杭海城际", TransitIsland.normalizeLineName("杭海城际铁路大站车"))
        assertEquals("清远长隆磁浮", TransitIsland.normalizeLineName("清远长隆磁浮旅游专线"))
        assertEquals("磁悬浮S1线", TransitIsland.normalizeLineName("磁悬浮 S1线"))
        // 英文 / 字母写法原样
        assertEquals("HEXI", TransitIsland.normalizeLineName("HEXI"))
        assertEquals("S1号线", TransitIsland.normalizeLineName("S1号线"))
    }

    @Test
    fun capsuleLinesKeepNamesAndFoldOverflow() {
        assertEquals("2/4/13号线", TransitIsland.compactCapsuleLines("2号线 · 4号线 · 13号线"))
        assertEquals("1号线·亦庄线", TransitIsland.compactCapsuleLines("1号线·亦庄线"))
        assertEquals("1号线·S1号线", TransitIsland.compactCapsuleLines("1号线·S1号线"))
        assertEquals("1/2/3号线 +2", TransitIsland.compactCapsuleLines("1号线·2号线·3号线·4号线·5号线"))
        assertEquals("八通线", TransitIsland.compactCapsuleLines("八通线"))
        assertEquals("乘车码", TransitIsland.compactCapsuleLines(""))
    }

    private val metroTopic = "metro_qr_code.metro_qr_code.open_metro_code"

    @Test
    fun `乘车码卡片改成岛上的站，小爱原来报的站另存`() {
        val card = mutableMapOf<String, String>("location_name" to "西直门站", "line_info" to """{"2号线":"#0052A5","4号线":"#008C95"}""")
        val patch = TransitIsland.metroCardPatch(metroTopic, card::get, "积水潭站", listOf(TransitIsland.LineBadge("2号线", "#0052A5")))
        card += patch
        assertEquals("积水潭站", card["location_name"])
        assertEquals("""{"2号线":"#0052A5"}""", card["line_info"])
        assertEquals("西直门站", card[TransitIsland.SLOT_SRC_STATION])
        // 岛走到下一站再改一次，留的仍是小爱原来那份
        card += TransitIsland.metroCardPatch(metroTopic, card::get, "鼓楼大街站", emptyList())
        assertEquals("鼓楼大街站", card["location_name"])
        assertEquals("西直门站", card[TransitIsland.SLOT_SRC_STATION])
    }

    @Test
    fun `改过的卡片再收到时，报站仍按小爱原来那份算`() {
        val slots = mapOf(
            "location_name" to "积水潭站",
            "line_info" to """{\"2号线\":\"#0052A5\"}""",
            TransitIsland.SLOT_SRC_STATION to "西直门站",
            TransitIsland.SLOT_SRC_LINES to """{\"4号线\":\"#008C95\"}""",
        ).entries.joinToString(",") { "\"${it.key}\":\"${it.value}\"" }
        val event = TransitIsland.parseMetroDelivery(
            action = "com.miui.servicedelivery.updateDataSet",
            deliveryEntityJson = """{"intentServiceInfoList":[{"instanceId":"metro_code.subway.enter","extraInfo":{"topicName":"$metroTopic"},"slots":{$slots}}]}""",
        )
        assertNotNull(event)
        assertEquals("西直门站", event.station)
        assertEquals("4号线", event.lines)
    }

    @Test
    fun `不该改的卡片不动：同一站、低优兜底、教学、别的业务`() {
        fun patch(topic: String, vararg slots: Pair<String, String>) =
            TransitIsland.metroCardPatch(topic, mapOf(*slots)::get, "积水潭站", emptyList())
        assertTrue(patch(metroTopic, "location_name" to "积水潭").isEmpty(), "只差一个「站」字")
        assertTrue(patch(metroTopic, "location_name" to "西直门站", "default_flag" to "1").isEmpty())
        assertTrue(patch(metroTopic).isEmpty(), "没有站名")
        assertTrue(patch("metro_qr_code.metro_qr_code_education.metro_education", "location_name" to "西直门站").isEmpty())
        assertTrue(patch("hotel.check_in", "location_name" to "西直门站").isEmpty())
    }
}
