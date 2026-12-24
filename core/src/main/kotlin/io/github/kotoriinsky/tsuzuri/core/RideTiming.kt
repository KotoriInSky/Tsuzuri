package io.github.kotoriinsky.tsuzuri.core

/**
 * 站间运行时间估算（关门 → 开门）。
 *
 * 同一条线路 18 段实录拟合直线距离得 47 s + D / 15.7 m/s，误差多在 ±25 s 内，
 * 弯道段会低估到 48 s。所以它只做门槛和兜底：不到估算的 [GATE] 不认到站，
 * 超过估算还没等到气压信号才按时间提示「即将到站」；准确的时刻由 [PressureStopDetector] 给。
 */
object RideTiming {
    /** 实录里最快的一段是估算的 0.85。 */
    const val GATE = 0.75

    /** 认减速的最早时刻：减速比开门早 25–45 秒，所以比 [GATE] 小。 */
    const val SLOWING_GATE = 0.6
    /** 发车时刻是估的，放宽些。 */
    const val SLOWING_GATE_LOOSE = 0.4
    /** 气压起伏到这么大说明在隧道里，看得出减速，超过估算的 [OVERDUE] 倍才按时间提示。 */
    const val TUNNEL_RANGE_HPA = 1.0
    const val OVERDUE = 1.25

    private const val FIXED_MS = 45_000.0
    private const val CITY_MPS = 16.0
    /** 站距超过这么长的多是市域 / 机场线，超出的部分按更高的速度算。 */
    private const val LONG_M = 3_000.0
    private const val EXPRESS_MPS = 28.0

    fun runMs(distanceM: Double): Long {
        val city = minOf(distanceM, LONG_M) / CITY_MPS
        val express = maxOf(0.0, distanceM - LONG_M) / EXPRESS_MPS
        return (FIXED_MS + (city + express) * 1_000.0).toLong()
    }
}
