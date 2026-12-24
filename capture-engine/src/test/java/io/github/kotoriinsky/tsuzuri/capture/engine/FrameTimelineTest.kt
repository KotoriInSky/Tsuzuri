package io.github.kotoriinsky.tsuzuri.capture.engine

import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FrameTimelineTest {
    /** 按 [frames]（画面编号 to 时长）循环播放，从 [phase] 毫秒处开始录 [total] 毫秒，每次刷新看一眼；[missed] 里的刷新没看到。 */
    private fun record(
        frames: List<Pair<Int, Int>>, total: Int, phase: Int = 0, refresh: Double = 1000 / 120.0, missed: (Int) -> Boolean = { false },
    ) = FrameTimeline().apply {
        val round = frames.sumOf { it.second }
        var tick = 0
        while (tick * refresh < total) {
            val now = tick * refresh
            var t = (now + phase) % round
            var i = 0
            while (t >= frames[i].second) t -= frames[i++].second
            if (!missed(tick)) add(frames[i].first, now.toLong())
            tick++
        }
    }

    private fun assertLoop(frames: List<Pair<Int, Int>>, t: FrameTimeline, message: String = "") {
        val cut = assertNotNull(t.loop(), message)
        assertTrue(cut.closed)
        val ids = frames.map { it.first }
        val turn = ids.indices.firstOrNull { ids.drop(it) + ids.take(it) == cut.ids }
        assertNotNull(turn, "$message 得到 ${cut.ids}")
        val wanted = frames.drop(turn) + frames.take(turn)
        cut.delaysMs.forEachIndexed { i, d -> assertTrue(abs(d - wanted[i].second) <= 9, "$message 第 $i 段 $d") }
        assertTrue(abs(cut.delaysMs.sum() - frames.sumOf { it.second }) <= 9 + frames.size, "$message 总长 ${cut.delaysMs.sum()}")
    }

    @Test fun `从任意时刻开始录都截得出一圈`() {
        val quick = List(4) { it to 20 }
        val normal = List(12) { it to 80 }
        val uneven = listOf(0 to 40, 1 to 40, 2 to 500, 3 to 100)
        for (frames in listOf(quick, normal, uneven)) for (phase in 0 until frames.sumOf { it.second } step 37) {
            assertLoop(frames, record(frames, 3000, phase), "$frames 从 $phase 开始")
        }
    }

    @Test fun `六十赫兹屏幕也行`() {
        val frames = List(10) { it to 50 }
        assertLoop(frames, record(frames, 3000, 13, 1000 / 60.0))
    }

    @Test fun `来回播放与中途重复不会截短`() {
        val swing = listOf(0, 1, 2, 3, 2, 1).map { it to 60 }
        assertLoop(swing, record(swing, 2500, 100))
        // 先连眨三次眼，再转头
        val blink = listOf(0, 1, 0, 1, 0, 1, 2, 3, 4).map { it to 70 }
        assertLoop(blink, record(blink, 2500, 0))
        assertLoop(blink, record(blink, 2500, 300))
    }

    @Test fun `没录满两圈不算`() {
        val frames = List(20) { it to 100 }
        assertNull(record(frames, 3000).loop())
        assertNotNull(record(frames, 4400).loop())
    }

    @Test fun `开头卡顿或先播一段片头也截得出`() {
        val frames = List(6) { it to 80 }
        assertLoop(frames, record(frames, 4000) { it in 5..60 })
        val intro = FrameTimeline().apply {
            for (i in 0 until 8) add(100 + i, i * 80L)
            for (i in 0 until 50) add(i % 6, 640 + i * 80L)
        }
        assertEquals(6, assertNotNull(intro.loop()).ids.size)
    }

    @Test fun `长循环偶尔漏看一帧仍能接上`() {
        val frames = List(50) { it to 50 }
        val cut = assertNotNull(record(frames, 7000, 20) { it in 700..708 || it in 300..307 }.loop())
        assertTrue(cut.closed)
        assertTrue(cut.ids.size in 48..50, "段数 ${cut.ids.size}")
        assertTrue(abs(cut.delaysMs.sum() - 2500) <= 60, "总长 ${cut.delaysMs.sum()}")
    }

    @Test fun `有小重复的动图漏帧时也不会截短`() {
        val blink = listOf(0, 1, 0, 1, 0, 1, 2, 3, 4).map { it to 70 }
        val swing = listOf(0, 1, 2, 3, 2, 1).map { it to 60 }
        for (seed in 0 until 200) {
            val random = Random(seed)
            val lost = HashSet<Int>().apply { repeat(3) { val from = random.nextInt(260); addAll(from..from + 9) } }
            for (frames in listOf(blink, swing)) {
                val cut = record(frames, 2600, random.nextInt(600)) { it in lost }.loop() ?: continue
                val round = frames.sumOf { it.second }
                assertTrue(abs(cut.delaysMs.sum() - round) <= 20 || abs(cut.delaysMs.sum() - round * 2) <= 40, "种子 $seed 得到 ${cut.ids} ${cut.delaysMs}")
            }
        }
    }

    @Test fun `快速短循环频繁漏帧时不会把两圈当一圈`() {
        for (seed in 0 until 200) {
            val random = Random(seed)
            // 每次卡顿漏掉连续几次刷新
            val lost = HashSet<Int>().apply { repeat(6) { val from = random.nextInt(130); addAll(from..from + random.nextInt(1, 5)) } }
            for (frames in listOf(List(4) { it to 20 }, List(6) { it to 40 })) {
                val cut = record(frames, 2200, random.nextInt(80), 1000 / 60.0) { it in lost }.loop() ?: continue
                assertEquals(frames.size, cut.ids.size, "种子 $seed 得到 ${cut.ids}")
                assertTrue(abs(cut.delaysMs.sum() - frames.sumOf { it.second }) <= 12, "种子 $seed 时长 ${cut.delaysMs}")
            }
        }
    }

    @Test fun `卡顿时多录一会儿总能找到一圈`() {
        val frames = List(12) { it to 60 }
        val found = (0 until 200).count { seed ->
            val random = Random(seed)
            val lost = HashSet<Int>().apply { repeat(8) { val from = random.nextInt(780); addAll(from..from + random.nextInt(1, 8)) } }
            val cut = record(frames, 8000, random.nextInt(700)) { it in lost }.loop()
            if (cut != null) assertEquals(12, cut.ids.size, "种子 $seed 得到 ${cut.ids}")
            cut != null
        }
        assertTrue(found >= 190, "只找到 $found 次")
    }

    @Test fun `不循环的内容不会硬凑出一圈`() {
        val random = Random(5)
        repeat(200) {
            val t = FrameTimeline()
            for (i in 0 until 120) t.add(random.nextInt(40), i * 40L)
            assertNull(t.loop())
        }
        // 播完后只剩末尾两张来回切
        val tail = FrameTimeline()
        for (i in 0 until 60) tail.add(if (i < 45) i else 100 + i % 2, i * 50L)
        assertNull(tail.loop())
    }

    /** 绕圈移动的方块，[turn] 是转过的圈数；[wobble] 让前后半圈不一样。 */
    private fun orbit(turn: Double, wobble: Boolean = true) = 96.let { side ->
        val a = turn * 2 * Math.PI
        val r = if (wobble) 24 + 10 * Math.sin(a) else 24.0
        val x = 48 + r * Math.cos(a)
        val y = 48 + r * Math.sin(a)
        FrameThumb.of(side, side) { px, py -> if (abs(px - x) < 12 && abs(py - y) < 12) 0xFFE02020.toInt() else 0 }
    }

    private fun continuous(period: Double, total: Int, step: () -> Double, image: (Double) -> FrameThumb): Pair<FrameTimeline, List<FrameThumb>> {
        val thumbs = ArrayList<FrameThumb>()
        val t = FrameTimeline()
        var now = 0.0
        while (now < total) {
            thumbs += image(now / period)
            t.add(thumbs.lastIndex, now.toLong())
            now += step()
        }
        return t to thumbs
    }

    @Test fun `连续变化的矢量动画按相似度找一圈`() {
        val random = Random(9)
        for (period in listOf(700.0, 1337.0, 2500.0)) for (jitter in listOf(false, true)) {
            val (t, thumbs) = continuous(period, 6000, { if (jitter) 25 + random.nextDouble() * 17 else 33.3 }, ::orbit)
            assertNull(t.loop())
            val cut = assertNotNull(t.nearLoop(thumbs), "周期 $period")
            assertTrue(cut.closed)
            assertTrue(abs(cut.delaysMs.sum() - period) <= 40, "周期 $period 得到 ${cut.delaysMs.sum()}")
            assertTrue(cut.delaysMs.all { it >= 10 })
        }
    }

    @Test fun `矢量动画恰好取到相同画面也找得出一圈`() {
        val thumbs = ArrayList<FrameThumb>()
        val known = HashMap<Long, Int>()
        val t = FrameTimeline()
        val random = Random(4)
        // 周期正好是取样间隔的整数倍，时钟又只精确到毫秒，隔一圈常常落在同一毫秒上
        for (i in 0 until 240) {
            val now = i * 100L / 3 + random.nextInt(2)
            t.add(known.getOrPut(now % 1300) { thumbs += orbit(now % 1300 / 1300.0); thumbs.lastIndex }, now)
        }
        assertTrue(thumbs.size < 200)
        val cut = assertNotNull(t.loop() ?: t.nearLoop(thumbs))
        assertTrue(abs(cut.delaysMs.sum() - 1300) <= 40, "得到 ${cut.delaysMs.sum()}")
    }

    @Test fun `不重复的连续画面与逐帧动图都不走相似度`() {
        // 一路向右移动，没有循环
        val (line, thumbs) = continuous(9000.0, 6000, { 33.3 }) { turn ->
            FrameThumb.of(96, 96) { x, y -> if (abs(x - turn * 90) < 10 && y in 30..60) 0xFF2060E0.toInt() else 0 }
        }
        assertNull(line.nearLoop(thumbs))
        // 左右脚很像的走路动图：要等精确判断录满两圈，不能只截半圈
        val walk = List(20) { it to 80 }
        val steps = List(20) { orbit(it / 10.0 + it * 0.0001, false) }
        assertNull(record(walk, 2600).nearLoop(steps))
    }

    @Test fun `截不出一圈时全部保留`() {
        assertNull(FrameTimeline().all())
        assertNull(FrameTimeline().apply { add(1, 0); add(1, 500) }.all())
        val t = FrameTimeline().apply { add(1, 0); add(2, 100); add(3, 250); add(3, 5000) }
        val cut = assertNotNull(t.all())
        assertFalse(cut.closed)
        assertEquals(listOf(1, 2, 3), cut.ids)
        assertEquals(listOf(100, 150, 1000), cut.delaysMs)
        assertEquals(3, t.size)
        assertEquals(5000, t.durationMs)
    }
}
