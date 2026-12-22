package io.github.kotoriinsky.tsuzuri.core

import kotlin.math.sqrt

/**
 * 用加速度计识别列车停站 / 开动（docs/109 停站检测，理论版，阈值待乘车录制标定）。
 *
 * 不依赖手机朝向：只看加速度模长在短窗口内的波动（标准差）。
 * - 列车行驶：轮轨振动持续存在，波动落在 [Config.moveStd, Config.walkStd) 之间
 * - 停站：振动消失，波动低于 [Config.quietStd]
 * - 走路 / 手里晃：波动远大于列车振动（≥ [Config.walkStd]），不算列车行驶
 *
 * 停站判定要求「此前列车行驶累计 ≥ minMoveMs」且「安静持续 ≥ minDwellMs」，
 * 事件时间回填为安静开始的时刻（判定本身晚 minDwellMs 发出）。
 */
class StopDetector(private val cfg: Config = Config()) {

    data class Config(
        val windowMs: Long = 2_000L,
        val quietStd: Double = 0.04,
        val moveStd: Double = 0.08,
        val walkStd: Double = 0.9,
        val minDwellMs: Long = 10_000L,
        val minMoveMs: Long = 25_000L,
        val departConfirmMs: Long = 4_000L,
    )

    enum class Kind { STOP, DEPART }

    data class Event(
        val kind: Kind,
        val t: Long,
        val detectedAt: Long,
        /** 由开门 / 关门台阶判出，[t] 是准确时刻（[DoorStepDetector]）。 */
        val door: Boolean = false,
        /** 刚关上又打开，车没动过：还在同一站。 */
        val reopened: Boolean = false,
    )

    private enum class State { IDLE, MOVING, STOPPED }

    private val ts = LongArray(256)
    private val ms = DoubleArray(256)
    private var head = 0
    private var size = 0

    private var state = State.IDLE
    private var moveAccum = 0L
    private var lastT = -1L
    private var quietSince = -1L
    private var trainSince = -1L

    /** 最近一个窗口的波动（调试 / 录制用）。 */
    var lastStd: Double = 0.0
        private set

    fun reset() {
        head = 0; size = 0
        state = State.IDLE
        moveAccum = 0L
        lastT = -1L
        quietSince = -1L
        trainSince = -1L
        lastStd = 0.0
    }

    fun feed(t: Long, x: Float, y: Float, z: Float): Event? {
        val m = sqrt((x * x + y * y + z * z).toDouble())
        push(t, m)
        val std = windowStd(t)
        lastStd = std
        val dt = if (lastT < 0) 0L else (t - lastT).coerceIn(0L, 1_000L)
        lastT = t

        val quiet = std < cfg.quietStd
        val train = std >= cfg.moveStd && std < cfg.walkStd
        val walking = std >= cfg.walkStd

        quietSince = if (quiet) (if (quietSince < 0) t else quietSince) else -1L
        trainSince = if (train) (if (trainSince < 0) t else trainSince) else -1L

        when (state) {
            State.IDLE -> {
                if (train && t - trainSince >= cfg.departConfirmMs) {
                    state = State.MOVING
                    moveAccum = t - trainSince
                    return Event(Kind.DEPART, trainSince, t)
                }
            }
            State.MOVING -> {
                if (train) moveAccum += dt
                if (walking) moveAccum = 0L // 车厢里走动 / 换乘步行，之前的累计作废
                if (quiet && t - quietSince >= cfg.minDwellMs) {
                    val enough = moveAccum >= cfg.minMoveMs
                    state = State.STOPPED
                    moveAccum = 0L
                    if (enough) return Event(Kind.STOP, quietSince, t)
                }
            }
            State.STOPPED -> {
                if (train && t - trainSince >= cfg.departConfirmMs) {
                    state = State.MOVING
                    moveAccum = t - trainSince
                    return Event(Kind.DEPART, trainSince, t)
                }
            }
        }
        return null
    }

    private fun push(t: Long, m: Double) {
        ts[head] = t
        ms[head] = m
        head = (head + 1) % ts.size
        if (size < ts.size) size++
    }

    private fun windowStd(now: Long): Double {
        var n = 0
        var sum = 0.0
        var sq = 0.0
        for (k in 0 until size) {
            val i = (head - 1 - k + ts.size) % ts.size
            if (now - ts[i] > cfg.windowMs) break
            sum += ms[i]
            sq += ms[i] * ms[i]
            n++
        }
        if (n < 3) return 0.0
        val mean = sum / n
        return sqrt(((sq / n) - mean * mean).coerceAtLeast(0.0))
    }
}
