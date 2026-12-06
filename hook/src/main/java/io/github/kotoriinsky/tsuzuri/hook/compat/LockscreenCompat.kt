package io.github.kotoriinsky.tsuzuri.hook.compat

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import io.github.kotoriinsky.tsuzuri.core.CleanStatusBar
import io.github.kotoriinsky.tsuzuri.core.geometry.FingerSensor
import io.github.kotoriinsky.tsuzuri.core.geometry.FingerprintQuickGeometry
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * HyperOS 4 锁屏与媒体通知相关厂商私有类的反射封装。
 *
 * 所有厂商内部类名、字段名与方法名全部收口于此；找不到符号或签名变更时一律返回 `null` / `false`，
 * 由调用方优雅降级，绝不把异常抛进 SystemUI。
 */
internal object LockscreenCompat {

    const val CLS_MEDIA_CONTROLLER =
        "com.android.systemui.statusbar.notification.mediacontrol.MiuiMediaNotificationControllerImpl"
    const val CLS_MEDIA_HEADER =
        "com.android.systemui.statusbar.notification.mediacontrol.MiuiMediaHeaderView"
    const val CLS_KEYGUARD_BOTTOM_SECTION =
        "com.android.keyguard.blueprint.KeyguardBottomAreaSection"
    const val CLS_KEYGUARD_BOTTOM_INJECTOR =
        "com.android.keyguard.injector.KeyguardBottomAreaInjector"
    const val CLS_KEYGUARD_BOTTOM_VIEW =
        "com.android.systemui.statusbar.phone.KeyguardBottomAreaView"
    const val CLS_INDICATION_ROTATE =
        "com.android.systemui.keyguard.KeyguardIndicationRotateTextViewController"
    const val CLS_GXZW_ICON_VIEW =
        "com.miui.keyguard.biometrics.fod.MiuiGxzwIconView"
    const val CLS_GXZW_UTILS =
        "com.miui.keyguard.biometrics.fod.MiuiGxzwUtils"
    const val CLS_FACE_UNLOCK_VIEW =
        "com.miui.keyguard.biometrics.faceunlock.MiuiKeyguardFaceUnlockView"
    const val CLS_KEYGUARD_STATUSBAR =
        "com.android.systemui.statusbar.phone.MiuiKeyguardStatusBarView"
    const val CLS_NOTIF_FILTER =
        "com.android.systemui.statusbar.notification.policy.NotificationFilterController"
    const val CLS_CC_EVENT_HANDLER =
        "com.miui.systemui.controlcenter.container.ControlCenterEventHandlerImpl"
    const val CLS_NOTIF_LIST_STRATEGY =
        "com.miui.systemui.notification.view.strategy.KeyguardNotificationListStateStrategy"
    const val CLS_KEYGUARD_REPO_BOTTOM_LAMBDA =
        "com.miui.systemui.keyguard.data.repository.MiuiKeyguardRepositoryImpl\$notificationBottomOnKeyguard\$2\$1"
    const val CLS_NOTIF_LISTENER =
        "com.android.systemui.statusbar.notification.MiuiNotificationListener"
    const val CLS_NOTIF_LISTENER_AOSP =
        "com.android.systemui.statusbar.NotificationListener"
    const val CLS_MIUI_CHARGE_MANAGER =
        "com.miui.charge.MiuiChargeManager"

    fun loadClassOrNull(cl: ClassLoader, name: String): Class<*>? =
        runCatching { Class.forName(name, false, cl) }.getOrNull()

