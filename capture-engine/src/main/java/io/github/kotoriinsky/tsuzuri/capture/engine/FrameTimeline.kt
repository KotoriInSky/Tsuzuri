package io.github.kotoriinsky.tsuzuri.capture.engine

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 录制时看到的画面顺序：同一画面连着出现算一段，只记编号和开始时间。用来从录下的内容里截出完整的一圈。
 */
class FrameTimeline {
    /** 要存成动图的画面编号与每张停留的毫秒数；[closed] 表示首尾接得上。 */
    class Cut(val ids: List<Int>, val delaysMs: List<Int>, val closed: Boolean)

    private val ids = ArrayList<Int>()
    private val at = ArrayList<Long>()
    private var end = 0L
    private var samples = 0

    /** 目前看到几段画面；1 表示一直没变过。 */
    val size: Int get() = ids.size
    val durationMs: Long get() = if (at.isEmpty()) 0 else end - at[0]

    fun add(id: Int, atMs: Long) {
        end = atMs
        samples++
        if (ids.isNotEmpty() && ids.last() == id) return
        ids += id
        at += atMs
    }

    /**
     * 完整的一圈；还没录满两圈时返回 null。
     *
     * 从某一段起，之后的内容必须一直按同一周期重复到最后：只看开头几段会把动作里的小重复
     * （连眨两次眼）当成一圈。开头允许丢掉一些，首段从哪一刻开始的本来就不知道，
     * 应用刚响应完长按时也容易掉帧；但重复的部分要占到全部时长的三分之二。
     */
    fun loop(): Cut? {
        // 圈越短越好，解释不了的漏帧越少越好：只看长短会把小重复当一圈，只看漏帧会把卡过的好几圈当一圈
        var cost = Int.MAX_VALUE
        var start = 0
        var length = 0
        for (from in 1 until ids.size) {
            if ((end - at[from]) * 3 < durationMs * 2) break
            var period = 2
            while (period < cost && from + period < ids.size) {
                val lost = follow(from, period) { _, _, _ -> }
                if (lost >= 0 && period + lost < cost && confirmed(from, period)) { cost = period + lost; start = from; length = period }
                period++
            }
        }
        return if (length > 0) cut(start, length) else null
    }

    /**
     * 矢量动画按时间连续变化，每圈取到的画面都差一点点，没有哪两张完全相同；改按 [thumbs] 的相似度找一圈。
     *
     * 隔一个周期的两张画面应当几乎一样：间隔拉长时平均差异先升高，回落到明显低于平均水平的那个间隔就是周期。
     * 只看「够不够低」不行，隔得很近的两张画面本来就像。
     * 不是每次取都在变就不是这类动画，返回 null，交给 [loop] 精确判断。
     */
    fun nearLoop(thumbs: List<FrameThumb>): Cut? {
        val n = ids.size
        if (n < MIN_NEAR || n < samples * 0.9f) return null
        val start = at[1]
        val errors = ArrayList<Pair<Long, Float>>()
        for (j in 2 until n) {
            val period = at[j] - start
            if (period * 2 > at[n - 1] - start) break
            var sum = 0f
            var count = 0
            var k = j
            for (i in 1 until n) {
                val wanted = at[i] + period
                if (wanted > at[n - 1]) break
                while (k + 1 < n && at[k + 1] <= wanted) k++
                val nearest = if (k + 1 < n && at[k + 1] - wanted < wanted - at[k]) k + 1 else k
                sum += thumbs[ids[i]].errorTo(thumbs[ids[nearest]])
                count++
            }
            errors += period to sum / count
        }
        val mean = errors.map { it.second }.average().toFloat()
        val limit = mean * NEAR
        val risen = errors.indexOfFirst { it.second >= mean / 2 }.takeIf { it >= 0 } ?: return null
        val first = (risen until errors.size).firstOrNull { errors[it].second <= limit && errors[it].first >= MIN_PERIOD_MS } ?: return null
        // 走到谷底再取，刚跌破门槛的那个间隔还差一点
        val best = errors.drop(first).takeWhile { it.second <= limit }.minByOrNull { it.second } ?: return null
        val picked = ArrayList<Int>()
        for (i in 1 until n) if (at[i] < start + best.first - MIN_STEP_MS / 2 && (picked.isEmpty() || at[i] - at[picked.last()] >= MIN_STEP_MS)) picked += i
        val delays = picked.indices.map { ((if (it + 1 < picked.size) at[picked[it + 1]] else start + best.first) - at[picked[it]]).toInt() }
        return Cut(picked.map(ids::get), delays, true)
    }

