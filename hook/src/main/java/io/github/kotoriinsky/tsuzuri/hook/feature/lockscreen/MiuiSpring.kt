package io.github.kotoriinsky.tsuzuri.hook.feature.lockscreen

import android.view.Choreographer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.cosh
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt

/**
 * 120Hz `Choreographer` 驱动的 MiuiX Folme 闭式阻尼物理弹簧引擎。
 *
 * 严格对齐 HyperOS 4 `miuix.animation.physics.SpringOperator` 的解析解：
 * 以 `(damping = ζ, response = T)` 定义角频率 `ω = 2π / T`，支持欠阻尼/临界阻尼/过阻尼，
 * 且天然可打断、保留当前速度与位移，在 120Hz 掉帧或手势接管时无任何数值发散与跳变。
 */
internal class MiuiSpring(
    initialValue: Float = 0f,
    private val valueThreshold: Float = 0.001f,
    private val velocityThreshold: Float = 0.01f,
    private val onUpdate: (Float) -> Unit,
    private val onEnd: ((Float) -> Unit)? = null,
) : Choreographer.FrameCallback {

    var value: Float = initialValue
        private set
    var velocity: Float = 0f
        private set
    var target: Float = initialValue
        private set
    var isRunning: Boolean = false
        private set

    private var damping: Double = 0.90
    private var response: Double = 0.32
    private var lastFrameNanos: Long = 0L

    /**
     * 向 [newTarget] 发起可打断 MiuiX 弹簧过渡；保留当前位移与速度（也可注入手势松手初速度）。
     */
    fun animateTo(
        newTarget: Float,
        damping: Float = 0.90f,
        response: Float = 0.32f,
        initialVelocity: Float? = null,
    ) {
        this.target = newTarget
        this.damping = damping.toDouble().coerceIn(0.15, 2.0)
        this.response = response.toDouble().coerceIn(0.08, 1.5)
        if (initialVelocity != null) {
            this.velocity = initialVelocity
        }
        if (abs(value - target) <= valueThreshold && abs(velocity) <= velocityThreshold) {
            snapTo(target)
            return
        }
        if (!isRunning) {
            isRunning = true
            lastFrameNanos = 0L
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    /** 立即定格到 [newValue]，取消未完成帧回调并同步通知回调（确保退出/切屏绝不卡死中间态）。 */
    fun snapTo(newValue: Float, notifyEnd: Boolean = true) {
        cancel()
        value = newValue
        target = newValue
        velocity = 0f
        onUpdate(value)
        if (notifyEnd) {
            onEnd?.invoke(value)
        }
    }

    fun cancel() {
        if (isRunning) {
            isRunning = false
            Choreographer.getInstance().removeFrameCallback(this)
        }
        lastFrameNanos = 0L
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!isRunning) return
        val dt = if (lastFrameNanos == 0L) {
            1.0 / 120.0
        } else {
            ((frameTimeNanos - lastFrameNanos) / 1_000_000_000.0).coerceIn(0.001, 0.05)
        }
        lastFrameNanos = frameTimeNanos

        step(dt)
        onUpdate(value)

        if (abs(value - target) <= valueThreshold && abs(velocity) <= velocityThreshold) {
            value = target
            velocity = 0f
            isRunning = false
            lastFrameNanos = 0L
            onUpdate(value)
            onEnd?.invoke(value)
        } else {
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun step(dt: Double) {
        val omega = (2.0 * PI) / response
        val zeta = damping
        val c = 2.0 * omega * zeta
        val x0 = (value - target).toDouble()
        val v0 = velocity.toDouble()
        val decay = exp(-0.5 * c * dt)

        val x: Double
        val v: Double
        when {
            zeta < 1.0 -> {
                val omegaD = omega * sqrt(1.0 - zeta * zeta)
                val b = (0.5 * c * x0 + v0) / omegaD
                val cosT = cos(omegaD * dt)
                val sinT = sin(omegaD * dt)
                x = (x0 * cosT + b * sinT) * decay
                v = ((b * cosT - x0 * sinT) * omegaD * decay) - (0.5 * c * x)
            }
            abs(zeta - 1.0) < 1e-4 -> {
                val b = 0.5 * c * x0 + v0
                x = (x0 + b * dt) * decay
                v = (b * decay) - (0.5 * c * x)
            }
            else -> {
                val omegaH = omega * sqrt(zeta * zeta - 1.0)
                val b = (0.5 * c * x0 + v0) / omegaH
                val coshT = cosh(omegaH * dt)
                val sinhT = sinh(omegaH * dt)
                x = (x0 * coshT + b * sinhT) * decay
                v = ((x0 * sinhT + b * coshT) * omegaH * decay) - (0.5 * c * x)
            }
        }
        value = (target + x).toFloat()
        velocity = v.toFloat()
    }

    companion object {
        // HyperOS 4 实测 MiuiX Folme 弹簧预设
        const val OPEN_DAMPING = 0.86f
        const val OPEN_RESPONSE = 0.36f
        const val CLOSE_DAMPING = 0.96f
        const val CLOSE_RESPONSE = 0.28f
        const val FLIP_DAMPING = 0.82f
        const val FLIP_RESPONSE = 0.32f
        const val PRESS_DAMPING = 0.88f
        const val PRESS_RESPONSE = 0.22f
    }
}
