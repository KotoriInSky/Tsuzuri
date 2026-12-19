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

    // ── 持续通知类别收取 ──────────────────────────────────────────────

    private fun classify(
        pkg: String = "com.example.app",
        ongoing: Boolean = false,
        fgs: Boolean = false,
        groupSummary: Boolean = false,
        chrono: Boolean = false,
        category: String? = null,
        focus: Boolean = false,
        promoted: Boolean = false,
        tsuzuri: Boolean = false,
    ) = LockscreenNowBar.classifyPersistentActivity(
        packageName = pkg,
        ongoing = ongoing,
        foregroundService = fgs,
        groupSummary = groupSummary,
        showChronometer = chrono,
        category = category,
        isFocusIsland = focus,
        isPromoted = promoted,
        isTsuzuriIsland = tsuzuri,
    )

    @Test fun persistentCategoryRulesAcceptFourOngoingCategoriesOnly() {
        // 常驻或前台服务：call / navigation / workout → 实况岛，stopwatch → 计时
        assertEquals(LockscreenNowBar.CardKind.LIVE_ISLAND, classify(category = "call", ongoing = true))
        assertEquals(LockscreenNowBar.CardKind.LIVE_ISLAND, classify(category = "navigation", fgs = true))
        assertEquals(LockscreenNowBar.CardKind.LIVE_ISLAND, classify(category = "workout", ongoing = true))
        assertEquals(LockscreenNowBar.CardKind.TIMER_RECORDER, classify(category = "stopwatch", fgs = true))

        // 不区分应用名：任意包名的这四类常驻通知都能进
        assertEquals(
            LockscreenNowBar.CardKind.LIVE_ISLAND,
            classify(pkg = "com.random.vendor.caller", category = "call", ongoing = true),
        )

        // 不是常驻也不是前台服务 → 不按类别收
        assertNull(classify(category = "call"))
        assertNull(classify(category = "navigation"))
        assertNull(classify(category = "workout"))
        assertNull(classify(category = "stopwatch"))

        // GROUP_SUMMARY 一律不收，哪怕带类别 / 岛参数 / 常驻
        assertNull(classify(category = "call", ongoing = true, groupSummary = true))
        assertNull(classify(category = "stopwatch", fgs = true, groupSummary = true))
        assertNull(classify(focus = true, groupSummary = true))
        assertNull(classify(promoted = true, ongoing = true, groupSummary = true))
    }

    @Test fun persistentCategoryRulesBlockNoiseAndPlainOngoingNotifications() {
        // SYSTEM_NOISE_PACKAGES 不因类别放行
        for (noise in listOf("android", "com.miui.powerkeeper", "com.xiaomi.mirror", "com.android.providers.downloads")) {
            assertTrue(noise in LockscreenNowBar.SYSTEM_NOISE_PACKAGES)
            assertNull(classify(pkg = noise, category = "call", ongoing = true))
            assertNull(classify(pkg = noise, category = "stopwatch", fgs = true))
        }

        // 没有这四类、也没有岛参数的常驻 / 前台服务通知照旧全部挡掉（保活、互联、同步、下载等）
        assertNull(classify(pkg = "com.example.keepalive", ongoing = true))
        assertNull(classify(pkg = "com.example.sync", fgs = true))
        assertNull(classify(pkg = "com.example.download", ongoing = true, fgs = true, category = "progress"))
        assertNull(classify(pkg = "com.example.service", ongoing = true, category = "service"))
    }

    @Test fun existingIslandAndTimerRulesStillWork() {
        // 原有计时 / 闹钟 / 录音 / 录屏规则不变
        assertEquals(
            LockscreenNowBar.CardKind.TIMER_RECORDER,
            classify(pkg = "com.android.deskclock", category = "alarm", ongoing = false),
        )
        assertEquals(
            LockscreenNowBar.CardKind.TIMER_RECORDER,
            classify(pkg = "com.miui.screenrecorder", ongoing = true),
        )
        assertEquals(
            LockscreenNowBar.CardKind.TIMER_RECORDER,
            classify(pkg = "com.miui.soundrecorder", chrono = true),
        )
        // 原有超级岛 / 实况 / Tsuzuri 规则不变（包括系统包上的 Tsuzuri 岛）
        assertEquals(LockscreenNowBar.CardKind.LIVE_ISLAND, classify(focus = true))
        assertEquals(LockscreenNowBar.CardKind.LIVE_ISLAND, classify(promoted = true))
        assertEquals(
            LockscreenNowBar.CardKind.LIVE_ISLAND,
            classify(pkg = "com.android.systemui", tsuzuri = true),
        )
    }

    // ── 急缓级别与排序 ────────────────────────────────────────────────

    @Test fun activityLevelMatchesUrgencyOrder() {
        assertEquals(LockscreenNowBar.ActivityLevel.ALARM, LockscreenNowBar.activityLevel(timer, "com.android.deskclock", "alarm"))
        assertEquals(LockscreenNowBar.ActivityLevel.CALL, LockscreenNowBar.activityLevel(live, "com.android.phone", "call"))
        assertEquals(LockscreenNowBar.ActivityLevel.NAVIGATION, LockscreenNowBar.activityLevel(live, "com.autonavi", "navigation"))
        assertEquals(LockscreenNowBar.ActivityLevel.TIMER, LockscreenNowBar.activityLevel(timer, "com.android.deskclock", "stopwatch"))
        assertEquals(LockscreenNowBar.ActivityLevel.TIMER, LockscreenNowBar.activityLevel(timer, "com.miui.soundrecorder", null))
        assertEquals(LockscreenNowBar.ActivityLevel.TIMER, LockscreenNowBar.activityLevel(timer, "com.miui.screenrecorder", null))
        assertEquals(LockscreenNowBar.ActivityLevel.TIMER, LockscreenNowBar.activityLevel(live, "com.example.fit", "workout"))
        assertEquals(LockscreenNowBar.ActivityLevel.OTHER_ISLAND, LockscreenNowBar.activityLevel(live, "com.example.express", null))
        assertEquals(LockscreenNowBar.ActivityLevel.MEDIA, LockscreenNowBar.activityLevel(media, "com.example.music", null))
        assertEquals(LockscreenNowBar.ActivityLevel.NOTIFICATION, LockscreenNowBar.activityLevel(notif, "com.example.chat", null))
        // 急缓顺序：闹钟 → 通话 → 导航 → 计时类 → 其他超级岛 → 媒体 → 普通通知
        val order = listOf(LockscreenNowBar.ActivityLevel.ALARM, LockscreenNowBar.ActivityLevel.CALL, LockscreenNowBar.ActivityLevel.NAVIGATION, LockscreenNowBar.ActivityLevel.TIMER, LockscreenNowBar.ActivityLevel.OTHER_ISLAND, LockscreenNowBar.ActivityLevel.MEDIA, LockscreenNowBar.ActivityLevel.NOTIFICATION)
        assertEquals(order, order.sortedBy { it.urgency })
        assertTrue(LockscreenNowBar.ActivityLevel.ALARM.isUrgent && LockscreenNowBar.ActivityLevel.CALL.isUrgent)
        assertFalse(LockscreenNowBar.ActivityLevel.NAVIGATION.isUrgent || LockscreenNowBar.ActivityLevel.TIMER.isUrgent)
    }

    @Test fun cardOrderIsStableForSameLevelActivitiesAndUsesUpdatedAtForNormal() {
        // 同级活动按首次出现时间倒序；内容刷新改变 updatedAt 不影响顺序
        val older = LockscreenNowBar.compareCardOrder(LockscreenNowBar.ActivityLevel.TIMER, 100L, 9999L, "a", LockscreenNowBar.ActivityLevel.TIMER, 200L, 1L, "b")
        assertTrue(older > 0, "首次出现更早的应排在后面（倒序）")
        val refreshed = LockscreenNowBar.compareCardOrder(LockscreenNowBar.ActivityLevel.TIMER, 100L, 1L, "a", LockscreenNowBar.ActivityLevel.TIMER, 200L, 9999L, "b")
        assertEquals(older, refreshed, "内容刷新不能改变同级顺序")
        // 级别优先于时间
        val urgent = LockscreenNowBar.compareCardOrder(LockscreenNowBar.ActivityLevel.ALARM, 1L, 1L, "z", LockscreenNowBar.ActivityLevel.MEDIA, 9999L, 9999L, "a")
        assertTrue(urgent < 0)
        // 普通通知按更新时间倒序
        val newerNotif = LockscreenNowBar.compareCardOrder(LockscreenNowBar.ActivityLevel.NOTIFICATION, 1L, 300L, "a", LockscreenNowBar.ActivityLevel.NOTIFICATION, 9999L, 100L, "b")
        assertTrue(newerNotif < 0)
    }

    // ── 主岛占用状态机 ────────────────────────────────────────────────

    private fun occ(id: String, level: LockscreenNowBar.ActivityLevel) =
        LockscreenNowBar.OccupancyCard(id, level)

    private fun occCards(vararg items: Pair<String, LockscreenNowBar.ActivityLevel>) =
        items.map { occ(it.first, it.second) }

    @Test fun occupancyNormalNotificationBehaviorUnchangedWhenNoActivity() {
        val sm = LockscreenNowBar.IslandOccupancy()
        sm.update(occCards("n1" to LockscreenNowBar.ActivityLevel.NOTIFICATION), nowMs = 0L)
        assertEquals("n1", sm.activeId)
        sm.update(occCards("n1" to LockscreenNowBar.ActivityLevel.NOTIFICATION, "n2" to LockscreenNowBar.ActivityLevel.NOTIFICATION), "n2", nowMs = 100L)
        assertEquals("n2", sm.activeId)
        assertNull(sm.returnDeadlineMs, "没有活动时不自动返回")
        assertFalse(sm.onPeekTimeout(10_000L))
        assertEquals("n2", sm.activeId)
    }

    @Test fun occupancyNormalNotificationPeeksAndReturnsAfterFiveSeconds() {
        val sm = LockscreenNowBar.IslandOccupancy()
        sm.update(occCards("m" to LockscreenNowBar.ActivityLevel.MEDIA, "n1" to LockscreenNowBar.ActivityLevel.NOTIFICATION), nowMs = 0L)
        assertEquals("m", sm.activeId)
        // 有活动时来普通通知：露出 5 秒
        sm.update(occCards("m" to LockscreenNowBar.ActivityLevel.MEDIA, "n1" to LockscreenNowBar.ActivityLevel.NOTIFICATION), "n1", nowMs = 1000L)
        assertEquals("n1", sm.activeId)
        assertEquals("m", sm.returnToId)
        assertEquals(6000L, sm.returnDeadlineMs)
        // 露出期间又来新的普通通知：显示最新的、重新计 5 秒，回去目标不变
        sm.update(
            occCards("m" to LockscreenNowBar.ActivityLevel.MEDIA, "n1" to LockscreenNowBar.ActivityLevel.NOTIFICATION, "n2" to LockscreenNowBar.ActivityLevel.NOTIFICATION),
            "n2",
            nowMs = 3000L,
        )
        assertEquals("n2", sm.activeId)
        assertEquals("m", sm.returnToId)
        assertEquals(8000L, sm.returnDeadlineMs)
        // 未到截止不切
        assertFalse(sm.onPeekTimeout(7999L))
        assertEquals("n2", sm.activeId)
        // 到点回到原卡
        assertTrue(sm.onPeekTimeout(8000L))
        assertEquals("m", sm.activeId)
        assertNull(sm.returnToId)
        assertNull(sm.returnDeadlineMs)
    }

    @Test fun occupancyAlarmOrCallBlocksNormalNotificationPeek() {
        val sm = LockscreenNowBar.IslandOccupancy()
        sm.update(occCards("alarm" to LockscreenNowBar.ActivityLevel.ALARM, "n" to LockscreenNowBar.ActivityLevel.NOTIFICATION), nowMs = 0L)
        sm.update(occCards("alarm" to LockscreenNowBar.ActivityLevel.ALARM, "n" to LockscreenNowBar.ActivityLevel.NOTIFICATION), "n", nowMs = 100L)
        assertEquals("alarm", sm.activeId)
        assertNull(sm.returnToId)

        val sm2 = LockscreenNowBar.IslandOccupancy()
        sm2.update(occCards("call" to LockscreenNowBar.ActivityLevel.CALL, "n" to LockscreenNowBar.ActivityLevel.NOTIFICATION), nowMs = 0L)
        sm2.update(occCards("call" to LockscreenNowBar.ActivityLevel.CALL, "n" to LockscreenNowBar.ActivityLevel.NOTIFICATION), "n", nowMs = 100L)
        assertEquals("call", sm2.activeId)
        assertNull(sm2.returnToId)
    }

    @Test fun occupancyNewActivityRulesByLevelAndManualSelection() {
        val sm = LockscreenNowBar.IslandOccupancy()
        // 当前媒体，来导航（更急）→ 立即占
        sm.update(occCards("m" to LockscreenNowBar.ActivityLevel.MEDIA, "nav" to LockscreenNowBar.ActivityLevel.NAVIGATION), "nav", nowMs = 0L)
        assertEquals("nav", sm.activeId)
        // 当前导航，来计时（更缓）→ 不占
        sm.update(
            occCards("m" to LockscreenNowBar.ActivityLevel.MEDIA, "nav" to LockscreenNowBar.ActivityLevel.NAVIGATION, "t" to LockscreenNowBar.ActivityLevel.TIMER),
            "t",
            nowMs = 100L,
        )
        assertEquals("nav", sm.activeId)
        // 当前导航，来通话（更急）→ 占
        sm.update(
            occCards("m" to LockscreenNowBar.ActivityLevel.MEDIA, "nav" to LockscreenNowBar.ActivityLevel.NAVIGATION, "t" to LockscreenNowBar.ActivityLevel.TIMER, "call" to LockscreenNowBar.ActivityLevel.CALL),
            "call",
            nowMs = 200L,
        )
        assertEquals("call", sm.activeId)
        // 当前通话时来了普通通知不露出
        sm.update(
            occCards("m" to LockscreenNowBar.ActivityLevel.MEDIA, "call" to LockscreenNowBar.ActivityLevel.CALL, "n" to LockscreenNowBar.ActivityLevel.NOTIFICATION),
            "n",
            nowMs = 300L,
        )
        assertEquals("call", sm.activeId)
        // 同 id 活动内容刷新不算新活动：通话刷新不抢（即使当前是手动选的媒体）
        sm.onManualSelect("m")
        assertEquals("m", sm.activeId)
        sm.update(
            occCards("m" to LockscreenNowBar.ActivityLevel.MEDIA, "call" to LockscreenNowBar.ActivityLevel.CALL),
            "call",
            nowMs = 400L,
        )
        assertEquals("m", sm.activeId, "同一 id 内容刷新不能抢主岛")
        // 手动选过时，非急的新活动不占主岛
        sm.update(
            occCards("m" to LockscreenNowBar.ActivityLevel.MEDIA, "call" to LockscreenNowBar.ActivityLevel.CALL, "nav2" to LockscreenNowBar.ActivityLevel.NAVIGATION),
            "nav2",
            nowMs = 500L,
        )
        assertEquals("m", sm.activeId)
        // 急的活动到来：立即占主岛并让手动选择失效
        sm.update(
            occCards("m" to LockscreenNowBar.ActivityLevel.MEDIA, "call" to LockscreenNowBar.ActivityLevel.CALL, "alarm" to LockscreenNowBar.ActivityLevel.ALARM),
            "alarm",
            nowMs = 600L,
        )
        assertEquals("alarm", sm.activeId)
        assertNull(sm.manualId)
    }

    @Test fun occupancyManualSelectionSurvivesNormalPeekAndClearsOnRemoval() {
        val sm = LockscreenNowBar.IslandOccupancy()
        sm.update(occCards("m" to LockscreenNowBar.ActivityLevel.MEDIA, "t" to LockscreenNowBar.ActivityLevel.TIMER, "n" to LockscreenNowBar.ActivityLevel.NOTIFICATION), nowMs = 0L)
        sm.onManualSelect("t")
        assertEquals("t", sm.activeId)
        assertTrue(sm.isPeeking.not())
        // 普通通知仍可露出 5 秒，之后回到用户选的
        sm.update(
            occCards("m" to LockscreenNowBar.ActivityLevel.MEDIA, "t" to LockscreenNowBar.ActivityLevel.TIMER, "n" to LockscreenNowBar.ActivityLevel.NOTIFICATION),
            "n",
            nowMs = 1000L,
        )
        assertEquals("n", sm.activeId)
        assertEquals("t", sm.returnToId)
        assertTrue(sm.onPeekTimeout(6000L))
        assertEquals("t", sm.activeId)
        // 用户选的卡消失：手动选择失效并落到级别最高
        sm.update(occCards("m" to LockscreenNowBar.ActivityLevel.MEDIA, "n" to LockscreenNowBar.ActivityLevel.NOTIFICATION), nowMs = 7000L)
        assertNull(sm.manualId)
        assertEquals("m", sm.activeId)
    }

    @Test fun occupancyUserInteractCancelsAutoReturn() {
        val sm = LockscreenNowBar.IslandOccupancy()
        sm.update(occCards("m" to LockscreenNowBar.ActivityLevel.MEDIA, "n" to LockscreenNowBar.ActivityLevel.NOTIFICATION), nowMs = 0L)
        sm.update(occCards("m" to LockscreenNowBar.ActivityLevel.MEDIA, "n" to LockscreenNowBar.ActivityLevel.NOTIFICATION), "n", nowMs = 1000L)
        assertEquals("n", sm.activeId)
        sm.onUserInteract()
        assertNull(sm.returnDeadlineMs)
        assertNull(sm.returnToId)
        assertFalse(sm.onPeekTimeout(99999L))
        assertEquals("n", sm.activeId, "用户碰了主岛后取消自动返回，停在当前卡")
    }

    @Test fun occupancyFallsBackToHighestLevelWhenActiveDisappears() {
        val sm = LockscreenNowBar.IslandOccupancy()
        sm.update(occCards("m" to LockscreenNowBar.ActivityLevel.MEDIA, "t" to LockscreenNowBar.ActivityLevel.TIMER), nowMs = 0L)
        sm.onManualSelect("t")
        assertEquals("t", sm.activeId)
        // t 消失：不是沿用旧下标，落到剩下里级别最高的 m
        sm.update(occCards("m" to LockscreenNowBar.ActivityLevel.MEDIA, "n" to LockscreenNowBar.ActivityLevel.NOTIFICATION), nowMs = 100L)
        assertEquals("m", sm.activeId)
        assertNull(sm.manualId)
    }

    @Test fun occupancyNewActivityIsDetectedWithoutItsOwnEvent() {
        val level = LockscreenNowBar.ActivityLevel.NOTIFICATION
        // 闹钟和普通通知挨着到：事件 id 只剩后到的普通通知，闹钟仍要占主岛且不被露出顶掉
        val sm = LockscreenNowBar.IslandOccupancy()
        sm.update(occCards("m" to LockscreenNowBar.ActivityLevel.MEDIA), nowMs = 0L)
        sm.update(
            occCards("alarm" to LockscreenNowBar.ActivityLevel.ALARM, "m" to LockscreenNowBar.ActivityLevel.MEDIA, "n" to level),
            "n",
            nowMs = 100L,
        )
        assertEquals("alarm", sm.activeId)
        assertNull(sm.returnDeadlineMs)

        // 停在普通通知时开始放音乐（没有事件）：媒体占主岛
        val sm2 = LockscreenNowBar.IslandOccupancy()
        sm2.update(occCards("n" to level), nowMs = 0L)
        sm2.update(occCards("m" to LockscreenNowBar.ActivityLevel.MEDIA, "n" to level), nowMs = 100L)
        assertEquals("m", sm2.activeId)

        // 手动选过时，没有事件的非急活动同样不抢
        val sm3 = LockscreenNowBar.IslandOccupancy()
        sm3.update(occCards("m" to LockscreenNowBar.ActivityLevel.MEDIA, "n" to level), nowMs = 0L)
        sm3.onManualSelect("n")
        sm3.update(
            occCards("t" to LockscreenNowBar.ActivityLevel.TIMER, "m" to LockscreenNowBar.ActivityLevel.MEDIA, "n" to level),
            nowMs = 100L,
        )
        assertEquals("n", sm3.activeId)
    }

    @Test fun narrowPillKeepsLongTimeCompleteByScalingThenDroppingButton() {
        val d = 3.25f
        fun at(pillDp: Float, timeDp: Float) = LockscreenNowBar.solvePillContent(
            pillWidthPx = pillDp * d,
            density = d,
            hasIcon = true,
            iconWidthPx = 26f * d,
            iconEndMarginPx = 9f * d,
            padLeftPx = 8f * d,
            padRightPx = 10f * d,
            hasTime = true,
            timeWidthPx = timeDp * d,
            hasQuickAction = true,
            quickActionWidthPx = 32f * d,
            hasStackCount = false,
            stackCountWidthPx = 0f,
            stackCountMarginPx = 0f,
            isMedia = false,
            mediaFullWidthPx = 0f,
            mediaCompactWidthPx = 0f,
            rightSlotMarginStartPx = 6f * d,
        )
        // 119dp：两侧内边距 16、图标 26+4、按钮 32，剩 41dp 给时间
        val short = at(119f, 33f)
        assertTrue(short.showQuickAction)
        assertEquals(1f, short.timeScale)
        val hour = at(119f, 45f)
        assertTrue(hour.showQuickAction, "略缩字号就放得下，按钮要留着")
        assertTrue(hour.timeScale < 1f && 45f * hour.timeScale <= 41.01f, "缩放后数字必须完整")
        val tooLong = at(112f, 45f)
        assertFalse(tooLong.showQuickAction, "缩到下限仍放不下时先去掉按钮")
        assertEquals(1f, tooLong.timeScale)
    }

    // ── 主岛快捷按钮选择 ──────────────────────────────────────────────

    private fun quick(
        kind: LockscreenNowBar.CardKind = timer,
        pkg: String = "com.android.deskclock",
        category: String? = null,
        labels: List<String>,
        incoming: Boolean = false,
    ) = LockscreenNowBar.selectQuickAction(kind, pkg, category, labels, incoming)

    @Test fun quickActionTimerPauseAndResumeMatching() {
        val pause = quick(labels = listOf(" 暂停 ", "完成"))!!
        assertEquals(0, pause.buttonIndex)
        assertEquals(LockscreenNowBar.QuickActionIcon.PAUSE, pause.icon)
        assertFalse(pause.longPress)
        assertEquals(" 暂停 ", pause.label)

        // 继续 / 恢复 / 开始 都可作恢复，且整串/前缀都认
        for (label in listOf("继续", "恢复", "开始", "Resume", "开始计时")) {
            val r = quick(labels = listOf(label))!!
            assertEquals(LockscreenNowBar.QuickActionIcon.RESUME, r.icon, label)
            assertFalse(r.longPress)
        }
        // 同时有暂停和开始时选暂停
        val both = quick(labels = listOf("开始", "暂停"))!!
        assertEquals(LockscreenNowBar.QuickActionIcon.PAUSE, both.icon)
        assertEquals(1, both.buttonIndex)
        // 整串相等优先于关键词开头
        val exact = quick(labels = listOf("暂停一下", "暂停"))!!
        assertEquals(1, exact.buttonIndex)
        // 不做任意位置包含匹配
        assertNull(quick(labels = listOf("这是一个暂停演示", "关闭")))
    }

    @Test fun quickActionScreenRecorderStopIsLongPress() {
        for (label in listOf("停止", "结束", "完成", "结束录制")) {
            val sel = quick(kind = timer, pkg = "com.miui.screenrecorder", labels = listOf(label))!!
            assertEquals(LockscreenNowBar.QuickActionIcon.STOP, sel.icon, label)
            assertTrue(sel.longPress)
        }
        // 录屏同时有结束和完成时，整串相等优先（同为精确取靠前按钮）
        val sel = quick(pkg = "com.miui.screenrecorder", labels = listOf("完成", "结束"))!!
        assertEquals(0, sel.buttonIndex)
    }

    @Test fun quickActionAlarmSnoozeClickAndDismissOnlyHasNoButton() {
        val snooze = quick(pkg = "com.android.deskclock", category = "alarm", labels = listOf("关闭", "稍后提醒"))!!
        assertEquals(1, snooze.buttonIndex)
        assertEquals(LockscreenNowBar.QuickActionIcon.SNOOZE, snooze.icon)
        assertFalse(snooze.longPress)
        for (label in listOf("再响", "小睡", "延后", "Snooze")) {
            assertEquals(
                LockscreenNowBar.QuickActionIcon.SNOOZE,
                quick(pkg = "com.android.deskclock", category = "alarm", labels = listOf(label))!!.icon,
                label,
            )
        }
        // 只有关闭时不放按钮
        assertNull(quick(pkg = "com.android.deskclock", category = "alarm", labels = listOf("关闭")))
    }

    @Test fun quickActionCallHangUpLongPressAndIncomingSuppressed() {
        val hang = quick(kind = live, pkg = "com.android.phone", category = "call", labels = listOf("挂断", "静音"))!!
        assertEquals(0, hang.buttonIndex)
        assertEquals(LockscreenNowBar.QuickActionIcon.HANG_UP, hang.icon)
        assertTrue(hang.longPress)
        for (label in listOf("结束通话", "Hang up", "End call")) {
            val sel = quick(kind = live, category = "call", labels = listOf(label))!!
            assertEquals(LockscreenNowBar.QuickActionIcon.HANG_UP, sel.icon, label)
            assertTrue(sel.longPress)
        }
        // 有接听按钮的来电不放按钮
        assertNull(
            quick(
                kind = live,
                category = "call",
                labels = listOf("接听", "拒绝", "挂断"),
            ),
        )
        // CallStyle 类型为来电也不放按钮
        assertNull(
            quick(
                kind = live,
                category = "call",
                labels = listOf("挂断"),
                incoming = true,
            ),
        )
    }

    @Test fun quickActionOtherActivitiesHaveNoButton() {
        // 导航、运动、其他超级岛、媒体、普通通知都不放快捷按钮
        assertNull(quick(kind = live, category = "navigation", labels = listOf("结束导航")))
        assertNull(quick(kind = live, category = "workout", labels = listOf("暂停", "结束")))
        assertNull(quick(kind = live, category = null, labels = listOf("暂停", "挂断")))
        assertNull(quick(kind = media, pkg = "com.example.music", labels = listOf("暂停")))
        assertNull(quick(kind = notif, pkg = "com.example.chat", labels = listOf("暂停")))
        // 没匹配上就不显示按钮
        assertNull(quick(labels = listOf("清除")))
    }

    // ── 窄主岛宽度判定 ────────────────────────────────────────────────

    @Test fun narrowPillHidesTitleAndCompactsMediaControls() {
        val d = 3.25f
        // 112dp 主岛：图标 26dp + 间距 9dp、时间约 36dp、快捷按钮 28dp、左右内边距 18dp、右槽起点 6dp
        val narrow = LockscreenNowBar.solvePillContent(
            pillWidthPx = 112f * d,
            density = d,
            hasIcon = true,
            iconWidthPx = 26f * d,
            iconEndMarginPx = 9f * d,
            padLeftPx = 8f * d,
            padRightPx = 10f * d,
            hasTime = true,
            timeWidthPx = 36f * d,
            hasQuickAction = true,
            quickActionWidthPx = 28f * d,
            hasStackCount = false,
            stackCountWidthPx = 0f,
            stackCountMarginPx = 0f,
            isMedia = false,
            mediaFullWidthPx = 84f * d,
            mediaCompactWidthPx = 32f * d,
            rightSlotMarginStartPx = 6f * d,
        )
        assertFalse(narrow.showTitle, "标题列可用宽度小于 48dp 时应整列隐藏")
        assertTrue(narrow.showQuickAction, "快捷按钮优先级高于标题，必须保留")
        assertTrue(narrow.evenlyDistribute)
        assertFalse(narrow.showStackCount)

        // 112dp 媒体卡：上一首 + 播放/暂停 + 下一首（84dp）放不下，只留播放/暂停
        val narrowMedia = LockscreenNowBar.solvePillContent(
            pillWidthPx = 112f * d,
            density = d,
            hasIcon = true,
            iconWidthPx = 26f * d,
            iconEndMarginPx = 9f * d,
            padLeftPx = 8f * d,
            padRightPx = 10f * d,
            hasTime = false,
            timeWidthPx = 0f,
            hasQuickAction = false,
            quickActionWidthPx = 0f,
            hasStackCount = false,
            stackCountWidthPx = 0f,
            stackCountMarginPx = 0f,
            isMedia = true,
            mediaFullWidthPx = 84f * d,
            mediaCompactWidthPx = 32f * d,
            rightSlotMarginStartPx = 6f * d,
        )
        assertTrue(narrowMedia.compactMediaControls, "112dp 主岛放不下上一首/播放/下一首，应退化成只留播放/暂停")
        assertFalse(narrowMedia.showTitle)

        // 140dp 主岛：完整媒体控制放得下，只是标题让位隐藏，不应误砍成只留播放/暂停
        val midMedia = LockscreenNowBar.solvePillContent(
            pillWidthPx = 140f * d,
            density = d,
            hasIcon = true,
            iconWidthPx = 26f * d,
            iconEndMarginPx = 9f * d,
            padLeftPx = 8f * d,
            padRightPx = 10f * d,
            hasTime = false,
            timeWidthPx = 0f,
            hasQuickAction = false,
            quickActionWidthPx = 0f,
            hasStackCount = false,
            stackCountWidthPx = 0f,
            stackCountMarginPx = 0f,
            isMedia = true,
            mediaFullWidthPx = 84f * d,
            mediaCompactWidthPx = 32f * d,
            rightSlotMarginStartPx = 6f * d,
        )
        assertFalse(midMedia.compactMediaControls)
        assertFalse(midMedia.showTitle)
    }

    @Test fun widePillShowsTitleAndFullMediaControls() {
        val d = 3.25f
        val wide = LockscreenNowBar.solvePillContent(
            pillWidthPx = 240f * d,
            density = d,
            hasIcon = true,
            iconWidthPx = 32f * d,
            iconEndMarginPx = 9f * d,
            padLeftPx = 10f * d,
            padRightPx = 10f * d,
            hasTime = false,
            timeWidthPx = 0f,
            hasQuickAction = false,
            quickActionWidthPx = 0f,
            hasStackCount = true,
            stackCountWidthPx = 30f * d,
            stackCountMarginPx = 5f * d,
            isMedia = true,
            mediaFullWidthPx = 84f * d,
            mediaCompactWidthPx = 32f * d,
            rightSlotMarginStartPx = 6f * d,
        )
        assertTrue(wide.showTitle)
        assertFalse(wide.compactMediaControls)
        assertTrue(wide.showStackCount)
        assertFalse(wide.evenlyDistribute)

        // 刚好够 48dp 标题 + 按钮时不隐藏标题；再窄 1px 才隐藏
        fun at(pillDp: Float) = LockscreenNowBar.solvePillContent(
            pillWidthPx = pillDp * d,
            density = d,
            hasIcon = true,
            iconWidthPx = 20f * d,
            iconEndMarginPx = 4f * d,
            padLeftPx = 4f * d,
            padRightPx = 4f * d,
            hasTime = false,
            timeWidthPx = 0f,
            hasQuickAction = true,
            quickActionWidthPx = 28f * d,
            hasStackCount = false,
            stackCountWidthPx = 0f,
            stackCountMarginPx = 0f,
            isMedia = false,
            mediaFullWidthPx = 0f,
            mediaCompactWidthPx = 0f,
            rightSlotMarginStartPx = 0f,
        )
        // 左右内边距 4+4 + 图标 20+4 + 按钮 28 + 标题 48 = 108dp
        assertTrue(at(108f).showTitle)
        assertFalse(at(107f).showTitle)
        assertTrue(at(107f).evenlyDistribute)
    }
}
