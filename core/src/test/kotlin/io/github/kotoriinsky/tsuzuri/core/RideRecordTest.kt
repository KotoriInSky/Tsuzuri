package io.github.kotoriinsky.tsuzuri.core

import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RideRecordTest {

    @Test
    fun `文件名带本地时间且字典序即时间序`() {
        val tz = TimeZone.getTimeZone("Asia/Shanghai")
        // 2026-01-01 00:00:00 +08:00
        assertEquals("ride-20260101-000000.csv", RideRecord.fileName(1767196800000L, tz))
    }

    @Test
    fun `各类记录行字段数固定`() {
        assertEquals("A,1000,0.120,-9.810,0.000", RideRecord.accel(1000, 0.12f, -9.81f, 0f))
        assertEquals("G,1000,0.0123,-1.5000,0.0000", RideRecord.gyro(1000, 0.0123f, -1.5f, 0f))
        assertEquals("P,1000,1012.250", RideRecord.pressure(1000, 1012.25f))
        assertEquals(
            "L,1000,30.000000,120.000000,25.0,0.0,network",
            RideRecord.location(1000, 30.0, 120.0, 25f, 0f, "network"),
        )
        assertEquals(
            "C,1000,LTE:1:123456:7:8:-95|NR:0:99:3:8:-110",
            RideRecord.cells(
                1000,
                listOf(
                    RideRecord.Cell("LTE", true, 123456, 7, 8, -95),
                    RideRecord.Cell("NR", false, 99, 3, 8, -110),
                ),
            ),
        )
    }

    @Test
    fun `事件里的分隔符被清掉，不会串行或多出字段`() {
        val line = RideRecord.event(5, "metro", mapOf("station" to "示例地铁(人民广场站),x", "lines" to "3号线;S1\n"))
        assertEquals("E,5,metro,station=示例地铁(人民广场站) x;lines=3号线 S1", line)
        assertEquals(4, line.split(',').size)
    }

    @Test
    fun `字段编码可往返`() {
        val m = mapOf("active" to "true", "station" to "人民广场")
        assertEquals(m, RideRecord.decodeFields(RideRecord.encodeFields(m)))
        assertEquals(emptyMap(), RideRecord.decodeFields(null))
    }

    @Test
    fun `只删超出保留份数的最旧录制`() {
        val names = listOf("ride-20261207-1.csv", "ride-20261205-1.csv", "ride-20261206-1.csv", "other.txt")
        assertEquals(listOf("ride-20261205-1.csv"), RideRecord.filesToPrune(names, keep = 2))
        assertEquals(emptyList(), RideRecord.filesToPrune(names, keep = 3))
    }

    @Test
    fun `窗口：有站开始，撤岛后拖尾再停，期间再来站则续录`() {
        val w = RideRecord.Window(tailMs = 100, maxMs = 10_000)
        assertTrue(w.onActive(0))
        assertFalse(w.onActive(10), "已在录制，不重开")
        w.onInactive(50)
        assertFalse(w.shouldStop(149))
        assertTrue(w.shouldStop(150))
        // 拖尾期间又来站：取消停止
        w.onActive(120)
        assertFalse(w.shouldStop(500))
    }

    @Test
    fun `窗口：超过上限强制停，reset 后可重开`() {
        val w = RideRecord.Window(tailMs = 100, maxMs = 1_000)
        w.onActive(0)
        assertTrue(w.shouldStop(1_000))
        w.reset()
        assertFalse(w.recording)
        assertTrue(w.onActive(2_000))
    }

    @Test
    fun `未录制时撤岛不会触发停止`() {
        val w = RideRecord.Window(tailMs = 100, maxMs = 1_000)
        w.onInactive(0)
        assertFalse(w.shouldStop(10_000))
    }
}
