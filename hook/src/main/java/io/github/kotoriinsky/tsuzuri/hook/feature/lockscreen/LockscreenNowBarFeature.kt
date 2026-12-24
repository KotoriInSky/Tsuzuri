package io.github.kotoriinsky.tsuzuri.hook.feature.lockscreen

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.LockscreenNowBar
import io.github.kotoriinsky.tsuzuri.core.NowBarIconPlate
import io.github.kotoriinsky.tsuzuri.core.PasscodeIsland
import io.github.kotoriinsky.tsuzuri.core.geometry.FingerSensor
import io.github.kotoriinsky.tsuzuri.core.geometry.ShortcutMetrics
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import io.github.kotoriinsky.tsuzuri.hook.compat.LockscreenCompat
import io.github.kotoriinsky.tsuzuri.hook.feature.gesture.SystemUiEnv
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/**
 * 锁屏实时窗（One UI 7/8 交互 + 小米原生深浅色/全屏息屏同步，SystemUI 侧，[Catalog.LOCKSCREEN_NOWBAR]）。
 *
 * - 统一聚合 4 类锁屏实时内容：媒体播放、计时/秒表/录音/录屏/闹钟、系统/Tsuzuri 实况岛、普通锁屏通知（不含冗余充电卡片）；
 * - 自动对齐 `keyguard_shortcut_container` 左右快捷方式中心且不遮挡快捷按钮；
 * - 深浅色与息屏行为与小米原生 `NotifiFullAodController` / `UI_MODE_NIGHT_YES` 完全一致，
 *   并在全屏息屏（Full AOD）期间挂载在 `KeyguardRootView` 保持可见并平滑渐变到低亮暗底。
 */
internal object LockscreenNowBarFeature : Feature(Catalog.require(Catalog.LOCKSCREEN_NOWBAR)) {

    private const val TAG = "FP-NowBar"
    private const val FLAG_PROMOTED_ONGOING = 0x00004000
    private const val MAX_NORMAL_NOTIFICATION_CARDS = 6
    private const val MAX_TOMBSTONES = 256
    private const val RECONCILE_DELAY_MS = 400L
    /** 垫底板后的图标边长：最大显示位约 42dp，够清晰又不占内存。 */
    private const val PLATED_ICON_PX = 128

    /** 系统后台常驻/调试/互联噪声包黑名单（与 core 分类规则共用同一份）。 */
    private val SYSTEM_NOISE_PACKAGES = LockscreenNowBar.SYSTEM_NOISE_PACKAGES

    private val main = Handler(Looper.getMainLooper())

    @Volatile private var hookCtx: HookContext? = null
    @Volatile private var hostContext: Context? = null
    @Volatile private var cachedSensor: FingerSensor? = null
    @Volatile private var cachedShortcuts: ShortcutMetrics? = null

    @Volatile private var bottomAreaRef: WeakReference<ViewGroup>? = null
    @Volatile private var mountHostRef: WeakReference<ViewGroup>? = null
    @Volatile private var shortcutContainerRef: WeakReference<View>? = null
    @Volatile private var shortcutLayoutListener: View.OnLayoutChangeListener? = null
    @Volatile private var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    @Volatile private var overlayView: NowBarOverlayView? = null
    @Volatile private var notifListenerRef: WeakReference<NotificationListenerService>? = null
    @Volatile private var kgNotifVisibilityProviderRef: WeakReference<Any>? = null
    @Volatile private var fullAodControllerRef: WeakReference<Any>? = null
    @Volatile private var fullAodCallbackHandle: LockscreenCompat.FullAodCallbackHandle? = null
    @Volatile private var activeNotificationsSeeded = false
    @Volatile private var focusNotificationsSeeded = false

    // ── 小米原生深浅色与全屏息屏过渡状态 ───────────────────────────────────
    @Volatile private var systemDarkMode: Boolean = true
    @Volatile private var fullAodActive: Boolean = false
    @Volatile private var fullAodAnimating: Boolean = false
    @Volatile private var isDozing: Boolean = false
    @Volatile private var dozeAmount: Float = 0f

