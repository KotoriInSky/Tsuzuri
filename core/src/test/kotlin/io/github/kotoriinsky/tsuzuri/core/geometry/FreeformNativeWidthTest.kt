package io.github.kotoriinsky.tsuzuri.core.geometry

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class FreeformNativeWidthTest {

    @Test
    fun `MIUI default window narrows to screen width and keeps aspect`() {
        // 真机 2026-12-08 Xiaomi 17 Pro：小窗 bounds 1394×2409，屏宽 1220 → App 看到 sw429dp
        val fit = assertNotNull(FreeformNativeWidth.fit(width = 1394f, height = 2409f, displayShortSide = 1220))
        assertEquals(1220f, fit.width)
        assertEquals(2409f * 1220f / 1394f, fit.height, 0.01f)
        assertEquals(1394f / 1220f, fit.scaleFactor, 1e-5f)
    }

    @Test
    fun `visual size on screen stays the same`() {
        val fit = assertNotNull(FreeformNativeWidth.fit(1394f, 2409f, 1220))
        val miuiScale = 0.7f
        val newScale = miuiScale * fit.scaleFactor
        assertEquals(1394f * miuiScale, fit.width * newScale, 0.01f)
        assertEquals(2409f * miuiScale, fit.height * newScale, 0.01f)
    }

    @Test
    fun `already screen width is left alone`() {
        assertNull(FreeformNativeWidth.fit(1220f, 2656f, 1220))
        assertNull(FreeformNativeWidth.fit(1220.4f, 2656f, 1220))
    }

    @Test
    fun `narrower than screen also maps to screen width`() {
        // 与全屏同宽是目标本身；窄了同样会让 App 换成另一套排版
        val fit = assertNotNull(FreeformNativeWidth.fit(1000f, 2000f, 1220))
        assertEquals(1220f, fit.width)
        assertEquals(2440f, fit.height, 0.01f)
        assertEquals(1000f / 1220f, fit.scaleFactor, 1e-5f)
    }

    @Test
    fun `degenerate input is rejected`() {
        assertNull(FreeformNativeWidth.fit(0f, 2409f, 1220))
        assertNull(FreeformNativeWidth.fit(1394f, 0f, 1220))
        assertNull(FreeformNativeWidth.fit(1394f, 2409f, 0))
        assertNull(FreeformNativeWidth.fit(Float.NaN, 2409f, 1220))
    }
}
