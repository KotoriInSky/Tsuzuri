package io.github.kotoriinsky.tsuzuri.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 建议与传送门胶囊「展开 ↔ 退让圆标」的纯数学运动学模型。
 *
 * 设计目标：
 * 1. **几何与文字节奏解耦**：
 *    - 收缩时文字在前 80ms 内快速淡出并轻移收向图标，避免在胶囊变窄过程中被挤压或闪烁省略号；
 *      胶囊壳体通过近临界阻尼弹簧（damping=0.90, response=0.25s）干脆收口成圆标。
 *    - 展开时胶囊通过轻欠阻尼弹簧（damping=0.78, response=0.28s）迅速弹开并带约 2% 克制回弹；
 *      前 45ms 先撑开基础空间，随后 115ms 内文字干脆淡入并顺势滑出。
 * 2. **二阶阻尼谐振子解析解**：
 *    任意帧间隔（60/90/120Hz 或偶发掉帧）均无条件稳定，且中途打断反向时天然衔接当前位置与速度。
 */
object CapsuleCollapseMotion {

    const val COLLAPSE_DAMPING = 0.90f
    const val COLLAPSE_RESPONSE_SEC = 0.25f

    const val EXPAND_DAMPING = 0.78f
    const val EXPAND_RESPONSE_SEC = 0.28f

    /** 收缩时文字快速消失时长（秒）。 */
    const val COLLAPSE_TEXT_DURATION_SEC = 0.080f

    /** 展开时文字延迟起显时长（秒），先让胶囊快速撑开大半空间。 */
    const val EXPAND_TEXT_DELAY_SEC = 0.045f

    /** 展开时文字快速显现时长（秒）。 */
    const val EXPAND_TEXT_DURATION_SEC = 0.115f

    /** 文字收向/展开的轻微位移量（dp）。 */
    const val COLLAPSE_TEXT_SHIFT_DP = 6f
    const val EXPAND_TEXT_SHIFT_DP = 8f

    /** 展开弹簧允许的最大像素过冲上限（dp）。 */
    const val MAX_OVERSHOOT_DP = 10f

    /** 多张胶囊同时退让/展开的阶梯错峰间隔（毫秒）。 */
    const val STAGGER_STEP_MS = 25L

    /** 弹簧收稳阈值。 */
    const val POSITION_EPSILON = 0.0012f
    const val VELOCITY_EPSILON = 0.008f

    data class SpringState(
        val position: Float,
        val velocity: Float,
    )

    data class TextFrame(
        val alpha: Float,
        /** 0f = 原始静止位置，1f = 最大向图标侧收拢偏移。 */
        val shiftFactor: Float,
        val done: Boolean,
    )

    /**
     * 二阶阻尼谐振子精确解析步进。
     * @param position 当前状态（0f = 展开态，1f = 圆标态）
     * @param velocity 当前速度（每秒）
     * @param target 目标状态（0f 或 1f）
     */
    fun stepSpring(
        position: Float,
        velocity: Float,
        target: Float,
        dampingRatio: Float,
        responseSec: Float,
        dtSec: Float,
    ): SpringState {
        if (dtSec <= 0f || !dtSec.isFinite()) return SpringState(position, velocity)
        val dt = dtSec.coerceAtMost(0.05f).toDouble()
        val zeta = dampingRatio.coerceAtLeast(0.1f).toDouble()
        val omega0 = (2.0 * PI) / responseSec.coerceAtLeast(0.05f).toDouble()
        val x0 = (position - target).toDouble()
        val v0 = velocity.toDouble()

        val nextX: Double
        val nextV: Double
        if (zeta < 0.9999) {
            val omegaD = omega0 * sqrt(1.0 - zeta * zeta)
            val decay = exp(-zeta * omega0 * dt)
            val cosPart = cos(omegaD * dt)
            val sinPart = sin(omegaD * dt)
            val a = x0
            val b = (v0 + zeta * omega0 * x0) / omegaD
            nextX = decay * (a * cosPart + b * sinPart)
            nextV = decay * (
                (b * omegaD - a * zeta * omega0) * cosPart -
                    (a * omegaD + b * zeta * omega0) * sinPart
                )
        } else if (zeta <= 1.0001) {
            val decay = exp(-omega0 * dt)
            val a = x0
            val b = v0 + omega0 * x0
            nextX = decay * (a + b * dt)
            nextV = decay * (b - omega0 * (a + b * dt))
        } else {
            val s = sqrt(zeta * zeta - 1.0)
            val r1 = -omega0 * (zeta - s)
            val r2 = -omega0 * (zeta + s)
            val c1 = (v0 - r2 * x0) / (r1 - r2)
            val c2 = x0 - c1
            val e1 = exp(r1 * dt)
            val e2 = exp(r2 * dt)
            nextX = c1 * e1 + c2 * e2
            nextV = c1 * r1 * e1 + c2 * r2 * e2
        }

        val outPos = (target + nextX).toFloat()
        val outVel = nextV.toFloat()
        return if (outPos.isFinite() && outVel.isFinite()) {
            SpringState(outPos, outVel)
        } else {
            SpringState(target, 0f)
        }
    }

