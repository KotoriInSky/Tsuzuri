package io.github.kotoriinsky.tsuzuri.core

/**
 * 从车厢气压认出列车进站减速，比「气压走平」早十几秒。
 *
 * 隧道里车越快车厢气压越低；一减速，气压就从低点持续回升，进站后停在高位。
 * 51 段站间实录：回升比开门早 25–45 秒。中途经过通风井也会回升，但会冲过这段行驶的最高值、
 * 几秒内又掉回去，所以冲过高点的要多等一会，掉回去就撤回。
 *
 * 只喂平滑后的 1 秒值，不存历史。
 */
class SlowdownDetector(private val cfg: Config = Config()) {

    data class Config(
        /** 从低点回升多少才算：至少 [minRiseHpa]，随本段起伏加大，封顶 [maxRiseHpa]。 */
        val minRiseHpa: Double = 0.5,
        val riseRatio: Double = 0.25,
        val maxRiseHpa: Double = 0.8,
        val holdMs: Long = 4_000L,
        /** 回升后离本段高点不足 [overMarginHpa]（多半是通风井）时要稳住更久。 */
        val overMarginHpa: Double = 0.15,
        val overHoldMs: Long = 15_000L,
        /** 从回升后的最高值掉回这么多就不算：两者取大。 */
        val backHpa: Double = 0.3,
        val backRatio: Double = 0.5,
    )

    /** 正在减速进站；掉回去会变回 false。 */
    var slowing: Boolean = false
        private set

    /** 本段行驶到现在的气压起伏。 */
    val rangeHpa: Double get() = if (started) max - min else 0.0

    private var started = false
    private var min = 0.0
    private var max = 0.0
    private var low = 0.0
    /** 到达 [low] 之前的最高值。 */
    private var highBeforeLow = 0.0
    private var risingSince = -1L
    private var peak = 0.0

    fun reset() {
        started = false
        slowing = false
        risingSince = -1L
    }

    fun feed(t: Long, hpa: Double) {
        if (!started) {
            started = true
            min = hpa; max = hpa; low = hpa; highBeforeLow = hpa
            return
        }
        if (risingSince < 0) {
            if (hpa < low) {
                low = hpa
                highBeforeLow = max
            }
            val need = maxOf(cfg.minRiseHpa, cfg.riseRatio * (max - min)).coerceAtMost(cfg.maxRiseHpa)
            if (hpa >= low + need) {
                risingSince = t
                peak = hpa
            }
        } else {
            peak = maxOf(peak, hpa)
            if (hpa < peak - maxOf(cfg.backHpa, cfg.backRatio * (peak - low))) {
                risingSince = -1L
                slowing = false
                low = hpa
                highBeforeLow = max
            }
        }
        max = maxOf(max, hpa)
        min = minOf(min, hpa)
        if (risingSince >= 0 && !slowing) {
            val hold = if (peak <= highBeforeLow - cfg.overMarginHpa) cfg.holdMs else cfg.overHoldMs
            slowing = t - risingSince >= hold
        }
    }
}