    // ── 数据源状态 ────────────────────────────────────────────────────────
    @Volatile private var mediaCard: NowBarCard? = null
    @Volatile private var pendingFocusCardId: String? = null
    private val notifCards = ConcurrentHashMap<String, NowBarCard>()
    private val observedEntryTimes = ConcurrentHashMap<String, Long>()
    /** 卡片首次出现时间（内容刷新不变，用于同级活动稳定排序）。 */
    private val cardFirstSeenAt = ConcurrentHashMap<String, Long>()
    /** 已移除通知的墓碑（key → postTime）：挡住移除后管线迟到的 shouldHide / onEntryUpdated 把卡片补回来。 */
    private val removedTombstones = ConcurrentHashMap<String, Long>()
    private val reconcileRunnable = Runnable { reconcileWithActiveNotifications() }
    /** 主岛快捷按钮上次触发时刻，用于 800ms 防重复。 */
    @Volatile private var lastActionDispatchAt = 0L
    private val dismissedIds = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val hiddenIslandViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    // 媒体监听引用
    private var mediaSessionManager: MediaSessionManager? = null
    private var activeMediaController: MediaController? = null
    private var sessionsListener: MediaSessionManager.OnActiveSessionsChangedListener? = null
    private var mediaCallback: MediaController.Callback? = null
    private var systemReceiver: BroadcastReceiver? = null

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, k ->
        if (k != null && (k.startsWith("${Catalog.LOCKSCREEN_NOWBAR}.") || k == "f.${Catalog.LOCKSCREEN_NOWBAR}")) {
            main.post {
                syncToView()
                LockscreenCompat.invalidateKeyguardNotificationVisibility(
                    kgNotifVisibilityProviderRef?.get(),
                    "tsuzuri_nowbar_pref_changed",
                )
            }
        }
    }

    override fun supportsProcess(processName: String, isSystemServer: Boolean): Boolean =
        !isSystemServer && processName == PasscodeIsland.SYSTEM_UI_PACKAGE

    private fun currentConfig(): LockscreenNowBar.Config =
        LockscreenNowBar.from(HookRegistry.prefs())

    override fun install(ctx: HookContext): InstallReport {
        val host = SystemUiEnv.context() ?: return InstallReport(0, notes = listOf("系统界面尚未就绪"))
        hookCtx = ctx
        hostContext = host
        cachedSensor = LockscreenCompat.readFingerSensor(host, ctx.classLoader)
        systemDarkMode = LockscreenCompat.isSystemNightMode(host)

        ctx.store?.registerOnSharedPreferenceChangeListener(prefListener)

        val missing = ArrayList<String>()
        hookKeyguardBottomArea(ctx, missing)
        hookNotificationListener(ctx, missing)
        hookFocusCoordinator(ctx)
        hookNativeLockscreenNotificationHide(ctx, missing)
        hookNativeThemeAndFullAod(ctx, missing)
        LockscreenIslandGate.install(ctx) { currentConfig().let { it.enabled && it.hideTopIsland } }

        main.post {
            registerSystemReceiver(host)
            registerMediaObserver(host)
            LockscreenCompat.findAttachedKeyguardBottomView()?.let { attachForBottomArea(it) }
            syncToView()
        }

        ctx.log(Log.INFO, "[$TAG] 锁屏实时窗已安装：hooked=$installedHooks missing=$missing dark=$systemDarkMode")
        return InstallReport(installedHooks, missing = missing)
    }

    override fun uninstall() {
        hookCtx?.store?.unregisterOnSharedPreferenceChangeListener(prefListener)
        main.post {
            unregisterSystemReceiver()
            unregisterMediaObserver()
            LockscreenCompat.unregisterFullAodCallback(fullAodCallbackHandle)
            fullAodCallbackHandle = null
            fullAodControllerRef = null
            detachOverlayView()
            restoreTopDynamicIslands()
            LockscreenCompat.invalidateKeyguardNotificationVisibility(
                kgNotifVisibilityProviderRef?.get(),
                "tsuzuri_nowbar_uninstall",
            )
            kgNotifVisibilityProviderRef = null
            LockscreenTweaksFeature.activeNowBarAvoidBottomPx = 0f
            LockscreenTweaksFeature.nowBarTouchGuard = null
        }
        LockscreenIslandGate.uninstall()
        super.uninstall()
        mediaCard = null
        pendingFocusCardId = null
        notifCards.clear()
        observedEntryTimes.clear()
        cardFirstSeenAt.clear()
        removedTombstones.clear()
        main.removeCallbacks(reconcileRunnable)
        dismissedIds.clear()
        notifListenerRef = null
        activeNotificationsSeeded = false
        focusNotificationsSeeded = false
        lastActionDispatchAt = 0L
        cachedShortcuts = null
        fullAodActive = false
        fullAodAnimating = false
        isDozing = false
        dozeAmount = 0f
        hookCtx = null
    }

    // ── 1. 挂载与实时快捷方式对齐 + 全屏息屏可见性同步 ─────────────────────

    private fun hookKeyguardBottomArea(ctx: HookContext, missing: MutableList<String>) {
        val injectorCls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_KEYGUARD_BOTTOM_INJECTOR)
        val setView = injectorCls?.declaredMethods?.firstOrNull {
            it.name == "setView" && it.parameterTypes.size == 1
        }
        if (setView == null) {
            missing += "${LockscreenCompat.CLS_KEYGUARD_BOTTOM_INJECTOR}#setView"
        } else {
            track(ctx.module.hook(setView).intercept { chain ->
                val res = chain.proceed()
                val injector = chain.thisObject
                if (injector != null) {
                    val stateCtrl = LockscreenCompat.getField(injector, "mStatusBarStateController")
                    val initialDoze = (LockscreenCompat.callNoArg(stateCtrl, "getDozeAmount") as? Float) ?: dozeAmount
                    val initialDozing = (LockscreenCompat.callNoArg(stateCtrl, "isDozing") as? Boolean) ?: isDozing
                    dozeAmount = initialDoze.coerceIn(0f, 1f)
                    isDozing = initialDozing
                }
                val bottomArea = chain.getArg(0) as? ViewGroup
                if (bottomArea != null) {
                    main.post { attachForBottomArea(bottomArea) }
                }
                res
            })
        }

        val sectionCls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_KEYGUARD_BOTTOM_SECTION)
        val bindData = sectionCls?.declaredMethods?.firstOrNull {
            it.name == "bindData" && it.parameterTypes.size == 1
        }
        if (bindData != null) {
            track(ctx.module.hook(bindData).intercept { chain ->
                val res = chain.proceed()
                val root = chain.getArg(0) as? ViewGroup
                if (root != null && bottomAreaRef?.get() == null) {
                    main.post {
                        findKeyguardBottomView(root)?.let { attachForBottomArea(it) }
                    }
                }
                res
            })
        }
    }

    private fun findKeyguardBottomView(root: ViewGroup): ViewGroup? {
        if (root.javaClass.name == LockscreenCompat.CLS_KEYGUARD_BOTTOM_VIEW) return root
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i) as? ViewGroup ?: continue
            val hit = findKeyguardBottomView(child)
            if (hit != null) return hit
        }
        return null
    }

    private fun attachForBottomArea(bottomArea: ViewGroup) {
        val parentHost = (bottomArea.parent as? ViewGroup) ?: bottomArea
        val existing = overlayView
        if (existing != null && existing.parent === parentHost && bottomAreaRef?.get() === bottomArea) {
            cachedShortcuts = LockscreenCompat.readShortcutMetrics(bottomArea)
            systemDarkMode = LockscreenCompat.isSystemNightMode(bottomArea.context)
            existing.setSurfaceTone(systemDarkMode, dozeAmount, animateTheme = false)
            syncToView()
            return
        }
        detachOverlayView()

        cachedShortcuts = LockscreenCompat.readShortcutMetrics(bottomArea)
        systemDarkMode = LockscreenCompat.isSystemNightMode(bottomArea.context)

        val view = NowBarOverlayView(
            context = bottomArea.context,
            onDismissCard = { cardId ->
                dismissCardOrGroup(cardId)
                syncToView()
            },
            onDismissAllNotifications = {
                val ids = ArrayList<String>()
                for (c in notifCards.values) {
                    if (c.kind == LockscreenNowBar.CardKind.NOTIFICATION || c.kind == LockscreenNowBar.CardKind.LIVE_ISLAND) {
                        dismissedIds.add(c.id)
                        ids += c.id
                    }
                }
                clearSystemNotifications(ids)
                syncToView()
            },
            onLayoutBoundsChanged = { avoidBottomPx ->
                LockscreenTweaksFeature.activeNowBarAvoidBottomPx = avoidBottomPx
            },
        ).apply {
            // 必须分配唯一 View ID：KeyguardRootView 为 ConstraintLayout，
            // NotificationNumStateViewBinder 会对其执行 ConstraintSet.clone()，任何 NO_ID 子视图都会直接崩溃。
            id = View.generateViewId()
        }
        view.setSurfaceTone(systemDarkMode, dozeAmount, animateTheme = false)

        val parentLp = LockscreenCompat.createMatchParentLayoutParams(parentHost)
        val mountedIntoParent = runCatching {
            parentHost.clipChildren = false
            parentHost.clipToPadding = false
            val bottomIdx = parentHost.indexOfChild(bottomArea)
            if (parentHost !== bottomArea && bottomIdx >= 0) {
                parentHost.addView(view, bottomIdx + 1, parentLp)
            } else {
                parentHost.addView(view, parentLp)
            }
            true
        }.getOrDefault(false)

        val finalHost = if (mountedIntoParent) {
            parentHost
        } else {
            runCatching {
                bottomArea.clipChildren = false
                bottomArea.clipToPadding = false
                bottomArea.addView(view, LockscreenCompat.createMatchParentLayoutParams(bottomArea))
                bottomArea
            }.getOrNull() ?: return
        }

        overlayView = view
        bottomAreaRef = WeakReference(bottomArea)
        mountHostRef = WeakReference(finalHost)
        observeShortcutLayout(bottomArea)
        if (finalHost !== bottomArea) {
            observeBottomAreaTransform(bottomArea, view)
        }
        LockscreenTweaksFeature.nowBarTouchGuard = { x, y ->
            overlayView?.containsRawPoint(x, y) == true
        }
        hookCtx?.log(Log.INFO, "[$TAG] 实时窗视图已挂载：host=${finalHost.javaClass.simpleName}")
        syncToView()
    }

    private fun observeShortcutLayout(bottomArea: ViewGroup) {
        val shortcutContainer = LockscreenCompat.findShortcutContainer(bottomArea) ?: return
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val metrics = LockscreenCompat.readShortcutMetrics(bottomArea)
            cachedShortcuts = metrics
            overlayView?.updateShortcutMetrics(metrics)
        }
        shortcutContainer.addOnLayoutChangeListener(listener)
        shortcutContainerRef = WeakReference(shortcutContainer)
        shortcutLayoutListener = listener
    }

    /**
     * 当挂载在 `KeyguardRootView`（与 `KeyguardBottomAreaView` 同级）时，
     * 亮屏态严格同步原生底部区域的透明度/缩放/显隐，而在全屏息屏（Full AOD）态保持可见并随息屏过渡变暗。
     */
    private fun observeBottomAreaTransform(bottomArea: ViewGroup, overlay: NowBarOverlayView) {
        val listener = ViewTreeObserver.OnPreDrawListener {
            val locked = LockscreenCompat.isKeyguardLocked(bottomArea.context)
            val hasCards = currentConfig().enabled && overlay.visibility == View.VISIBLE
            if (hasCards) {
                if (!locked) {
                    overlay.closeFullscreenImmediate()
                    overlay.alpha = 0f
                } else if (fullAodActive || isDozing || dozeAmount > 0.01f) {
                    // 息屏（含全屏息屏与普通 AOD 过渡期）强制保持可见，避免原生底部快捷方式淡出把实时窗一并隐藏
                    overlay.alpha = 1f
                    overlay.translationY = 0f
                    overlay.scaleX = 1f
                    overlay.scaleY = 1f
                } else {
                    val bottomVisible = bottomArea.visibility == View.VISIBLE
                    val targetAlpha = if (bottomVisible) {
                        (bottomArea.alpha * bottomArea.transitionAlpha).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    overlay.alpha = targetAlpha
                    overlay.translationY = bottomArea.translationY
                    overlay.scaleX = bottomArea.scaleX
                    overlay.scaleY = bottomArea.scaleY
                }
            }
            true
        }
        bottomArea.viewTreeObserver.addOnPreDrawListener(listener)
        preDrawListener = listener
    }

    private fun detachOverlayView() {
        shortcutLayoutListener?.let { l ->
            shortcutContainerRef?.get()?.removeOnLayoutChangeListener(l)
        }
        shortcutLayoutListener = null
        shortcutContainerRef = null

        preDrawListener?.let { l ->
            runCatching { bottomAreaRef?.get()?.viewTreeObserver?.removeOnPreDrawListener(l) }
        }
        preDrawListener = null

        val view = overlayView ?: return
        (view.parent as? ViewGroup)?.removeView(view)
        overlayView = null
        bottomAreaRef = null
        mountHostRef = null
        LockscreenTweaksFeature.nowBarTouchGuard = null
        LockscreenTweaksFeature.activeNowBarAvoidBottomPx = 0f
    }

    // ── 2. 锁屏原生通知默认同步隐藏（仅纯锁屏/息屏态生效，解锁/下拉通知栏完整保留） ──

    private fun hookNativeLockscreenNotificationHide(ctx: HookContext, missing: MutableList<String>) {
        val providerCls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_KG_NOTIF_VISIBILITY)
        val shouldHide = providerCls?.declaredMethods?.firstOrNull {
            it.name == "shouldHideNotification" &&
                it.parameterTypes.size == 2 &&
                it.parameterTypes[1] == Boolean::class.javaPrimitiveType
        }
        if (shouldHide == null) {
            missing += "${LockscreenCompat.CLS_KG_NOTIF_VISIBILITY}#shouldHideNotification(NotificationEntry,boolean)"
            return
        }
        track(ctx.module.hook(shouldHide).intercept { chain ->
            val provider = chain.thisObject
            if (provider != null && kgNotifVisibilityProviderRef?.get() !== provider) {
                kgNotifVisibilityProviderRef = WeakReference(provider)
            }
            // 热重载后未收到新通知前，主动从 SystemUI 正在过滤的 NotificationEntry 补种现有活跃通知
            val entry = chain.getArg(0)
            val entrySbn = LockscreenCompat.getField(entry, "mSbn") as? StatusBarNotification
            if (entrySbn != null) {
                val key = entrySbn.key
                val pt = entrySbn.postTime
                if (key != null && observedEntryTimes[key] != pt) {
                    observedEntryTimes[key] = pt
                    val ranking = LockscreenCompat.getField(entry, "mRanking") as? NotificationListenerService.Ranking
                    val importance = ranking?.importance
                    main.post {
                        runCatching {
                            onNotificationPosted(
                                sbn = entrySbn,
                                rankingMap = null,
                                directImportance = importance,
                                isNewEvent = false,
                            )
                        }
                    }
                }
            }
            val isLockedArg = (chain.getArg(1) as? Boolean) == true
            if (isLockedArg) {
                val cfg = currentConfig()
                if (cfg.enabled && cfg.normalNotifications) {
                    val stateCtrl = LockscreenCompat.getField(provider, "statusBarStateController")
                    val barState = (LockscreenCompat.callNoArg(stateCtrl, "getState") as? Int) ?: -1
                    // StatusBarState: SHADE = 0, KEYGUARD = 1, SHADE_LOCKED = 2
                    // 仅在纯锁屏/息屏态（KEYGUARD == 1）隐藏系统原生锁屏通知列表，
                    // 解锁后或锁屏下拉通知中心（SHADE_LOCKED == 2）一律正常展示全部通知。
                    if (barState == 1) {
                        return@intercept true
                    }
                }
            }
            chain.proceed()
        })
    }

    // ── 3. 小米原生深浅色与 120Hz 全屏息屏连续过渡（INotifiFullAodListener Proxy + Doze） ──

    private fun hookNativeThemeAndFullAod(ctx: HookContext, missing: MutableList<String>) {
        val fullAodCls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_NOTIFI_FULL_AOD)
        val listenerCls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_NOTIFI_FULL_AOD_LISTENER)

        fun runOnMainSync(action: () -> Unit) {
            if (Looper.myLooper() === Looper.getMainLooper()) {
                action()
            } else {
                main.post(action)
            }
        }

        fun readStaticBool(cls: Class<*>, name: String, fallback: Boolean): Boolean = runCatching {
            cls.getDeclaredField(name).apply { isAccessible = true }.getBoolean(null)
        }.getOrDefault(fallback)

        fun ensureFullAodProxy(controller: Any?) {
            controller ?: return
            if (fullAodControllerRef?.get() === controller && fullAodCallbackHandle != null) return
            LockscreenCompat.unregisterFullAodCallback(fullAodCallbackHandle)
            fullAodControllerRef = WeakReference(controller)
            fullAodCallbackHandle = LockscreenCompat.registerFullAodCallback(
                controller = controller,
                classLoader = ctx.classLoader,
                onUpdateFrame = { frame ->
                    val state = LockscreenCompat.readFullAodState(controller, frame.glassParams)
                    val dark = state?.first ?: systemDarkMode
                    val enabled = state?.second ?: fullAodActive
                    val aodDepth = state?.third ?: dozeAmount
                    fullAodActive = enabled
                    fullAodAnimating = true
                    systemDarkMode = dark
                    dozeAmount = aodDepth
                    runOnMainSync {
                        overlayView?.applyFullAodFrame(
                            isSystemDark = systemDarkMode,
                            aodDepth = dozeAmount,
                            color1 = frame.color1.takeIf { it != 0 },
                            mode1 = frame.mode1.takeIf { it > 0 },
                            color2 = frame.color2.takeIf { it != 0 },
                            mode2 = frame.mode2.takeIf { it > 0 },
                            glassParams = frame.glassParams,
                        )
                    }
                },
                onFullAodChange = { dark, _ ->
                    // onFullAodChange 在动画中段被触发用于切换原生行样式，不硬跳 dozeAmount
                    systemDarkMode = dark
                },
                onComplete = {
                    val state = LockscreenCompat.readFullAodState(controller, null)
                    val dark = state?.first ?: systemDarkMode
                    val enabled = state?.second ?: fullAodActive
                    fullAodActive = enabled
                    fullAodAnimating = false
                    systemDarkMode = dark
                    dozeAmount = if (enabled) 1f else 0f
                    runOnMainSync {
                        overlayView?.setSurfaceTone(systemDarkMode, dozeAmount, animateTheme = false)
                    }
                },
            )
        }

        // 3.1 通过 NotifiFullAodController.addCallback 捕获宿主控制器并挂入我们的 INotifiFullAodListener 代理
        val addCallback = fullAodCls?.declaredMethods?.firstOrNull {
            it.name == "addCallback" && it.parameterTypes.size == 1
        }
        if (addCallback != null) {
            track(ctx.module.hook(addCallback).intercept { chain ->
                val res = chain.proceed()
                val controller = chain.thisObject
                if (controller != null && fullAodCallbackHandle == null) {
                    main.post { ensureFullAodProxy(controller) }
                }
                res
            })
        }

        // 3.2 兼顾热重载后未再次调用 addCallback 以及深色非玻璃模式跳过 mListeners 的兜底同帧同步
        val onUpdate = listenerCls?.declaredMethods?.firstOrNull {
            it.name == "onUpdate" && it.parameterTypes.size == 2
        }
        if (onUpdate != null && fullAodCls != null) {
            track(ctx.module.hook(onUpdate).intercept { chain ->
                val res = chain.proceed()
                val outer = LockscreenCompat.getField(chain.thisObject, "this\$0")
                if (outer != null && fullAodCallbackHandle == null) {
                    ensureFullAodProxy(outer)
                }
                val dark = readStaticBool(fullAodCls, "mDarkMode", systemDarkMode)
                val isGlass = LockscreenCompat.getBooleanField(outer, "mIsGlassMode", false)
                // 当代理未就绪，或处于深色非玻璃模式（HyperOS 会跳过 mListeners 分发）时，直接同帧推进
                if (fullAodCallbackHandle == null || (dark && !isGlass)) {
                    val enabled = readStaticBool(fullAodCls, "mEnableFullAod", fullAodActive)
                    val fraction = ((LockscreenCompat.getField(outer, "mCurrentFraction") as? Float) ?: 0f).coerceIn(0f, 1f)
                    fullAodActive = enabled
                    fullAodAnimating = readStaticBool(fullAodCls, "mIsAnimating", true)
                    systemDarkMode = dark
                    dozeAmount = (if (enabled) fraction else (1f - fraction)).coerceIn(0f, 1f)
                    runOnMainSync {
                        overlayView?.applyFullAodFrame(
                            isSystemDark = systemDarkMode,
                            aodDepth = dozeAmount,
                            color1 = null,
                            mode1 = null,
                            color2 = null,
                            mode2 = null,
                            glassParams = null,
                        )
                    }
                }
                res
            })
        }

        val onCancel = listenerCls?.declaredMethods?.firstOrNull {
            it.name == "onCancel" && it.parameterTypes.size == 1
        }
        if (onCancel != null) {
            track(ctx.module.hook(onCancel).intercept { chain ->
                val res = chain.proceed()
                fullAodAnimating = false
                res
            })
        }

        val resetFullAod = fullAodCls?.declaredMethods?.firstOrNull {
            it.name == "resetRowFullAodStyle" && it.parameterTypes.isEmpty()
        }
        if (resetFullAod != null) {
            track(ctx.module.hook(resetFullAod).intercept { chain ->
                val res = chain.proceed()
                val controller = chain.thisObject
                if (controller != null && fullAodCallbackHandle == null) {
                    main.post { ensureFullAodProxy(controller) }
                }
                fullAodActive = false
                fullAodAnimating = false
                dozeAmount = 0f
                systemDarkMode = LockscreenCompat.isSystemNightMode(hostContext)
                runOnMainSync {
                    overlayView?.setSurfaceTone(systemDarkMode, 0f, animateTheme = false)
                }
                res
            })
        }

        // 3.3 AOSP StatusBarStateControllerImpl 息屏量兜底（仅在非小米全屏息屏期生效，绝不与 Folme 曲线互抢）
        val stateCls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_STATUS_BAR_STATE_CTRL)
        if (stateCls == null) {
            missing += LockscreenCompat.CLS_STATUS_BAR_STATE_CTRL
            return
        }
        val setDozeAmount = stateCls.declaredMethods.firstOrNull {
            it.name == "setDozeAmountInternal" &&
                it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == Float::class.javaPrimitiveType
        }
        if (setDozeAmount != null) {
            track(ctx.module.hook(setDozeAmount).intercept { chain ->
                val res = chain.proceed()
                val amount = (chain.getArg(0) as? Float)?.coerceIn(0f, 1f)
                val miuiAnimating = fullAodCls?.let { readStaticBool(it, "mIsAnimating", fullAodAnimating) } ?: fullAodAnimating
                if (amount != null && !miuiAnimating && !fullAodActive && kotlin.math.abs(amount - dozeAmount) > 0.002f) {
                    dozeAmount = amount
                    runOnMainSync {
                        overlayView?.setSurfaceTone(systemDarkMode, dozeAmount, animateTheme = false)
                    }
                }
                res
            })
        }

        val setIsDozing = stateCls.declaredMethods.firstOrNull {
            it.name == "setIsDozing" &&
                it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == Boolean::class.javaPrimitiveType
        }
        if (setIsDozing != null) {
            track(ctx.module.hook(setIsDozing).intercept { chain ->
                val res = chain.proceed()
                val dozing = chain.getArg(0) as? Boolean
                if (dozing != null) {
                    isDozing = dozing
                    val miuiAnimating = fullAodCls?.let { readStaticBool(it, "mIsAnimating", fullAodAnimating) } ?: fullAodAnimating
                    if (!dozing && !miuiAnimating) {
                        fullAodActive = false
                        if (dozeAmount > 0.99f) {
                            dozeAmount = 0f
                            runOnMainSync {
                                overlayView?.setSurfaceTone(systemDarkMode, 0f, animateTheme = false)
                            }
                        }
                    }
                }
                res
            })
        }
    }

    // ── 3. 媒体播放源（MediaSessionManager + 专辑主色提取 + 实时进度） ─────

    private fun registerMediaObserver(context: Context) {
        runCatching {
            val mgr = context.getSystemService(MediaSessionManager::class.java) ?: return
            mediaSessionManager = mgr
            val listener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
                main.post { onActiveSessionsChanged(controllers.orEmpty()) }
            }
            sessionsListener = listener
            mgr.addOnActiveSessionsChangedListener(listener, null, main)
            onActiveSessionsChanged(mgr.getActiveSessions(null).orEmpty())
        }.onFailure {
            hookCtx?.log(Log.WARN, "[$TAG] 注册 MediaSessionManager 监听失败（降级无媒体源）", it)
        }
    }

    private fun unregisterMediaObserver() {
        runCatching {
            activeMediaController?.let { ctrl ->
                mediaCallback?.let { ctrl.unregisterCallback(it) }
            }
            sessionsListener?.let { mediaSessionManager?.removeOnActiveSessionsChangedListener(it) }
        }
        activeMediaController = null
        mediaCallback = null
        sessionsListener = null
        mediaSessionManager = null
    }

    private fun onActiveSessionsChanged(controllers: List<MediaController>) {
        val preferred = controllers.firstOrNull { isPlayingState(it.playbackState) }
            ?: controllers.firstOrNull { isPausedOrActiveState(it.playbackState) }

        if (preferred?.sessionToken != activeMediaController?.sessionToken) {
            activeMediaController?.let { prev ->
                mediaCallback?.let { runCatching { prev.unregisterCallback(it) } }
            }
            activeMediaController = preferred
            if (preferred != null) {
                val cb = object : MediaController.Callback() {
                    override fun onPlaybackStateChanged(state: PlaybackState?) {
                        main.post { updateMediaCard(preferred) }
                    }

                    override fun onMetadataChanged(metadata: MediaMetadata?) {
                        main.post { updateMediaCard(preferred) }
                    }

                    override fun onSessionDestroyed() {
                        main.post {
                            if (activeMediaController?.sessionToken == preferred.sessionToken) {
                                activeMediaController = null
                                mediaCard = null
                                cardFirstSeenAt.remove("media")
                                syncToView()
                            }
                        }
                    }
                }
                mediaCallback = cb
                runCatching { preferred.registerCallback(cb, main) }
            }
        }
        if (preferred != null) {
            updateMediaCard(preferred)
        } else {
            mediaCard = null
            cardFirstSeenAt.remove("media")
            syncToView()
        }
    }

    private fun updateMediaCard(controller: MediaController) {
        val state = controller.playbackState
        if (!isPausedOrActiveState(state)) {
            mediaCard = null
            cardFirstSeenAt.remove("media")
            syncToView()
            return
        }
        val appLabel = resolveAppLabel(controller.packageName)
        val meta = controller.metadata
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.takeIf { it.isNotBlank() }
            ?: appLabel
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM)?.takeIf { it.isNotBlank() }
            ?: appLabel

        val rawArt = (meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON))
            ?.let { scaleBitmap(it, 160) }
        val appIcon = loadAppIconBitmap(controller.packageName, 112)
        val art = rawArt ?: appIcon
        val appBadge = if (rawArt != null) loadAppIconBitmap(controller.packageName, 56) else null

        val playing = isPlayingState(state)
        if (playing) dismissedIds.remove("media")

        val duration = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val pos = state?.position ?: -1L
        val speed = state?.playbackSpeed?.takeIf { it > 0f } ?: 1f
        val updateTime = state?.lastPositionUpdateTime ?: 0L
        val progress = if (duration > 0L && pos >= 0L) (pos.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else null
        val accent = art?.let { extractDominantColor(it) } ?: Color.parseColor("#60A5FA")

        val controls = controller.transportControls
        val actions = listOf(
            NowBarAction("上一首", NowBarIconKind.PREV) { runCatching { controls.skipToPrevious() } },
            NowBarAction(
                label = if (playing) "暂停" else "播放",
                iconKind = if (playing) NowBarIconKind.PAUSE else NowBarIconKind.PLAY,
            ) {
                runCatching { if (playing) controls.pause() else controls.play() }
            },
            NowBarAction("下一首", NowBarIconKind.NEXT) { runCatching { controls.skipToNext() } },
        )

        val mediaFirstSeen = cardFirstSeenAt["media"] ?: System.currentTimeMillis().also {
            cardFirstSeenAt["media"] = it
        }
        mediaCard = NowBarCard(
            id = "media",
            kind = LockscreenNowBar.CardKind.MEDIA,
            activityLevel = LockscreenNowBar.ActivityLevel.MEDIA,
            firstSeenAt = mediaFirstSeen,
            packageName = controller.packageName,
            title = title,
            subtitle = artist,
            sourceAppName = appLabel,
            accentColor = accent,
            icon = art,
            sourceAppIcon = appIcon,
            appBadgeIcon = appBadge,
            progress = progress,
            isPlaying = playing,
            positionMs = pos,
            durationMs = duration,
            playbackSpeed = speed,
            positionUpdateTimeMs = updateTime,
            actions = actions,
            onContentTap = controller.sessionActivity?.let { pi ->
                { launchPendingIntentFromLockscreen(pi) }
            },
            onSeekTo = if (duration > 0L) {
                { targetMs -> runCatching { controls.seekTo(targetMs.coerceIn(0L, duration)) } }
            } else {
                null
            },
        )
        syncToView()
    }

    private fun isPlayingState(state: PlaybackState?): Boolean =
        state?.state == PlaybackState.STATE_PLAYING || state?.state == PlaybackState.STATE_BUFFERING

    private fun isPausedOrActiveState(state: PlaybackState?): Boolean {
        val s = state?.state ?: return false
        return s == PlaybackState.STATE_PLAYING ||
            s == PlaybackState.STATE_BUFFERING ||
            s == PlaybackState.STATE_PAUSED
    }

    // ── 4. 系统深浅色/亮灭屏广播 ──────────────────────────────────────────

    private fun registerSystemReceiver(context: Context) {
        if (systemReceiver != null) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_CONFIGURATION_CHANGED)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                intent ?: return
                when (intent.action) {
                    Intent.ACTION_CONFIGURATION_CHANGED -> {
                        val isDark = LockscreenCompat.isSystemNightMode(hostContext ?: ctx)
                        if (isDark != systemDarkMode) {
                            systemDarkMode = isDark
                            overlayView?.setSurfaceTone(systemDarkMode, dozeAmount, animateTheme = true)
                        }
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        overlayView?.closeFullscreenImmediate()
                        syncToView()
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        // 解锁退出时必须强制收起全屏面板并恢复底部胶囊状态，
                        // 且不静默抹掉系统仍活跃的通知（只有用户主动清除或应用打开消掉后才消失）。
                        overlayView?.closeFullscreenImmediate()
                        fullAodActive = false
                        fullAodAnimating = false
                        isDozing = false
                        dozeAmount = 0f
                        overlayView?.setSurfaceTone(systemDarkMode, 0f, animateTheme = false)
                        restoreTopDynamicIslands()
                        syncToView()
                        scheduleReconcile(0L)
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        overlayView?.closeFullscreenImmediate()
                        systemDarkMode = LockscreenCompat.isSystemNightMode(hostContext ?: ctx)
                        if (!fullAodAnimating && !fullAodActive && !isDozing && dozeAmount > 0.5f) {
                            dozeAmount = 0f
                            overlayView?.setSurfaceTone(systemDarkMode, 0f, animateTheme = false)
                        }
                        syncToView()
                        scheduleReconcile(0L)
                    }
                }
            }
        }
        systemReceiver = receiver
        runCatching {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        }
    }

    private fun unregisterSystemReceiver() {
        val r = systemReceiver ?: return
        runCatching { hostContext?.unregisterReceiver(r) }
        systemReceiver = null
    }

    // ── 5. 计时器 / 录音 / 实况岛 / 普通通知统一接入 ───────────────────────

    private fun hookNotificationListener(ctx: HookContext, missing: MutableList<String>) {
        val listenerCls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_NOTIF_LISTENER)
            ?: LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_NOTIF_LISTENER_AOSP)
        if (listenerCls == null) {
            missing += LockscreenCompat.CLS_NOTIF_LISTENER
            return
        }

        val onConnected = LockscreenCompat.findMethodInHierarchy(listenerCls, "onListenerConnected")
        if (onConnected != null) {
            track(ctx.module.hook(onConnected).intercept { chain ->
                val res = chain.proceed()
                val svc = chain.thisObject as? NotificationListenerService
                if (svc != null) {
                    notifListenerRef = WeakReference(svc)
                    activeNotificationsSeeded = true
                    main.postDelayed({ seedActiveNotifications(svc) }, 450L)
                }
                res
            })
        }

        val posted = LockscreenCompat.findMethodInHierarchy(
            listenerCls,
            "onNotificationPosted",
            StatusBarNotification::class.java,
            NotificationListenerService.RankingMap::class.java,
        ) ?: LockscreenCompat.findMethodInHierarchy(
            listenerCls,
            "onNotificationPosted",
            StatusBarNotification::class.java,
        )
        if (posted == null) {
            missing += "${listenerCls.name}#onNotificationPosted"
        } else {
            track(ctx.module.hook(posted).intercept { chain ->
                val svc = chain.thisObject as? NotificationListenerService
                if (svc != null) {
                    notifListenerRef = WeakReference(svc)
                    if (!activeNotificationsSeeded) {
                        activeNotificationsSeeded = true
                        main.post { seedActiveNotifications(svc) }
                    }
                }
                val rankingMap = chain.args.getOrNull(1) as? NotificationListenerService.RankingMap
                runCatching {
                    onNotificationPosted(
                        chain.getArg(0) as? StatusBarNotification,
                        rankingMap,
                        isNewEvent = true,
                        authoritative = true,
                    )
                }
                chain.proceed()
            })
        }

        val onRankingUpdate = LockscreenCompat.findMethodInHierarchy(
            listenerCls,
            "onNotificationRankingUpdate",
            NotificationListenerService.RankingMap::class.java,
        )
        if (onRankingUpdate != null) {
            track(ctx.module.hook(onRankingUpdate).intercept { chain ->
                val svc = chain.thisObject as? NotificationListenerService
                if (svc != null && !activeNotificationsSeeded) {
                    notifListenerRef = WeakReference(svc)
                    activeNotificationsSeeded = true
                    main.post { seedActiveNotifications(svc) }
                }
                chain.proceed()
            })
        }

        val removed = LockscreenCompat.findMethodInHierarchy(
            listenerCls,
            "onNotificationRemoved",
            StatusBarNotification::class.java,
            NotificationListenerService.RankingMap::class.java,
            Int::class.javaPrimitiveType!!,
        ) ?: LockscreenCompat.findMethodInHierarchy(
            listenerCls,
            "onNotificationRemoved",
            StatusBarNotification::class.java,
            NotificationListenerService.RankingMap::class.java,
        ) ?: LockscreenCompat.findMethodInHierarchy(
            listenerCls,
            "onNotificationRemoved",
            StatusBarNotification::class.java,
        )
        if (removed == null) {
            missing += "${listenerCls.name}#onNotificationRemoved"
        } else {
            track(ctx.module.hook(removed).intercept { chain ->
                runCatching { onNotificationRemoved(chain.getArg(0) as? StatusBarNotification) }
                chain.proceed()
            })
        }
    }

    private fun seedActiveNotifications(service: NotificationListenerService) {
        val active = runCatching { service.activeNotifications }.getOrNull() ?: return
        val rankingMap = runCatching { service.currentRanking }.getOrNull()
        for (sbn in active) {
            runCatching { onNotificationPosted(sbn, rankingMap, isNewEvent = false, authoritative = true) }
        }
        scheduleReconcile(0L)
        syncToView()
    }

    /**
     * 挂载 HyperOS 4 `FocusCoordinator` 监听全部超级岛 / 焦点通知（含 `show_notification=false`
     * 及 `miui.focus.rv` 自定义超级岛），并在热重载后立刻从 `mFocusNotifications` 补种活跃岛。
     */
    private fun hookFocusCoordinator(ctx: HookContext) {
        val listenerCls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_FOCUS_COORDINATOR_LISTENER)
        if (listenerCls != null) {
            val onAdded = listenerCls.declaredMethods.firstOrNull {
                it.name == "onEntryAdded" && it.parameterTypes.size == 1
            }
            if (onAdded != null) {
                track(ctx.module.hook(onAdded).intercept { chain ->
                    val res = chain.proceed()
                    runCatching {
                        seedFocusCoordinatorIfNeeded(LockscreenCompat.getField(chain.thisObject, "this\$0"))
                        val entry = chain.getArg(0)
                        val sbn = LockscreenCompat.getField(entry, "mSbn") as? StatusBarNotification
                        if (sbn != null && isFocusOrIslandNotification(sbn)) {
                            onNotificationPosted(sbn, rankingMap = null, isNewEvent = true)
                        }
                    }
                    res
                })
            }

            val onUpdated = listenerCls.declaredMethods.firstOrNull {
                it.name == "onEntryUpdated" && it.parameterTypes.size >= 1
            }
            if (onUpdated != null) {
                track(ctx.module.hook(onUpdated).intercept { chain ->
                    val res = chain.proceed()
                    runCatching {
                        seedFocusCoordinatorIfNeeded(LockscreenCompat.getField(chain.thisObject, "this\$0"))
                        val entry = chain.getArg(0)
                        val sbn = LockscreenCompat.getField(entry, "mSbn") as? StatusBarNotification
                        if (sbn != null && isFocusOrIslandNotification(sbn)) {
                            onNotificationPosted(sbn, rankingMap = null, isNewEvent = false)
                        }
                    }
                    res
                })
            }

            val onRemoved = listenerCls.declaredMethods.firstOrNull {
                it.name == "onEntryRemoved" && it.parameterTypes.size >= 1
            }
            if (onRemoved != null) {
                track(ctx.module.hook(onRemoved).intercept { chain ->
                    val res = chain.proceed()
                    runCatching {
                        val entry = chain.getArg(0)
                        val sbn = LockscreenCompat.getField(entry, "mSbn") as? StatusBarNotification
                        if (sbn != null) onNotificationRemoved(sbn)
                    }
                    res
                })
            }
        }

        val beforeFilterCls = LockscreenCompat.loadClassOrNull(
            ctx.classLoader,
            LockscreenCompat.CLS_FOCUS_COORDINATOR_BEFORE_FILTER,
        )
        val beforeFilter = beforeFilterCls?.declaredMethods?.firstOrNull {
            it.name == "onBeforeFinalizeFilter" && it.parameterTypes.size == 1
        }
        if (beforeFilter != null) {
            track(ctx.module.hook(beforeFilter).intercept { chain ->
                val res = chain.proceed()
                if (!focusNotificationsSeeded) {
                    runCatching {
                        seedFocusCoordinatorIfNeeded(LockscreenCompat.getField(chain.thisObject, "this\$0"))
                    }
                }
                res
            })
        }
    }

    private fun seedFocusCoordinatorIfNeeded(coordinator: Any?) {
        if (coordinator == null || focusNotificationsSeeded) return
        val map = LockscreenCompat.getField(coordinator, "mFocusNotifications") as? Map<*, *> ?: return
        focusNotificationsSeeded = true
        for (entry in map.values) {
            val sbn = LockscreenCompat.getField(entry, "mSbn") as? StatusBarNotification ?: continue
            runCatching { onNotificationPosted(sbn, rankingMap = null, isNewEvent = false) }
        }
        main.post { syncToView() }
    }

    private fun isFocusOrIslandNotification(sbn: StatusBarNotification): Boolean {
        val n = sbn.notification ?: return false
        val extras = n.extras ?: Bundle.EMPTY
        return !extras.getString("miui.focus.param").isNullOrBlank() ||
            !extras.getString("miui.focus.param.custom").isNullOrBlank() ||
            extras.containsKey("miui.focus.rv") ||
            (n.flags and FLAG_PROMOTED_ONGOING) != 0 ||
            !extras.getCharSequence("android.shortCriticalText").isNullOrBlank() ||
            (sbn.packageName == PasscodeIsland.SYSTEM_UI_PACKAGE && n.channelId?.startsWith("tsuzuri_") == true)
    }

    private fun onNotificationPosted(
        sbn: StatusBarNotification?,
        rankingMap: NotificationListenerService.RankingMap?,
        isNewEvent: Boolean,
        directImportance: Int? = null,
        authoritative: Boolean = false,
    ) {
        sbn ?: return
        val n = sbn.notification ?: return
        val extras = n.extras ?: Bundle.EMPTY
        val pkg = sbn.packageName.orEmpty()
        val cardId = "notif:${sbn.key}"
        sbn.key?.let { key ->
            if (authoritative) {
                removedTombstones.remove(key)
            } else if (removedTombstones[key] == sbn.postTime) {
                // 系统已移除这条通知，管线里残留的旧 entry 不再补回
                return
            }
            observedEntryTimes[key] = sbn.postTime
        }

        val ongoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val foregroundService = (n.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0
        val groupSummary = (n.flags and Notification.FLAG_GROUP_SUMMARY) != 0
        val showChronometer = extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false)
        val isFocusIsland = !extras.getString("miui.focus.param").isNullOrBlank() ||
            !extras.getString("miui.focus.param.custom").isNullOrBlank() ||
            extras.containsKey("miui.focus.rv")
        val isPromoted = (n.flags and FLAG_PROMOTED_ONGOING) != 0 ||
            !extras.getCharSequence("android.shortCriticalText").isNullOrBlank()
        val isTsuzuriIsland = pkg == PasscodeIsland.SYSTEM_UI_PACKAGE &&
            (n.channelId?.startsWith("tsuzuri_") == true)
        val isChargingSystemIsland = !isTsuzuriIsland &&
            pkg in SYSTEM_NOISE_PACKAGES &&
            isChargingOrUsbNoise(extras)
        val persistentKind = LockscreenNowBar.classifyPersistentActivity(
            packageName = pkg,
            ongoing = ongoing,
            foregroundService = foregroundService,
            groupSummary = groupSummary,
            showChronometer = showChronometer,
            category = n.category,
            isFocusIsland = isFocusIsland,
            isPromoted = isPromoted,
            isTsuzuriIsland = isTsuzuriIsland,
        )

        val kind = when {
            isChargingSystemIsland -> {
                if (notifCards.remove(cardId) != null) {
                    cardFirstSeenAt.remove(cardId)
                    main.post { syncToView() }
                }
                return
            }
            persistentKind != null -> persistentKind
            isEligibleNormalNotification(sbn, n, extras, rankingMap, directImportance) -> LockscreenNowBar.CardKind.NOTIFICATION
            else -> {
                if (notifCards.remove(cardId) != null) {
                    cardFirstSeenAt.remove(cardId)
                    main.post { syncToView() }
                }
                return
            }
        }

        val targetPkg = extras.getString("miui.targetPkg")?.takeIf { it.isNotBlank() } ?: pkg
        val appLabel = resolveAppLabel(targetPkg)
        val focusPayload = if (kind == LockscreenNowBar.CardKind.LIVE_ISLAND) {
            parseFocusIslandPayload(extras)
        } else {
            null
        }

        val rawTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        val rawBody = extractNotificationBody(extras)
        val rawFullBody = extractFullNotificationBody(extras, fallback = rawBody)

        val title = focusPayload?.title?.takeIf { it.isNotBlank() }
            ?: rawTitle
            ?: appLabel
        val body = focusPayload?.body?.takeIf { it.isNotBlank() && it != title }
            ?: rawBody.takeIf { it.isNotBlank() && it != title }
            ?: focusPayload?.secondary?.takeIf { it.isNotBlank() && it != title }
            ?: ""
        val fullBody = focusPayload?.fullBody?.takeIf { it.isNotBlank() }
            ?: rawFullBody.ifBlank { body }

        // Android 普通应用默认 visibility == VISIBILITY_PRIVATE(0)，不能一刀切脱敏；
        // 仅对显式 VISIBILITY_SECRET 或包含验证码/动态密码/OTP 的通知做隐私脱敏。
        val sensitive = isSensitiveNotification(n, title, fullBody)

        val usesChrono = extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false)
        val chronoDown = extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN, false)
        val chronoBase = if (usesChrono && n.`when` > 0L) {
            SystemClock.elapsedRealtime() + (n.`when` - System.currentTimeMillis())
        } else {
            0L
        }

        val prog = extras.getInt(Notification.EXTRA_PROGRESS, -1)
        val progMax = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
        val progress = focusPayload?.progress
            ?: if (prog >= 0 && progMax > 0) (prog.toFloat() / progMax.toFloat()).coerceIn(0f, 1f) else null

        val focusPicBitmap = if (kind == LockscreenNowBar.CardKind.LIVE_ISLAND) {
            extractFocusIslandIcon(extras, hostContext)
        } else {
            null
        }
        val appIconBitmap = loadAppIconBitmap(targetPkg, 112)
        val rawIconBitmap = if (focusPicBitmap != null && (targetPkg == PasscodeIsland.SYSTEM_UI_PACKAGE || targetPkg == "io.github.kotoriinsky.tsuzuri")) {
            focusPicBitmap
        } else {
            appIconBitmap ?: focusPicBitmap
        }
        // 岛自带的图标是给黑底胶囊画的透明字形，垫上底板才和应用图标成套；强调色仍从原图取
        val iconBitmap = if (rawIconBitmap != null && rawIconBitmap === focusPicBitmap) {
            withIconPlate(rawIconBitmap)
        } else {
            rawIconBitmap
        }
        val rightAvatarBitmap = extractNotificationLargeIcon(n, hostContext)
        val bigPictureBitmap = extractNotificationBigPicture(extras, hostContext)

        val extractedActions = extractNotificationActions(n, extras, kind, pkg, n.category)
        val actions = extractedActions.actions
        val quickAction = extractedActions.quickAction

        val badgeText = focusPayload?.badge?.takeIf { it.isNotBlank() && it != title }?.take(10)
            ?: extras.getCharSequence("android.shortCriticalText")?.toString()?.trim()?.takeIf { it.isNotBlank() }?.take(10)

        val accent = when (kind) {
            LockscreenNowBar.CardKind.TIMER_RECORDER -> Color.parseColor("#F59E0B")
            LockscreenNowBar.CardKind.LIVE_ISLAND -> rawIconBitmap?.let { extractDominantColor(it) } ?: Color.parseColor("#38BDF8")
            LockscreenNowBar.CardKind.NOTIFICATION -> iconBitmap?.let { extractDominantColor(it) } ?: Color.parseColor("#6366F1")
            else -> Color.parseColor("#3B82F6")
        }

        val contentIntent = n.contentIntent
        val firstSeen = cardFirstSeenAt[cardId] ?: System.currentTimeMillis().also {
            cardFirstSeenAt[cardId] = it
        }
        val card = NowBarCard(
            id = cardId,
            kind = kind,
            activityLevel = LockscreenNowBar.activityLevel(kind, pkg, n.category),
            firstSeenAt = firstSeen,
            packageName = targetPkg,
            title = title,
            subtitle = body,
            fullBody = fullBody,
            sourceAppName = appLabel,
            badgeText = badgeText,
            accentColor = accent,
            icon = iconBitmap,
            sourceAppIcon = appIconBitmap,
            rightIcon = rightAvatarBitmap,
            bigPicture = bigPictureBitmap,
            sensitive = sensitive,
            progress = progress,
            chronometerBase = chronoBase,
            chronometerCountDown = chronoDown,
            actions = actions,
            quickAction = quickAction,
            onContentTap = contentIntent?.let { pi -> { launchPendingIntentFromLockscreen(pi) } },
            updatedAt = if (sbn.postTime > 0L) sbn.postTime else System.currentTimeMillis(),
        )
        if (isNewEvent) {
            dismissedIds.remove(cardId)
            pendingFocusCardId = cardId
        }
        notifCards[cardId] = card
        main.post { syncToView() }
    }

    private fun extractNotificationBody(extras: Bundle): String {
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
        if (!bigText.isNullOrEmpty()) return bigText

        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
        if (!text.isNullOrEmpty()) return text

        // 聊天类 MessagingStyle（微信/QQ 折叠消息）：取最新一条
        @Suppress("DEPRECATION")
        val msgs = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (msgs != null && msgs.isNotEmpty()) {
            val last = msgs.lastOrNull() as? Bundle
            val msgText = last?.getCharSequence("text")?.toString()?.trim()
            if (!msgText.isNullOrEmpty()) return msgText
        }

        // 汇总类 InboxStyle（多条通知折叠）：取最新一行
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
        if (lines != null && lines.isNotEmpty()) {
            val lastLine = lines.lastOrNull()?.toString()?.trim()
            if (!lastLine.isNullOrEmpty()) return lastLine
        }

        return extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
    }

    /**
     * 提取展开全部通知抽屉使用的完整正文（保留 `MessagingStyle` 多条聊天记录、`BigText` 完整长文与 `InboxStyle` 多行汇总）。
     */
    private fun extractFullNotificationBody(extras: Bundle, fallback: String): String {
        @Suppress("DEPRECATION")
        val msgs = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (msgs != null && msgs.isNotEmpty()) {
            val lines = msgs.takeLast(5).mapNotNull { item ->
                val b = item as? Bundle ?: return@mapNotNull null
                val msgText = b.getCharSequence("text")?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                val sender = b.getCharSequence("sender")?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                if (sender != null) "$sender：$msgText" else msgText
            }
            if (lines.isNotEmpty()) return lines.joinToString("\n")
        }

        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
        if (!bigText.isNullOrEmpty()) return bigText

        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
            ?.takeLast(5)
        if (!lines.isNullOrEmpty()) return lines.joinToString("\n")

        return fallback
    }

    private data class FocusIslandPayload(
        val title: String?,
        val body: String?,
        val secondary: String?,
        val fullBody: String?,
        val badge: String?,
        val progress: Float?,
    )

    /**
     * 解析 HyperOS 4 超级岛 `miui.focus.param`（含 `param_v2`）与 `miui.focus.param.custom`（扁平 JSON），
     * 提取主标题、副正文、右侧高亮角标（取餐码/到达时间/状态）与进度比例。
     */
    private fun parseFocusIslandPayload(extras: Bundle): FocusIslandPayload? {
        val rawCustom = extras.getString("miui.focus.param.custom")?.takeIf { it.isNotBlank() }
        val rawParam = extras.getString("miui.focus.param")?.takeIf { it.isNotBlank() }
        val root = runCatching {
            val baseJson = JSONObject(rawParam ?: rawCustom ?: return null)
            baseJson.optJSONObject("param_v2") ?: baseJson
        }.getOrNull() ?: return null
        val customObj = if (rawCustom != null && rawCustom != rawParam) {
            runCatching { JSONObject(rawCustom) }.getOrNull()
        } else {
            null
        }

        fun optStr(obj: JSONObject?, key: String): String? =
            obj?.optString(key, "")
                ?.let { LockscreenNowBar.stripIslandMarkup(it) }
                ?.trim()
                ?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }

        val baseInfo = root.optJSONObject("baseInfo") ?: customObj?.optJSONObject("baseInfo")
        val chatInfo = root.optJSONObject("chatInfo") ?: customObj?.optJSONObject("chatInfo")
        val highlightInfo = root.optJSONObject("highlightInfo") ?: customObj?.optJSONObject("highlightInfo")
        val hintInfo = root.optJSONObject("hintInfo") ?: customObj?.optJSONObject("hintInfo")
        val paramIsland = root.optJSONObject("param_island") ?: customObj?.optJSONObject("param_island")
        val bigArea = paramIsland?.optJSONObject("bigIslandArea")
        val smallArea = paramIsland?.optJSONObject("smallIslandArea")

        val islandLeftTitle = optStr(bigArea?.optJSONObject("imageTextInfoLeft")?.optJSONObject("textInfo"), "title")
            ?: optStr(bigArea?.optJSONObject("textInfo"), "title")
        val islandRightTitle = optStr(bigArea?.optJSONObject("imageTextInfoRight")?.optJSONObject("textInfo"), "title")
            ?: optStr(bigArea?.optJSONObject("sameWidthDigitInfo"), "content")
            ?: optStr(bigArea?.optJSONObject("textInfo"), "content")
            ?: optStr(smallArea?.optJSONObject("combinePicInfo")?.optJSONObject("textInfo"), "title")

        val title = optStr(baseInfo, "title")
            ?: optStr(chatInfo, "title")
            ?: optStr(highlightInfo, "title")
            ?: optStr(hintInfo, "title")
            ?: islandLeftTitle
            ?: optStr(root, "ticker")

        val content1 = optStr(baseInfo, "content")
            ?: optStr(chatInfo, "content")
            ?: optStr(highlightInfo, "content")
            ?: optStr(hintInfo, "content")
            ?: optStr(baseInfo, "subContent")
            ?: islandRightTitle
        val content2 = optStr(baseInfo, "subContent")?.takeIf { it != content1 }
            ?: optStr(baseInfo, "extraTitle")?.takeIf { it != title && it != content1 }
            ?: optStr(hintInfo, "title")?.takeIf { it != title && it != content1 }

        val fullLines = listOfNotNull(content1, content2).distinct()
        val fullBody = fullLines.joinToString(" · ").takeIf { it.isNotBlank() }

        val badge = listOfNotNull(
            optStr(bigArea?.optJSONObject("sameWidthDigitInfo"), "content"),
            optStr(bigArea?.optJSONObject("imageTextInfoRight")?.optJSONObject("textInfo"), "title"),
            optStr(highlightInfo, "title")?.takeIf { it.length <= 10 && it != title },
            optStr(bigArea?.optJSONObject("textInfo"), "title")?.takeIf { it.length <= 10 && it != title },
        ).firstOrNull()

        val progRaw = (root.optJSONObject("progressInfo") ?: root.optJSONObject("multiProgressInfo"))
            ?.optInt("progress", -1)
            ?: -1
        val progress = if (progRaw in 0..100) progRaw / 100f else null

        if (title == null && content1 == null && badge == null && progress == null) return null
        return FocusIslandPayload(
            title = title,
            body = content1,
            secondary = content2,
            fullBody = fullBody,
            badge = badge,
            progress = progress,
        )
    }

    private fun extractFocusIslandIcon(extras: Bundle, ctx: Context?): Bitmap? {
        ctx ?: return null
        val pics = extras.getBundle("miui.focus.pics") ?: return null
        val keys = pics.keySet().orEmpty()
        if (keys.isEmpty()) return null
        val orderedKeys = keys.sortedBy { k ->
            val lower = k.lowercase()
            when {
                lower.contains("app") -> 0
                lower.contains("icon") || lower.contains("logo") || lower.contains("brand") -> 1
                lower.contains("dark") -> 3
                else -> 2
            }
        }
        for (k in orderedKeys) {
            @Suppress("DEPRECATION")
            val icon = pics.getParcelable<android.graphics.drawable.Icon>(k) ?: continue
            val d = runCatching { icon.loadDrawable(ctx) }.getOrNull() ?: continue
            return drawableToBitmap(d, 112)
        }
        return null
    }

    private data class ActionDraft(
        val label: String,
        val onClick: () -> Unit,
        val quickEligible: Boolean,
    )

    private data class ExtractedActionSet(
        val actions: List<NowBarAction>,
        val quickAction: NowBarAction?,
    )

    /**
     * 统一抽取通知自带按钮、超级岛按钮与 CallStyle 挂断 / 接听 / 拒绝意图。
     *
     * - 展开页按钮：合成通话按钮优先（挂断 / 接听 / 拒绝），其余沿用通知与焦点动作顺序；
     * - 主岛快捷按钮：过滤掉 `isAuthenticationRequired`、带 RemoteInput、没有 `actionIntent` 的按钮后由 core 选。
     */
    private fun extractNotificationActions(
        n: Notification,
        extras: Bundle,
        kind: LockscreenNowBar.CardKind,
        pkg: String,
        category: String?,
    ): ExtractedActionSet {
        val drafts = ArrayList<ActionDraft>(5)
        val seenLabels = HashSet<String>()

        fun appendDraft(labelRaw: String?, pi: PendingIntent?, quickEligibleHint: Boolean = true) {
            val label = labelRaw?.trim()?.takeIf { it.isNotEmpty() } ?: return
            if (!seenLabels.add(label)) return
            val eligible = quickEligibleHint && pi != null
            drafts += ActionDraft(
                label = label,
                onClick = { dispatchActionPendingIntent(pi) },
                quickEligible = eligible,
            )
        }

        fun appendSystemAction(act: Notification.Action?) {
            act ?: return
            val label = act.title?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: return
            if (!seenLabels.add(label)) return
            val pi: PendingIntent? = act.actionIntent
            val noRemote = act.remoteInputs.isNullOrEmpty() && act.dataOnlyRemoteInputs.isNullOrEmpty()
            val authRequired = runCatching { act.isAuthenticationRequired() }.getOrDefault(false)
            drafts += ActionDraft(
                label = label,
                onClick = { dispatchActionPendingIntent(pi) },
                quickEligible = pi != null && !authRequired && noRemote,
            )
        }

        // CallStyle 的挂断 / 来电接听 / 拒绝不在 n.actions 里，需要另取 extra 并合并进展开页
        @Suppress("DEPRECATION")
        val hangUpIntent: PendingIntent? = extras.getParcelable(Notification.EXTRA_HANG_UP_INTENT)
        @Suppress("DEPRECATION")
        val answerIntent: PendingIntent? = extras.getParcelable(Notification.EXTRA_ANSWER_INTENT)
        @Suppress("DEPRECATION")
        val declineIntent: PendingIntent? = extras.getParcelable(Notification.EXTRA_DECLINE_INTENT)
        val callType = extras.getInt(Notification.EXTRA_CALL_TYPE, Notification.CallStyle.CALL_TYPE_UNKNOWN)
        val incomingCall = callType == Notification.CallStyle.CALL_TYPE_INCOMING ||
            answerIntent != null || declineIntent != null
        val isCall = category == LockscreenNowBar.CATEGORY_CALL || hangUpIntent != null ||
            answerIntent != null || declineIntent != null
        if (isCall) {
            if (answerIntent != null) appendDraft("接听", answerIntent)
            if (declineIntent != null) appendDraft("拒绝", declineIntent)
            if (hangUpIntent != null) appendDraft("挂断", hangUpIntent)
        }

        n.actions?.forEach { appendSystemAction(it) }
        val focusActs = extras.getBundle("miui.focus.actions")
        if (focusActs != null) {
            for (k in focusActs.keySet().orEmpty()) {
                @Suppress("DEPRECATION")
                appendSystemAction(focusActs.getParcelable(k))
            }
        }

        val quickCandidates = drafts.filter { it.quickEligible }
        val selection = LockscreenNowBar.selectQuickAction(
            kind = kind,
            packageName = pkg,
            category = category,
            buttonLabels = quickCandidates.map { it.label },
            incomingCall = incomingCall,
        )
        val quickAction = selection?.let { sel ->
            val draft = quickCandidates.getOrNull(sel.buttonIndex) ?: return@let null
            val iconKind = when (sel.icon) {
                LockscreenNowBar.QuickActionIcon.PAUSE -> NowBarIconKind.PAUSE
                LockscreenNowBar.QuickActionIcon.RESUME -> NowBarIconKind.PLAY
                LockscreenNowBar.QuickActionIcon.STOP -> NowBarIconKind.STOP
                LockscreenNowBar.QuickActionIcon.HANG_UP -> NowBarIconKind.HANG_UP
                LockscreenNowBar.QuickActionIcon.SNOOZE -> NowBarIconKind.SNOOZE
            }
            NowBarAction(
                label = draft.label,
                iconKind = iconKind,
                onClick = { runQuickActionOnce(draft.onClick) },
                longPress = sel.longPress,
            )
        }
        return ExtractedActionSet(
            actions = drafts.take(4).map { NowBarAction(label = it.label, iconKind = NowBarIconKind.TEXT, onClick = it.onClick) },
            quickAction = quickAction,
        )
    }

    private fun isChargingOrUsbNoise(extras: Bundle): Boolean {
        val combined = buildString {
            extras.getCharSequence(Notification.EXTRA_TITLE)?.let { append(it).append(' ') }
            extras.getCharSequence(Notification.EXTRA_TEXT)?.let { append(it).append(' ') }
            extras.getString("miui.focus.param")?.let { append(it) }
        }.lowercase()
        return combined.contains("充电") ||
            combined.contains("快充") ||
            combined.contains("charging") ||
            combined.contains("usb")
    }

    private fun isSensitiveNotification(n: Notification, title: String, body: String): Boolean {
        if (n.visibility == Notification.VISIBILITY_SECRET) return true
        val ch = n.channelId.orEmpty()
        if (ch.contains("otp", ignoreCase = true) || ch.contains("verify", ignoreCase = true)) return true
        val combined = "$title $body"
        return combined.contains("验证码") ||
            combined.contains("动态密码") ||
            combined.contains("校验码") ||
            combined.contains("安全码") ||
            Regex("\\bOTP\\b", RegexOption.IGNORE_CASE).containsMatchIn(combined)
    }

    private fun isEligibleNormalNotification(
        sbn: StatusBarNotification,
        n: Notification,
        extras: Bundle,
        rankingMap: NotificationListenerService.RankingMap?,
        directImportance: Int? = null,
    ): Boolean {
        val pkg = sbn.packageName.orEmpty()
        if (pkg.isBlank() || pkg in SYSTEM_NOISE_PACKAGES) return false
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return false
        if ((n.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0) return false
        if ((n.flags and Notification.FLAG_ONGOING_EVENT) != 0) return false
        if (n.visibility == Notification.VISIBILITY_SECRET) return false
        if (extras.containsKey(Notification.EXTRA_MEDIA_SESSION)) return false

        val category = n.category
        if (category == Notification.CATEGORY_SERVICE ||
            category == Notification.CATEGORY_TRANSPORT ||
            category == Notification.CATEGORY_SYSTEM ||
            category == Notification.CATEGORY_STATUS
        ) {
            return false
        }

        // 过滤静默/低优先级后台通知（仅保留 IMPORTANCE_DEFAULT 及以上的有效用户通知）
        val resolvedImportance = when {
            directImportance != null && directImportance != NotificationManager.IMPORTANCE_UNSPECIFIED -> directImportance
            rankingMap != null -> {
                val ranking = NotificationListenerService.Ranking()
                if (rankingMap.getRanking(sbn.key, ranking)) ranking.importance else null
            }
            else -> null
        }
        if (resolvedImportance != null && resolvedImportance < NotificationManager.IMPORTANCE_DEFAULT) return false

        val hasTitle = !extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().isNullOrEmpty()
        val hasBody = extractNotificationBody(extras).isNotEmpty()
        return hasTitle || hasBody
    }

    private fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn ?: return
        sbn.key?.let { key ->
            observedEntryTimes.remove(key)
            if (removedTombstones.size > MAX_TOMBSTONES) removedTombstones.clear()
            removedTombstones[key] = sbn.postTime
        }
        val cardId = "notif:${sbn.key}"
        cardFirstSeenAt.remove(cardId)
        if (notifCards.remove(cardId) != null) {
            dismissedIds.remove(cardId)
            main.post { syncToView() }
        }
        scheduleReconcile()
    }

    private fun scheduleReconcile(delayMs: Long = RECONCILE_DELAY_MS) {
        main.removeCallbacks(reconcileRunnable)
        main.postDelayed(reconcileRunnable, delayMs)
    }

    /**
     * 与系统活跃通知列表对账：卡片表只靠事件增量维护，漏一次移除就会一直挂着。
     * 以 NMS 的原始活跃列表为准，丢掉系统里已不存在的卡片。
     */
    private fun reconcileWithActiveNotifications() {
        val keys = LockscreenCompat.nmsActiveNotificationKeys(notifListenerRef?.get()) ?: return
        // 空列表分不清「真的没有」还是「拿不到」，此时不动卡片（真清空会走移除事件）
        if (keys.isEmpty()) return
        val liveIds = keys.mapTo(HashSet(keys.size * 2)) { "notif:$it" }
        var changed = false
        for (id in notifCards.keys) {
            if (id !in liveIds && notifCards.remove(id) != null) {
                dismissedIds.remove(id)
                cardFirstSeenAt.remove(id)
                changed = true
            }
        }
        hookCtx?.log(Log.DEBUG, "[$TAG] 对账：系统活跃=${keys.size} 卡片=${notifCards.size} 清理=$changed")
        if (changed) main.post { syncToView() }
    }

    /** 主岛快捷按钮 800ms 内不重复触发；展开页按钮不限（如连点「+1 分钟」）。 */
    private fun runQuickActionOnce(action: () -> Unit) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastActionDispatchAt < 800L) return
        lastActionDispatchAt = now
        action()
    }

    /** 触发通知按钮：`isActivity` 的走锁屏解锁后启动，其余沿用 `send()`；不自行猜状态，等通知刷新。 */
    private fun dispatchActionPendingIntent(pi: PendingIntent?) {
        pi ?: return
        if (pi.isActivity) {
            launchPendingIntentFromLockscreen(pi)
        } else {
            runCatching { pi.send() }
            hookCtx?.log(Log.INFO, "[$TAG] 通知按钮动作已发送：${pi.creatorPackage}")
        }
    }

    private fun launchPendingIntentFromLockscreen(pi: PendingIntent) {
        val cl = hookCtx?.classLoader
        val viaStarter = if (cl != null) LockscreenCompat.startPendingIntentDismissingKeyguard(cl, pi) else false
        if (cl == null) runCatching { pi.send() }
        hookCtx?.log(Log.INFO, "[$TAG] 点通知打开：${pi.creatorPackage} 解锁后启动=$viaStarter")
    }

    private fun dismissCardOrGroup(cardId: String) {
        val ids = ArrayList<String>()
        if (cardId.startsWith("group:")) {
            val pkg = cardId.removePrefix("group:")
            for (c in notifCards.values) {
                if (c.kind == LockscreenNowBar.CardKind.NOTIFICATION && c.packageName == pkg) {
                    dismissedIds.add(c.id)
                    ids += c.id
                }
            }
        } else {
            dismissedIds.add(cardId)
            ids += cardId
        }
        clearSystemNotifications(ids)
    }

    /**
     * 在实时窗删除 = 通知中心里同步清掉。走 SystemUI 自己的通知监听向 NMS 发清除，
     * NMS 只清可清除的通知；常驻 / 不可清除的（进行中的岛、计时）仍只在实时窗隐藏。
     * 系统随后回调 onNotificationRemoved，卡片表与墓碑照常更新。
     */
    private fun clearSystemNotifications(cardIds: Collection<String>) {
        val keys = cardIds.filter { it.startsWith("notif:") }.map { it.removePrefix("notif:") }
        if (keys.isEmpty()) return
        val svc = notifListenerRef?.get()
        val ok = svc != null && runCatching { svc.cancelNotifications(keys.toTypedArray()) }.isSuccess
        hookCtx?.log(Log.INFO, "[$TAG] 删除同步清除系统通知：${keys.size} 条 成功=$ok")
    }

    // ── 6. 汇聚、同 App 分组合并、刷新视图与顶部超级岛联动 ──────────────────

    private fun syncToView() {
        val cfg = currentConfig()
        val host = hostContext
        val locked = LockscreenCompat.isKeyguardLocked(host)

        val visibleCards = if (!cfg.enabled) {
            emptyList()
        } else {
            val normalNotifs = if (cfg.normalNotifications) {
                val activeNormal = notifCards.values
                    .filter { card ->
                        card.kind == LockscreenNowBar.CardKind.NOTIFICATION &&
                            card.id !in dismissedIds
                    }
                    .sortedByDescending { it.updatedAt }

                // 按应用包名自动合并（对照 HyperOS 4 通知中心同 App 分组策略）
                activeNormal
                    .groupBy { it.packageName.ifBlank { it.id } }
                    .values
                    .map { group ->
                        if (group.size <= 1) {
                            group.first()
                        } else {
                            val latest = group.first()
                            val summaryBody = group.take(4).joinToString("\n") { item ->
                                val t = item.title.takeIf { it.isNotBlank() && it != latest.sourceAppName }
                                val b = item.subtitle.takeIf { it.isNotBlank() }
                                when {
                                    t != null && b != null -> "$t：$b"
                                    b != null -> b
                                    else -> t.orEmpty()
                                }
                            }
                            latest.copy(
                                id = "group:${latest.packageName}",
                                fullBody = summaryBody.ifBlank { latest.fullBody },
                                badgeText = "${group.size}条",
                                groupChildren = group,
                            )
                        }
                    }
                    .sortedByDescending { it.updatedAt }
                    .take(MAX_NORMAL_NOTIFICATION_CARDS)
            } else {
                emptyList()
            }

            buildList {
                if (cfg.media) mediaCard?.let { add(it) }
                for (c in notifCards.values) {
                    if (c.kind == LockscreenNowBar.CardKind.TIMER_RECORDER && cfg.timerRecorder) add(c)
                    if (c.kind == LockscreenNowBar.CardKind.LIVE_ISLAND && cfg.liveIslands) add(c)
                }
                addAll(normalNotifs)
            }
                .filterNot { it.id in dismissedIds }
                .sortedWith { a, b ->
                    LockscreenNowBar.compareCardOrder(
                        aLevel = a.activityLevel,
                        aFirstSeenMs = a.firstSeenAt,
                        aUpdatedAtMs = a.updatedAt,
                        aId = a.id,
                        bLevel = b.activityLevel,
                        bFirstSeenMs = b.firstSeenAt,
                        bUpdatedAtMs = b.updatedAt,
                        bId = b.id,
                    )
                }
        }

        val rawFocusId = pendingFocusCardId
        pendingFocusCardId = null
        val focusId = if (rawFocusId != null && visibleCards.none { it.id == rawFocusId }) {
            visibleCards.firstOrNull { c -> c.groupChildren.any { it.id == rawFocusId } }?.id ?: rawFocusId
        } else {
            rawFocusId
        }
        overlayView?.updateState(
            newConfig = cfg,
            newSensor = cachedSensor,
            newShortcuts = cachedShortcuts,
            locked = locked,
            newCards = visibleCards,
            focusCardId = focusId,
        )

        // 正常由 LockscreenIslandGate 让系统自己藏；插件签名对不上时才退回直接藏窗口
        val hideIslandWindow = cfg.enabled && cfg.hideTopIsland && locked && !LockscreenIslandGate.ready
        if (hideIslandWindow) {
            hideTopDynamicIslands()
        } else {
            restoreTopDynamicIslands()
        }
    }

    private fun hideTopDynamicIslands() {
        for (v in LockscreenCompat.findDynamicIslandViews()) {
            if (v.visibility == View.VISIBLE) {
                hiddenIslandViews.add(v)
                v.visibility = View.INVISIBLE
            }
        }
    }

    private fun restoreTopDynamicIslands() {
        if (hiddenIslandViews.isEmpty()) return
        for (v in hiddenIslandViews.toList()) {
            runCatching {
                if (v.visibility == View.INVISIBLE) {
                    v.visibility = View.VISIBLE
                }
            }
        }
        hiddenIslandViews.clear()
    }

    // ── 工具函数 ──────────────────────────────────────────────────────────

    private fun resolveAppLabel(pkg: String): String {
        val host = hostContext ?: return pkg
        return runCatching {
            val info = host.packageManager.getApplicationInfo(pkg, 0)
            host.packageManager.getApplicationLabel(info).toString()
        }.getOrDefault(pkg)
    }

    private fun loadAppIconBitmap(pkg: String, maxSizePx: Int): Bitmap? {
        val host = hostContext ?: return null
        return runCatching {
            val d = host.packageManager.getApplicationIcon(pkg)
            drawableToBitmap(d, maxSizePx)
        }.getOrNull()
    }

    private fun drawableToBitmap(drawable: Drawable, maxSizePx: Int): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return scaleBitmap(drawable.bitmap, maxSizePx)
        }
        val w = drawable.intrinsicWidth.takeIf { it > 0 }?.coerceAtMost(maxSizePx) ?: maxSizePx
        val h = drawable.intrinsicHeight.takeIf { it > 0 }?.coerceAtMost(maxSizePx) ?: maxSizePx
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        drawable.setBounds(0, 0, w, h)
        drawable.draw(c)
        return bmp
    }

    /** 没有底的图标垫一块底板，原图标等比缩进中间；本来就有底的原样返回。圆角由各显示位置自己裁。 */
    private fun withIconPlate(src: Bitmap): Bitmap = runCatching {
        // 硬件位图不能逐像素读
        val glyph = if (src.config == Bitmap.Config.ARGB_8888) src else src.copy(Bitmap.Config.ARGB_8888, false)
        val pixels = IntArray(glyph.width * glyph.height)
        glyph.getPixels(pixels, 0, glyph.width, 0, 0, glyph.width, glyph.height)
        val plan = NowBarIconPlate.plan(pixels, glyph.width, glyph.height) ?: return@runCatching src

        val out = Bitmap.createBitmap(PLATED_ICON_PX, PLATED_ICON_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(plan.plateColor)
        val w = plan.right - plan.left
        val h = plan.bottom - plan.top
        val scale = PLATED_ICON_PX * NowBarIconPlate.GLYPH_SHARE / maxOf(w, h)
        val left = (PLATED_ICON_PX - w * scale) / 2f
        val top = (PLATED_ICON_PX - h * scale) / 2f
        canvas.drawBitmap(
            glyph,
            Rect(plan.left, plan.top, plan.right, plan.bottom),
            RectF(left, top, left + w * scale, top + h * scale),
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG),
        )
        out
    }.getOrDefault(src)

    private fun scaleBitmap(src: Bitmap, maxSizePx: Int): Bitmap {
        if (src.width <= maxSizePx && src.height <= maxSizePx) return src
        val ratio = maxSizePx.toFloat() / maxOf(src.width, src.height).toFloat()
        val nw = (src.width * ratio).toInt().coerceAtLeast(1)
        val nh = (src.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, nw, nh, true)
    }

    /** 提取通知右侧大图标/联系人头像（对标 `MiuiNotificationTemplateViewWrapper.mRightIcon`）。 */
    private fun extractNotificationLargeIcon(n: Notification, ctx: Context?): Bitmap? {
        ctx ?: return null
        return runCatching {
            val icon = n.getLargeIcon() ?: return@runCatching null
            val d = icon.loadDrawable(ctx) ?: return@runCatching null
            drawableToBitmap(d, 128)
        }.getOrNull()
    }

    /** 提取 BigPictureStyle 通知大图预览（限制最大边 720px，防止 SystemUI 内存膨胀）。 */
    private fun extractNotificationBigPicture(extras: Bundle, ctx: Context?): Bitmap? {
        return runCatching {
            @Suppress("DEPRECATION")
            val bmp = extras.getParcelable<Bitmap>(Notification.EXTRA_PICTURE)
            if (bmp != null && !bmp.isRecycled) {
                return@runCatching scaleBitmap(bmp, 720)
            }
            if (ctx != null) {
                @Suppress("DEPRECATION")
                val icon = extras.getParcelable<android.graphics.drawable.Icon>(Notification.EXTRA_PICTURE_ICON)
                val d = icon?.loadDrawable(ctx)
                if (d != null) return@runCatching drawableToBitmap(d, 720)
            }
            null
        }.getOrNull()
    }

    /** 轻量采样专辑封面 / 应用图标的饱和主色，用于 One UI 氛围微光。 */
    private fun extractDominantColor(bmp: Bitmap): Int {
        return runCatching {
            val small = Bitmap.createScaledBitmap(bmp, 8, 8, true)
            val hsv = FloatArray(3)
            var bestColor = Color.parseColor("#60A5FA")
            var bestScore = -1f
            for (y in 1 until 7) {
                for (x in 1 until 7) {
                    val px = small.getPixel(x, y)
                    if (Color.alpha(px) < 160) continue
                    Color.colorToHSV(px, hsv)
                    val sat = hsv[1]
                    val value = hsv[2]
                    val score = sat * 1.4f + (1f - kotlin.math.abs(value - 0.65f)) * 0.6f
                    if (score > bestScore && sat > 0.15f) {
                        bestScore = score
                        hsv[1] = sat.coerceIn(0.45f, 0.85f)
                        hsv[2] = value.coerceIn(0.55f, 0.92f)
                        bestColor = Color.HSVToColor(hsv)
                    }
                }
            }
            if (small !== bmp) small.recycle()
            bestColor
        }.getOrDefault(Color.parseColor("#60A5FA"))
    }
}
