package io.github.kotoriinsky.tsuzuri.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FreeformEnhanceTest {

    @Test fun defaultsMatchTempOnlyAndMiniGestures() {
        val cfg = FreeformEnhance.from(Prefs(null))
        assertTrue(cfg.ephemeralRecents)
        assertEquals(FreeformEnhance.SCOPE_TEMP_ONLY, cfg.ephemeralScope)
        assertTrue(cfg.miniLongPressMenu)
        assertTrue(cfg.miniDoubleTapSwap)
        assertTrue(cfg.swapToMini)
        assertTrue(cfg.needsMiniHooks)
    }

    @Test fun tempOnlyScopeKeepsPreExistingTasksAndRemovesTemporaryOnes() {
        val cfg = FreeformEnhance.from(Prefs(null))
        assertTrue(FreeformEnhance.shouldRemoveOnClose(cfg, "com.example.calc", wasInRecentsBefore = false))
        assertFalse(FreeformEnhance.shouldRemoveOnClose(cfg, "com.tencent.mm", wasInRecentsBefore = true))
    }

    @Test fun allScopeRemovesEvenPreExistingTasksExceptProtectedPackages() {
        val cfg = FreeformEnhance.from(Prefs(null)).copy(ephemeralScope = FreeformEnhance.SCOPE_ALL)
        assertTrue(FreeformEnhance.shouldRemoveOnClose(cfg, "com.tencent.mm", wasInRecentsBefore = true))
        assertFalse(FreeformEnhance.shouldRemoveOnClose(cfg, "com.android.systemui", wasInRecentsBefore = false))
        assertFalse(FreeformEnhance.shouldRemoveOnClose(cfg, "com.miui.home", wasInRecentsBefore = false))
    }

    @Test fun disabledEphemeralNeverRemoves() {
        val cfg = FreeformEnhance.from(Prefs(null)).copy(ephemeralRecents = false)
        assertFalse(FreeformEnhance.shouldRemoveOnClose(cfg, "com.example.calc", wasInRecentsBefore = false))
    }

    @Test fun needsMiniHooksReflectsBothMiniSwitches() {
        val off = FreeformEnhance.from(Prefs(null)).copy(
            miniLongPressMenu = false,
            miniDoubleTapSwap = false,
        )
        assertFalse(off.needsMiniHooks)
        assertTrue(off.copy(miniLongPressMenu = true).needsMiniHooks)
        assertTrue(off.copy(miniDoubleTapSwap = true).needsMiniHooks)
    }

    @Test fun enlargedMiniScaleGrowsAndRespectsPortraitAndLandscapeCaps() {
        // 典型竖屏小窗：raw=1080x2200, movable=1020x2100, mini=0.30, normal=0.72
        val port = FreeformEnhance.computeEnlargedMiniScale(
            baseScale = 0.30f,
            rawWidth = 1080,
            rawHeight = 2200,
            movableWidth = 1020,
            movableHeight = 2100,
            restoreScale = 0.72f,
            isLandscape = false,
        )
        assertTrue(port > 0.30f * 1.30f && port <= 0.30f * 1.38f + 0.001f)
        assertTrue(port * 1080f <= 1020f * 0.56f + 0.5f)

        // 典型横屏视频小窗：raw=2200x1080, movable=1020x2100, mini=0.28, normal=0.45
        val land = FreeformEnhance.computeEnlargedMiniScale(
            baseScale = 0.28f,
            rawWidth = 2200,
            rawHeight = 1080,
            movableWidth = 1020,
            movableHeight = 2100,
            restoreScale = 0.45f,
            isLandscape = true,
        )
        assertTrue(land > 0.28f * 1.35f)
        assertTrue(land * 2200f <= 1020f * 0.88f + 0.5f)
        assertTrue(land <= 0.45f * 0.92f + 0.001f)

        // 若已经紧贴普通小窗，则不再放大
        val tight = FreeformEnhance.computeEnlargedMiniScale(
            baseScale = 0.65f,
            rawWidth = 1080,
            rawHeight = 2200,
            movableWidth = 1020,
            movableHeight = 2100,
            restoreScale = 0.70f,
            isLandscape = false,
        )
        assertEquals(0.65f, tight)
    }

    @Test fun jumpDefaultsMatchFlymeAndSafeThirdPartyDefault() {
        val cfg = FreeformEnhance.from(Prefs(null))
        assertTrue(cfg.jumpToSettings)
        assertTrue(cfg.jumpTextSearch)
        assertTrue(cfg.jumpInGame)
        assertTrue(cfg.jumpFromFreeform)
        assertTrue(cfg.jumpShare)
        assertFalse(cfg.jumpToThird)
        assertTrue(cfg.jumpBlocklist.isEmpty())
        assertTrue(cfg.unlockNotifFreeform)
        assertTrue(cfg.followFanPlacement)
        assertTrue(cfg.smoothIslandAnim)
        assertTrue(cfg.needsJumpHooks)
        assertTrue(cfg.needsNotifJumpHooks)
        assertTrue(FreeformEnhance.shouldHideFromRecents(cfg, "com.example.calc", wasInRecentsBefore = false))
        assertFalse(FreeformEnhance.shouldHideFromRecents(cfg, "com.tencent.mm", wasInRecentsBefore = true))
    }

    @Test fun jumpShareOpensChooserAndDirectShareTargetsButSkipsUtilityAndSameApp() {
        val cfg = FreeformEnhance.from(Prefs(null))
        // 从系统分享面板分享给微信
        val fromChooser = FreeformJumpPolicy.decide(
            cfg,
            FreeformJumpPolicy.Request(
                targetPackage = "com.tencent.mm",
                targetClassName = "com.tencent.mm.ui.tools.ShareImgUI",
                action = "android.intent.action.SEND",
                callerPackage = "tv.danmaku.bili",
                sourcePackage = "com.android.intentresolver",
                sourceWindowingMode = FreeformJumpPolicy.WINDOWING_MODE_FULLSCREEN,
                callerIsSystem = true,
            ),
        )
        assertEquals(FreeformJumpPolicy.Decision.OpenFreeform(FreeformJumpPolicy.Reason.SHARE), fromChooser)

        // 多图分享（应用直调）
        val directMulti = FreeformJumpPolicy.decide(
            cfg,
            FreeformJumpPolicy.Request(
                targetPackage = "com.tencent.mobileqq",
                action = "android.intent.action.SEND_MULTIPLE",
                callerPackage = "com.miui.gallery",
                sourcePackage = "com.miui.gallery",
                sourceWindowingMode = FreeformJumpPolicy.WINDOWING_MODE_FULLSCREEN,
                callerIsSystem = true,
            ),
        )
        assertEquals(FreeformJumpPolicy.Decision.OpenFreeform(FreeformJumpPolicy.Reason.SHARE), directMulti)

        // 系统无界面分享动作（小米互传 / 贴背屏）放行
        assertEquals(
            FreeformJumpPolicy.Decision.Pass,
            FreeformJumpPolicy.decide(
                cfg,
                FreeformJumpPolicy.Request(
                    targetPackage = "com.xiaomi.mishare.connectivity",
                    action = "android.intent.action.SEND",
                    callerPackage = "tv.danmaku.bili",
                    sourcePackage = "com.android.intentresolver",
                ),
            ),
        )
        assertEquals(
            FreeformJumpPolicy.Decision.Pass,
            FreeformJumpPolicy.decide(
                cfg,
                FreeformJumpPolicy.Request(
                    targetPackage = "com.xiaomi.subscreencenter",
                    action = "android.intent.action.SEND",
                    callerPackage = "tv.danmaku.bili",
                    sourcePackage = "com.android.intentresolver",
                ),
            ),
        )

        // 分享给来源应用自身放行
        assertEquals(
            FreeformJumpPolicy.Decision.Pass,
            FreeformJumpPolicy.decide(
                cfg,
                FreeformJumpPolicy.Request(
                    targetPackage = "com.tencent.mm",
                    action = "android.intent.action.SEND",
                    callerPackage = "com.tencent.mm",
                    sourcePackage = "com.android.intentresolver",
                ),
            ),
        )

        // 关闭开关或命中排除名单放行
        assertEquals(
            FreeformJumpPolicy.Decision.Pass,
            FreeformJumpPolicy.decide(
                cfg.copy(jumpShare = false),
                FreeformJumpPolicy.Request(
                    targetPackage = "com.tencent.mm",
                    action = "android.intent.action.SEND",
                    callerPackage = "tv.danmaku.bili",
                    sourcePackage = "com.android.intentresolver",
                ),
            ),
        )
        assertEquals(
            FreeformJumpPolicy.Decision.Pass,
            FreeformJumpPolicy.decide(
                cfg.copy(jumpBlocklist = setOf("com.tencent.mm")),
                FreeformJumpPolicy.Request(
                    targetPackage = "com.tencent.mm",
                    action = "android.intent.action.SEND",
                    callerPackage = "tv.danmaku.bili",
                    sourcePackage = "com.android.intentresolver",
                ),
            ),
        )
    }

    @Test fun jumpFromFreeformKeepsCrossAppInFreeformUnlessReturningToUnderFull() {
        val cfg = FreeformEnhance.from(Prefs(null))
        val cross = FreeformJumpPolicy.decide(
            cfg,
            FreeformJumpPolicy.Request(
                targetPackage = "com.taobao.taobao",
                callerPackage = "com.tencent.mm",
                sourcePackage = "com.tencent.mm",
                sourceWindowingMode = FreeformJumpPolicy.WINDOWING_MODE_FREEFORM,
                underFullPackage = "tv.danmaku.bili",
            ),
        )
        assertEquals(FreeformJumpPolicy.Decision.OpenFreeform(FreeformJumpPolicy.Reason.FROM_FREEFORM), cross)

        // 同包跳转交由 HyperOS 原生 + FreeformTrampolinePlacement 处理
        val samePkg = FreeformJumpPolicy.decide(
            cfg,
            FreeformJumpPolicy.Request(
                targetPackage = "com.tencent.mm",
                callerPackage = "com.tencent.mm",
                sourcePackage = "com.tencent.mm",
                sourceWindowingMode = FreeformJumpPolicy.WINDOWING_MODE_FREEFORM,
            ),
        )
        assertEquals(FreeformJumpPolicy.Decision.Pass, samePkg)

        // 回跳底层全屏应用自身时不叠重复小窗
        val backToFull = FreeformJumpPolicy.decide(
            cfg,
            FreeformJumpPolicy.Request(
                targetPackage = "tv.danmaku.bili",
                callerPackage = "com.tencent.mm",
                sourcePackage = "com.tencent.mm",
                sourceWindowingMode = FreeformJumpPolicy.WINDOWING_MODE_FREEFORM,
                underFullPackage = "tv.danmaku.bili",
            ),
        )
        assertEquals(FreeformJumpPolicy.Decision.Pass, backToFull)
    }

    @Test fun jumpToSettingsAndTextSearchFollowFlymeExclusions() {
        val cfg = FreeformEnhance.from(Prefs(null))
        val settingsJump = FreeformJumpPolicy.decide(
            cfg,
            FreeformJumpPolicy.Request(
                targetPackage = "com.android.settings",
                action = "android.settings.APPLICATION_DETAILS_SETTINGS",
                callerPackage = "com.tencent.mm",
                sourcePackage = "com.tencent.mm",
                sourceWindowingMode = FreeformJumpPolicy.WINDOWING_MODE_FULLSCREEN,
                targetIsSystem = true,
            ),
        )
        assertEquals(FreeformJumpPolicy.Decision.OpenFreeform(FreeformJumpPolicy.Reason.TO_SETTINGS), settingsJump)

        val skippedBattery = FreeformJumpPolicy.decide(
            cfg,
            FreeformJumpPolicy.Request(
                targetPackage = "com.android.settings",
                action = "android.settings.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
                callerPackage = "com.tencent.mm",
                sourcePackage = "com.tencent.mm",
                sourceWindowingMode = FreeformJumpPolicy.WINDOWING_MODE_FULLSCREEN,
            ),
        )
        assertEquals(FreeformJumpPolicy.Decision.Pass, skippedBattery)

        val webSearch = FreeformJumpPolicy.decide(
            cfg,
            FreeformJumpPolicy.Request(
                targetPackage = "mark.via.gp",
                action = "android.intent.action.WEB_SEARCH",
                callerPackage = "com.tencent.mm",
                sourcePackage = "com.tencent.mm",
                sourceWindowingMode = FreeformJumpPolicy.WINDOWING_MODE_FULLSCREEN,
            ),
        )
        assertEquals(FreeformJumpPolicy.Decision.OpenFreeform(FreeformJumpPolicy.Reason.TEXT_SEARCH), webSearch)
    }

    @Test fun jumpInGameAndThirdPartyRespectGuardsAndBlocklist() {
        val base = FreeformEnhance.from(Prefs(null))
        val gameLogin = FreeformJumpPolicy.decide(
            base,
            FreeformJumpPolicy.Request(
                targetPackage = "com.tencent.mm",
                targetClassName = "com.tencent.mm.plugin.base.stub.WXEntryActivity",
                callerPackage = "com.tencent.tmgp.sgame",
                sourcePackage = "com.tencent.tmgp.sgame",
                sourceWindowingMode = FreeformJumpPolicy.WINDOWING_MODE_FULLSCREEN,
                isGameCaller = true,
            ),
        )
        assertEquals(FreeformJumpPolicy.Decision.OpenFreeform(FreeformJumpPolicy.Reason.IN_GAME), gameLogin)

        // 默认 jumpToThird=false，普通应用间跳转放行
        val thirdDefault = FreeformJumpPolicy.decide(
            base,
            FreeformJumpPolicy.Request(
                targetPackage = "com.taobao.taobao",
                callerPackage = "com.tencent.mm",
                sourcePackage = "com.tencent.mm",
                sourceWindowingMode = FreeformJumpPolicy.WINDOWING_MODE_FULLSCREEN,
            ),
        )
        assertEquals(FreeformJumpPolicy.Decision.Pass, thirdDefault)

        // 开启 jumpToThird 后命中，但系统选择器与排除名单仍放行
        val thirdOn = base.copy(jumpToThird = true, jumpBlocklist = setOf("com.eg.android.AlipayGphone"))
        assertEquals(
            FreeformJumpPolicy.Decision.OpenFreeform(FreeformJumpPolicy.Reason.TO_THIRD),
            FreeformJumpPolicy.decide(
                thirdOn,
                FreeformJumpPolicy.Request(
                    targetPackage = "com.taobao.taobao",
                    callerPackage = "com.tencent.mm",
                    sourcePackage = "com.tencent.mm",
                    sourceWindowingMode = FreeformJumpPolicy.WINDOWING_MODE_FULLSCREEN,
                ),
            ),
        )
        assertEquals(
            FreeformJumpPolicy.Decision.Pass,
            FreeformJumpPolicy.decide(
                thirdOn,
                FreeformJumpPolicy.Request(
                    targetPackage = "com.eg.android.AlipayGphone",
                    callerPackage = "com.tencent.mm",
                    sourcePackage = "com.tencent.mm",
                    sourceWindowingMode = FreeformJumpPolicy.WINDOWING_MODE_FULLSCREEN,
                ),
            ),
        )
        assertEquals(
            FreeformJumpPolicy.Decision.Pass,
            FreeformJumpPolicy.decide(
                thirdOn,
                FreeformJumpPolicy.Request(
                    targetPackage = "com.taobao.taobao",
                    targetClassName = "com.android.internal.app.ResolverActivity",
                    callerPackage = "com.tencent.mm",
                    sourcePackage = "com.tencent.mm",
                    sourceWindowingMode = FreeformJumpPolicy.WINDOWING_MODE_FULLSCREEN,
                ),
            ),
        )
        assertEquals(
            FreeformJumpPolicy.Decision.Pass,
            FreeformJumpPolicy.decide(
                thirdOn,
                FreeformJumpPolicy.Request(
                    targetPackage = "com.taobao.taobao",
                    callerPackage = "com.miui.home",
                    sourceIsHome = true,
                    callerIsLauncher = true,
                ),
            ),
        )
    }

    @Test fun launcherTrampolineChainPassesWithoutFreeform() {
        val thirdOn = FreeformEnhance.from(Prefs(null)).copy(jumpToThird = true)
        assertTrue(FreeformJumpPolicy.isLauncherTrampoline(200L, sourceFinishing = false, sourceTransparent = false))
        assertTrue(FreeformJumpPolicy.isLauncherTrampoline(2200L, sourceFinishing = true, sourceTransparent = false))
        assertTrue(FreeformJumpPolicy.isLauncherTrampoline(2200L, sourceFinishing = false, sourceTransparent = true))
        assertFalse(FreeformJumpPolicy.isLauncherTrampoline(2200L, sourceFinishing = false, sourceTransparent = false))
        assertFalse(FreeformJumpPolicy.isLauncherTrampoline(4000L, sourceFinishing = true, sourceTransparent = true))
        assertFalse(FreeformJumpPolicy.isLauncherTrampoline(-1L, sourceFinishing = true, sourceTransparent = true))

        // Gemini 壳从桌面冷启后链式拉起 Google 宿主：放行全屏，不进小窗
        assertEquals(
            FreeformJumpPolicy.Decision.Pass,
            FreeformJumpPolicy.decide(
                thirdOn,
                FreeformJumpPolicy.Request(
                    targetPackage = "com.google.android.googlequicksearchbox",
                    callerPackage = "com.google.android.apps.bard",
                    sourcePackage = "com.google.android.apps.bard",
                    sourceWindowingMode = FreeformJumpPolicy.WINDOWING_MODE_FULLSCREEN,
                    sourceIsLauncherTrampoline = true,
                ),
            ),
        )
    }
}
