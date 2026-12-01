package io.github.kotoriinsky.tsuzuri.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VpnHotspotTest {

    @Test
    fun shouldUseVpnUpstreamRequiresBothFeatureAndGlobalSetting() {
        assertFalse(VpnHotspot.shouldUseVpnUpstream(featureEnabled = false, settingValue = 0))
        assertFalse(VpnHotspot.shouldUseVpnUpstream(featureEnabled = false, settingValue = 1))
        assertFalse(VpnHotspot.shouldUseVpnUpstream(featureEnabled = true, settingValue = 0))
        assertTrue(VpnHotspot.shouldUseVpnUpstream(featureEnabled = true, settingValue = 1))
    }

    @Test
    fun supportsTetheringProcessMatchesBothProcessAndPackage() {
        assertTrue(VpnHotspot.supportsTetheringProcess("com.android.networkstack.process"))
        assertTrue(VpnHotspot.supportsTetheringProcess("com.android.networkstack.tethering"))
        assertFalse(VpnHotspot.supportsTetheringProcess("com.android.systemui"))
    }

    @Test
    fun fallbackVpnInterfaceNameOnlyAppliesToVpnWithValidName() {
        assertNull(VpnHotspot.fallbackVpnInterfaceName(isVpn = false, linkInterfaceName = "tun0"))
        assertNull(VpnHotspot.fallbackVpnInterfaceName(isVpn = true, linkInterfaceName = null))
        assertNull(VpnHotspot.fallbackVpnInterfaceName(isVpn = true, linkInterfaceName = "  "))
        assertEquals("tun0", VpnHotspot.fallbackVpnInterfaceName(isVpn = true, linkInterfaceName = "tun0"))
    }

    @Test
    fun catalogDeclaresVpnHotspotInMiscWithSettingsAndTetheringScopes() {
        val spec = Catalog.require(Catalog.VPN_HOTSPOT)
        assertEquals(FeatureGroup.APPS, spec.group)
        assertEquals(
            listOf(ScopeTarget.SETTINGS, ScopeTarget.NETWORK_STACK_TETHERING),
            spec.scope,
        )
        assertTrue(spec.prefs.isEmpty())
    }
}
