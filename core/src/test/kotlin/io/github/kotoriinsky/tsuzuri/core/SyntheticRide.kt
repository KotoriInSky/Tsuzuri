package io.github.kotoriinsky.tsuzuri.core

import kotlin.random.Random

/**
 * 合成加速度信号（10 Hz），用来在没有真机数据前验证停站检测的逻辑。
 * 幅度是理论值：列车轮轨振动每轴 σ≈0.15 m/s²、静止 σ≈0.01、走路 σ≈2；加减速 ≈0.9 m/s²。
 */
object SyntheticRide {

    enum class Phase { QUIET, TRAIN, ACCEL, DECEL, WALK }

    data class Seg(val phase: Phase, val ms: Long)

    data class Sample(val t: Long, val x: Float, val y: Float, val z: Float)

    fun generate(segs: List<Seg>, startT: Long = 0L, seed: Int = 7, periodMs: Long = 100L): List<Sample> {
        val rnd = Random(seed)
        fun g(sigma: Double) = (rnd.nextDouble() + rnd.nextDouble() + rnd.nextDouble() - 1.5) * 2.0 * sigma
        val out = ArrayList<Sample>()
        var t = startT
        for (s in segs) {
            val end = t + s.ms
            while (t < end) {
                val (sigma, ax) = when (s.phase) {
                    Phase.QUIET -> 0.01 to 0.0
                    Phase.TRAIN -> 0.15 to 0.0
                    Phase.ACCEL -> 0.15 to 0.9
                    Phase.DECEL -> 0.15 to -0.9
                    Phase.WALK -> 2.0 to 0.0
                }
                out += Sample(
                    t,
                    (ax + g(sigma)).toFloat(),
                    g(sigma).toFloat(),
                    (9.81 + g(sigma)).toFloat(),
                )
                t += periodMs
            }
        }
        return out
    }

    /** 一段站间行驶：加速 20 s、巡航、减速 20 s（都带轮轨振动）。 */
    fun run(totalMs: Long): List<Seg> = listOf(
        Seg(Phase.ACCEL, 20_000),
        Seg(Phase.TRAIN, totalMs - 40_000),
        Seg(Phase.DECEL, 20_000),
    )
}
