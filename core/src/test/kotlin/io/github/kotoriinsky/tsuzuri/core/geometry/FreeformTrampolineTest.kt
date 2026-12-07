package io.github.kotoriinsky.tsuzuri.core.geometry

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FreeformTrampolineTest {

    private val now = 1_000_000L

    @Test
    fun `finished trampoline root still counts as just opened`() {
        // 真机 2026-12-07：WXPayEntryActivity 先 finish 再起 OrderHandlerUI，
        // getRootActivity()（只看未 finish 的）返回 null，只剩最底下的那个（含 finish）
        val openedAt = FreeformTrampoline.openedAtMs(bottomMostCreatedMs = now - 140, rootCreatedMs = null)
        assertEquals(now - 140, openedAt)
        assertTrue(FreeformTrampoline.isYoung(openedAt, now))
    }

    @Test
    fun `bottom most activity wins over non finishing root`() {
        // 窗口很早就开了，后来最底下那个 finish 了、上面的新页面成了 root：仍按开窗时刻算
        val openedAt = FreeformTrampoline.openedAtMs(bottomMostCreatedMs = now - 60_000, rootCreatedMs = now - 100)
        assertEquals(now - 60_000, openedAt)
        assertFalse(FreeformTrampoline.isYoung(openedAt, now))
    }

    @Test
    fun `falls back to root when bottom most is unavailable`() {
        val openedAt = FreeformTrampoline.openedAtMs(bottomMostCreatedMs = null, rootCreatedMs = now - 200)
        assertEquals(now - 200, openedAt)
        assertTrue(FreeformTrampoline.isYoung(openedAt, now))
    }

    @Test
    fun `nothing known is not young`() {
        assertNull(FreeformTrampoline.openedAtMs(null, null))
        assertFalse(FreeformTrampoline.isYoung(null, now))
    }

    @Test
    fun `non positive create time is treated as unknown`() {
        // ActivityRecord.createTime 字段读不到时反射兜底是 0：不能当成「开了 50 年」也不能当成刚开
        assertNull(FreeformTrampoline.openedAtMs(bottomMostCreatedMs = 0L, rootCreatedMs = null))
        assertEquals(now - 10, FreeformTrampoline.openedAtMs(bottomMostCreatedMs = 0L, rootCreatedMs = now - 10))
    }

    @Test
    fun `young window boundaries`() {
        assertTrue(FreeformTrampoline.isYoung(now, now))
        assertTrue(FreeformTrampoline.isYoung(now - FreeformTrampoline.YOUNG_MS, now))
        assertFalse(FreeformTrampoline.isYoung(now - FreeformTrampoline.YOUNG_MS - 1, now))
        // 时钟回拨（开窗时刻在未来）不算刚开
        assertFalse(FreeformTrampoline.isYoung(now + 5, now))
    }
}
