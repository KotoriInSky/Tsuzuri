package io.github.kotoriinsky.tsuzuri.hook.feature.lockscreen

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.LockscreenTweaks
import io.github.kotoriinsky.tsuzuri.core.PasscodeIsland
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import io.github.kotoriinsky.tsuzuri.hook.compat.LockscreenCompat
import io.github.kotoriinsky.tsuzuri.hook.feature.gesture.SystemUiEnv
import java.util.Collections
import java.util.WeakHashMap

/**
 * 锁屏增强（SystemUI 侧，[Catalog.LOCKSCREEN_TWEAKS]）。
 *
 * 所有子项均支持热开关，关闭总开关或卸载时立刻恢复被调整视图的可见性与透明度，
 * 做到关态与未安装模块完全一致。
 */
internal object LockscreenTweaksFeature : Feature(Catalog.require(Catalog.LOCKSCREEN_TWEAKS)) {

    private const val TAG = "FP-LockTweaks"
    private const val CLS_GXZW_FRAME_ANIMATION =
        "com.miui.keyguard.biometrics.fod.MiuiGxzwFrameAnimation"
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var hookCtx: HookContext? = null
    @Volatile private var hostContext: Context? = null
    @Volatile private var bleUnlockMsgResId: Int = 0
    @Volatile private var notifBottomOverridePx: Float = 0f

    private val mediaControllers = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private val mediaHeaderViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val indicationControllers = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private val bottomIndicationTextViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val customLockscreenButtons = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val numStateViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val gxzwIconViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val faceUnlockViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val statusBarViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val suppressedToasts = Collections.newSetFromMap(WeakHashMap<Toast, Boolean>())
    private val doubleTapAttachedViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    /** 供 [LockscreenNowBarFeature] 同步通知避让底边界与点击热区。 */
    @Volatile var activeNowBarAvoidBottomPx: Float = 0f
    @Volatile var nowBarTouchGuard: ((Float, Float) -> Boolean)? = null

