package io.github.kotoriinsky.tsuzuri.hook.feature.flipsilent

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.Keys
import io.github.kotoriinsky.tsuzuri.core.ScopeTarget
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import io.github.kotoriinsky.tsuzuri.hook.feature.gesture.SystemUiEnv
import kotlin.math.abs

/**
 * 翻面静音 / 勿扰（`SystemUI`，支持热装卸）：
 *
 * 检测手机水平扣置（屏幕朝下且保持稳定 1.2s），自动切换为勿扰 / 静音 / 震动，
 * 并记录翻面前的原始状态；翻回正面或卸载特性时自动恢复（若期间用户手动调整过则尊重用户选择）。
 */
internal object FlipSilentFeature : Feature(Catalog.require(Catalog.FLIP_SILENT)) {

    private const val TAG = "FP-FlipSilent"
    // 兼容摄像头模组/手机壳垫高带来的轻微倾角
    private const val FACE_DOWN_Z_THRESHOLD = -7.5f
    private const val FACE_DOWN_XY_MAX = 5.2f
    private const val FACE_UP_Z_THRESHOLD = -4.0f
    private const val STABLE_HOLD_MS = 1200L
    private const val SCREEN_OFF_WINDOW_MS = 10_000L

    private val KEY_MODE = Keys.pref(Catalog.FLIP_SILENT, "mode")
    private val KEY_AUTO_RESTORE = Keys.pref(Catalog.FLIP_SILENT, "auto_restore")

    private val main = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var sensorManager: SensorManager? = null
    private var motionSensor: Sensor? = null
    private var screenReceiver: BroadcastReceiver? = null
    private var listenerRegistered = false
    private var faceDownSinceMs = 0L

    private var appliedByUs = false
    private var appliedMode: String? = null
    private var prevInterruptionFilter: Int? = null
    private var prevRingerMode: Int? = null

    private val stopAfterScreenOff = Runnable {
        if (!appliedByUs) unregisterSensor()
    }

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (!HookRegistry.prefs().isEnabled(key)) return
            val x = event.values.getOrNull(0) ?: return
            val y = event.values.getOrNull(1) ?: return
            val z = event.values.getOrNull(2) ?: return
            val now = System.currentTimeMillis()

