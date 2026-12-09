package io.github.kotoriinsky.tsuzuri.hook.compat

import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import io.github.kotoriinsky.tsuzuri.core.CleanStatusBar
import io.github.kotoriinsky.tsuzuri.core.LockscreenNowBar
import io.github.kotoriinsky.tsuzuri.core.geometry.FingerSensor
import io.github.kotoriinsky.tsuzuri.core.geometry.FingerprintQuickGeometry
import io.github.kotoriinsky.tsuzuri.core.geometry.LockscreenNowBarGeometry
import io.github.kotoriinsky.tsuzuri.core.geometry.ShortcutMetrics
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import kotlin.math.abs
import kotlin.math.roundToInt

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
    const val CLS_KEYGUARD_BOTTOM_MIUI_CB =
        "com.android.keyguard.injector.KeyguardBottomAreaInjector\$mMiuiKeyguardUpdateMonitorCallback\$1"
    const val CLS_SHORTCUT_CONTROLLER =
        "com.android.keyguard.shortcut.MiuiShortcutController"
    const val CLS_STATUS_BAR_STATE_CTRL =
        "com.android.systemui.statusbar.StatusBarStateControllerImpl"
    const val CLS_NOTIFI_FULL_AOD =
        "com.android.systemui.statusbar.notification.fullaod.NotifiFullAodController"
    const val CLS_NOTIFI_FULL_AOD_INTERFACE =
        "com.android.systemui.statusbar.notification.fullaod.INotifiFullAodListener"
    const val CLS_NOTIFI_FULL_AOD_LISTENER =
        "com.android.systemui.statusbar.notification.fullaod.NotifiFullAodController\$FullAodTransitionListener"
    const val CLS_KG_NOTIF_VISIBILITY =
        "com.android.systemui.statusbar.notification.interruption.KeyguardNotificationVisibilityProviderImpl"
    const val CLS_DEPENDENCY =
        "com.android.systemui.Dependency"
    const val CLS_ACTIVITY_STARTER =
        "com.android.systemui.plugins.ActivityStarter"
    const val CLS_MIUI_BLUR_UTILS =
        "miuix.core.util.MiuiBlurUtils"
    const val CLS_INDICATION_ROTATE =
        "com.android.systemui.keyguard.KeyguardIndicationRotateTextViewController"
    const val CLS_INDICATION_CONTROLLER =
        "com.android.systemui.statusbar.KeyguardIndicationController"
    const val CLS_INDICATION_INJECTOR =
        "com.android.keyguard.injector.KeyguardIndicationInjector"
    const val CLS_NOTIF_NUM_STATE_VIEW =
        "com.miui.systemui.notification.view.NotificationNumStateView"
    const val CLS_NUM_STATE_ANIMATE_EXT =
        "com.miui.systemui.notification.ext.NumStateViewAnimateExt"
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
    const val CLS_FOCUS_COORDINATOR_BEFORE_FILTER =
        "com.android.systemui.statusbar.notification.focus.FocusCoordinator\$3"
    const val CLS_FOCUS_COORDINATOR_LISTENER =
        "com.android.systemui.statusbar.notification.focus.FocusCoordinator\$4"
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

    fun findMethodInHierarchy(clazz: Class<*>, name: String, vararg paramTypes: Class<*>): Method? {
        var c: Class<*>? = clazz
        while (c != null) {
            val m = runCatching { c.getDeclaredMethod(name, *paramTypes).apply { isAccessible = true } }.getOrNull()
            if (m != null) return m
            c = c.superclass
        }
        return null
    }

    /**
     * 直接向 NMS 取监听者可见的全部活跃通知 key，绕开 SystemUI 改写过的 `getActiveNotifications()`
     * （那条路径会过插件过滤、逐条查 ContentProvider，常驻岛会被滤掉）。
     * 取不到返回 null，调用方应跳过对账。
     */
    fun nmsActiveNotificationKeys(listener: Any?): Set<String>? {
        if (listener == null) return null
        return runCatching {
            val nls = android.service.notification.NotificationListenerService::class.java
            val nm = findNoArgMethod(nls, "getNotificationInterface")?.invoke(listener) ?: return null
            val wrapper = findField(nls, "mWrapper")?.get(listener) ?: return null
            val call = nm.javaClass.methods.firstOrNull {
                it.name == "getActiveNotificationsFromListener" && it.parameterTypes.size == 3
            } ?: return null
            val slice = call.invoke(nm, wrapper, null, 0) ?: return null
            val list = callNoArg(slice, "getList") as? List<*> ?: return null
            list.mapNotNullTo(HashSet()) { (it as? android.service.notification.StatusBarNotification)?.key }
        }.getOrNull()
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

    /**
     * 读取锁屏底部左右快捷方式在 `KeyguardBottomAreaView` 坐标系中的真实中心与半径。
     *
     * 优先实测 `keyguard_shortcut_container` / `shortcut_view_left_layout` / `shortcut_view_right_layout`，
     * 未完成首次布局时回退 `R.dimen.keyguard_affordance_fixed_height` / `fixed_width`。
     */
    fun readShortcutMetrics(bottomContainer: ViewGroup): ShortcutMetrics {
        val ctx = bottomContainer.context
        val dm = ctx.resources.displayMetrics
        val density = dm.density
        val sw = (if (bottomContainer.width > 0) bottomContainer.width else dm.widthPixels).toFloat()
        val sh = (if (bottomContainer.height > 0) bottomContainer.height else dm.heightPixels).toFloat()
        val iconR = LockscreenNowBarGeometry.SHORTCUT_RADIUS_DP * density

        val shortcutContainer = findShortcutContainer(bottomContainer)
        if (shortcutContainer != null && shortcutContainer.width > 0 && shortcutContainer.height > 0) {
            val containerTop = shortcutContainer.top.toFloat()
            val containerH = shortcutContainer.height.toFloat()
            val centerY = containerTop + containerH * 0.5f

            val leftId = ctx.resources.getIdentifier("shortcut_view_left_layout", "id", ctx.packageName)
            val rightId = ctx.resources.getIdentifier("shortcut_view_right_layout", "id", ctx.packageName)
            val leftView = if (leftId != 0) shortcutContainer.findViewById<View>(leftId) else null
            val rightView = if (rightId != 0) shortcutContainer.findViewById<View>(rightId) else null

            val leftCenterX = if (leftView != null && leftView.width > 0) {
                leftView.left + leftView.width * 0.5f
            } else {
                containerH * 0.5f
            }
            val rightCenterX = if (rightView != null && rightView.width > 0) {
                rightView.left + rightView.width * 0.5f
            } else {
                shortcutContainer.width - containerH * 0.5f
            }
            return ShortcutMetrics(
                leftCenterX = leftCenterX,
                rightCenterX = rightCenterX,
                centerY = centerY,
                iconRadiusPx = iconR,
            )
        }

        val fixedHId = ctx.resources.getIdentifier("keyguard_affordance_fixed_height", "dimen", ctx.packageName)
        val fixedWId = ctx.resources.getIdentifier("keyguard_affordance_fixed_width", "dimen", ctx.packageName)
        val fixedH = if (fixedHId != 0) runCatching { ctx.resources.getDimension(fixedHId) }.getOrDefault(0f) else 0f
        val fixedW = if (fixedWId != 0) runCatching { ctx.resources.getDimension(fixedWId) }.getOrDefault(0f) else 0f
        if (fixedH > 0f && fixedW > 0f) {
            return ShortcutMetrics(
                leftCenterX = fixedW * 0.5f,
                rightCenterX = sw - fixedW * 0.5f,
                centerY = sh - fixedH * 0.5f,
                iconRadiusPx = iconR,
            )
        }
        return LockscreenNowBarGeometry.defaultShortcuts(sw, sh, density)
    }

    fun findShortcutContainer(bottomContainer: ViewGroup): View? {
        val ctx = bottomContainer.context
        val id = ctx.resources.getIdentifier("keyguard_shortcut_container", "id", ctx.packageName)
        return if (id != 0) bottomContainer.findViewById(id) else null
    }

    /**
     * 为挂载到宿主容器（特别是 `KeyguardRootView` 等 `ConstraintLayout`）的铺满覆层构造匹配的 `LayoutParams`。
     *
     * 当宿主为 `ConstraintLayout` 时，使用宿主自身类加载器构造 `ConstraintLayout.LayoutParams` 并四边约束到
     * `PARENT_ID (0)`，避免 SystemUI 后续调用 `ConstraintSet.clone / applyTo` 时丢失位置或尺寸。
     */
    fun createMatchParentLayoutParams(parent: ViewGroup): ViewGroup.LayoutParams {
        val cl = parent.javaClass.classLoader
        val isConstraintLayout = runCatching {
            var c: Class<*>? = parent.javaClass
            var hit = false
            while (c != null) {
                if (c.name == "androidx.constraintlayout.widget.ConstraintLayout") {
                    hit = true
                    break
                }
                c = c.superclass
            }
            hit
        }.getOrDefault(false)

        if (isConstraintLayout && cl != null) {
            val lp = runCatching {
                val lpCls = Class.forName(
                    "androidx.constraintlayout.widget.ConstraintLayout\$LayoutParams",
                    false,
                    cl,
                )
                val ctor = lpCls.getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                val instance = ctor.newInstance(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ) as ViewGroup.LayoutParams
                for (fieldName in arrayOf("startToStart", "endToEnd", "topToTop", "bottomToBottom", "leftToLeft", "rightToRight")) {
                    runCatching { lpCls.getField(fieldName).setInt(instance, 0) }
                }
                instance
            }.getOrNull()
            if (lp != null) return lp
        }
        return ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
    }

    fun isSystemNightMode(context: Context?): Boolean {
        if (context == null) return true
        return runCatching {
            val uiMode = context.resources.configuration.uiMode
            (uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
        }.getOrDefault(true)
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

    /**
     * 在当前 SystemUI 进程已挂载的窗口视图树中查找 `KeyguardBottomAreaView`。
     * 用于 `autoHotReload` 热重载后无需重启 SystemUI 即可立刻重挂 `NowBarOverlayView`。
     */
    fun findAttachedKeyguardBottomView(): ViewGroup? = runCatching {
        val g = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        val views = g.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(g) as List<*>
        for (v in views) {
            val vg = v as? ViewGroup ?: continue
            val hit = findViewByClassName(vg, CLS_KEYGUARD_BOTTOM_VIEW)
            if (hit != null) return@runCatching hit
        }
        null
    }.getOrNull()

    private fun findViewByClassName(root: ViewGroup, className: String): ViewGroup? {
        if (root.javaClass.name == className) return root
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i) as? ViewGroup ?: continue
            val hit = findViewByClassName(child, className)
            if (hit != null) return hit
        }
        return null
    }

    /** 在当前进程已挂载的所有窗口树中查找指定类名的视图（用于热重载后立即捕获已有宿主视图）。 */
    fun findAttachedViewsByClassName(className: String): List<View> = runCatching {
        val g = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        val views = g.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(g) as List<*>
        val out = ArrayList<View>(2)
        fun walk(v: View) {
            if (v.javaClass.name == className) out += v
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    v.getChildAt(i)?.let { walk(it) }
                }
            }
        }
        for (v in views) {
            if (v is View) walk(v)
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

    // ── HyperOS 4 MiuiX 原生双层硬件模糊 / 元素混色 / 液态玻璃 / 阴影 ────────

    private val mSetBgBlurMode: Method? by lazy {
        runCatching { View::class.java.getMethod("setMiBackgroundBlurMode", Int::class.javaPrimitiveType) }.getOrNull()
    }
    private val mSetBgBlurRadius: Method? by lazy {
        runCatching { View::class.java.getMethod("setMiBackgroundBlurRadius", Int::class.javaPrimitiveType) }.getOrNull()
    }
    private val mSetPassWindowBlur: Method? by lazy {
        runCatching { View::class.java.getMethod("setPassWindowBlurEnabled", Boolean::class.javaPrimitiveType) }.getOrNull()
    }
    private val mSetViewBlurMode: Method? by lazy {
        runCatching { View::class.java.getMethod("setMiViewBlurMode", Int::class.javaPrimitiveType) }.getOrNull()
    }
    private val mSetMiBlurWinType: Method? by lazy {
        runCatching { View::class.java.getMethod("setMiBlurWinType", Int::class.javaPrimitiveType) }.getOrNull()
    }
    private val mClearBlendColor: Method? by lazy {
        runCatching { View::class.java.getMethod("clearMiBackgroundBlendColor") }.getOrNull()
    }
    private val mAddBlendColor: Method? by lazy {
        runCatching {
            View::class.java.getMethod(
                "addMiBackgroundBlendColor",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
    }
    private val mSetMaterialType: Method? by lazy {
        runCatching { View::class.java.getMethod("setMiViewMaterialType", Int::class.javaPrimitiveType) }.getOrNull()
    }
    private val mSetGlassParams: Method? by lazy {
        runCatching { View::class.java.getMethod("setMiGlass", FloatArray::class.java) }.getOrNull()
    }
    private val mSetGlassBlurRadius: Method? by lazy {
        runCatching {
            View::class.java.getDeclaredMethod(
                "setMiGlassBlurRadius",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }
        }.getOrNull()
    }
    private val mSetGlassSdfMaxSize: Method? by lazy {
        runCatching {
            View::class.java.getDeclaredMethod(
                "setMiGlassSdfMaxSize",
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
            ).apply { isAccessible = true }
        }.getOrNull()
    }
    private val mSetMiShadow: Method? by lazy {
        runCatching {
            View::class.java.getMethod(
                "setMiShadow",
                Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
            )
        }.getOrNull()
    }

    /** 缓存 SystemUI 锁屏混色、液态玻璃与 MiuiX 卡片尺寸资源，避免每帧重复查询 Resources。 */
    internal data class MiuiMaterialTokens(
        val blurRadiusPx: Int,
        val glassSmallBlurRadiusPx: Int,
        val glassBigBlurRadiusPx: Int,
        val cardRadiusPx: Float,
        val sidePaddingPx: Float,
        val solidLightBg: Int,
        val solidDarkBg: Int,
        val lightColor1: Int,
        val lightColor2: Int,
        val darkColor1: Int,
        val darkColor2: Int,
        val mode1: Int,
        val mode2: Int,
        val glassAwakeParams: FloatArray?,
        val glassFullAodParams: FloatArray?,
    )

    @Volatile private var cachedTokens: MiuiMaterialTokens? = null

    fun resolveMaterialTokens(context: Context): MiuiMaterialTokens {
        cachedTokens?.let { return it }
        val pkg = context.packageName
        val density = context.resources.displayMetrics.density

        val lightCtx = runCatching {
            val cfg = Configuration(context.resources.configuration)
            cfg.uiMode = (cfg.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_NO
            context.createConfigurationContext(cfg)
        }.getOrDefault(context)

        val darkCtx = runCatching {
            val cfg = Configuration(context.resources.configuration)
            cfg.uiMode = (cfg.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
            context.createConfigurationContext(cfg)
        }.getOrDefault(context)

        fun readColor(ctx: Context, name: String, fallback: Int): Int {
            val id = ctx.resources.getIdentifier(name, "color", pkg)
            return if (id != 0) runCatching { ctx.resources.getColor(id, ctx.theme) }.getOrDefault(fallback) else fallback
        }

        fun readInt(name: String, fallback: Int): Int {
            val id = context.resources.getIdentifier(name, "integer", pkg)
            return if (id != 0) runCatching { context.resources.getInteger(id) }.getOrDefault(fallback) else fallback
        }

        fun readDimenPx(name: String, fallbackPx: Int): Int {
            val id = context.resources.getIdentifier(name, "dimen", pkg)
            return if (id != 0) runCatching { context.resources.getDimensionPixelSize(id) }.getOrDefault(fallbackPx) else fallbackPx
        }

        fun readDimenFloat(name: String, fallbackPx: Float): Float {
            val id = context.resources.getIdentifier(name, "dimen", pkg)
            return if (id != 0) runCatching { context.resources.getDimension(id) }.getOrDefault(fallbackPx) else fallbackPx
        }

        fun readFloatArray(name: String): FloatArray? {
            val id = context.resources.getIdentifier(name, "array", pkg)
            if (id == 0) return null
            return runCatching {
                val arr = context.resources.getStringArray(id)
                FloatArray(arr.size) { idx -> arr[idx]?.trim()?.toFloatOrNull() ?: 0f }
            }.getOrNull()?.takeIf { it.isNotEmpty() }
        }

        // HyperOS 4 实测原值：notification_container_blur_radius=100dp，notification_item_bg_radius=24dp，
        // notification_side_paddings=14dp，mode1=107，mode2=106，solid=#F3FAFAFA/#F7171717
        val blurRadius = readDimenPx("notification_container_blur_radius", (100f * density).roundToInt())
            .coerceIn((24f * density).roundToInt(), (140f * density).roundToInt())
        val fallbackGlass = readDimenPx("notification_glass_blur_radius", (36f * density).roundToInt())
        val glassSmallMax = readDimenPx("notification_glass_small_blur_max_radius", fallbackGlass)
            .coerceIn((12f * density).roundToInt(), (100f * density).roundToInt())
        val glassBigMax = readDimenPx("notification_glass_big_blur_max_radius", fallbackGlass)
            .coerceIn((16f * density).roundToInt(), (120f * density).roundToInt())
        val cardRadius = readDimenFloat("notification_item_bg_radius", 24f * density)
        val sidePad = readDimenFloat("notification_side_paddings", 14f * density)

        val tokens = MiuiMaterialTokens(
            blurRadiusPx = blurRadius,
            glassSmallBlurRadiusPx = glassSmallMax,
            glassBigBlurRadiusPx = glassBigMax,
            cardRadiusPx = cardRadius,
            sidePaddingPx = sidePad,
            solidLightBg = readColor(lightCtx, "notification_bg_color", 0xF3FAFAFA.toInt()),
            solidDarkBg = readColor(darkCtx, "notification_bg_color", 0xF7171717.toInt()),
            lightColor1 = readColor(lightCtx, "notification_element_blend_keyguard_color_1", 0xFF919191.toInt()),
            lightColor2 = readColor(lightCtx, "notification_element_blend_keyguard_color_2", 0xFFBDFA00.toInt()),
            darkColor1 = readColor(darkCtx, "notification_element_blend_keyguard_color_1", 0xFF777777.toInt()),
            darkColor2 = readColor(darkCtx, "notification_element_blend_keyguard_color_2", 0xFF155900.toInt()),
            mode1 = readInt("notification_element_blend_keyguard_mode_1", 107),
            mode2 = readInt("notification_element_blend_keyguard_mode_2", 106),
            glassAwakeParams = readFloatArray("notification_glass_params_on_keyguard")
                ?: readFloatArray("focus_notification_glass_params_on_keyguard"),
            glassFullAodParams = readFloatArray("notification_glass_params_full_aod")
                ?: readFloatArray("focus_notification_glass_params_full_aod"),
        )
        cachedTokens = tokens
        return tokens
    }

    /**
     * 第一层（父容器）：按 HyperOS 4 `NotificationUtil.applyContainerViewBlur` 契约为模糊宿主开启背景模糊采样。
     *
     * 关键约束：父容器只开 `setMiBackgroundBlurMode(1)` 且必须保持 `setMiViewBlurMode(0)`，
     * 严禁与子元素混色/液态玻璃写在同一 View 上，否则 HWUI 混色通道会断层跳变。
     */
    fun configureBlurHost(blurHost: View, enabled: Boolean): Boolean {
        if (!enabled) {
            clearBlurHost(blurHost)
            return false
        }
        val bgBlurMode = mSetBgBlurMode ?: return false
        val bgBlurRadius = mSetBgBlurRadius ?: return false
        val tokens = resolveMaterialTokens(blurHost.context)
        return runCatching {
            bgBlurRadius.invoke(blurHost, tokens.blurRadiusPx)
            mSetGlassBlurRadius?.invoke(blurHost, tokens.glassSmallBlurRadiusPx, tokens.glassBigBlurRadiusPx)
            mSetViewBlurMode?.invoke(blurHost, 0)
            bgBlurMode.invoke(blurHost, 1)
            mSetPassWindowBlur?.invoke(blurHost, true)
            mSetMiBlurWinType?.invoke(blurHost, 1)
            true
        }.getOrDefault(false)
    }

    fun clearBlurHost(blurHost: View) {
        runCatching { mSetBgBlurMode?.invoke(blurHost, 0) }
        runCatching { mSetViewBlurMode?.invoke(blurHost, 0) }
        runCatching { mSetPassWindowBlur?.invoke(blurHost, false) }
    }

    /**
     * 第二层（子背景视图）：按 HyperOS 4 `NotificationUtil.applyElementViewBlend` + `MiGlassCompat`
     * 契约对卡片独立背景层应用元素混色与液态玻璃材质。
     *
     * 关键约束：子视图必须保持 `setMiBackgroundBlurMode(0)`、`setMiViewBlurMode(1)`，直接采样父容器
     * 的 100dp 硬件模糊缓冲区；文字与图标绘制在子背景层之上，不受混色污染。
     */
    fun applyElementSurface(
        backdropView: View,
        material: String,
        darkProgress: Float,
        dozeAmount: Float,
        shadowHost: View = backdropView,
        shadowAlphaScale: Float = 1f,
        nativeColor1: Int? = null,
        nativeMode1: Int? = null,
        nativeColor2: Int? = null,
        nativeMode2: Int? = null,
        nativeGlassParams: FloatArray? = null,
    ): Boolean {
        val dark = darkProgress.coerceIn(0f, 1f)
        val aod = dozeAmount.coerceIn(0f, 1f)
        val density = backdropView.resources.displayMetrics.density

        if (material == LockscreenNowBar.MATERIAL_SOLID) {
            clearElementSurface(backdropView, shadowHost)
            applyMiuiShadow(
                shadowHost,
                alpha = ((1f - aod) * 70f * shadowAlphaScale).roundToInt(),
                offsetY = 6f * density,
                radius = 22f * density,
            )
            return false
        }

        val viewBlurMode = mSetViewBlurMode ?: return false
        val clearBlend = mClearBlendColor ?: return false
        val addBlend = mAddBlendColor ?: return false

        val tokens = resolveMaterialTokens(backdropView.context)
        val effDark = (dark + (1f - dark) * aod).coerceIn(0f, 1f)
        val c1 = nativeColor1 ?: lerpArgb(tokens.lightColor1, tokens.darkColor1, effDark)
        val m1 = nativeMode1 ?: tokens.mode1
        val c2 = nativeColor2 ?: lerpArgb(tokens.lightColor2, tokens.darkColor2, effDark)
        val m2 = nativeMode2 ?: tokens.mode2

        return runCatching {
            val isGlass = material == LockscreenNowBar.MATERIAL_GLASS
            mSetBgBlurMode?.invoke(backdropView, 0)
            viewBlurMode.invoke(backdropView, 1)
            clearBlend.invoke(backdropView)
            addBlend.invoke(backdropView, c1, m1)
            addBlend.invoke(backdropView, c2, m2)

            if (isGlass && mSetMaterialType != null) {
                if (backdropView.width > 0 && backdropView.height > 0) {
                    mSetGlassSdfMaxSize?.invoke(backdropView, backdropView.width.toFloat(), backdropView.height.toFloat())
                }
                applyInterpolatedGlassParams(backdropView, tokens, aod, overrideParams = nativeGlassParams)
                mSetMaterialType?.invoke(backdropView, 1)
            } else {
                mSetMaterialType?.invoke(backdropView, 0)
            }

            val shadowAlpha = ((1f - aod) * (if (isGlass) 54f else 74f) * shadowAlphaScale).roundToInt()
            applyMiuiShadow(shadowHost, alpha = shadowAlpha, offsetY = 6f * density, radius = 24f * density)
            true
        }.getOrDefault(false)
    }

    /**
     * 120Hz 动画逐帧轻量更新（对标 `ExpandableNotificationRowInjector.MiuiRowFullAodListener`）：
     * 仅刷新 `backdropView` 的元素混色与液态玻璃数组，绝不重设容器模糊模式或重建材质管线。
     */
    fun updateElementBlendFrame(
        backdropView: View,
        material: String,
        darkProgress: Float,
        dozeAmount: Float,
        shadowHost: View = backdropView,
        shadowAlphaScale: Float = 1f,
        nativeColor1: Int? = null,
        nativeMode1: Int? = null,
        nativeColor2: Int? = null,
        nativeMode2: Int? = null,
        nativeGlassParams: FloatArray? = null,
    ) {
        val dark = darkProgress.coerceIn(0f, 1f)
        val aod = dozeAmount.coerceIn(0f, 1f)
        val density = backdropView.resources.displayMetrics.density
        val isGlass = material == LockscreenNowBar.MATERIAL_GLASS

        if (material == LockscreenNowBar.MATERIAL_SOLID) {
            applyMiuiShadow(
                shadowHost,
                alpha = ((1f - aod) * 70f * shadowAlphaScale).roundToInt(),
                offsetY = 6f * density,
                radius = 22f * density,
            )
            return
        }

        val clearBlend = mClearBlendColor ?: return
        val addBlend = mAddBlendColor ?: return
        val tokens = resolveMaterialTokens(backdropView.context)
        val effDark = (dark + (1f - dark) * aod).coerceIn(0f, 1f)
        val c1 = nativeColor1 ?: lerpArgb(tokens.lightColor1, tokens.darkColor1, effDark)
        val m1 = nativeMode1 ?: tokens.mode1
        val c2 = nativeColor2 ?: lerpArgb(tokens.lightColor2, tokens.darkColor2, effDark)
        val m2 = nativeMode2 ?: tokens.mode2

        runCatching {
            clearBlend.invoke(backdropView)
            addBlend.invoke(backdropView, c1, m1)
            addBlend.invoke(backdropView, c2, m2)
            if (isGlass && mSetGlassParams != null) {
                applyInterpolatedGlassParams(backdropView, tokens, aod, overrideParams = nativeGlassParams)
            }
            val shadowAlpha = ((1f - aod) * (if (isGlass) 54f else 74f) * shadowAlphaScale).roundToInt()
            applyMiuiShadow(shadowHost, alpha = shadowAlpha, offsetY = 6f * density, radius = 24f * density)
        }
    }

    private fun applyInterpolatedGlassParams(
        view: View,
        tokens: MiuiMaterialTokens,
        aod: Float,
        overrideParams: FloatArray?,
    ) {
        val mGlass = mSetGlassParams ?: return
        if (overrideParams != null && overrideParams.isNotEmpty()) {
            mGlass.invoke(view, overrideParams)
            return
        }
        val awakeParams = tokens.glassAwakeParams ?: return
        val aodParams = tokens.glassFullAodParams
        val params = if (aodParams != null && aodParams.size == awakeParams.size && aod > 0.002f) {
            FloatArray(awakeParams.size) { i ->
                awakeParams[i] * (1f - aod) + aodParams[i] * aod
            }
        } else {
            awakeParams
        }
        mGlass.invoke(view, params)
    }

    /** 液态玻璃 SDF 尺寸随视图布局变化实时同步。 */
    fun updateMiuiGlassSdfSize(view: View, width: Float, height: Float) {
        if (width <= 0f || height <= 0f) return
        runCatching { mSetGlassSdfMaxSize?.invoke(view, width, height) }
    }

    fun applyMiuiShadow(view: View, alpha: Int, offsetY: Float, radius: Float) {
        val m = mSetMiShadow ?: return
        runCatching {
            val clamped = alpha.coerceIn(0, 160)
            if (clamped <= 2 || radius <= 0.5f) {
                m.invoke(view, 0, 0f, 0f, 0f, 1f)
            } else {
                m.invoke(view, Color.argb(clamped, 0, 0, 0), 0f, offsetY, radius, 1f)
            }
        }
    }

    fun clearElementSurface(backdropView: View, shadowHost: View = backdropView) {
        runCatching { mSetMaterialType?.invoke(backdropView, 0) }
        runCatching { mSetBgBlurMode?.invoke(backdropView, 0) }
        runCatching { mSetViewBlurMode?.invoke(backdropView, 0) }
        runCatching { mClearBlendColor?.invoke(backdropView) }
        runCatching { mSetPassWindowBlur?.invoke(backdropView, false) }
        applyMiuiShadow(shadowHost, 0, 0f, 0f)
    }

    fun clearMiuiSurfaceMaterial(view: View) {
        clearElementSurface(view, view)
    }

    /**
     * 全屏展开背景磨砂幕层：复用同一 `blurHost` 的 100dp 硬件模糊缓冲，
     * 对标 HyperOS 4 通知中心仅保留通透硬件模糊与极轻中性暗度（绝不叠乳白色雾层），
     * 收起后立即释放硬件模糊。
     */
    fun updateFullscreenBlurBackdrop(backdrop: View, enabled: Boolean, effDark: Float, progress: Float) {
        val p = progress.coerceIn(0f, 1f)
        if (!enabled || p <= 0.01f) {
            runCatching { mSetViewBlurMode?.invoke(backdrop, 0) }
            runCatching { mClearBlendColor?.invoke(backdrop) }
            backdrop.setBackgroundColor(Color.TRANSPARENT)
            return
        }
        val dark = effDark.coerceIn(0f, 1f)
        val hasBlur = runCatching {
            mSetBgBlurMode?.invoke(backdrop, 0)
            mSetViewBlurMode?.invoke(backdrop, 1)
            mClearBlendColor?.invoke(backdrop)
            true
        }.getOrDefault(false)
        val lightDim = Color.argb(((if (hasBlur) 36f else 118f) * p).roundToInt(), 0, 0, 0)
        val darkDim = Color.argb(((if (hasBlur) 96f else 176f) * p).roundToInt(), 0, 0, 0)
        backdrop.setBackgroundColor(lerpArgb(lightDim, darkDim, dark))
    }

    // ── NotifiFullAodController 120Hz 原生回调代理 ──────────────────────────

    internal data class FullAodCallbackHandle(
        val controller: Any,
        val proxy: Any,
    )

    internal data class FullAodFrame(
        val color1: Int,
        val mode1: Int,
        val color2: Int,
        val mode2: Int,
        val glassParams: FloatArray?,
        val isGlassMode: Boolean,
        val transitionAlpha: Float,
    )

    /**
     * 通过动态代理向 HyperOS 4 `NotifiFullAodController` 直接注册 `INotifiFullAodListener`，
     * 接收系统 Folme 驱动的 120Hz 逐帧混色与液态玻璃参数，与原生锁屏通知严格同频。
     */
    fun registerFullAodCallback(
        controller: Any,
        classLoader: ClassLoader,
        onUpdateFrame: (FullAodFrame) -> Unit,
        onFullAodChange: (darkMode: Boolean, isGlassMode: Boolean) -> Unit,
        onComplete: () -> Unit,
    ): FullAodCallbackHandle? {
        val iface = loadClassOrNull(classLoader, CLS_NOTIFI_FULL_AOD_INTERFACE) ?: return null
        val addMethod = findMethodInHierarchy(controller.javaClass, "addCallback", iface) ?: return null
        return runCatching {
            val proxy = Proxy.newProxyInstance(classLoader, arrayOf(iface)) { proxyObj, method, args ->
                when (method.name) {
                    "updateFullAodAnimState" -> {
                        if (args != null && args.size >= 14) {
                            val frame = FullAodFrame(
                                color1 = (args[0] as? Int) ?: 0,
                                mode1 = (args[1] as? Int) ?: 107,
                                color2 = (args[2] as? Int) ?: 0,
                                mode2 = (args[3] as? Int) ?: 106,
                                glassParams = args[10] as? FloatArray,
                                isGlassMode = (args[12] as? Boolean) ?: false,
                                transitionAlpha = (args[13] as? Float) ?: 1f,
                            )
                            onUpdateFrame(frame)
                        }
                        null
                    }
                    "onFullAodChange" -> {
                        val dark = (args?.getOrNull(0) as? Boolean) ?: false
                        val glass = (args?.getOrNull(1) as? Boolean) ?: false
                        onFullAodChange(dark, glass)
                        null
                    }
                    "completeFullAodAnim" -> {
                        onComplete()
                        null
                    }
                    "equals" -> proxyObj === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxyObj)
                    "toString" -> "TsuzuriFullAodListener"
                    else -> null
                }
            }
            addMethod.invoke(controller, proxy)
            FullAodCallbackHandle(controller, proxy)
        }.getOrNull()
    }

    fun unregisterFullAodCallback(handle: FullAodCallbackHandle?) {
        handle ?: return
        runCatching {
            val listeners = getField(handle.controller, "mListeners") as? MutableList<*>
            listeners?.remove(handle.proxy)
        }
    }

    /**
     * 读取 `NotifiFullAodController` 当前连续息屏深度（`0f` = 亮屏，`1f` = 全屏息屏）。
     */
    fun readFullAodState(controller: Any?, glassParams: FloatArray? = null): Triple<Boolean, Boolean, Float>? {
        controller ?: return null
        return runCatching {
            val cls = controller.javaClass
            val enableFullAod = cls.getDeclaredField("mEnableFullAod").apply { isAccessible = true }.getBoolean(null)
            val darkMode = cls.getDeclaredField("mDarkMode").apply { isAccessible = true }.getBoolean(null)
            val animating = cls.getDeclaredField("mIsAnimating").apply { isAccessible = true }.getBoolean(null)
            val fraction = ((getField(controller, "mCurrentFraction") as? Float) ?: 0f).coerceIn(0f, 1f)
            val aodDepth = when {
                animating && fraction > 0f -> if (enableFullAod) fraction else (1f - fraction)
                glassParams != null -> estimateAodDepthFromGlass(controller, glassParams)
                    ?: if (enableFullAod) 1f else 0f
                else -> if (enableFullAod) 1f else 0f
            }.coerceIn(0f, 1f)
            Triple(darkMode, enableFullAod, aodDepth)
        }.getOrNull()
    }

    private fun estimateAodDepthFromGlass(controller: Any, current: FloatArray): Float? {
        val awake = getField(controller, "mGlassParamsOnKeyguard") as? FloatArray ?: return null
        val fullAod = getField(controller, "mGlassParamsFullAod") as? FloatArray ?: return null
        if (awake.size != fullAod.size || current.size != awake.size) return null
        var bestIdx = -1
        var maxSpan = 0.05f
        for (i in awake.indices) {
            val span = abs(fullAod[i] - awake[i])
            if (span > maxSpan) {
                maxSpan = span
                bestIdx = i
            }
        }
        if (bestIdx < 0) return null
        return ((current[bestIdx] - awake[bestIdx]) / (fullAod[bestIdx] - awake[bestIdx])).coerceIn(0f, 1f)
    }

    // ── 锁屏原生通知显隐刷新 & 锁屏点击解锁启动 ────────────────────────────

    /** 主动通知 `KeyguardNotificationVisibilityProviderImpl` 刷新锁屏原生通知列表显隐。 */
    fun invalidateKeyguardNotificationVisibility(provider: Any?, reason: String) {
        provider ?: return
        runCatching {
            val method = provider.javaClass.declaredMethods.firstOrNull {
                it.name == "access\$notifyStateChanged" && it.parameterTypes.size == 2
            }
            if (method != null) {
                method.isAccessible = true
                method.invoke(null, provider, reason)
                return
            }
            val listenerSet = getField(provider, "onStateChangedListeners") ?: return
            val listeners = getField(listenerSet, "listeners") as? Iterable<*> ?: return
            for (item in listeners) {
                val accept = item?.javaClass?.getMethod("accept", Any::class.java)
                accept?.invoke(item, reason)
            }
        }
    }

    /**
     * 在锁屏态通过 SystemUI 原生 `ActivityStarter.postStartActivityDismissingKeyguard(PendingIntent)`
     * 触发平滑解锁并打开目标应用；找不到单例时回退直接 `PendingIntent.send()`。
     */
    fun startPendingIntentDismissingKeyguard(classLoader: ClassLoader, pendingIntent: PendingIntent): Boolean {
        val launched = runCatching {
            val starter = resolveActivityStarter(classLoader) ?: return@runCatching false
            val m = findMethodInHierarchy(
                starter.javaClass,
                "postStartActivityDismissingKeyguard",
                PendingIntent::class.java,
            ) ?: findMethodInHierarchy(
                starter.javaClass,
                "startPendingIntentDismissingKeyguard",
                PendingIntent::class.java,
            ) ?: return@runCatching false
            m.invoke(starter, pendingIntent)
            true
        }.getOrDefault(false)
        if (launched) return true
        return runCatching {
            pendingIntent.send()
            true
        }.getOrDefault(false)
    }

    private fun resolveActivityStarter(classLoader: ClassLoader): Any? = runCatching {
        val depCls = loadClassOrNull(classLoader, CLS_DEPENDENCY) ?: return@runCatching null
        val sDep = depCls.getDeclaredField("sDependency").apply { isAccessible = true }.get(null) ?: return@runCatching null
        val legacy = getField(sDep, "mMiuiLegacyDependency")
        val lazyStarter = getField(legacy, "mActivityStarter")
        val fromLegacy = callNoArg(lazyStarter, "get")
        if (fromLegacy != null) return@runCatching fromLegacy

        val starterIface = loadClassOrNull(classLoader, CLS_ACTIVITY_STARTER) ?: return@runCatching null
        val getDep = findMethodInHierarchy(depCls, "getDependencyInner", Any::class.java) ?: return@runCatching null
        getDep.invoke(sDep, starterIface)
    }.getOrNull()

    private fun lerpArgb(from: Int, to: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        val a = (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * k).roundToInt().coerceIn(0, 255)
        val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * k).roundToInt().coerceIn(0, 255)
        val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * k).roundToInt().coerceIn(0, 255)
        val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * k).roundToInt().coerceIn(0, 255)
        return Color.argb(a, r, g, b)
    }
}