    /** 上一次实际生效的自定义指纹图标值：变了才重画指纹（重画会打断识别动画，不能每次改配置都来）。 */
    @Volatile private var appliedFodIconValue: String? = null

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, k ->
        if (k != null && (k.startsWith("${Catalog.LOCKSCREEN_TWEAKS}.") || k == "f.${Catalog.LOCKSCREEN_TWEAKS}")) {
            main.post {
                applyAllVisualStates()
                refreshFodIconIfChanged()
            }
        }
    }

    override fun supportsProcess(processName: String, isSystemServer: Boolean): Boolean =
        !isSystemServer && processName == PasscodeIsland.SYSTEM_UI_PACKAGE

    private fun currentConfig(): LockscreenTweaks.Config =
        LockscreenTweaks.from(HookRegistry.prefs())

    override fun install(ctx: HookContext): InstallReport {
        val host = SystemUiEnv.context() ?: return InstallReport(0, notes = listOf("系统界面尚未就绪"))
        hookCtx = ctx
        hostContext = host
        bleUnlockMsgResId = runCatching {
            host.resources.getIdentifier("miui_keyguard_ble_unlock_succeed_msg", "string", host.packageName)
        }.getOrDefault(0)

        ctx.store?.registerOnSharedPreferenceChangeListener(prefListener)

        val missing = ArrayList<String>()
        hookMediaCard(ctx, missing)
        hookBottomIndication(ctx, missing)
        hookFodIcon(ctx, missing)
        hookFodCustomIcon(ctx, missing)
        hookFaceIcon(ctx, missing)
        hookKeyguardStatusBar(ctx, missing)
        hookBleUnlockToast(ctx, missing)
        hookKeepNotifications(ctx, missing)
        hookBlockControlCenter(ctx, missing)
        hookNotificationPosition(ctx, missing)
        hookDoubleTapSleep(ctx, missing)

        main.post {
            LockscreenCompat.findAttachedKeyguardBottomView()?.let {
                collectBottomTextViews(it)
                attachDoubleTapDetector(it, ctx.classLoader)
            }
            for (v in LockscreenCompat.findAttachedViewsByClassName(LockscreenCompat.CLS_NOTIF_NUM_STATE_VIEW)) {
                numStateViews.add(v)
            }
            applyAllVisualStates()
        }
        return InstallReport(installedHooks, missing = missing)
    }

    override fun uninstall() {
        hookCtx?.store?.unregisterOnSharedPreferenceChangeListener(prefListener)
        main.post { restoreAllVisualStates() }
        super.uninstall()
        // hook 已摘掉：再重画一次，指纹回到原生图
        if (appliedFodIconValue != null) {
            appliedFodIconValue = null
            val views = gxzwIconViews.toList()
            main.post { for (v in views) runCatching { redrawFodIcon(v) } }
        }
        mediaControllers.clear()
        mediaHeaderViews.clear()
        indicationControllers.clear()
        bottomIndicationTextViews.clear()
        customLockscreenButtons.clear()
        numStateViews.clear()
        gxzwIconViews.clear()
        faceUnlockViews.clear()
        statusBarViews.clear()
        suppressedToasts.clear()
        doubleTapAttachedViews.clear()
        hookCtx = null
    }

    // ── 1. 屏蔽 HyperOS 自带锁屏媒体卡（保留通知栏媒体） ──────────────────────

    private fun hookMediaCard(ctx: HookContext, missing: MutableList<String>) {
        val ctrlCls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_MEDIA_CONTROLLER)
        val setVis = ctrlCls?.declaredMethods?.firstOrNull {
            it.name == "setVisibility" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Boolean::class.javaPrimitiveType
        }
        if (setVis == null) {
            missing += "${LockscreenCompat.CLS_MEDIA_CONTROLLER}#setVisibility"
        } else {
            track(ctx.module.hook(setVis).intercept { chain ->
                val ctrl = chain.thisObject
                if (ctrl != null) mediaControllers.add(ctrl)
                val cfg = currentConfig()
                if (cfg.effectiveHideMediaCard() && isControllerOnKeyguard(ctrl)) {
                    // 仅锁屏态强制隐藏，解锁或通知栏展开后走原生可见性
                    return@intercept chain.proceed(arrayOf<Any?>(false))
                }
                chain.proceed()
            })
        }

        val headerCls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_MEDIA_HEADER)
        val setSuperVis = headerCls?.declaredMethods?.firstOrNull {
            it.name == "setSuperVisibility" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType
        }
        if (setSuperVis == null) {
            missing += "${LockscreenCompat.CLS_MEDIA_HEADER}#setSuperVisibility"
        } else {
            track(ctx.module.hook(setSuperVis).intercept { chain ->
                val view = chain.thisObject as? View
                if (view != null) mediaHeaderViews.add(view)
                val vis = (chain.getArg(0) as? Int) ?: View.GONE
                val ctrl = LockscreenCompat.getField(view, "mediaNotificationController")
                if (vis == View.VISIBLE && currentConfig().effectiveHideMediaCard() && isControllerOnKeyguard(ctrl)) {
                    return@intercept chain.proceed(arrayOf<Any?>(View.GONE))
                }
                chain.proceed()
            })
        }
    }

    private fun isControllerOnKeyguard(ctrl: Any?): Boolean {
        val monitor = LockscreenCompat.getField(ctrl, "keyguardUpdateMonitorInjector")
        if (monitor != null) {
            return LockscreenCompat.getBooleanField(monitor, "mKeyguardShowing", false)
        }
        return LockscreenCompat.isKeyguardLocked(hostContext)
    }

    // ── 2. 完整隐藏锁屏底部静态/引导提示（仅保留真实指纹/密码报错） ─────────────

    private fun hookBottomIndication(ctx: HookContext, missing: MutableList<String>) {
        val cls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_INDICATION_ROTATE)
        val updateMethod = cls?.declaredMethods?.firstOrNull {
            it.name == "updateIndication" &&
                it.parameterTypes.size == 3 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType
        }
        if (updateMethod == null) {
            missing += "${LockscreenCompat.CLS_INDICATION_ROTATE}#updateIndication"
        } else {
            val hideMethod = cls.declaredMethods.firstOrNull {
                it.name == "hideIndication" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
            }
            track(ctx.module.hook(updateMethod).intercept { chain ->
                val ctrl = chain.thisObject
                if (ctrl != null) {
                    indicationControllers.add(ctrl)
                    (LockscreenCompat.getField(ctrl, "mView") as? View)?.let { bottomIndicationTextViews.add(it) }
                }
                val type = (chain.getArg(0) as? Int) ?: -1
                val indication = chain.getArg(1)
                val msg = LockscreenCompat.getField(indication, "mMessage") as? CharSequence
                if (currentConfig().effectiveHideBottomText() && LockscreenTweaks.shouldSuppressIndication(type, msg)) {
                    runCatching { hideMethod?.invoke(ctrl, type) }
                    (LockscreenCompat.getField(ctrl, "mView") as? View)?.let { applyIndicationTextViewHidden(it, hide = true) }
                    return@intercept null
                }
                chain.proceed()
            })

            val showMethod = cls.declaredMethods.firstOrNull {
                it.name == "showIndication" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
            }
            if (showMethod != null) {
                track(ctx.module.hook(showMethod).intercept { chain ->
                    val ctrl = chain.thisObject
                    if (ctrl != null) {
                        indicationControllers.add(ctrl)
                        (LockscreenCompat.getField(ctrl, "mView") as? View)?.let { bottomIndicationTextViews.add(it) }
                    }
                    val type = (chain.getArg(0) as? Int) ?: -1
                    val msgMap = LockscreenCompat.getField(ctrl, "mIndicationMessages") as? Map<*, *>
                    val indication = msgMap?.get(type)
                    val msg = LockscreenCompat.getField(indication, "mMessage") as? CharSequence
                    if (currentConfig().effectiveHideBottomText() && LockscreenTweaks.shouldSuppressIndication(type, msg)) {
                        (LockscreenCompat.getField(ctrl, "mView") as? View)?.let { applyIndicationTextViewHidden(it, hide = true) }
                        return@intercept null
                    }
                    val res = chain.proceed()
                    if (currentConfig().effectiveHideBottomText()) {
                        (LockscreenCompat.getField(ctrl, "mView") as? View)?.let {
                            if (it.alpha < 1f) it.alpha = 1f
                        }
                    }
                    res
                })
            }
        }

        // 拦截 HyperOS 充电文字入场动画（避免把已隐藏的 keyguard_indication_text_bottom 拉回 VISIBLE/alpha=1）
        val indInjectorCls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_INDICATION_INJECTOR)
        val powerAnim = indInjectorCls?.declaredMethods?.firstOrNull {
            it.name == "handlePowerIndicationAnimation" && it.parameterTypes.size == 1
        }
        if (powerAnim != null) {
            track(ctx.module.hook(powerAnim).intercept { chain ->
                val tv = chain.getArg(0) as? View
                if (tv != null) bottomIndicationTextViews.add(tv)
                if (currentConfig().effectiveHideBottomText()) {
                    tv?.let { applyIndicationTextViewHidden(it, hide = true) }
                    return@intercept null
                }
                chain.proceed()
            })
        }

        // 拦截 KeyguardIndicationController 刷新底部文字时把 mLockScreenIndicationView / mTopIndicationView 重新设为可见
        val indCtrlCls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_INDICATION_CONTROLLER)
        val updateEntry = indCtrlCls?.declaredMethods?.firstOrNull {
            it.name == "updateDeviceEntryIndication" && it.parameterTypes.size == 1
        }
        if (updateEntry != null) {
            track(ctx.module.hook(updateEntry).intercept { chain ->
                val res = chain.proceed()
                val ctrl = chain.thisObject
                (LockscreenCompat.getField(ctrl, "mLockScreenIndicationView") as? View)?.let { bottomIndicationTextViews.add(it) }
                (LockscreenCompat.getField(ctrl, "mTopIndicationView") as? View)?.let { bottomIndicationTextViews.add(it) }
                if (currentConfig().effectiveHideBottomText()) {
                    applyBottomTextVisualState(hide = true)
                }
                res
            })
        }

        // 拦截底部「长按进入编辑 / 自定义锁屏」按钮更新，隐藏底部文字时同步屏蔽
        val bottomInjectorCls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_KEYGUARD_BOTTOM_INJECTOR)
        val updateCustomBtn = bottomInjectorCls?.declaredMethods?.firstOrNull {
            it.name == "updateCustomLockscreenButtonLayoutParams" && it.parameterTypes.isEmpty()
        }
        if (updateCustomBtn != null) {
            track(ctx.module.hook(updateCustomBtn).intercept { chain ->
                val res = chain.proceed()
                val btn = LockscreenCompat.getField(chain.thisObject, "mCustomLockscreenButton") as? View
                if (btn != null) {
                    customLockscreenButtons.add(btn)
                    if (currentConfig().effectiveHideBottomText()) {
                        btn.alpha = 0f
                        btn.visibility = View.GONE
                    }
                }
                res
            })
        }

        // 拦截 HyperOS 4 底部「勿扰模式 | N 条通知」独立组件（NotificationNumStateView + NumStateViewAnimateExt）
        val numStateCls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_NOTIF_NUM_STATE_VIEW)
        if (numStateCls != null) {
            for (m in numStateCls.declaredMethods) {
                when {
                    m.name == "onFinishInflate" || m.name == "updateZenViewText" || m.name == "updateNotificationCountView" -> {
                        track(ctx.module.hook(m).intercept { chain ->
                            val res = chain.proceed()
                            val v = chain.thisObject as? View
                            if (v != null) {
                                numStateViews.add(v)
                                if (currentConfig().effectiveHideBottomText()) {
                                    applyNumStateViewHidden(v, hide = true)
                                }
                            }
                            res
                        })
                    }
                    (m.name == "setAlpha" || m.name == "setNumStateAlpha") &&
                        m.parameterTypes.size == 1 &&
                        m.parameterTypes[0] == Float::class.javaPrimitiveType -> {
                        track(ctx.module.hook(m).intercept { chain ->
                            val v = chain.thisObject as? View
                            if (v != null) numStateViews.add(v)
                            if (currentConfig().effectiveHideBottomText()) {
                                return@intercept chain.proceed(arrayOf<Any?>(0f))
                            }
                            chain.proceed()
                        })
                    }
                }
            }
        }

        val numStateAnimCls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_NUM_STATE_ANIMATE_EXT)
        if (numStateAnimCls != null) {
            for (m in numStateAnimCls.declaredMethods) {
                if (m.name == "animateUpdateViewVisibility" && m.parameterTypes.isNotEmpty()) {
                    track(ctx.module.hook(m).intercept { chain ->
                        val targetView = chain.getArg(0) as? View
                        val parent = targetView?.parent as? View
                        if (parent != null && parent.javaClass.name == LockscreenCompat.CLS_NOTIF_NUM_STATE_VIEW) {
                            numStateViews.add(parent)
                        }
                        if (currentConfig().effectiveHideBottomText()) {
                            targetView?.let { tv ->
                                val hideAction = {
                                    tv.alpha = 0f
                                    tv.visibility = View.INVISIBLE
                                }
                                if (Looper.myLooper() === Looper.getMainLooper()) hideAction() else main.post(hideAction)
                            }
                            if (parent != null && parent.javaClass.name == LockscreenCompat.CLS_NOTIF_NUM_STATE_VIEW) {
                                applyNumStateViewHidden(parent, hide = true)
                            }
                            return@intercept null
                        }
                        chain.proceed()
                    })
                }
            }
        }
    }

    private fun applyNumStateViewHidden(numStateView: View, hide: Boolean) {
        val run = {
            runCatching {
                val zenView = LockscreenCompat.getField(numStateView, "zenView") as? View
                val dividingLine = LockscreenCompat.getField(numStateView, "dividingLine") as? View
                val notifCountView = LockscreenCompat.getField(numStateView, "notificationCountView") as? View
                if (hide) {
                    numStateView.alpha = 0f
                    numStateView.visibility = View.INVISIBLE
                    zenView?.let { it.alpha = 0f; it.visibility = View.INVISIBLE }
                    dividingLine?.let { it.alpha = 0f; it.visibility = View.INVISIBLE }
                    notifCountView?.let { it.alpha = 0f; it.visibility = View.INVISIBLE }
                } else {
                    val zenOn = LockscreenCompat.getBooleanField(numStateView, "isZenModeEnabled", false)
                    val countOn = LockscreenCompat.getBooleanField(numStateView, "isNotificationCountViewVisible", false)
                    numStateView.visibility = View.VISIBLE
                    numStateView.alpha = 1f
                    LockscreenCompat.findMethodInHierarchy(
                        numStateView.javaClass,
                        "setNumStateAlpha",
                        Float::class.javaPrimitiveType!!,
                    )?.invoke(numStateView, 1f)
                    zenView?.let {
                        it.alpha = if (zenOn) 1f else 0f
                        it.visibility = if (zenOn) View.VISIBLE else View.INVISIBLE
                    }
                    notifCountView?.let {
                        it.alpha = if (countOn) 1f else 0f
                        it.visibility = if (countOn) View.VISIBLE else View.INVISIBLE
                    }
                    dividingLine?.let {
                        val showDiv = zenOn && countOn
                        it.alpha = if (showDiv) 1f else 0f
                        it.visibility = if (showDiv) View.VISIBLE else View.INVISIBLE
                    }
                    LockscreenCompat.callNoArg(numStateView, "updateZenViewText")
                    LockscreenCompat.callNoArg(numStateView, "updateNotificationCountView")
                }
            }
        }
        if (Looper.myLooper() === Looper.getMainLooper()) run() else main.post { run() }
    }

    private fun collectBottomTextViews(bottomView: View) {
        val ctx = bottomView.context
        val pkg = ctx.packageName
        for (idName in arrayOf("keyguard_indication_text", "keyguard_indication_text_bottom")) {
            val id = ctx.resources.getIdentifier(idName, "id", pkg)
            if (id != 0) {
                bottomView.findViewById<View>(id)?.let { bottomIndicationTextViews.add(it) }
            }
        }
        for (idName in arrayOf("custom_lockscreen_button", "custom_lockscreen_text")) {
            val id = ctx.resources.getIdentifier(idName, "id", pkg)
            if (id != 0) {
                bottomView.findViewById<View>(id)?.let { customLockscreenButtons.add(it) }
            }
        }
    }

    private fun applyIndicationTextViewHidden(view: View, hide: Boolean) {
        val run = {
            if (hide) {
                val tv = view as? android.widget.TextView
                val text = tv?.text
                // 若当前正好展示真实报错/锁定告警，则放行；否则彻底清空隐藏
                if (text.isNullOrBlank() || LockscreenTweaks.shouldSuppressIndication(5, text)) {
                    tv?.text = ""
                    view.alpha = 0f
                    view.visibility = View.INVISIBLE
                }
            } else {
                view.alpha = 1f
                view.visibility = View.VISIBLE
            }
        }
        if (Looper.myLooper() === Looper.getMainLooper()) run() else main.post { run() }
    }

    private fun applyBottomTextVisualState(hide: Boolean) {
        for (v in bottomIndicationTextViews.toList()) {
            runCatching { applyIndicationTextViewHidden(v, hide) }
        }
        for (btn in customLockscreenButtons.toList()) {
            runCatching {
                if (hide) {
                    btn.alpha = 0f
                    btn.visibility = View.GONE
                } else {
                    btn.alpha = 1f
                }
            }
        }
        for (nsv in numStateViews.toList()) {
            runCatching { applyNumStateViewHidden(nsv, hide) }
        }
    }

    // ── 3. 隐藏屏下指纹图标（锁屏 / 应用内分开，保留传感与解锁；息屏 AOD 不动） ──────

    private fun hookFodIcon(ctx: HookContext, missing: MutableList<String>) {
        val cls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_GXZW_ICON_VIEW)
        if (cls == null) {
            missing += LockscreenCompat.CLS_GXZW_ICON_VIEW
            return
        }
        val targets = listOfNotNull(
            cls.declaredMethods.firstOrNull { it.name == "setGxzwIconOpaque" && it.parameterTypes.isEmpty() },
            cls.declaredMethods.firstOrNull {
                it.name == "show" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Boolean::class.javaPrimitiveType
            },
            // 锁屏 ↔ 应用内验证切换时场景变了，要按新场景重算一次
            cls.declaredMethods.firstOrNull {
                it.name == "onKeyguardAuthen" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Boolean::class.javaPrimitiveType
            },
        )
        if (targets.isEmpty()) {
            missing += "${LockscreenCompat.CLS_GXZW_ICON_VIEW}#setGxzwIconOpaque/show"
            return
        }
        for (m in targets) {
            track(ctx.module.hook(m).intercept { chain ->
                val res = chain.proceed()
                val iconView = chain.thisObject as? View
                if (iconView != null) {
                    gxzwIconViews.add(iconView)
                    applyFodVisual(iconView, currentConfig())
                }
                res
            })
        }
    }

    private fun applyFodVisual(iconView: View, cfg: LockscreenTweaks.Config?) {
        val apply = {
            runCatching {
                // mKeyguardAuthen 读不到时按锁屏处理（与拆分前的行为一致）
                val keyguardAuthen = LockscreenCompat.getBooleanField(iconView, "mKeyguardAuthen", true)
                val hide = cfg?.effectiveHideFod(keyguardAuthen) ?: false
                val dozing = LockscreenCompat.getBooleanField(iconView, "mDozing", false)
                val animWrapper = LockscreenCompat.getField(iconView, "mMiuiGxzwAnimView")
                val internalView = LockscreenCompat.getField(animWrapper, "mMiuiGxzwAnimView") as? View
                if (internalView != null) {
                    val targetAlpha = if (hide && !dozing) 0f else 1f
                    if (internalView.alpha != targetAlpha) {
                        internalView.alpha = targetAlpha
                    }
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            apply()
        } else {
            main.post { apply() }
        }
    }

    // ── 3b. 自定义屏下指纹图标（见 FodCustomIcon） ───────────────────────────

    private fun hookFodCustomIcon(ctx: HookContext, missing: MutableList<String>) {
        val cls = LockscreenCompat.loadClassOrNull(ctx.classLoader, CLS_GXZW_FRAME_ANIMATION)
        val decode = cls?.declaredMethods?.firstOrNull {
            it.name == "decodeBitmap" && it.parameterTypes.size == 2 &&
                it.parameterTypes[0] == Any::class.java && it.parameterTypes[1] == Boolean::class.javaPrimitiveType
        }
        if (decode == null) {
            missing += "$CLS_GXZW_FRAME_ANIMATION#decodeBitmap"
            return
        }
        appliedFodIconValue = FodCustomIcon.currentValue(HookRegistry.prefs())
        track(ctx.module.hook(decode).intercept { chain ->
            val res = chain.proceed()
            val original = res as? Bitmap ?: return@intercept res
            val resId = chain.getArg(0) as? Int ?: return@intercept res
            val host = hostContext ?: return@intercept res
            runCatching {
                if (!FodCustomIcon.isReplaceable(host, resId)) return@runCatching null
                val value = FodCustomIcon.currentValue(HookRegistry.prefs()) ?: return@runCatching null
                FodCustomIcon.compose(host, value, original)
            }.getOrNull() ?: res
        })
        // 装上时指纹可能已经画好了（热重载）：按当前配置重画一次
        if (appliedFodIconValue != null) {
            main.post { for (v in gxzwIconViews.toList()) runCatching { redrawFodIcon(v) } }
        }
    }

    private fun refreshFodIconIfChanged() {
        val value = FodCustomIcon.currentValue(HookRegistry.prefs())
        if (value == appliedFodIconValue) return
        appliedFodIconValue = value
        for (v in gxzwIconViews.toList()) runCatching { redrawFodIcon(v) }
    }

    /** 只在亮屏、图标正显示时重画（息屏 / 隐藏时下一次显示会自己走 decodeBitmap）。 */
    private fun redrawFodIcon(iconView: View) {
        if (LockscreenCompat.getBooleanField(iconView, "mDozing", false)) return
        if (!LockscreenCompat.getBooleanField(iconView, "mShowing", false)) return
        val animWrapper = LockscreenCompat.getField(iconView, "mMiuiGxzwAnimView")
        val internal = LockscreenCompat.getField(animWrapper, "mMiuiGxzwAnimView") ?: return
        internal.javaClass.declaredMethods.firstOrNull {
            it.name == "drawFingerprintIcon" && it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == Boolean::class.javaPrimitiveType
        }?.apply { isAccessible = true }?.invoke(internal, false)
    }

    // ── 4. 隐藏锁屏人脸解锁图标 ──────────────────────────────────────────────

    private fun hookFaceIcon(ctx: HookContext, missing: MutableList<String>) {
        val cls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_FACE_UNLOCK_VIEW)
        val update = cls?.declaredMethods?.firstOrNull {
            it.name == "updateFaceUnlockIconStatus" && it.parameterTypes.isEmpty()
        }
        if (update == null) {
            missing += "${LockscreenCompat.CLS_FACE_UNLOCK_VIEW}#updateFaceUnlockIconStatus"
            return
        }
        track(ctx.module.hook(update).intercept { chain ->
            val res = chain.proceed()
            val v = chain.thisObject as? View
            if (v != null) {
                faceUnlockViews.add(v)
                if (currentConfig().effectiveHideFaceIcon()) {
                    v.alpha = 0f
                    v.visibility = View.INVISIBLE
                }
            }
            res
        })
    }

    // ── 5. 隐藏锁屏状态栏 ───────────────────────────────────────────────────

    private fun hookKeyguardStatusBar(ctx: HookContext, missing: MutableList<String>) {
        val cls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_KEYGUARD_STATUSBAR)
        if (cls == null) {
            missing += LockscreenCompat.CLS_KEYGUARD_STATUSBAR
            return
        }
        val setAlpha = runCatching {
            View::class.java.getDeclaredMethod("setAlpha", Float::class.javaPrimitiveType)
        }.getOrNull()
        val setVis = runCatching {
            View::class.java.getDeclaredMethod("setVisibility", Int::class.javaPrimitiveType)
        }.getOrNull()
        val hookedAny = listOfNotNull(setAlpha, setVis)
        if (hookedAny.isEmpty()) {
            missing += "${LockscreenCompat.CLS_KEYGUARD_STATUSBAR}#setAlpha/setVisibility"
            return
        }
        setAlpha?.let { m ->
            track(ctx.module.hook(m).intercept { chain ->
                val v = chain.thisObject as? View
                if (v != null && cls.isInstance(v)) {
                    statusBarViews.add(v)
                    if (currentConfig().effectiveHideStatusBar() && LockscreenCompat.isKeyguardLocked(v.context)) {
                        return@intercept chain.proceed(arrayOf<Any?>(0f))
                    }
                }
                chain.proceed()
            })
        }
        setVis?.let { m ->
            track(ctx.module.hook(m).intercept { chain ->
                val v = chain.thisObject as? View
                if (v != null && cls.isInstance(v)) {
                    statusBarViews.add(v)
                    val vis = (chain.getArg(0) as? Int) ?: View.VISIBLE
                    if (vis == View.VISIBLE && currentConfig().effectiveHideStatusBar() && LockscreenCompat.isKeyguardLocked(v.context)) {
                        v.alpha = 0f
                    }
                }
                chain.proceed()
            })
        }
    }

    // ── 6. 屏蔽蓝牙设备解锁 Toast ────────────────────────────────────────────

    private fun hookBleUnlockToast(ctx: HookContext, missing: MutableList<String>) {
        val makeText = runCatching {
            Toast::class.java.getDeclaredMethod(
                "makeText",
                Context::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
        val show = runCatching { Toast::class.java.getDeclaredMethod("show") }.getOrNull()
        if (makeText == null || show == null) {
            missing += "android.widget.Toast#makeText/show"
            return
        }
        track(ctx.module.hook(makeText).intercept { chain ->
            val res = chain.proceed()
            val resId = (chain.getArg(1) as? Int) ?: 0
            if (bleUnlockMsgResId != 0 && resId == bleUnlockMsgResId && currentConfig().effectiveHideBleToast()) {
                (res as? Toast)?.let { suppressedToasts.add(it) }
            }
            res
        })
        track(ctx.module.hook(show).intercept { chain ->
            val toast = chain.thisObject as? Toast
            if (toast != null && suppressedToasts.remove(toast)) {
                return@intercept null
            }
            chain.proceed()
        })
    }

    // ── 7. 解锁后保留锁屏通知 ───────────────────────────────────────────────

    private fun hookKeepNotifications(ctx: HookContext, missing: MutableList<String>) {
        val cls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_NOTIF_FILTER)
        val method = cls?.declaredMethods?.firstOrNull {
            it.name == "forceHideOnKeyguard" && it.parameterTypes.size == 1
        }
        if (method == null) {
            missing += "${LockscreenCompat.CLS_NOTIF_FILTER}#forceHideOnKeyguard"
            return
        }
        track(ctx.module.hook(method).intercept { chain ->
            if (!currentConfig().effectiveKeepNotifications()) {
                return@intercept chain.proceed()
            }
            val entry = chain.getArg(0)
            val sbn = LockscreenCompat.getField(entry, "mSbn")
            val canShow = (LockscreenCompat.callNoArg(sbn, "canShowOnKeyguard") as? Boolean) ?: true
            if (canShow) {
                return@intercept false
            }
            chain.proceed()
        })
    }

    // ── 8. 锁屏禁拉控制中心 ─────────────────────────────────────────────────

    private fun hookBlockControlCenter(ctx: HookContext, missing: MutableList<String>) {
        val cls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_CC_EVENT_HANDLER)
        val method = cls?.declaredMethods?.firstOrNull {
            it.name == "handleExpandEvent" && it.parameterTypes.size == 2
        }
        if (method == null) {
            missing += "${LockscreenCompat.CLS_CC_EVENT_HANDLER}#handleExpandEvent"
            return
        }
        track(ctx.module.hook(method).intercept { chain ->
            if (currentConfig().effectiveBlockControlCenter() && LockscreenCompat.isKeyguardLocked(hostContext)) {
                return@intercept false
            }
            chain.proceed()
        })
    }

    // ── 9. 通知下沉 + Now Bar 通知底边界避让 ────────────────────────────────

    private fun hookNotificationPosition(ctx: HookContext, missing: MutableList<String>) {
        val listCls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_NOTIF_LIST_STRATEGY)
        val calcTarget = listCls?.declaredMethods?.firstOrNull {
            it.name == "calculateTargetYPosition" && it.parameterTypes.size == 2
        }
        if (calcTarget == null) {
            missing += "${LockscreenCompat.CLS_NOTIF_LIST_STRATEGY}#calculateTargetYPosition"
        } else {
            track(ctx.module.hook(calcTarget).intercept { chain ->
                val result = (chain.proceed() as? Float) ?: return@intercept null
                val sinkDp = currentConfig().effectiveNotifSinkDp()
                val avoidBottom = activeNowBarAvoidBottomPx
                val host = hostContext ?: return@intercept result
                var adjusted = result
                if (sinkDp > 0f) {
                    val sinkPx = sinkDp * host.resources.displayMetrics.density
                    val info = chain.getArg(1)
                    val bottom = (LockscreenCompat.getField(info, "notificationBottomOnKeyguard") as? Float)
                        ?: (host.resources.displayMetrics.heightPixels * 0.78f)
                    val maxTop = (bottom - 96f * host.resources.displayMetrics.density).coerceAtLeast(result)
                    adjusted = (result + sinkPx).coerceAtMost(maxTop)
                }
                if (avoidBottom > 0f) {
                    val info = chain.getArg(1)
                    val notifsHeight = (LockscreenCompat.getField(info, "notifsHeight") as? Float) ?: 0f
                    val minClock = (LockscreenCompat.getField(info, "keyguardClockMinHeight") as? Float) ?: 0f
                    if (adjusted + notifsHeight > avoidBottom) {
                        adjusted = (avoidBottom - notifsHeight).coerceAtLeast(minClock)
                    }
                }
                adjusted
            })
        }

        val repoLambda = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_KEYGUARD_REPO_BOTTOM_LAMBDA)
        val invokeSuspend = repoLambda?.declaredMethods?.firstOrNull {
            it.name == "invokeSuspend" && it.parameterTypes.size == 1
        }
        if (invokeSuspend != null) {
            track(ctx.module.hook(invokeSuspend).intercept { chain ->
                val res = chain.proceed()
                val avoidBottom = activeNowBarAvoidBottomPx
                if (avoidBottom > 0f && res is Int && res > 0) {
                    val clamped = res.coerceAtMost(avoidBottom.toInt())
                    notifBottomOverridePx = clamped.toFloat()
                    return@intercept clamped
                }
                res
            })
        }
    }

    // ── 10. 锁屏空白处双击息屏 ──────────────────────────────────────────────

    private fun hookDoubleTapSleep(ctx: HookContext, missing: MutableList<String>) {
        val injectorCls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_KEYGUARD_BOTTOM_INJECTOR)
        val setView = injectorCls?.declaredMethods?.firstOrNull {
            it.name == "setView" && it.parameterTypes.size == 1
        }
        if (setView == null) {
            missing += "${LockscreenCompat.CLS_KEYGUARD_BOTTOM_INJECTOR}#setView"
            return
        }
        track(ctx.module.hook(setView).intercept { chain ->
            val res = chain.proceed()
            val bottomView = chain.getArg(0) as? View
            if (bottomView != null) {
                main.post {
                    collectBottomTextViews(bottomView)
                    if (currentConfig().effectiveHideBottomText()) {
                        applyBottomTextVisualState(hide = true)
                    }
                    attachDoubleTapDetector(bottomView, ctx.classLoader)
                }
            }
            res
        })
    }

    private fun attachDoubleTapDetector(bottomView: View, classLoader: ClassLoader) {
        if (!doubleTapAttachedViews.add(bottomView)) return
        val context = bottomView.context
        val detector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (!currentConfig().effectiveDoubleTapSleep()) return false
                    if (!LockscreenCompat.isKeyguardLocked(context)) return false
                    val x = e.rawX
                    val y = e.rawY
                    if (nowBarTouchGuard?.invoke(x, y) == true) return false
                    val sensor = LockscreenCompat.readFingerSensor(context, classLoader)
                    val dx = x - sensor.centerX
                    val dy = y - sensor.centerY
                    if (dx * dx + dy * dy <= (sensor.radius * 1.4f) * (sensor.radius * 1.4f)) {
                        return false
                    }
                    return LockscreenCompat.goToSleep(context)
                }
            },
        )
        bottomView.setOnTouchListener { _, ev ->
            if (currentConfig().effectiveDoubleTapSleep()) {
                detector.onTouchEvent(ev)
            }
            false
        }
    }

    // ── 热刷新 / 卸载恢复 ───────────────────────────────────────────────────

    private fun applyAllVisualStates() {
        val cfg = currentConfig()
        applyBottomTextVisualState(cfg.effectiveHideBottomText())
        for (v in gxzwIconViews.toList()) runCatching { applyFodVisual(v, cfg) }
        val hideFace = cfg.effectiveHideFaceIcon()
        for (v in faceUnlockViews.toList()) {
            runCatching {
                if (hideFace) {
                    v.alpha = 0f
                    v.visibility = View.INVISIBLE
                } else {
                    v.alpha = 1f
                    LockscreenCompat.callNoArg(v, "updateFaceUnlockIconStatus")
                }
            }
        }
        val hideSb = cfg.effectiveHideStatusBar()
        for (v in statusBarViews.toList()) {
            runCatching {
                v.alpha = if (hideSb && LockscreenCompat.isKeyguardLocked(v.context)) 0f else 1f
            }
        }
        refreshMediaControllers()
    }

    private fun restoreAllVisualStates() {
        applyBottomTextVisualState(false)
        for (v in gxzwIconViews.toList()) runCatching { applyFodVisual(v, null) }
        for (v in faceUnlockViews.toList()) {
            runCatching {
                v.alpha = 1f
                LockscreenCompat.callNoArg(v, "updateFaceUnlockIconStatus")
            }
        }
        for (v in statusBarViews.toList()) runCatching { v.alpha = 1f }
        refreshMediaControllers()
    }

    private fun refreshMediaControllers() {
        for (ctrl in mediaControllers.toList()) {
            runCatching {
                val m = ctrl.javaClass.declaredMethods.firstOrNull {
                    it.name == "setVisibility" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Boolean::class.javaPrimitiveType
                }
                m?.isAccessible = true
                m?.invoke(ctrl, true)
            }
        }
    }
}
