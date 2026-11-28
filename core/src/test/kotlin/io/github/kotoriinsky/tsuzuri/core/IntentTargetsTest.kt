package io.github.kotoriinsky.tsuzuri.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IntentTargetsTest {

    @Test
    fun roundTripsStoredIntentWithHostAndLabel() {
        val rawUri = "intent:#Intent;action=android.settings.WIFI_SETTINGS;end"
        val encoded = IntentTargets.stored("com.android.settings", "WLAN", rawUri)
        assertNotNull(encoded)
        assertTrue(IntentTargets.isIntent(encoded))
        assertNull(IntentTargets.check(encoded))
        assertEquals("com.android.settings", IntentTargets.packageOf(encoded))
        assertEquals("WLAN", IntentTargets.labelOf(encoded))
        assertEquals(rawUri, IntentTargets.intentUriOf(encoded))
        assertEquals("WLAN", IntentTargets.fallbackLabel(encoded))

        val item = ShortcutEntries.parse(encoded)
        assertEquals(ShortcutEntries.Kind.INTENT, item.kind)
        assertEquals("com.android.settings", item.pkg)
        assertEquals(rawUri, item.linkUri)
    }

    @Test
    fun parsesBareIntentUriAndExtractsComponentPackage() {
        val bare = "intent:#Intent;component=com.netease.cloudmusic/.loading.activity.IdentifyShortcutActivity;end"
        assertTrue(IntentTargets.isIntent(bare))
        assertNull(IntentTargets.check(bare))
        assertEquals("com.netease.cloudmusic", IntentTargets.packageOf(bare))
        assertEquals("IdentifyShortcutActivity", IntentTargets.fallbackLabel(bare))
        assertFalse(LinkTargets.isLink(bare))
        assertEquals(ShortcutEntries.Kind.INTENT, ShortcutEntries.parse(bare).kind)
    }

    @Test
    fun rejectsUnsafeSchemesAndMalformedInputs() {
        val fileIntent = "intent://a/b#Intent;scheme=file;end"
        assertEquals(IntentTargets.Rejection.UNSAFE_SCHEME, IntentTargets.check(fileIntent))
        assertNull(IntentTargets.stored("com.example.app", "坏项", fileIntent))

        assertEquals(IntentTargets.Rejection.BAD_FORMAT, IntentTargets.check("intent:weixin://scanqrcode"))
        assertEquals(IntentTargets.Rejection.CONTROL_CHAR, IntentTargets.check("intent:#Intent;action=a\nb;end"))
        assertFalse(IntentTargets.isIntent("com.tencent.mm"))
        assertFalse(IntentTargets.isIntent("link:weixin://scanqrcode"))
    }

    @Test
    fun sanitizesPipeAndNewlineInLabel() {
        val rawUri = "intent:#Intent;action=com.example.ACTION;end"
        val encoded = IntentTargets.stored("com.example.app", "测试|换行\n名", rawUri)
        assertNotNull(encoded)
        assertEquals("测试 换行 名", IntentTargets.labelOf(encoded))
        assertEquals(rawUri, IntentTargets.intentUriOf(encoded))
    }
}