    fun isSpringSettled(state: SpringState, target: Float): Boolean =
        abs(state.position - target) < POSITION_EPSILON && abs(state.velocity) < VELOCITY_EPSILON

    /**
     * 计算文字快速消失/显现帧参数（与几何弹簧解耦）。
     *
     * @param collapsing true = 收缩退场，false = 展开进场
     * @param elapsedSec 本次动画方向已过去的时间（秒）
     * @param startAlpha 本次方向切换瞬间的文字起始透明度（支持中途打断无缝衔接）
     * @param startShift 本次方向切换瞬间的文字起始位移因子 [0..1]
     */
    fun evalText(
        collapsing: Boolean,
        elapsedSec: Float,
        startAlpha: Float,
        startShift: Float,
    ): TextFrame {
        val t = elapsedSec.coerceAtLeast(0f)
        val a0 = startAlpha.coerceIn(0f, 1f)
        val s0 = startShift.coerceIn(0f, 1f)
        return if (collapsing) {
            val u = (t / COLLAPSE_TEXT_DURATION_SEC).coerceIn(0f, 1f)
            if (u >= 0.999f) {
                TextFrame(alpha = 0f, shiftFactor = 1f, done = true)
            } else {
                val eased = easeOutCubic(u)
                TextFrame(
                    alpha = lerp(a0, 0f, eased).coerceIn(0f, 1f),
                    shiftFactor = lerp(s0, 1f, eased).coerceIn(0f, 1f),
                    done = false,
                )
            }
        } else {
            // 中途打断时如果文字本身还留有一定可见度，缩短等待延迟，避免文字停滞感
            val delay = EXPAND_TEXT_DELAY_SEC * (1f - a0)
            if (t <= delay) {
                TextFrame(alpha = a0, shiftFactor = s0, done = false)
            } else {
                val u = ((t - delay) / EXPAND_TEXT_DURATION_SEC).coerceIn(0f, 1f)
                if (u >= 0.999f) {
                    TextFrame(alpha = 1f, shiftFactor = 0f, done = true)
                } else {
                    val eased = easeOutCubic(u)
                    TextFrame(
                        alpha = lerp(a0, 1f, eased).coerceIn(0f, 1f),
                        shiftFactor = lerp(s0, 0f, eased).coerceIn(0f, 1f),
                        done = false,
                    )
                }
            }
        }
    }

    /**
     * 锚点图标微动缩放：
     * - 收缩收口尾段轻柔微压再回正（0.955 → 1.0），赋予圆标落锁手感；
     * - 展开起步由 0.92 快速轻弹回 1.0，响应指尖点击。
     */
    fun evalIconScale(collapsing: Boolean, elapsedSec: Float, progressClamped: Float): Float {
        val p = progressClamped.coerceIn(0f, 1f)
        return if (collapsing) {
            if (p <= 0.50f) {
                1f
            } else {
                val u = ((p - 0.50f) / 0.50f).coerceIn(0f, 1f)
                val dip = sin(u * PI).toFloat()
                1f - 0.045f * dip
            }
        } else {
            val u = (elapsedSec / 0.14f).coerceIn(0f, 1f)
            0.92f + 0.08f * easeOutCubic(u)
        }
    }

    /**
     * 将物理进度映射为胶囊实时像素宽度：
     * - `progress in 0..1` 在 `[expandedWidth, collapsedSize]` 间插值；
     * - 展开轻微过冲（`progress < 0`）受 [maxOvershootPx] 与 [maxParentWidth] 双重保护，绝不撑破父容器。
     */
    fun resolveWidthPx(
        expandedWidth: Int,
        collapsedSize: Int,
        progress: Float,
        maxOvershootPx: Int,
        maxParentWidth: Int = Int.MAX_VALUE,
    ): Int {
        val raw = (expandedWidth + (collapsedSize - expandedWidth) * progress).roundToInt()
        val upper = minOf(expandedWidth + maxOvershootPx.coerceAtLeast(0), maxParentWidth)
            .coerceAtLeast(expandedWidth)
        return raw.coerceIn(collapsedSize, upper)
    }

    private fun easeOutCubic(u: Float): Float {
        val inv = 1f - u
        return 1f - inv * inv * inv
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
}
