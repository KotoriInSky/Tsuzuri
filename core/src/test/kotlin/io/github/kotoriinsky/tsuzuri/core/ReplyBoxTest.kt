package io.github.kotoriinsky.tsuzuri.core

import java.util.Collections
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ReplyBoxTest {
    @Test fun `取走的应答不会再被丢弃，没取走的恰好丢弃一次`() {
        repeat(3000) { round ->
            val discarded = Collections.synchronizedList(ArrayList<Int>())
            val box = ReplyBox<Int>(discarded::add)
            val start = CyclicBarrier(2)
            val sender = thread { start.await(); box.put(1); box.put(2) }
            start.await()
            val taken = box.use { it.poll(1000) }
            sender.join()
            assertEquals(1, taken, "第 $round 轮")
            assertEquals(listOf(2), discarded, "第 $round 轮")
        }
    }

    @Test fun `超时没等到时，迟到的应答直接丢弃`() {
        val discarded = ArrayList<String>()
        val box = ReplyBox<String>(discarded::add)
        assertNull(box.use { it.poll(1) })
        box.put("迟到")
        assertEquals(listOf("迟到"), discarded)
        assertNull(box.poll(1))
    }
}
