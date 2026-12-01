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
}
