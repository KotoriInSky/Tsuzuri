package io.github.kotoriinsky.tsuzuri.hook.feature.flipsilent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.os.Bundle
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
import org.json.JSONArray
import org.json.JSONObject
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
    private const val CHANNEL_ID = "tsuzuri_flip_silent"
    private const val ISLAND_ID = 0x54534653
    private const val PIC_ICON = "flip_silent_icon"
    private const val PIC_RESTORE = "flip_silent_restore"
    private const val RESTORE_ACTION_KEY = "flip_silent_restore_btn"
    private const val ACTION_RESTORE_FROM_ISLAND = "io.github.kotoriinsky.tsuzuri.FLIP_SILENT_RESTORE"
    private const val RESTORE_DISMISS_MS = 2400L

    private val KEY_MODE = Keys.pref(Catalog.FLIP_SILENT, "mode")
    private val KEY_AUTO_RESTORE = Keys.pref(Catalog.FLIP_SILENT, "auto_restore")

    private val main = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var sensorManager: SensorManager? = null
    private var motionSensor: Sensor? = null
    private var screenReceiver: BroadcastReceiver? = null
    private var restoreReceiver: BroadcastReceiver? = null
    private var listenerRegistered = false
    private var faceDownSinceMs = 0L

    private var appliedByUs = false
    private var appliedMode: String? = null
    private var prevInterruptionFilter: Int? = null
    private var prevRingerMode: Int? = null

    private val stopAfterScreenOff = Runnable {
        if (!appliedByUs) unregisterSensor()
    }
    private val dismissIsland = Runnable {
        cancelIsland()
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
        val restoreRec = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                restoreSilentState(showRestoredIsland = true)
            }
        }
        runCatching {
            context.registerReceiver(restoreRec, IntentFilter(ACTION_RESTORE_FROM_ISLAND), Context.RECEIVER_NOT_EXPORTED)
            restoreReceiver = restoreRec
        }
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
                    showFocusIsland(title = "已开启勿扰", subtitle = "翻回正面自动恢复", showRestoreBtn = true)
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
                    .onSuccess {
                        Log.i(TAG, "[$TAG] 翻面扣置 → 已切换为 $mode（由系统自带 vol_island_notify 提示）")
                    }
            }
        }
    }

    private fun restoreSilentState(showRestoredIsland: Boolean = true) {
        val context = appContext ?: return
        if (!appliedByUs) return
        var restored = false
        when (appliedMode) {
            "dnd" -> {
                val prev = prevInterruptionFilter
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                if (prev != null && nm != null && nm.currentInterruptionFilter != prev) {
                    runCatching { nm.setInterruptionFilter(prev); restored = true }
                        .onFailure {
                            runCatching {
                                val m = nm.javaClass.getMethod("setZenMode", Int::class.javaPrimitiveType, android.net.Uri::class.java, String::class.java)
                                m.invoke(nm, 0, null, TAG)
                                restored = true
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
                    runCatching { am.ringerMode = prev; restored = true }
                    Log.i(TAG, "[$TAG] 翻回正面 → 已恢复响铃前状态")
                }
            }
        }
        val wasDnd = appliedMode == "dnd"
        clearSavedState()
        if (showRestoredIsland && restored && wasDnd) {
            showFocusIsland(title = "已恢复响铃", subtitle = "翻面勿扰已解除", showRestoreBtn = false)
            main.removeCallbacks(dismissIsland)
            main.postDelayed(dismissIsland, RESTORE_DISMISS_MS)
        } else {
            cancelIsland()
        }
    }

    private fun showFocusIsland(title: String, subtitle: String, showRestoreBtn: Boolean) {
        val context = appContext ?: return
        main.removeCallbacks(dismissIsland)
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "翻面静音提示", NotificationManager.IMPORTANCE_LOW).apply {
                    setSound(null, null)
                    enableVibration(false)
                },
            )
            val moonIcon = Icon.createWithBitmap(drawMoonBitmap())
            val restoreIcon = Icon.createWithBitmap(drawRestoreBitmap())
            val restoreIntent = Intent(ACTION_RESTORE_FROM_ISLAND).setPackage(context.packageName)
            val restorePending = PendingIntent.getBroadcast(
                context,
                ISLAND_ID,
                restoreIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

            val picture = JSONObject().put("type", 1).put("pic", PIC_ICON).put("picDark", PIC_ICON)
            val param = JSONObject()
                .put("protocol", 1)
                .put("updatable", true)
                .put("enableFloat", true)
                .put("timeout", if (showRestoreBtn) Int.MAX_VALUE else 3)
                .put("isShowNotification", false)
                .put("islandFirstFloat", true)
                .put("business", "tsuzuri_flip_silent")
                .put("notifyId", "com.android.systemui.$CHANNEL_ID")
                .put("content", title)
                .put("ticker", title)
                .put("aodTitle", title)
                .put("tickerPic", PIC_ICON)
                .put("tickerPicDark", PIC_ICON)
                .put("aodPic", PIC_ICON)
                .put(
                    "param_island",
                    JSONObject()
                        .put("islandPriority", 1)
                        .put("islandTimeout", if (showRestoreBtn) Int.MAX_VALUE else 3)
                        .put("islandProperty", 2)
                        .put(
                            "bigIslandArea",
                            JSONObject()
                                .put(
                                    "imageTextInfoLeft",
                                    JSONObject()
                                        .put("type", 1)
                                        .put("picInfo", picture)
                                        .put("textInfo", JSONObject().put("title", "")),
                                )
                                .put("textInfo", JSONObject().put("title", title)),
                        )
                        .put("smallIslandArea", JSONObject().put("picInfo", picture)),
                )
                .put(
                    "iconTextInfo",
                    JSONObject()
                        .put("animIconInfo", JSONObject().put("type", 0).put("src", PIC_ICON).put("srcDark", PIC_ICON))
                        .put("title", title)
                        .put("content", subtitle),
                )
            if (showRestoreBtn) {
                param.put(
                    "actions",
                    JSONArray().put(
                        JSONObject()
                            .put("type", 2)
                            .put("action", RESTORE_ACTION_KEY)
                            .put("actionTitle", "恢复")
                            .put("actionIntentType", 2)
                            .put("actionIntent", restoreIntent.toUri(Intent.URI_INTENT_SCHEME)),
                    ),
                )
            }

            val island = Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(moonIcon)
                .setContentTitle(title)
                .setOngoing(showRestoreBtn)
                .setAutoCancel(!showRestoreBtn)
            island.extras.putBoolean("show_notification", false)
            island.extras.putString("miui.focus.param", JSONObject().put("param_v2", param).toString())
            island.extras.putBundle(
                "miui.focus.pics",
                Bundle().apply {
                    putParcelable(PIC_ICON, moonIcon)
                    putParcelable(PIC_RESTORE, restoreIcon)
                },
            )
            if (showRestoreBtn) {
                island.extras.putBundle(
                    "miui.focus.actions",
                    Bundle().apply {
                        putParcelable(RESTORE_ACTION_KEY, Notification.Action.Builder(restoreIcon, "恢复", restorePending).build())
                    },
                )
            }
            manager.notify(ISLAND_ID, island.build())
        }.onFailure { t ->
            Log.w(TAG, "[$TAG] 发送超级岛提示失败", t)
        }
    }

    private fun cancelIsland() {
        val context = appContext ?: return
        runCatching {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancel(ISLAND_ID)
        }
    }

    private fun drawMoonBitmap(): Bitmap {
        val bmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(122, 114, 255)
        }
        canvas.drawCircle(48f, 48f, 38f, p)
        val cut = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR)
        }
        canvas.drawCircle(64f, 34f, 28f, cut)
        return bmp
    }

    private fun drawRestoreBitmap(): Bitmap {
        val bmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 8f
            strokeCap = Paint.Cap.ROUND
        }
        canvas.drawArc(RectF(24f, 24f, 72f, 72f), 40f, 280f, false, p)
        return bmp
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
        main.removeCallbacks(dismissIsland)
        restoreSilentState(showRestoredIsland = false)
        cancelIsland()
        unregisterSensor()
        screenReceiver?.let { r -> runCatching { appContext?.unregisterReceiver(r) } }
        restoreReceiver?.let { r -> runCatching { appContext?.unregisterReceiver(r) } }
        screenReceiver = null
        restoreReceiver = null
        appContext = null
        sensorManager = null
        motionSensor = null
        super.uninstall()
    }
}
