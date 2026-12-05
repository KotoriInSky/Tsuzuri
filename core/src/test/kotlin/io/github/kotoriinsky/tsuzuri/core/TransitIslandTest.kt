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
        assertEquals("剩2站", spec.capsuleText)
        assertEquals("地铁10号线 · 还有2站下车", spec.title)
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
        assertEquals("150米", spec.capsuleText)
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
}
