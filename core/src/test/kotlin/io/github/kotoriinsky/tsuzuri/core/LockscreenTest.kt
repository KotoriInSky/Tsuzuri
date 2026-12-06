package io.github.kotoriinsky.tsuzuri.core

import io.github.kotoriinsky.tsuzuri.core.geometry.FingerSensor
import io.github.kotoriinsky.tsuzuri.core.geometry.LockscreenNowBarGeometry
import io.github.kotoriinsky.tsuzuri.core.geometry.ShortcutMetrics
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LockscreenTest {

    private fun emptyPrefs(): Prefs = Prefs(KeyValueStore.Empty)

    @Test fun catalogRegistersNowBarAndTweaksWithHotReloadAndSystemUiScope() {
        val nowBar = Catalog.require(Catalog.LOCKSCREEN_NOWBAR)
        val tweaks = Catalog.require(Catalog.LOCKSCREEN_TWEAKS)

        assertEquals(FeatureGroup.APPS, nowBar.group)
        assertEquals(FeatureGroup.APPS, tweaks.group)
        assertEquals(listOf(ScopeTarget.SYSTEM_UI), nowBar.scope)
        assertEquals(listOf(ScopeTarget.SYSTEM_UI), tweaks.scope)
        assertEquals(RestartPolicy.HOT, nowBar.restart)
        assertEquals(RestartPolicy.HOT, tweaks.restart)
        assertEquals(FeaturePreview.LOCKSCREEN_NOWBAR, nowBar.presentation.preview)
        assertEquals(FeaturePreview.LOCKSCREEN_NOWBAR, tweaks.presentation.preview)
    }

    @Test fun nowBarDefaultsAreOffAndClamped() {
        val cfg = LockscreenNowBar.from(emptyPrefs())
        assertFalse(cfg.enabled)
        assertTrue(cfg.media)
        assertTrue(cfg.charging)
        assertTrue(cfg.timerRecorder)
        assertTrue(cfg.liveIslands)
        assertTrue(cfg.normalNotifications)
        assertFalse(cfg.hideTopIsland)
        assertTrue(cfg.privacyRedact)
        assertEquals(LockscreenNowBar.MATERIAL_BLUR, cfg.material)
        assertTrue(cfg.alignShortcuts)
        assertEquals(LockscreenNowBar.DEFAULT_WIDTH_PERCENT, cfg.widthPercent)
        assertEquals(LockscreenNowBar.DEFAULT_HEIGHT_DP, cfg.heightDp)
        assertEquals(LockscreenNowBar.DEFAULT_BOTTOM_OFFSET_DP, cfg.bottomOffsetDp)
        assertEquals(LockscreenNowBar.DEFAULT_CORNER_RADIUS_DP, cfg.cornerRadiusDp)
    }

    @Test fun chargingWattageAndEtaFormatting() {
        // 4.35V * 5A (5_000_000 uA) ≈ 21.8W
        assertEquals(21.8f, LockscreenNowBar.estimateChargingWatts(4350, -5_000_000L))
        // 部分平台直接报 mA：4.2V * 2000mA = 8.4W
        assertEquals(8.4f, LockscreenNowBar.estimateChargingWatts(4200, 2000L))
        // 电流非法时回退 MIUI 协议最大功率
        assertEquals(90f, LockscreenNowBar.estimateChargingWatts(0, Long.MIN_VALUE, maxWattageFallback = 90))
        assertNull(LockscreenNowBar.estimateChargingWatts(0, 0L, maxWattageFallback = -1))

        assertEquals("约 18 分钟充满", LockscreenNowBar.formatChargeRemaining(18L * 60_000L))
        assertEquals("约 1 小时充满", LockscreenNowBar.formatChargeRemaining(60L * 60_000L))
        assertEquals("约 1 小时 15 分钟充满", LockscreenNowBar.formatChargeRemaining(75L * 60_000L))
        assertNull(LockscreenNowBar.formatChargeRemaining(0L))

        val sub = LockscreenNowBar.formatChargingSubtitle(
            watts = 67.2f,
            remainingMs = 22L * 60_000L,
            isFastCharge = true,
            isWireless = false,
        )
        assertEquals("快充 67W · 约 22 分钟充满", sub)
    }

    @Test fun privacyRedactionOnlyMasksSensitiveCardsWhileLocked() {
        assertEquals(
            "解锁后查看内容",
            LockscreenNowBar.redactIfNeeded("验证码 482910", sensitive = true, privacyRedactEnabled = true, deviceLocked = true),
        )
        assertEquals(
            "验证码 482910",
            LockscreenNowBar.redactIfNeeded("验证码 482910", sensitive = true, privacyRedactEnabled = true, deviceLocked = false),
        )
        assertEquals(
            "正在播放 · 晴天",
            LockscreenNowBar.redactIfNeeded("正在播放 · 晴天", sensitive = false, privacyRedactEnabled = true, deviceLocked = true),
        )
    }

    @Test fun tweaksNeverSuppressBiometricOrTransientErrorIndications() {
        val cfg = LockscreenTweaks.from(emptyPrefs())
        assertFalse(cfg.enabled)
        assertFalse(cfg.effectiveHideMediaCard())
        assertFalse(cfg.effectiveHideBottomText())
        assertEquals(0f, cfg.effectiveNotifSinkDp())

        // 报错提示类型 5/11/12 绝不能被屏蔽
        assertFalse(LockscreenTweaks.shouldSuppressIndicationType(5))
        assertFalse(LockscreenTweaks.shouldSuppressIndicationType(11))
        assertFalse(LockscreenTweaks.shouldSuppressIndicationType(12))
        // 静态充电(3)与上滑解锁提示(13)可被屏蔽
        assertTrue(LockscreenTweaks.shouldSuppressIndicationType(3))
        assertTrue(LockscreenTweaks.shouldSuppressIndicationType(13))

        // 精细文案判定：瞬态/生物识别通道中的真实错误放行，引导文案屏蔽
        assertFalse(LockscreenTweaks.shouldSuppressIndication(11, "指纹无法识别，请再试一次"))
        assertFalse(LockscreenTweaks.shouldSuppressIndication(5, "密码错误，请重试"))
        assertTrue(LockscreenTweaks.shouldSuppressIndication(5, "向上滑动解锁"))
        assertTrue(LockscreenTweaks.shouldSuppressIndication(11, "请轻触指纹"))
        assertTrue(LockscreenTweaks.shouldSuppressIndication(3, "正在快速充电 82%"))
    }

    @Test fun nowBarGeometryDetectsFingerOverlapAndNotificationClearance() {
        // Xiaomi 17 Pro 1220x2656, density=3.25
        val sensor = FingerSensor(centerX = 610f, centerY = 1910f, radius = 98f)
        val bottomLayout = LockscreenNowBarGeometry.solve(
            screenWidthPx = 1220f,
            screenHeightPx = 2656f,
            density = 3.25f,
            widthPercent = 68f,
            heightDp = 50f,
            bottomOffsetDp = 34f,
            cornerRadiusDp = 25f,
            sensor = sensor,
        )
        assertFalse(bottomLayout.overlapsFingerSensor, "底部 34dp 默认位不应压到中下偏上的指纹传感区")
        assertTrue(bottomLayout.notificationMaxBottomPx < bottomLayout.collapsedRect.top)
        assertTrue(bottomLayout.expandedRect.width >= bottomLayout.collapsedRect.width)
        assertTrue(bottomLayout.previewViewport.top < bottomLayout.expandedRect.top)

        // 把底部偏移抬到正好压住指纹中心 y=1910（关闭快捷对齐时由 bottomOffsetDp 手动控制）
        val overlapLayout = LockscreenNowBarGeometry.solve(
            screenWidthPx = 1220f,
            screenHeightPx = 2656f,
            density = 3.25f,
            widthPercent = 68f,
            heightDp = 50f,
            bottomOffsetDp = 210f,
            cornerRadiusDp = 25f,
            alignShortcuts = false,
            sensor = sensor,
        )
        assertTrue(overlapLayout.overlapsFingerSensor, "抬高到指纹高度时应检出重叠")
    }

    @Test fun alignShortcutsCentersVerticallyAndClampsBetweenShortcutIcons() {
        val shortcuts = ShortcutMetrics(
            leftCenterX = 169.5f,
            rightCenterX = 1050.5f,
            centerY = 2486.5f,
            iconRadiusPx = 78f,
        )
        val aligned = LockscreenNowBarGeometry.solve(
            screenWidthPx = 1220f,
            screenHeightPx = 2656f,
            density = 3.25f,
            widthPercent = 88f,
            heightDp = 50f,
            bottomOffsetDp = 120f,
            cornerRadiusDp = 25f,
            alignShortcuts = true,
            shortcuts = shortcuts,
        )
        val pillCenterY = (aligned.collapsedRect.top + aligned.collapsedRect.bottom) * 0.5f
        assertTrue(abs(pillCenterY - shortcuts.centerY) < 0.5f, "收起态应与快捷方式垂直居中对齐")
        assertTrue(aligned.collapsedRect.left >= shortcuts.leftCenterX + shortcuts.iconRadiusPx)
        assertTrue(aligned.collapsedRect.right <= shortcuts.rightCenterX - shortcuts.iconRadiusPx)
    }
}
