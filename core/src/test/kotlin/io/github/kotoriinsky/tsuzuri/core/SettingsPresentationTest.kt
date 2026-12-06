package io.github.kotoriinsky.tsuzuri.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsPresentationTest {
    @Test
    fun unavailableFeaturesStayOutOfSettingsWithoutRemovingBackendContracts() {
        val visible = Catalog.settingsFeatures.map { it.key }
        assertNull(Catalog.find("miui_widget_flag"))
        assertTrue(Catalog.find(Catalog.WIDGET_STYLE) != null)
        assertTrue(Catalog.features.filter { it.group == FeatureGroup.SCREEN_RECOGNITION }.all { it.key in visible })
    }

    /**
     * 指纹快捷（`agg_payment`）升级为自定义长按指纹快捷环后重新上架，归入「手势与小窗」。
     */
    @Test
    fun fingerprintQuickOpenIsListedInGestureGroupWithSlotCap() {
        val spec = Catalog.require(Catalog.AGG_PAYMENT)
        assertTrue(spec.key in Catalog.settingsFeatures.map { it.key })
        assertEquals(FeatureGroup.GESTURE, spec.group)
        assertEquals(FeaturePreview.FINGERPRINT_QUICK, spec.presentation.preview)
        val list = spec.prefs.filterIsInstance<PrefSpec.OrderedList>().single()
        assertEquals(FingerprintQuickOpen.MAX_SLOTS, list.maxCount)
    }

    /**
     * 负一屏与桌面小部件入口放在杂项，miuiWidget 注入仍然下架。
     */
    @Test
    fun widgetEntriesAreVisibleInMiscellaneous() {
        for (key in listOf(
            Catalog.PA_WIDGET_ADMISSION,
            Catalog.PA_WIDGET_PICKER_INJECT,
            Catalog.WIDGET_STYLE,
            Catalog.DESKTOP_WIDGET_STYLE,
            Catalog.DESKTOP_WIDGET_DRAG_PA,
            Catalog.DESKTOP_WIDGET_STACK,
        )) {
            assertTrue(Catalog.settingsFeatures.any { it.key == key && it.group == FeatureGroup.APPS }, key)
        }
        assertTrue(Catalog.settingsFeatures.none { it.group == FeatureGroup.NEGATIVE_SCREEN })
    }

    /**
     * 首页四组（2026-10-26 分享排序让「应用」组重新出现）：
     * 手势与小窗 / 识屏 / 复制 / 杂项，顺序即展示顺序。
     * 断言到每个键，防止有人改 group 时把某个功能悄悄挪进隐藏组或空组。
     */
    @Test
    fun homeListsExactlyFourGroupsInOrder() {
        val grouped = Catalog.settingsFeatures.groupBy { it.group }
        assertEquals(
            listOf(FeatureGroup.GESTURE, FeatureGroup.SCREEN_RECOGNITION, FeatureGroup.CLIPBOARD, FeatureGroup.APPS),
            FeatureGroup.entries.filter { it in grouped },
        )
        assertEquals(
            setOf(
                Catalog.CORNER_SMALL_WINDOW,
                Catalog.SIDE_INDEX,
                Catalog.MULTI_FREEFORM,
                Catalog.FREEFORM_ENHANCE,
                Catalog.BACK_TAP,
                Catalog.FLIP_SILENT,
                Catalog.AGG_PAYMENT,
            ),
            grouped.getValue(FeatureGroup.GESTURE).map { it.key }.toSet(),
        )
        assertEquals(
            // 取码上岛 2026-11-30 从识屏移来：码主动挂到岛上，与复制直达同为首页单列一行
            setOf(
                Catalog.PASSCODE_ISLAND, Catalog.PICKUP_ISLAND, Catalog.SUGGESTION_CAPSULE,
                Catalog.CONTEXT_INSTALL, Catalog.CONTEXT_MUSIC, Catalog.CONTEXT_SCREEN_ON,
                Catalog.CONTEXT_BG_MUTE, Catalog.LIVE_UPDATES_ISLAND, Catalog.OTP_ISLAND,
                Catalog.TRANSIT_ISLAND,
            ),
            grouped.getValue(FeatureGroup.CLIPBOARD).map { it.key }.toSet(),
        )
        assertEquals(
            setOf(Catalog.SHARE_ORDER, Catalog.TEXT_TOOLBAR, Catalog.CLEAN_STATUSBAR, Catalog.STATUSBAR_ICONS, Catalog.BATTERY_STYLE,
                Catalog.LOCKSCREEN_NOWBAR, Catalog.LOCKSCREEN_TWEAKS,
                Catalog.VPN_HOTSPOT,
                Catalog.PA_WIDGET_ADMISSION, Catalog.PA_WIDGET_PICKER_INJECT, Catalog.WIDGET_STYLE,
                Catalog.DESKTOP_WIDGET_STYLE, Catalog.DESKTOP_WIDGET_DRAG_PA, Catalog.DESKTOP_WIDGET_STACK),
            grouped.getValue(FeatureGroup.APPS).map { it.key }.toSet(),
        )
    }

    @Test
    fun sideIndexDeclaresPreviewAndIconToolsOnTheirParameterPages() {
        val spec = Catalog.require(Catalog.SIDE_INDEX)
        // side_feedback 没了：唯一一项「振动」并入触发
        assertEquals(setOf("side_trigger", "side_panel", "side_material"), spec.presentation.previewGroups)
        assertEquals("side_panel", spec.presentation.iconToolsGroup)
        assertTrue(spec.presentation.previewGroups.all { id -> spec.prefGroups().any { it.id == id } })
    }

    @Test
    fun fingerprintQuickLaunchModeOffersFullscreenAndFreeform() {
        val mode = Catalog.require(Catalog.AGG_PAYMENT).prefs.filterIsInstance<PrefSpec.Choice>().single()
        assertEquals(
            listOf(FingerprintQuickOpen.LAUNCH_FULLSCREEN, FingerprintQuickOpen.LAUNCH_FREEFORM),
            mode.options.map { it.value },
        )
    }
}
