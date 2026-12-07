package io.github.kotoriinsky.tsuzuri.core

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RideStationTrailTest {
    @Test
    fun `南京 3 号线诚信大道后回报天元西路被丢弃`() {
        val t = RideStationTrail()
        t.reset("南京南站")
        for (s in listOf("宏运大道站", "胜太西路站", "天元西路站", "九龙湖站", "诚信大道站")) {
            assertTrue(t.accept(s), s)
        }
        assertFalse(t.accept("天元西路站"))
        assertTrue(t.accept("东大九龙湖校区站"))
    }

    @Test
    fun `真往回坐一站一站回退放行`() {
        val t = RideStationTrail()
        t.reset("A站")
        assertTrue(t.accept("B站"))
        assertTrue(t.accept("C站"))
        assertTrue(t.accept("B站"))
        assertTrue(t.accept("A站"))
    }

    @Test
    fun `重复同站放行且重置后清空`() {
        val t = RideStationTrail()
        t.reset("A站")
        assertTrue(t.accept("B站"))
        assertTrue(t.accept("C站"))
        assertTrue(t.accept("C站"))
        t.reset()
        assertTrue(t.accept("A站"))
    }
}