    fun findField(clazz: Class<*>, name: String): Field? {
        var c: Class<*>? = clazz
        while (c != null) {
            val f = runCatching { c.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
            if (f != null) return f
            c = c.superclass
        }
        return null
    }

    fun getField(obj: Any?, name: String): Any? {
        if (obj == null) return null
        return runCatching { findField(obj.javaClass, name)?.get(obj) }.getOrNull()
    }

    fun getBooleanField(obj: Any?, name: String, default: Boolean = false): Boolean =
        (getField(obj, name) as? Boolean) ?: default

    fun getIntField(obj: Any?, name: String, default: Int = 0): Int =
        (getField(obj, name) as? Number)?.toInt() ?: default

    fun findNoArgMethod(clazz: Class<*>, name: String): Method? {
        var c: Class<*>? = clazz
        while (c != null) {
            val m = runCatching { c.getDeclaredMethod(name).apply { isAccessible = true } }.getOrNull()
            if (m != null) return m
            c = c.superclass
        }
        return null
    }

    fun callNoArg(obj: Any?, name: String): Any? {
        if (obj == null) return null
        return runCatching { findNoArgMethod(obj.javaClass, name)?.invoke(obj) }.getOrNull()
    }

    fun isKeyguardLocked(context: Context?): Boolean {
        if (context == null) return false
        return runCatching {
            val km = context.getSystemService(KeyguardManager::class.java)
            km?.isKeyguardLocked == true
        }.getOrDefault(false)
    }

    /**
     * 通过 `SystemProperties` 读取只读属性（SystemUI 进程内直接反射 `android.os.SystemProperties`）。
     */
    fun getSystemProperty(key: String, default: String = ""): String = runCatching {
        val sp = Class.forName("android.os.SystemProperties")
        val m = sp.getMethod("get", String::class.java, String::class.java)
        (m.invoke(null, key, default) as? String) ?: default
    }.getOrDefault(default)

    /**
     * 读取屏下指纹圆心与半径（屏幕 px）。
     * 优先读 `MiuiGxzwUtils` 运行时字段，其次读硬件系统属性，最后回退标准比例。
     */
    fun readFingerSensor(context: Context, classLoader: ClassLoader): FingerSensor {
        val dm = context.resources.displayMetrics
        val sw = dm.widthPixels.toFloat().coerceAtLeast(1f)
        val sh = dm.heightPixels.toFloat().coerceAtLeast(1f)

        val gxzw = loadClassOrNull(classLoader, CLS_GXZW_UTILS)
        if (gxzw != null) {
            runCatching {
                gxzw.getDeclaredMethod("caculateGxzwIconSize", Context::class.java)
                    .apply { isAccessible = true }
                    .invoke(null, context)
            }
            val x = runCatching { gxzw.getDeclaredField("GXZW_ICON_X").apply { isAccessible = true }.getInt(null) }.getOrDefault(-1)
            val y = runCatching { gxzw.getDeclaredField("GXZW_ICON_Y").apply { isAccessible = true }.getInt(null) }.getOrDefault(-1)
            val yOff = runCatching { gxzw.getDeclaredField("mGxzwIconYOffset").apply { isAccessible = true }.getInt(null) }.getOrDefault(0)
            val w = runCatching { gxzw.getDeclaredField("GXZW_ICON_WIDTH").apply { isAccessible = true }.getInt(null) }.getOrDefault(-1)
            val h = runCatching { gxzw.getDeclaredField("GXZW_ICON_HEIGHT").apply { isAccessible = true }.getInt(null) }.getOrDefault(-1)
            if (x >= 0 && y >= 0 && w > 0 && h > 0) {
                return FingerSensor(
                    centerX = x + w * 0.5f,
                    centerY = (y + yOff) + h * 0.5f,
                    radius = maxOf(w, h) * 0.5f,
                )
            }
        }

        val xy = getSystemProperty("persist.vendor.sys.fp.fod.location.X_Y")
        val wh = getSystemProperty("persist.vendor.sys.fp.fod.size.width_height")
        val defRes = getSystemProperty("persist.sys.miui_default_resolution")
        val xyParts = xy.split(",")
        val whParts = wh.split(",")
        val resParts = defRes.split("x", "X")
        if (xyParts.size == 2 && whParts.size == 2) {
            val fx = xyParts[0].trim().toIntOrNull() ?: -1
            val fy = xyParts[1].trim().toIntOrNull() ?: -1
            val fw = whParts[0].trim().toIntOrNull() ?: -1
            val fh = whParts[1].trim().toIntOrNull() ?: -1
            val pw = resParts.getOrNull(0)?.trim()?.toIntOrNull() ?: sw.toInt()
            val ph = resParts.getOrNull(1)?.trim()?.toIntOrNull() ?: sh.toInt()
            return FingerprintQuickGeometry.resolveFingerSensor(
                screenWidthPx = sw,
                screenHeightPx = sh,
                physicalWidthPx = pw,
                physicalHeightPx = ph,
                fodX = fx,
                fodY = fy,
                fodWidth = fw,
                fodHeight = fh,
            )
        }
        return FingerprintQuickGeometry.resolveFingerSensor(sw, sh)
    }

    /** 查找当前进程内 HyperOS 超级岛顶层窗口根视图（同 `CleanStatusBarFeature` 机制）。 */
    fun findDynamicIslandViews(): List<View> = runCatching {
        val g = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        val views = g.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(g) as List<*>
        val params = g.javaClass.getDeclaredField("mParams").apply { isAccessible = true }.get(g) as List<*>
        val out = ArrayList<View>(2)
        for (i in views.indices) {
            val v = views[i] as? View ?: continue
            val lp = params.getOrNull(i) as? WindowManager.LayoutParams ?: continue
            if (lp.title?.toString() == CleanStatusBar.ISLAND_WINDOW_TITLE) {
                out += v
            }
        }
        out
    }.getOrDefault(emptyList())

    /** 触发系统息屏（SystemUI 拥有 `DEVICE_POWER` 权限）。 */
    fun goToSleep(context: Context): Boolean = runCatching {
        val pm = context.getSystemService(PowerManager::class.java) ?: return false
        val m = PowerManager::class.java.getMethod("goToSleep", Long::class.javaPrimitiveType)
        m.invoke(pm, SystemClock.uptimeMillis())
        true
    }.getOrDefault(false)
}
