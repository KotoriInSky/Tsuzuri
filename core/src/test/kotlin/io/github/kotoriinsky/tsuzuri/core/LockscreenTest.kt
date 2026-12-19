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

    @Test fun islandMarkupIsStrippedToPlainText() {
        assertEquals("预计 12 分钟送达", LockscreenNowBar.stripIslandMarkup("预计 <font color='#FF6A00'>12</font> 分钟送达"))
        assertEquals("取餐码 A&B 8", LockscreenNowBar.stripIslandMarkup("<b>取餐码</b><br/>A&amp;B&nbsp;&#56;"))
        assertEquals("1 < 2", LockscreenNowBar.stripIslandMarkup("1 &lt; 2"))
        val plain = "普通文本 a<b"
        assertEquals(plain, LockscreenNowBar.stripIslandMarkup(plain))
        assertEquals("纯文本", LockscreenNowBar.stripIslandMarkup("纯文本"))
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

    // ── 主岛两侧活动缩略图标：选取规则 ──────────────────────────────────

    private val media = LockscreenNowBar.CardKind.MEDIA
    private val timer = LockscreenNowBar.CardKind.TIMER_RECORDER
    private val live = LockscreenNowBar.CardKind.LIVE_ISLAND
    private val notif = LockscreenNowBar.CardKind.NOTIFICATION

    @Test fun sideIconSelectionOnlyPicksActivityKinds() {
        assertTrue(LockscreenNowBar.isSideIconActivity(media))
        assertTrue(LockscreenNowBar.isSideIconActivity(timer))
        assertTrue(LockscreenNowBar.isSideIconActivity(live))
        assertFalse(LockscreenNowBar.isSideIconActivity(notif))
    }

    @Test fun sideIconSelectionSkipsNormalNotifications() {
        // 当前是媒体卡，计时与实况在列表里的下标分别是 1 与 3，普通通知不参与
        val kinds = listOf(media, timer, notif, live, notif)
        val sel = LockscreenNowBar.selectSideIcons(kinds, 0)
        assertEquals(timer, kinds[sel.rightIndex!!])
        assertEquals(live, kinds[sel.leftIndex!!])
    }

    @Test fun sideIconSelectionIsCyclicByCardOrder() {
        val kinds = listOf(media, timer, live)
        // 当前训练卡在中间：左 = 前一个活动，右 = 后一个活动
        val middle = LockscreenNowBar.selectSideIcons(kinds, 1)
        assertEquals(0, middle.leftIndex)
        assertEquals(2, middle.rightIndex)
        // 当前在首位：左侧循环回到最后一个活动
        val first = LockscreenNowBar.selectSideIcons(kinds, 0)
        assertEquals(2, first.leftIndex)
        assertEquals(1, first.rightIndex)
    }

    @Test fun sideIconSelectionHidesBothWhenNoOtherActivity() {
        val onlyOne = LockscreenNowBar.selectSideIcons(listOf(notif, media, notif), 1)
        assertNull(onlyOne.leftIndex)
        assertNull(onlyOne.rightIndex)
        assertEquals(LockscreenNowBar.SideIconDemand.NONE, onlyOne.demand)

        val noActivity = LockscreenNowBar.selectSideIcons(listOf(notif, notif), 0)
        assertNull(noActivity.leftIndex)
        assertNull(noActivity.rightIndex)
    }

    @Test fun sideIconSelectionShowsOnlyRightWhenOneOtherActivity() {
        val kinds = listOf(timer, media, notif)
        val sel = LockscreenNowBar.selectSideIcons(kinds, 1)
        assertNull(sel.leftIndex)
        assertEquals(0, sel.rightIndex)
        assertEquals(LockscreenNowBar.SideIconDemand.RIGHT, sel.demand)

        // 两位活动的循环：下一个就是另一个活动（右侧），左侧不显示
        val twoKinds = listOf(media, timer)
        val atFirst = LockscreenNowBar.selectSideIcons(twoKinds, 0)
        assertNull(atFirst.leftIndex)
        assertEquals(1, atFirst.rightIndex)
        val atSecond = LockscreenNowBar.selectSideIcons(twoKinds, 1)
        assertNull(atSecond.leftIndex)
        assertEquals(0, atSecond.rightIndex)
    }

    @Test fun sideIconSelectionShowsBothDistinctForAtLeastTwoOthers() {
        val kinds = listOf(media, timer, live, timer)
        val sel = LockscreenNowBar.selectSideIcons(kinds, 0)
        assertEquals(LockscreenNowBar.SideIconDemand.BOTH, sel.demand)
        assertTrue(sel.leftIndex != null && sel.rightIndex != null)
        assertTrue(sel.leftIndex != sel.rightIndex)
    }

    @Test fun sideIconSelectionForNormalNotificationShowsFirstActivityOnRight() {
        val kinds = listOf(notif, live, notif, media)
        val sel = LockscreenNowBar.selectSideIcons(kinds, 0)
        assertNull(sel.leftIndex)
        assertEquals(1, sel.rightIndex)
        assertEquals(LockscreenNowBar.SideIconDemand.RIGHT, sel.demand)
    }

    // ── 主岛两侧活动缩略图标：几何 ──────────────────────────────────────

    @Test fun sideIconGeometryIsUnchangedWhenNoDemand() {
        val base = LockscreenNowBarGeometry.solve(screenWidthPx = 1220f, screenHeightPx = 2656f, density = 3.25f)
        val explicitNone = LockscreenNowBarGeometry.solve(
            screenWidthPx = 1220f,
            screenHeightPx = 2656f,
            density = 3.25f,
            sideIcons = LockscreenNowBar.SideIconDemand.NONE,
        )
        assertEquals(base, explicitNone)
        assertNull(base.leftSideIconRect)
        assertNull(base.rightSideIconRect)
    }

    @Test fun sideIconGeometryPlacesBothSidesAndCentersWholeGroup() {
        val d = 3.25f
        val sw = 1220f
        val base = LockscreenNowBarGeometry.solve(
            screenWidthPx = sw,
            screenHeightPx = 2656f,
            density = d,
            widthPercent = 68f,
            heightDp = 50f,
            alignShortcuts = false,
        )
        val both = LockscreenNowBarGeometry.solve(
            screenWidthPx = sw,
            screenHeightPx = 2656f,
            density = d,
            widthPercent = 68f,
            heightDp = 50f,
            alignShortcuts = false,
            sideIcons = LockscreenNowBar.SideIconDemand.BOTH,
        )
        val left = both.leftSideIconRect!!
        val right = both.rightSideIconRect!!
        val pill = both.collapsedRect
        // 直径 = min(36dp, 胶囊高度 × 0.72)
        val expectedD = minOf(36f * d, pill.height * 0.72f)
        assertEquals(expectedD, left.width, 0.01f)
        assertEquals(left.width, left.height, 0.01f)
        assertEquals(expectedD, right.width, 0.01f)
        // 与主岛间隔 6dp
        assertEquals(6f * d, pill.left - left.right, 0.01f)
        assertEquals(6f * d, right.left - pill.right, 0.01f)
        // 整组总宽不超过原来的主岛宽，且整组居中
        assertEquals(base.collapsedRect.width, pill.width + left.width + right.width + 12f * d, 0.01f)
        assertEquals(sw * 0.5f, (left.left + right.right) * 0.5f, 0.01f)
        // 图标与主岛垂直居中对齐
        val pillCy = (pill.top + pill.bottom) * 0.5f
        assertEquals(pillCy, (left.top + left.bottom) * 0.5f, 0.01f)
        assertEquals(pillCy, (right.top + right.bottom) * 0.5f, 0.01f)
        // 让位后主岛宽度不小于 112dp
        assertTrue(pill.width >= 112f * d - 0.01f)
    }

    @Test fun sideIconGeometryCapsDiameterAt36dp() {
        val d = 3.25f
        val both = LockscreenNowBarGeometry.solve(
            screenWidthPx = 1220f,
            screenHeightPx = 2656f,
            density = d,
            widthPercent = 68f,
            heightDp = 64f,
            alignShortcuts = false,
            sideIcons = LockscreenNowBar.SideIconDemand.BOTH,
        )
        val icon = both.rightSideIconRect!!
        assertEquals(36f * d, icon.width, 0.01f)
    }

    @Test fun sideIconGeometryOnlyRightWhenBothDoNotFit() {
        val d = 3.25f
        val sw = 1220f
        val base = LockscreenNowBarGeometry.solve(
            screenWidthPx = sw,
            screenHeightPx = 2656f,
            density = d,
            widthPercent = 44f,
            heightDp = 50f,
            alignShortcuts = false,
        )
        val solved = LockscreenNowBarGeometry.solve(
            screenWidthPx = sw,
            screenHeightPx = 2656f,
            density = d,
            widthPercent = 44f,
            heightDp = 50f,
            alignShortcuts = false,
            sideIcons = LockscreenNowBar.SideIconDemand.BOTH,
        )
        assertNull(solved.leftSideIconRect)
        val right = solved.rightSideIconRect!!
        assertTrue(solved.collapsedRect.width >= 112f * d - 0.01f)
        assertEquals(base.collapsedRect.width, solved.collapsedRect.width + right.width + 6f * d, 0.01f)
        assertEquals(sw * 0.5f, (solved.collapsedRect.left + right.right) * 0.5f, 0.01f)
    }

    @Test fun sideIconGeometryDropsBothWhenEvenRightDoesNotFit() {
        val d = 3.25f
        val base = LockscreenNowBarGeometry.solve(
            screenWidthPx = 1000f,
            screenHeightPx = 2656f,
            density = d,
            widthPercent = 44f,
            heightDp = 50f,
            alignShortcuts = false,
        )
        val solved = LockscreenNowBarGeometry.solve(
            screenWidthPx = 1000f,
            screenHeightPx = 2656f,
            density = d,
            widthPercent = 44f,
            heightDp = 50f,
            alignShortcuts = false,
            sideIcons = LockscreenNowBar.SideIconDemand.BOTH,
        )
        assertNull(solved.leftSideIconRect)
        assertNull(solved.rightSideIconRect)
        assertEquals(base, solved)
    }

    @Test fun sideIconGeometryRightOnlyRequestPlacesSingleIconOnRight() {
        val d = 3.25f
        val sw = 1220f
        val base = LockscreenNowBarGeometry.solve(
            screenWidthPx = sw,
            screenHeightPx = 2656f,
            density = d,
            widthPercent = 68f,
            heightDp = 50f,
            alignShortcuts = false,
        )
        val solved = LockscreenNowBarGeometry.solve(
            screenWidthPx = sw,
            screenHeightPx = 2656f,
            density = d,
            widthPercent = 68f,
            heightDp = 50f,
            alignShortcuts = false,
            sideIcons = LockscreenNowBar.SideIconDemand.RIGHT,
        )
        assertNull(solved.leftSideIconRect)
        val right = solved.rightSideIconRect!!
        assertEquals(base.collapsedRect.width, solved.collapsedRect.width + right.width + 6f * d, 0.01f)
        assertEquals(sw * 0.5f, solved.collapsedRect.left + (solved.collapsedRect.width + right.width + 6f * d) * 0.5f, 0.01f)
    }

    // ── 录屏与闹钟识别 ──────────────────────────────────────────────────

    @Test fun screenRecorderAndAlarmAreRecognizedAsTimerOrRecorder() {
        assertTrue(LockscreenNowBar.isTimerOrRecorderPackage("com.miui.screenrecorder"))
        // 录屏常驻通知即便不带计时器也归入
        assertTrue(
            LockscreenNowBar.isTimerOrRecorderNotification(
                packageName = "com.miui.screenrecorder",
                ongoing = true,
                showChronometer = false,
                category = null,
            ),
        )
        assertFalse(
            LockscreenNowBar.isTimerOrRecorderNotification(
                packageName = "com.miui.screenrecorder",
                ongoing = false,
                showChronometer = false,
                category = null,
            ),
        )
        // 闹钟：CATEGORY_ALARM 或 ongoing
        assertTrue(
            LockscreenNowBar.isTimerOrRecorderNotification(
                packageName = "com.android.deskclock",
                ongoing = false,
                showChronometer = false,
                category = "alarm",
            ),
        )
        assertTrue(
            LockscreenNowBar.isTimerOrRecorderNotification(
                packageName = "com.android.deskclock",
                ongoing = true,
                showChronometer = false,
                category = null,
            ),
        )
        assertFalse(
            LockscreenNowBar.isTimerOrRecorderNotification(
                packageName = "com.android.deskclock",
                ongoing = false,
                showChronometer = false,
                category = "reminder",
            ),
        )
        // 非时钟应用的 alarm 分类不当闹钟；普通应用即使 ongoing 也不收
        assertFalse(
            LockscreenNowBar.isTimerOrRecorderNotification(
                packageName = "com.tencent.mm",
                ongoing = true,
                showChronometer = true,
                category = "alarm",
            ),
        )
    }
}
