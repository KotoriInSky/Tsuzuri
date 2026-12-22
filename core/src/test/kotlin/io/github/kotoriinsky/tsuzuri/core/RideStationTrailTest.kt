package io.github.kotoriinsky.tsuzuri.core

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RideStationTrailTest {
    @Test
    fun `回报两站以前的站被丢弃`() {
        val t = RideStationTrail()
        t.reset("甲站")
        for (s in listOf("乙站", "丙站", "丁站", "戊站", "己站")) {
            assertTrue(t.accept(s), s)
        }
        assertFalse(t.accept("丁站"))
        assertTrue(t.accept("庚站"))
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
