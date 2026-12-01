package io.github.kotoriinsky.tsuzuri.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveUpdatesBridgeTest {

    @Test
    fun `带 ProgressStyle 的海外导航通知正确映射到进度超级岛`() {
        val src = LiveUpdatesBridge.SourceNotification(
            key = "0|com.google.android.apps.maps|101|null|10200",
            packageName = "com.google.android.apps.maps",
            appLabel = "Google Maps",
            flags = LiveUpdatesBridge.FLAG_PROMOTED_ONGOING,
            isOngoing = true,
            hasMiuiFocus = false,
            requestPromotedOngoing = true,
            template = LiveUpdatesBridge.TEMPLATE_PROGRESS_STYLE,
            shortCriticalText = "5 min",
            title = "Line 2 · Next: People's Square",
            text = "3 stops remaining · Exit 4",
            subText = null,
            progress = 60,
            progressMax = 100,
            color = 0xFF1A73E8.toInt(),
        )
        assertTrue(LiveUpdatesBridge.shouldBridge(src))
        val spec = LiveUpdatesBridge.mapToIsland(src)
        assertNotNull(spec)
        assertEquals("5 min", spec.capsuleText)
        assertEquals(60, spec.progressPercent)
        assertEquals("Line 2 · Next: People's Square", spec.title)
        assertEquals("3 stops remaining · Exit 4", spec.content)
        assertEquals(0xFF1A73E8.toInt(), spec.accentColor)
    }

    @Test
    fun `已有小米原生超级岛或系统自身通知一律不抢占`() {
        val nativeIsland = LiveUpdatesBridge.SourceNotification(
            key = "0|com.autonavi.minimap|1|null|10201",
            packageName = "com.autonavi.minimap",
            appLabel = "高德地图",
            flags = LiveUpdatesBridge.FLAG_PROMOTED_ONGOING,
            isOngoing = true,
            hasMiuiFocus = true,
            requestPromotedOngoing = true,
            template = LiveUpdatesBridge.TEMPLATE_PROGRESS_STYLE,
            shortCriticalText = "3分钟",
            title = "前方200米右转",
            text = null,
            subText = null,
        )
        assertFalse(LiveUpdatesBridge.shouldBridge(nativeIsland))
        assertNull(LiveUpdatesBridge.mapToIsland(nativeIsland))

        val self = nativeIsland.copy(packageName = "com.android.systemui", hasMiuiFocus = false)
        assertFalse(LiveUpdatesBridge.shouldBridge(self))
    }

    @Test
    fun `无 shortCriticalText 时优先用进度百分比作为胶囊短文案且控长`() {
        val progressOnly = LiveUpdatesBridge.SourceNotification(
            key = "0|com.ubercab|2|null|10202",
            packageName = "com.ubercab",
            appLabel = "Uber",
            flags = 0,
            isOngoing = true,
            hasMiuiFocus = false,
            requestPromotedOngoing = false,
            template = LiveUpdatesBridge.TEMPLATE_PROGRESS_STYLE,
            shortCriticalText = null,
            title = "Driver is on the way to pick you up",
            text = "Toyota Prius · 2 min away",
            subText = null,
            progress = 3,
            progressMax = 4,
        )
        val spec = LiveUpdatesBridge.mapToIsland(progressOnly)
        assertNotNull(spec)
        assertEquals(75, spec.progressPercent)
        assertEquals("75%", spec.capsuleText)

        val longCritical = progressOnly.copy(
            shortCriticalText = "Arriving in 12 minutes",
            progress = -1,
            progressMax = 0,
        )
        val longSpec = LiveUpdatesBridge.mapToIsland(longCritical)
        assertNotNull(longSpec)
        assertNull(longSpec.progressPercent)
        assertTrue(longSpec.capsuleText.length <= 10)
        assertTrue(longSpec.capsuleText.endsWith("…"))
    }

    @Test
    fun `非 ongoing 聊天通知、旧误判位 0x20000 与分组汇总通知一律不触发`() {
        val qqMsg = LiveUpdatesBridge.SourceNotification(
            key = "0|com.tencent.mobileqq|1|null|10393",
            packageName = "com.tencent.mobileqq",
            appLabel = "QQ",
            flags = 0x20000,
            isOngoing = false,
            hasMiuiFocus = false,
            requestPromotedOngoing = false,
            template = null,
            shortCriticalText = null,
            title = "群消息",
            text = "你好",
            subText = null,
        )
        assertFalse(LiveUpdatesBridge.shouldBridge(qqMsg))
        assertFalse(LiveUpdatesBridge.shouldBridge(qqMsg.copy(isOngoing = true)))
        assertFalse(
            LiveUpdatesBridge.shouldBridge(
                qqMsg.copy(
                    isOngoing = true,
                    flags = LiveUpdatesBridge.FLAG_PROMOTED_ONGOING or LiveUpdatesBridge.FLAG_GROUP_SUMMARY,
                ),
            ),
        )
    }

    @Test
    fun `多节点进度与倒计时正确映射到 multiProgressInfo、右区按钮与 timerInfo`() {
        val targetEpoch = 1_800_000_000_000L
        val src = LiveUpdatesBridge.SourceNotification(
            key = "0|com.ubercab|9|null|10202",
            packageName = "com.ubercab",
            appLabel = "Uber",
            flags = LiveUpdatesBridge.FLAG_PROMOTED_ONGOING,
            isOngoing = true,
            hasMiuiFocus = false,
            requestPromotedOngoing = true,
            template = LiveUpdatesBridge.TEMPLATE_PROGRESS_STYLE,
            shortCriticalText = null,
            title = "Driver arriving",
            text = "2 stops away",
            subText = null,
            progress = 50,
            progressMax = 100,
            progressPointCount = 6,
            usesChronometer = true,
            chronometerCountDown = true,
            whenTimeMs = targetEpoch,
        )
        val spec = LiveUpdatesBridge.mapToIsland(src)
        assertNotNull(spec)
        assertTrue(spec.useRightActions)
        assertEquals(4, spec.progressPoints)
        assertEquals(LiveUpdatesBridge.TIMER_COUNT_DOWN, spec.timerType)
        assertEquals(targetEpoch, spec.timerWhenMs)
        assertFalse(spec.hasExplicitCriticalText)
    }
}
