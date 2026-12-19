package io.github.kotoriinsky.tsuzuri.hook.feature.transitisland

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager

/**
 * 地铁岛挂着时读气压和加速度，供停站检测用；岛收起就停，平时不占传感器也不持锁。
 *
 * 没有气压计的设备不启动：只靠加速度判停站已被实录证明不可用（手上动作盖住列车）。
 * 回调在自己的线程上。
 */
internal class RideSensors(
    private val onPressure: (Long, Float) -> Unit,
    private val onAccel: (Long, Float, Float, Float) -> Unit,
    private val log: (Int, String, Throwable?) -> Unit,
) {
    private var thread: HandlerThread? = null
    private var manager: SensorManager? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val t = e.timestamp / 1_000_000L
            runCatching {
                when (e.sensor.type) {
                    Sensor.TYPE_PRESSURE -> onPressure(t, e.values[0])
                    Sensor.TYPE_ACCELEROMETER -> onAccel(t, e.values[0], e.values[1], e.values[2])
                }
            }.onFailure {
                log(android.util.Log.WARN, "停站检测异常，本程停用", it)
                stop()
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    @Synchronized
    fun start(c: Context) {
        if (thread != null) return
        val sm = c.getSystemService(SensorManager::class.java) ?: return
        val baro = sm.getDefaultSensor(Sensor.TYPE_PRESSURE) ?: return
        val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        val th = HandlerThread("tsuzuri-ride").apply { start() }
        val h = Handler(th.looper)
        thread = th
        manager = sm
        val ok = runCatching {
            // 采样率与录制标定时一致；加速度攒 1 秒一批，少唤醒
            sm.registerListener(listener, baro, PRESSURE_US, 0, h) &&
                sm.registerListener(listener, accel, ACCEL_US, ACCEL_LATENCY_US, h)
        }.getOrDefault(false)
        if (!ok) {
            log(android.util.Log.WARN, "注册气压 / 加速度失败，只按报站显示", null)
            stop()
            return
        }
        // 息屏后 CPU 休眠会丢采样，断档就判不出停站
        wakeLock = runCatching {
            c.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tsuzuri:ride")
                ?.apply {
                    setReferenceCounted(false)
                    acquire(MAX_MS)
                }
        }.onFailure { log(android.util.Log.WARN, "持锁失败，息屏后可能漏站", it) }.getOrNull()
        log(android.util.Log.INFO, "停站检测已启动 wakelock=${wakeLock?.isHeld == true}", null)
    }

    @Synchronized
    fun stop() {
        val th = thread ?: return
        runCatching { manager?.unregisterListener(listener) }
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        th.quitSafely()
        thread = null
        manager = null
        wakeLock = null
        log(android.util.Log.INFO, "停站检测已停止", null)
    }

    private companion object {
        const val PRESSURE_US = 1_000_000
        const val ACCEL_US = 100_000
        const val ACCEL_LATENCY_US = 1_000_000
        const val MAX_MS = 2L * 60L * 60L * 1000L
    }
}