            val isFaceDownFlat = z < FACE_DOWN_Z_THRESHOLD && abs(x) < FACE_DOWN_XY_MAX && abs(y) < FACE_DOWN_XY_MAX
            if (!appliedByUs) {
                if (isFaceDownFlat) {
                    if (faceDownSinceMs == 0L) {
                        faceDownSinceMs = now
                    } else if (now - faceDownSinceMs >= STABLE_HOLD_MS) {
                        applySilentState()
                    }
                } else {
                    faceDownSinceMs = 0L
                }
            } else if (z > FACE_UP_Z_THRESHOLD) {
                faceDownSinceMs = 0L
                if (HookRegistry.prefs().rawBoolean(KEY_AUTO_RESTORE, true)) {
                    restoreSilentState()
                } else {
                    clearSavedState()
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    override fun supportsProcess(processName: String, isSystemServer: Boolean) =
        !isSystemServer && processName == ScopeTarget.SYSTEM_UI.packageName

    override fun install(ctx: HookContext): InstallReport {
        val context = SystemUiEnv.context() ?: return InstallReport(0, notes = listOf("no_context"))
        appContext = context
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            ?: return InstallReport(0, notes = listOf("no_sensor_manager"))
        sensorManager = sm
        motionSensor = sm.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            ?: return InstallReport(0, notes = listOf("no_motion_sensor"))

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_ON -> {
                        main.removeCallbacks(stopAfterScreenOff)
                        registerSensor()
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        main.removeCallbacks(stopAfterScreenOff)
                        if (!appliedByUs) {
                            main.postDelayed(stopAfterScreenOff, SCREEN_OFF_WINDOW_MS)
                        }
                    }
                }
            }
        }
        context.registerReceiver(
            receiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
            Context.RECEIVER_NOT_EXPORTED,
        )
        screenReceiver = receiver
        registerSensor()
        ctx.log(Log.INFO, "[$TAG] 已启用翻面静音监听")
        return InstallReport(1)
    }

    private fun registerSensor() {
        if (listenerRegistered) return
        val sm = sensorManager ?: return
        val sensor = motionSensor ?: return
        listenerRegistered = sm.registerListener(sensorListener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
    }

    private fun unregisterSensor() {
        if (!listenerRegistered) return
        runCatching { sensorManager?.unregisterListener(sensorListener) }
        listenerRegistered = false
        faceDownSinceMs = 0L
    }

    private fun applySilentState() {
        val context = appContext ?: return
        val mode = HookRegistry.prefs().rawString(KEY_MODE, "dnd") ?: "dnd"
        when (mode) {
            "dnd" -> {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                val cur = nm.currentInterruptionFilter
                if (cur != NotificationManager.INTERRUPTION_FILTER_ALL) return
                prevInterruptionFilter = cur
                prevRingerMode = null
                appliedMode = "dnd"
                appliedByUs = true
                val ok = runCatching {
                    nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                    true
                }.getOrElse { firstErr ->
                    // SystemUI 有时未列入 notification_policy_access_packages，回退用系统级 setZenMode
                    runCatching {
                        val m = nm.javaClass.getMethod("setZenMode", Int::class.javaPrimitiveType, android.net.Uri::class.java, String::class.java)
                        m.invoke(nm, 1, null, TAG)
                        true
                    }.getOrElse { secondErr ->
                        Log.w(TAG, "[$TAG] 切换勿扰失败: first=$firstErr, fallback=$secondErr")
                        false
                    }
                }
                if (!ok) {
                    clearSavedState()
                } else {
                    Log.i(TAG, "[$TAG] 翻面扣置 → 已开启勿扰")
                }
            }
            "mute", "vibrate" -> {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
                val cur = am.ringerMode
                if (cur != AudioManager.RINGER_MODE_NORMAL) return
                val target = if (mode == "vibrate") AudioManager.RINGER_MODE_VIBRATE else AudioManager.RINGER_MODE_SILENT
                prevRingerMode = cur
                prevInterruptionFilter = null
                appliedMode = mode
                appliedByUs = true
                runCatching { am.ringerMode = target }
                    .onFailure { t ->
                        Log.w(TAG, "[$TAG] 切换 $mode 失败", t)
                        clearSavedState()
                    }
                    .onSuccess { Log.i(TAG, "[$TAG] 翻面扣置 → 已切换为 $mode") }
            }
        }
    }

    private fun restoreSilentState() {
        val context = appContext ?: return
        if (!appliedByUs) return
        when (appliedMode) {
            "dnd" -> {
                val prev = prevInterruptionFilter
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                if (prev != null && nm != null && nm.currentInterruptionFilter != prev) {
                    runCatching { nm.setInterruptionFilter(prev) }
                        .onFailure {
                            runCatching {
                                val m = nm.javaClass.getMethod("setZenMode", Int::class.javaPrimitiveType, android.net.Uri::class.java, String::class.java)
                                m.invoke(nm, 0, null, TAG)
                            }.onFailure { t -> Log.w(TAG, "[$TAG] 恢复勿扰前状态失败", t) }
                        }
                    Log.i(TAG, "[$TAG] 翻回正面 → 已恢复勿扰前状态")
                }
            }
            "mute", "vibrate" -> {
                val prev = prevRingerMode
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                val expected = if (appliedMode == "vibrate") AudioManager.RINGER_MODE_VIBRATE else AudioManager.RINGER_MODE_SILENT
                if (prev != null && am != null && am.ringerMode == expected) {
                    runCatching { am.ringerMode = prev }
                    Log.i(TAG, "[$TAG] 翻回正面 → 已恢复响铃前状态")
                }
            }
        }
        clearSavedState()
    }

    private fun clearSavedState() {
        appliedByUs = false
        appliedMode = null
        prevInterruptionFilter = null
        prevRingerMode = null
        faceDownSinceMs = 0L
    }

    override fun uninstall() {
        main.removeCallbacks(stopAfterScreenOff)
        restoreSilentState()
        unregisterSensor()
        screenReceiver?.let { r -> runCatching { appContext?.unregisterReceiver(r) } }
        screenReceiver = null
        appContext = null
        sensorManager = null
        motionSensor = null
        super.uninstall()
    }
}