    /** 找不到完整一圈时，有多少存多少。 */
    fun all(): Cut? {
        if (ids.size < 2) return null
        val delays = List(ids.size) { ((if (it + 1 < at.size) at[it + 1] else end) - at[it]).toInt() }
        // 末段可能是播完后停住的画面，不必跟着停那么久
        return Cut(ids.toList(), delays.dropLast(1) + delays.last().coerceIn(MIN_LAST_MS, MAX_LAST_MS), false)
    }

    /**
     * [from] 起的 [period] 段能不能一直重复到最后：能则返回后面漏看了几段，不能返回 -1。
     * 只允许后面漏看，不允许冒出这一圈里没有的画面，否则缺了帧的那一圈会被当成完整的。
     * [onNext] 每前进到一段调用一次：从 [from] 起走了几步、当前段的下标、与上一段之间是否没有漏看。
     */
    private inline fun follow(from: Int, period: Int, onNext: (turn: Int, run: Int, whole: Boolean) -> Unit): Int {
        var turn = 0
        var lost = 0
        for (r in from + 1 until ids.size) {
            turn++
            var ahead = 0
            while (ids[from + (turn + ahead) % period] != ids[r]) if (++ahead >= period) return -1
            lost += ahead
            if (lost > 1 + (r - from) / SLIP) return -1
            turn += ahead
            onNext(turn, r, ahead == 0)
        }
        // 第二圈至少要看完
        return if (turn + 1 >= period * 2) lost else -1
    }

    /**
     * 圈里的每一步都在另一圈里原样再出现过，首尾相接的那一步也真的见过。
     * 只见过一次的步子，可能是漏了帧才连在一起的。
     */
    private fun confirmed(from: Int, period: Int): Boolean {
        val seen = BooleanArray(period)
        follow(from, period) { turn, _, whole -> if (whole && turn >= period) seen[(turn - 1) % period] = true }
        return seen.all { it }
    }

    private fun cut(from: Int, period: Int): Cut {
        val spans = List(period) { ArrayList<Long>() }
        val first = arrayOfNulls<Pair<Int, Long>>(period)
        val rounds = DoubleArray(period)
        follow(from, period) { turn, run, whole ->
            if (whole) spans[(turn - 1) % period] += at[run] - at[run - 1]
            val known = first[turn % period]
            if (known == null) first[turn % period] = turn to at[run]
            else rounds[turn % period] = (at[run] - known.second).toDouble() * period / (turn - known.first)
        }
        val delays = spans.map(::typical)
        // 整圈的时长按每个画面首末两次出现的间隔算，误差摊到所有圈里；差得太远说明卡顿漏掉了整整一圈，不用它
        val round = rounds.filter { it > 0 }.sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }
        val scale = (round / delays.sum()).takeIf { it in 0.85..1.15 } ?: 1.0
        return Cut(ids.subList(from, from + period).toList(), delays.map { (it * scale).roundToInt() }, true)
    }

    /** 每个时刻只能精确到一次屏幕刷新，多录了几圈就取平均；与中位数差得更多的是卡顿，不算。 */
    private fun typical(all: List<Long>): Double {
        val middle = all.sorted()[(all.size - 1) / 2]
        return all.filter { abs(it - middle) <= REFRESH_MS }.average()
    }

    private companion object {
        /** 平均每多少段允许漏看一段。 */
        const val SLIP = 4
        const val REFRESH_MS = 18
        const val MIN_LAST_MS = 40
        const val MAX_LAST_MS = 1000
        const val MIN_NEAR = 20
        const val MIN_PERIOD_MS = 250L
        const val NEAR = 0.25f

        /** GIF 每帧最短 20 毫秒，挨得更近的画面存不下。 */
        const val MIN_STEP_MS = 20L
    }
}
