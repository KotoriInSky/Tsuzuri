package io.github.kotoriinsky.tsuzuri.core

import kotlin.math.abs

/**
 * 从气压里认出列车开门 / 关门（2026-12-19、12-22 四份真实录制标定，均为南京 3 号线）。
 *
 * 关着门时空调送风让车厢气压略高于站台。开门瞬间掉 0.16–0.4 hPa，随后死平（极差 < 0.07）；
 * 关门瞬间弹回 0.13–0.46 hPa。台阶在 1–2 秒内完成，比「气压变平 / 变乱」早几十秒：
 * 12-22 九龙湖 419 秒关门，按波动要到 505 秒才认出开走。
 *
 * 不是每趟车每个站都有台阶（窗通风、人挡着、手机在上下移动），调用方必须保留原来的判据兜底。
 * 只喂 1 秒均值，固定内存。
 */
class DoorStepDetector(private val cfg: Config = Config()) {

    data class Config(
        /** 台阶大小：再大的是隧道活塞风，再小的分不清手机上下移动（1 米约 0.12 hPa）。 */
        val minStepHpa: Double = 0.12,
        val maxOpenStepHpa: Double = 0.48,
        val maxCloseStepHpa: Double = 0.75,
        /** 开门期间与站台连通，气压死平。 */
        val openFlatHpa: Double = 0.07,
        /** 开门前 4 秒 / 8 秒的极差上限：进站减速后车厢气压已经稳住。 */
        val beforeNearHpa: Double = 0.2,
        val beforeWideHpa: Double = 0.35,
        /**
         * 开门前十几秒里最多抬升这么多。刚进站时气压从隧道低点冲高，再回落 0.2–0.3 hPa 也像开门；
         * 四份录制里真开门前抬升 ≤ 0.26，两次误认是 0.74、0.85（12-22 九龙湖因此早了 23 秒）。
         */
        val maxRiseBeforeHpa: Double = 0.45,
        /** 关门后连续 3 秒都要高出这么多。 */
        val minCloseRiseHpa: Double = 0.11,
        /** 窗口里允许漏掉的秒数。 */
        val maxMissingMs: Long = 3_000L,
        /** 同一种台阶的最小间隔：一次台阶会连续几秒都满足条件。 */
        val repeatGapMs: Long = 5_000L,
    )

    enum class Kind { OPEN, CLOSE }

    /** [t] 台阶发生的时刻；[level] 开着门时的气压（= 站台气压）。 */
    data class Step(val kind: Kind, val t: Long, val level: Double)

    private val ts = LongArray(CAP)
    private val vs = DoubleArray(CAP)
    private var head = 0
    private var size = 0
    private var lastOpenAt = Long.MIN_VALUE
    private var lastCloseAt = Long.MIN_VALUE

    fun reset() {
        head = 0
        size = 0
        lastOpenAt = Long.MIN_VALUE
        lastCloseAt = Long.MIN_VALUE
    }

    /** 采样断档：只清窗口。 */
    fun clearWindow() {
        head = 0
        size = 0
    }

    /** 喂一个 1 秒均值。开门晚约 5 秒确认，关门晚约 3 秒。 */
    fun feed(t: Long, mean: Double): Step? {
        ts[head] = t
        vs[head] = mean
        head = (head + 1) % CAP
        if (size < CAP) size++
        return close(t) ?: open(t)
    }

    // 下标都是「往回第几个 1 秒桶」，0 = 最新
    private fun open(now: Long): Step? {
        if (!covered(OPEN_SPAN) || lastOpenAt != Long.MIN_VALUE && now - lastOpenAt <= cfg.repeatGapMs) return null
        if (range(0, 4) > cfg.openFlatHpa) return null
        val level = median(0, 4)
        val before = median(6, 8)
        val drop = before - level
        if (drop < cfg.minStepHpa || drop > cfg.maxOpenStepHpa) return null
        if (range(6, 9) > cfg.beforeNearHpa || range(6, OPEN_SPAN) > cfg.beforeWideHpa) return null
        // 刚断档过、没有那么久的数据时不查这条
        if (covered(RISE_SPAN) && before - median(RISE_SPAN - 2, RISE_SPAN) > cfg.maxRiseBeforeHpa) return null
        lastOpenAt = now
        return Step(Kind.OPEN, tsAt(4), level)
    }

    private fun close(now: Long): Step? {
        if (!covered(CLOSE_SPAN) || lastCloseAt != Long.MIN_VALUE && now - lastCloseAt <= cfg.repeatGapMs) return null
        if (range(4, CLOSE_SPAN) > cfg.openFlatHpa) return null
        val level = median(4, CLOSE_SPAN)
        for (k in 0..2) {
            val d = at(k) - level
            if (d < cfg.minCloseRiseHpa || d > cfg.maxCloseStepHpa) return null
        }
        lastCloseAt = now
        return Step(Kind.CLOSE, tsAt(2), level)
    }

    private fun covered(span: Int): Boolean =
        size > span && tsAt(0) - tsAt(span) <= span * 1_000L + cfg.maxMissingMs

    private fun idx(k: Int): Int = (head - 1 - k + CAP) % CAP
    private fun at(k: Int): Double = vs[idx(k)]
    private fun tsAt(k: Int): Long = ts[idx(k)]

    private fun range(from: Int, to: Int): Double {
        var min = Double.MAX_VALUE
        var max = -Double.MAX_VALUE
        for (k in from..to) {
            min = minOf(min, at(k))
            max = maxOf(max, at(k))
        }
        return max - min
    }

    /** 3 个或 5 个数的中位数：取到其余各数距离之和最小的那个，免得分配数组。 */
    private fun median(from: Int, to: Int): Double {
        var best = at(from)
        var bestSum = Double.MAX_VALUE
        for (i in from..to) {
            var s = 0.0
            for (j in from..to) s += abs(at(i) - at(j))
            if (s < bestSum) {
                bestSum = s
                best = at(i)
            }
        }
        return best
    }

    private companion object {
        const val CAP = 20
        const val OPEN_SPAN = 13
        const val RISE_SPAN = 18
        const val CLOSE_SPAN = 8
    }
}
