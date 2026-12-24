package io.github.kotoriinsky.tsuzuri.core

import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NowBarIconPlateTest {

    private val side = 96

    private fun image(color: Int, inside: (Float, Float) -> Boolean): IntArray = IntArray(side * side) { i ->
        val x = i % side + 0.5f
        val y = i / side + 0.5f
        if (inside(x, y)) color else 0
    }

    private fun disc(x: Float, y: Float, cx: Float, cy: Float, r: Float) = hypot(x - cx, y - cy) <= r

    private fun plan(color: Int, inside: (Float, Float) -> Boolean) =
        NowBarIconPlate.plan(image(color, inside), side, side)

    @Test fun fullIconsKeepTheirOwnShape() {
        val blue = 0xFF1677FF.toInt()
        assertNull(plan(blue) { _, _ -> true }, "满铺方图")
        assertNull(plan(blue) { x, y -> disc(x, y, 48f, 48f, 48f) }, "圆形徽标")
        assertNull(plan(blue) { x, y -> x in 8f..88f && y in 8f..88f }, "四周留一圈空白的图标")
    }

    @Test fun transparentImageHasNothingToPlate() {
        assertNull(plan(0) { _, _ -> false })
    }

    @Test fun bareGlyphsGetAPlate() {
        val moon = plan(0xFF7A72FF.toInt()) { x, y ->
            disc(x, y, 48f, 48f, 38f) && !disc(x, y, 64f, 34f, 28f)
        }
        val pauseRing = plan(0xFF8B5CF6.toInt()) { x, y ->
            disc(x, y, 48f, 48f, 40f) && !disc(x, y, 48f, 48f, 32f)
        }
        assertNotNull(moon)
        assertNotNull(pauseRing)
    }

    @Test fun smallSolidGlyphGetsAPlateAndReportsItsBounds() {
        val p = assertNotNull(plan(0xFFFFFFFF.toInt()) { x, y -> x in 30f..60f && y in 36f..60f })
        assertEquals(30, p.left)
        assertEquals(36, p.top)
        assertEquals(60, p.right)
        assertEquals(60, p.bottom)
    }

    @Test fun plateIsOpaqueAndGlyphStaysReadable() {
        val glyphs = listOf(
            0xFF7A72FF, 0xFF8B5CF6, 0xFFFFC531, 0xFFFFFFFF, 0xFF1F1F1F, 0xFF0A4FA0, 0xFF00B578, 0xFFFF3B30,
        ).map { it.toInt() }
        for (c in glyphs) {
            val p = assertNotNull(plan(c) { x, y -> disc(x, y, 48f, 48f, 20f) })
            assertEquals(0xFF, p.plateColor ushr 24, "底板不透明 ${Integer.toHexString(c)}")
            val contrast = NowBarIconPlate.contrast(c, p.plateColor)
            assertTrue(contrast >= 3.0, "${Integer.toHexString(c)} 对比度只有 $contrast")
        }
    }

    @Test fun brightGlyphsSitOnDarkPlateAndDarkGlyphsOnLightPlate() {
        val white = assertNotNull(plan(0xFFFFFFFF.toInt()) { x, y -> disc(x, y, 48f, 48f, 20f) })
        val ink = assertNotNull(plan(0xFF1F1F1F.toInt()) { x, y -> disc(x, y, 48f, 48f, 20f) })
        assertTrue(white.plateColor and 0xFF < 0x60)
        assertTrue(ink.plateColor and 0xFF > 0xC0)
    }
}
