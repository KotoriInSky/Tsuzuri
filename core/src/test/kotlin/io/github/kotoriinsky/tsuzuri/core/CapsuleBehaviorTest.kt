package io.github.kotoriinsky.tsuzuri.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CapsuleBehaviorTest {

    @Test
    fun disabledMasterSwitchKeepsBothTargetsOffAndFallsBackTimeout() {
        val prefs = Prefs(
            MapStore(
                mapOf(
                    Keys.enabled(Catalog.SUGGESTION_CAPSULE) to false,
                    Keys.pref(Catalog.SUGGESTION_CAPSULE, CapsuleBehavior.PREF_TIMEOUT_SECONDS) to 25f,
                ),
            ),
        )
        assertFalse(CapsuleBehavior.isAiTimeoutExitEnabled(prefs))
        assertFalse(CapsuleBehavior.isPortalTimeoutExitEnabled(prefs))
        assertEquals(8_000L, CapsuleBehavior.effectiveAiTimeoutMs(prefs, 8_000L))
        assertEquals(12_000L, CapsuleBehavior.effectivePortalTimeoutMs(prefs, 12_000L))
    }

    @Test
    fun enabledMasterSwitchDefaultsBothTargetsOnAndRespectsSplitToggles() {
        val bothOn = Prefs(
            MapStore(
                mapOf(
                    Keys.enabled(Catalog.SUGGESTION_CAPSULE) to true,
                    Keys.pref(Catalog.SUGGESTION_CAPSULE, CapsuleBehavior.PREF_TIMEOUT_SECONDS) to 18f,
                ),
            ),
        )
        assertTrue(CapsuleBehavior.isAiTimeoutExitEnabled(bothOn))
        assertTrue(CapsuleBehavior.isPortalTimeoutExitEnabled(bothOn))
        assertEquals(18_000L, CapsuleBehavior.effectiveAiTimeoutMs(bothOn, 10_000L))
        assertEquals(18_000L, CapsuleBehavior.effectivePortalTimeoutMs(bothOn, 10_000L))

        val aiOnly = Prefs(
            MapStore(
                mapOf(
                    Keys.enabled(Catalog.SUGGESTION_CAPSULE) to true,
                    Keys.pref(Catalog.SUGGESTION_CAPSULE, CapsuleBehavior.PREF_AI_CAPSULE) to true,
                    Keys.pref(Catalog.SUGGESTION_CAPSULE, CapsuleBehavior.PREF_PORTAL_CAPSULE) to false,
                    Keys.pref(Catalog.SUGGESTION_CAPSULE, CapsuleBehavior.PREF_TIMEOUT_SECONDS) to 20f,
                ),
            ),
        )
        assertTrue(CapsuleBehavior.isAiTimeoutExitEnabled(aiOnly))
        assertFalse(CapsuleBehavior.isPortalTimeoutExitEnabled(aiOnly))
        assertEquals(20_000L, CapsuleBehavior.effectiveAiTimeoutMs(aiOnly, 10_000L))
        assertEquals(7_000L, CapsuleBehavior.effectivePortalTimeoutMs(aiOnly, 7_000L))
    }

    @Test
    fun timeoutClampsBoundsAndHandlesNonFinite() {
        assertEquals(CapsuleBehavior.DEFAULT_TIMEOUT_MS, CapsuleBehavior.timeoutMs(null))
        assertEquals(CapsuleBehavior.DEFAULT_TIMEOUT_MS, CapsuleBehavior.timeoutMs(Float.NaN))
        assertEquals(CapsuleBehavior.DEFAULT_TIMEOUT_MS, CapsuleBehavior.timeoutMs(Float.POSITIVE_INFINITY))
        assertEquals(3_000L, CapsuleBehavior.timeoutMs(0.5f))
        assertEquals(60_000L, CapsuleBehavior.timeoutMs(120f))
        assertEquals(15_000L, CapsuleBehavior.timeoutMs(15f))
    }

    @Test
    fun outsideActionDefaultsToCollapseIconAndHandlesKeepOrInvalid() {
        val empty = Prefs(MapStore(emptyMap()))
        assertEquals(CapsuleBehavior.OUTSIDE_COLLAPSE_ICON, CapsuleBehavior.outsideAction(empty))
        assertTrue(CapsuleBehavior.shouldCollapseOnOutsideTap(empty))

        val keep = Prefs(
            MapStore(
                mapOf(
                    Keys.pref(Catalog.SUGGESTION_CAPSULE, CapsuleBehavior.PREF_OUTSIDE_ACTION) to CapsuleBehavior.OUTSIDE_KEEP,
                ),
            ),
        )
        assertEquals(CapsuleBehavior.OUTSIDE_KEEP, CapsuleBehavior.outsideAction(keep))
        assertFalse(CapsuleBehavior.shouldCollapseOnOutsideTap(keep))

        val invalid = Prefs(
            MapStore(
                mapOf(
                    Keys.pref(Catalog.SUGGESTION_CAPSULE, CapsuleBehavior.PREF_OUTSIDE_ACTION) to "unknown_value",
                ),
            ),
        )
        assertEquals(CapsuleBehavior.OUTSIDE_COLLAPSE_ICON, CapsuleBehavior.outsideAction(invalid))
        assertTrue(CapsuleBehavior.shouldCollapseOnOutsideTap(invalid))
    }

    @Test
    fun enablingPortalCapsuleCapabilityFromOffDoesNotEnableUnrelatedLookChildren() {
        val empty = Prefs(MapStore(emptyMap()))
        val writes = CapsuleBehavior.enablePortalCapabilityWrites(empty, "capsule")
        assertEquals(true, writes[Keys.enabled(Catalog.RECOGNITION_LOOK)])
        assertEquals(true, writes[Keys.pref(Catalog.RECOGNITION_LOOK, "capsule")])
        assertEquals(false, writes[Keys.pref(Catalog.RECOGNITION_LOOK, "full_bleed")])
        assertEquals(false, writes[Keys.pref(Catalog.RECOGNITION_LOOK, "horizontal")])
        assertEquals(false, writes[Keys.pref(Catalog.RECOGNITION_LOOK, "compact")])

        val hideWrites = CapsuleBehavior.enablePortalCapabilityWrites(empty, "hide_commerce")
        assertEquals(true, hideWrites[Keys.enabled(Catalog.RECOGNITION_LOOK)])
        assertEquals(true, hideWrites[Keys.pref(Catalog.RECOGNITION_LOOK, "hide_commerce")])
        assertEquals(false, hideWrites[Keys.pref(Catalog.RECOGNITION_LOOK, "capsule")])
        assertEquals(false, hideWrites[Keys.pref(Catalog.RECOGNITION_LOOK, "full_bleed")])

        val applied = Prefs(MapStore(hideWrites))
        assertEquals(1, CapsuleBehavior.portalHideCount(applied))
        assertFalse(ContentCapabilities.enabledButEmpty(applied, Catalog.RECOGNITION_LOOK))
    }

    @Test
    fun portalPickPreemptionOnlyFiresWhenWaitingSlotIsOccupied() {
        assertTrue(
            CapsuleBehavior.shouldPreemptPortalPick(
                portalTimeoutEnabled = true,
                isTaskFinished = false,
                isMainFloatShowing = false,
                isKeyboardShowing = false,
                isControlEvent = false,
                hasPickPayload = true,
            ),
        )
        // 开关关闭：保持原生
        assertFalse(
            CapsuleBehavior.shouldPreemptPortalPick(
                portalTimeoutEnabled = false,
                isTaskFinished = false,
                isMainFloatShowing = false,
                isKeyboardShowing = false,
                isControlEvent = false,
                hasPickPayload = true,
            ),
        )
        // 已无占用任务：无需洗槽
        assertFalse(
            CapsuleBehavior.shouldPreemptPortalPick(
                portalTimeoutEnabled = true,
                isTaskFinished = true,
                isMainFloatShowing = false,
                isKeyboardShowing = false,
                isControlEvent = false,
                hasPickPayload = true,
            ),
        )
        // 大卡片已经展开：绝不误洗
        assertFalse(
            CapsuleBehavior.shouldPreemptPortalPick(
                portalTimeoutEnabled = true,
                isTaskFinished = false,
                isMainFloatShowing = true,
                isKeyboardShowing = false,
                isControlEvent = false,
                hasPickPayload = true,
            ),
        )
        // 控制事件（back/move）或无识别载荷或键盘显示：不洗槽
        assertFalse(
            CapsuleBehavior.shouldPreemptPortalPick(
                portalTimeoutEnabled = true,
                isTaskFinished = false,
                isMainFloatShowing = false,
                isKeyboardShowing = false,
                isControlEvent = true,
                hasPickPayload = true,
            ),
        )
        assertFalse(
            CapsuleBehavior.shouldPreemptPortalPick(
                portalTimeoutEnabled = true,
                isTaskFinished = false,
                isMainFloatShowing = false,
                isKeyboardShowing = false,
                isControlEvent = false,
                hasPickPayload = false,
            ),
        )
        assertFalse(
            CapsuleBehavior.shouldPreemptPortalPick(
                portalTimeoutEnabled = true,
                isTaskFinished = false,
                isMainFloatShowing = false,
                isKeyboardShowing = true,
                isControlEvent = false,
                hasPickPayload = true,
            ),
        )
    }

    @Test
    fun portalClipboardPreemptionRespectsMainFloatAndToggle() {
        assertTrue(
            CapsuleBehavior.shouldPreemptPortalClipboard(
                portalTimeoutEnabled = true,
                isTaskFinished = false,
                isClipboardShowing = false,
                isMainFloatShowing = false,
            ),
        )
        assertTrue(
            CapsuleBehavior.shouldPreemptPortalClipboard(
                portalTimeoutEnabled = true,
                isTaskFinished = true,
                isClipboardShowing = true,
                isMainFloatShowing = false,
            ),
        )
        assertFalse(
            CapsuleBehavior.shouldPreemptPortalClipboard(
                portalTimeoutEnabled = true,
                isTaskFinished = false,
                isClipboardShowing = true,
                isMainFloatShowing = true,
            ),
        )
        assertFalse(
            CapsuleBehavior.shouldPreemptPortalClipboard(
                portalTimeoutEnabled = false,
                isTaskFinished = false,
                isClipboardShowing = true,
                isMainFloatShowing = false,
            ),
        )
    }

    @Test
    fun screenOnCapsuleIgnoresOutsideTouchesRightAfterShown() {
        val id = "${ContextSuggestion.CUE_PREFIX}${ContextSuggestion.SCREEN_ON}.abc"
        assertFalse(CapsuleBehavior.canCollapseOnOutsideTap(id, 0L))
        assertFalse(CapsuleBehavior.canCollapseOnOutsideTap(id, CapsuleBehavior.SCREEN_ON_COLLAPSE_GRACE_MS - 1))
        assertTrue(CapsuleBehavior.canCollapseOnOutsideTap(id, CapsuleBehavior.SCREEN_ON_COLLAPSE_GRACE_MS))
    }

    @Test
    fun otherCapsulesKeepCollapsingImmediately() {
        val music = "${ContextSuggestion.CUE_PREFIX}${ContextSuggestion.MUSIC}.abc"
        assertTrue(CapsuleBehavior.canCollapseOnOutsideTap(music, 0L))
        assertTrue(CapsuleBehavior.canCollapseOnOutsideTap("native-cue", 0L))
        assertTrue(CapsuleBehavior.canCollapseOnOutsideTap(null, 0L))
    }
}
