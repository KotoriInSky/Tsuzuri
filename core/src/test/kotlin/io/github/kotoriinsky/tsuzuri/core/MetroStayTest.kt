package io.github.kotoriinsky.tsuzuri.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MetroStayTest {

    private val min = 60_000L
    private val lat = 30.0
    private val lon = 120.0

    /** 正北 [m] 米处的纬度。 */
    private fun north(m: Double) = lat + m / 111_195.0

    @Test
    fun waitingIsNotExtendedByRepostingSameStation() {
        val s = MetroStay()
        assertEquals(8 * min, s.onShown(0L, waiting = true, newStation = true))
        assertEquals(3 * min, s.onShown(5 * min, waiting = true, newStation = false))
        assertEquals(0L, s.onExpire(8 * min, running = false))
    }

    @Test
    fun newStationAndCodeRestartWaiting() {
        val s = MetroStay()
        s.onShown(0L, waiting = true, newStation = true)
        assertEquals(8 * min, s.onShown(5 * min, waiting = true, newStation = true))
        assertEquals(8 * min, s.onCode(6 * min))
        assertEquals(14 * min, s.waitDeadline)
    }

    @Test
    fun boardedUsesRideWindow() {
        val s = MetroStay()
        s.onShown(0L, waiting = true, newStation = true)
        assertEquals(20 * min, s.onShown(4 * min, waiting = false, newStation = false))
        assertNull(s.onCode(5 * min))
        assertEquals(0L, s.onExpire(24 * min, running = true))
    }

    @Test
    fun trainStartingAtDeadlineGetsShortExtension() {
        val s = MetroStay()
        s.onShown(0L, waiting = true, newStation = true)
        assertEquals(MetroStay.RECHECK_MS, s.onExpire(8 * min, running = true))
        assertEquals(0L, s.onExpire(8 * min + MetroStay.RECHECK_MS, running = false))
        assertEquals(0L, s.onExpire(10 * min, running = true))
    }

    @Test
    fun leavingNeedsToHaveBeenNear() {
        val w = MetroLeaveWatch(lat, lon)
        // 弹岛时还在 586 米外，正往车站走
        assertFalse(w.onFix(north(586.0), lon, 30f, 0L))
        assertFalse(w.due(10 * min))
        assertFalse(w.onFix(north(268.0), lon, 100f, 2 * min))
        assertTrue(w.near)
        assertTrue(w.onFix(north(682.0), lon, 30f, 4 * min))
        assertFalse(w.due(4 * min + 30_000L))
        assertTrue(w.due(5 * min))
        assertFalse(w.due(6 * min), "走出去一次只报一次")
    }

    @Test
    fun comingBackWithinGraceCancelsLeave() {
        val w = MetroLeaveWatch(lat, lon)
        w.onFix(lat, lon, 30f, 0L)
        assertTrue(w.onFix(north(743.0), lon, 100f, min))
        assertFalse(w.onFix(north(42.0), lon, 30f, min + 40_000L))
        assertFalse(w.due(3 * min))
        assertTrue(w.onFix(north(615.0), lon, 30f, 4 * min))
        assertTrue(w.due(5 * min))
    }

    @Test
    fun coarseFixNeitherNearNorAway() {
        val w = MetroLeaveWatch(lat, lon)
        w.onFix(lat, lon, 500f, 0L)
        assertFalse(w.near)
        w.onFix(lat, lon, 30f, 0L)
        assertFalse(w.onFix(north(1000.0), lon, 500f, min))
    }

    @Test
    fun quietUntilAwayTwiceOrOneHour() {
        val q = MetroQuiet()
        q.hush("甲站", 0L, lat = lat, lon = lon)
        assertTrue(q.blocks("甲", min))
        assertFalse(q.blocks("乙站", min))
        // 站边徘徊不解除，单次跳点也不解除
        assertTrue(q.onFix(north(313.0), lon, 30f, 2 * min).isEmpty())
        assertTrue(q.onFix(north(743.0), lon, 100f, 3 * min).isEmpty())
        assertTrue(q.onFix(north(743.0), lon, 100f, 3 * min + 1_000L).isEmpty())
        assertTrue(q.onFix(north(42.0), lon, 30f, 4 * min).isEmpty())
        assertTrue(q.onFix(north(600.0), lon, 30f, 5 * min).isEmpty())
        assertEquals(listOf("甲站"), q.onFix(north(700.0), lon, 30f, 6 * min))
        assertFalse(q.blocks("甲站", 6 * min))

        q.hush("甲站", 0L)
        assertTrue(q.blocks("甲站", 59 * min))
        assertFalse(q.blocks("甲站", 60 * min))
    }

    @Test
    fun quietAfterRideOnlyCoversLateReports() {
        val q = MetroQuiet()
        q.hush("甲站", 0L, afterRide = true, lat = lat, lon = lon)
        // 走开了小爱还会晚报这一站
        q.onFix(north(900.0), lon, 30f, 2 * min)
        assertTrue(q.onFix(north(900.0), lon, 30f, 10 * min).isEmpty())
        assertTrue(q.blocks("甲站", 12 * min))
        // 在站边待一会儿再坐回去，要能弹
        assertFalse(q.blocks("甲站", 15 * min))
    }

    @Test
    fun severalStationsStayQuietIndependently() {
        val q = MetroQuiet()
        q.hush("甲站", 0L)
        q.hush("乙站", min)
        assertTrue(q.blocks("甲站", 2 * min))
        q.release("乙站")
        assertTrue(q.blocks("甲站", 2 * min))
        assertFalse(q.blocks("乙站", 2 * min))
    }
}
