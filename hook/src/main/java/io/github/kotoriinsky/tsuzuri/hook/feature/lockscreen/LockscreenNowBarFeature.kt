package io.github.kotoriinsky.tsuzuri.hook.feature.lockscreen

import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.LockscreenNowBar
import io.github.kotoriinsky.tsuzuri.core.PasscodeIsland
import io.github.kotoriinsky.tsuzuri.core.geometry.FingerSensor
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

/**
 * 锁屏实时窗（三星 Now Bar 风格，SystemUI 侧，[Catalog.LOCKSCREEN_NOWBAR]）。
 *
 * - 挂载在 `KeyguardBottomAreaView` 同进程层，不另建悬浮窗，自动随密码页/解锁/息屏切换；
 * - 聚合 4 类数据源：媒体播放、充电状态（含插电瞬态药丸）、计时/秒表/录音、实况/超级岛投影；
 * - 支持热更新所有开关与几何布局，关闭或卸载时完整移除视图并恢复顶部超级岛及通知底边界。
 */
internal object LockscreenNowBarFeature : Feature(Catalog.require(Catalog.LOCKSCREEN_NOWBAR)) {

    private const val TAG = "FP-NowBar"
    private const val ACTION_QUICK_CHARGE_TYPE = "miui.intent.action.ACTION_QUICK_CHARGE_TYPE"
    private const val EXTRA_POWER_MAX = "miui.intent.extra.POWER_MAX"
    private const val EXTRA_QUICK_CHARGE_TYPE = "miui.intent.extra.quick_charge_type"
    private const val FLAG_PROMOTED_ONGOING = 0x00004000
    private const val CHARGING_PULSE_DURATION_MS = 6_000L
    private const val CHARGING_REFRESH_MS = 8_000L

    private val main = Handler(Looper.getMainLooper())

    @Volatile private var hookCtx: HookContext? = null
    @Volatile private var hostContext: Context? = null
    @Volatile private var cachedSensor: FingerSensor? = null

    @Volatile private var bottomContainerRef: WeakReference<ViewGroup>? = null
    @Volatile private var overlayView: NowBarOverlayView? = null

    // ── 数据源状态 ────────────────────────────────────────────────────────
    @Volatile private var mediaCard: NowBarCard? = null
    @Volatile private var chargingCard: NowBarCard? = null
    private val notifCards = ConcurrentHashMap<String, NowBarCard>()
    private val dismissedIds = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val hiddenIslandViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    // 充电采样缓存
    @Volatile private var wasPlugged = false
    @Volatile private var lastPlugged = false
    @Volatile private var lastBatteryLevel = -1
    @Volatile private var lastBatteryVoltageMv = -1
    @Volatile private var lastBatteryPluggedType = 0
    @Volatile private var lastMaxWattage = -1
    @Volatile private var lastQuickChargeType = 0
    @Volatile private var chargingPulseUntilMs = 0L

    // 媒体监听引用
    private var mediaSessionManager: MediaSessionManager? = null
    private var activeMediaController: MediaController? = null
    private var sessionsListener: MediaSessionManager.OnActiveSessionsChangedListener? = null
    private var mediaCallback: MediaController.Callback? = null
    private var systemReceiver: BroadcastReceiver? = null

    private val pulseEndRunnable = Runnable {
        refreshChargingCard(forcePulse = false)
        syncToView()
    }

    private val chargingTickRunnable = object : Runnable {
        override fun run() {
            if (lastPlugged && currentConfig().enabled && currentConfig().charging) {
                refreshChargingCard(forcePulse = false)
                syncToView()
                main.postDelayed(this, CHARGING_REFRESH_MS)
            }
        }
    }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, k ->
        if (k != null && (k.startsWith("${Catalog.LOCKSCREEN_NOWBAR}.") || k == "f.${Catalog.LOCKSCREEN_NOWBAR}")) {
            main.post {
                refreshChargingCard(forcePulse = false)
                syncToView()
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

        ctx.store?.registerOnSharedPreferenceChangeListener(prefListener)

        val missing = ArrayList<String>()
        hookKeyguardBottomArea(ctx, missing)
        hookNotificationListener(ctx, missing)

        main.post {
            registerSystemReceiver(host)
            registerMediaObserver(host)
            syncToView()
        }

        ctx.log(Log.INFO, "[$TAG] 锁屏实时窗已安装：hooked=$installedHooks missing=$missing")
        return InstallReport(installedHooks, missing = missing)
    }

    override fun uninstall() {
        hookCtx?.store?.unregisterOnSharedPreferenceChangeListener(prefListener)
        main.removeCallbacks(pulseEndRunnable)
        main.removeCallbacks(chargingTickRunnable)
        main.post {
            unregisterSystemReceiver()
            unregisterMediaObserver()
            detachOverlayView()
            restoreTopDynamicIslands()
            LockscreenTweaksFeature.activeNowBarAvoidBottomPx = 0f
            LockscreenTweaksFeature.nowBarTouchGuard = null
        }
        super.uninstall()
        mediaCard = null
        chargingCard = null
        notifCards.clear()
        dismissedIds.clear()
        hookCtx = null
    }

    // ── 1. 挂载到 KeyguardBottomAreaView ──────────────────────────────────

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
                val container = chain.getArg(0) as? ViewGroup
                if (container != null) {
                    main.post { attachToContainer(container) }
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
                if (root != null && bottomContainerRef?.get() == null) {
                    main.post {
                        findKeyguardBottomView(root)?.let { attachToContainer(it) }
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

    private fun attachToContainer(container: ViewGroup) {
        val existing = overlayView
        if (existing != null && existing.parent === container) {
            syncToView()
            return
        }
        detachOverlayView()

        val view = NowBarOverlayView(
            context = container.context,
            onDismissCard = { cardId ->
                dismissedIds.add(cardId)
                syncToView()
            },
            onLayoutBoundsChanged = { avoidBottomPx ->
                LockscreenTweaksFeature.activeNowBarAvoidBottomPx = avoidBottomPx
            },
        )
        container.clipChildren = false
        container.clipToPadding = false
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        runCatching {
            container.addView(view, lp)
            overlayView = view
            bottomContainerRef = WeakReference(container)
            LockscreenTweaksFeature.nowBarTouchGuard = { x, y ->
                overlayView?.containsRawPoint(x, y) == true
            }
            syncToView()
        }.onFailure {
            hookCtx?.log(Log.WARN, "[$TAG] 挂载 NowBarOverlayView 失败", it)
        }
    }

    private fun detachOverlayView() {
        val view = overlayView ?: return
        (view.parent as? ViewGroup)?.removeView(view)
        overlayView = null
        bottomContainerRef = null
        LockscreenTweaksFeature.nowBarTouchGuard = null
        LockscreenTweaksFeature.activeNowBarAvoidBottomPx = 0f
    }

    // ── 2. 媒体播放源（MediaSessionManager） ──────────────────────────────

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
            syncToView()
        }
    }

    private fun updateMediaCard(controller: MediaController) {
        val state = controller.playbackState
        if (!isPausedOrActiveState(state)) {
            mediaCard = null
            syncToView()
            return
        }
        val meta = controller.metadata
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.takeIf { it.isNotBlank() }
            ?: resolveAppLabel(controller.packageName)
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM)?.takeIf { it.isNotBlank() }
            ?: resolveAppLabel(controller.packageName)

        val art = (meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON))
            ?.let { scaleBitmap(it, 128) }
            ?: loadAppIconBitmap(controller.packageName, 96)

        val playing = isPlayingState(state)
        if (playing) dismissedIds.remove("media")

        val duration = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val pos = state?.position ?: 0L
        val progress = if (duration > 0L && pos >= 0L) (pos.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else null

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

        mediaCard = NowBarCard(
            id = "media",
            kind = LockscreenNowBar.CardKind.MEDIA,
            title = title,
            subtitle = artist,
            accentColor = Color.parseColor("#60A5FA"),
            icon = art,
            progress = progress,
            isPlaying = playing,
            actions = actions,
            onContentTap = { runCatching { controller.sessionActivity?.send() } },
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

    // ── 3. 充电状态 + 锁屏生命周期广播 ────────────────────────────────────

    private fun registerSystemReceiver(context: Context) {
        if (systemReceiver != null) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(ACTION_QUICK_CHARGE_TYPE)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                intent ?: return
                when (intent.action) {
                    Intent.ACTION_BATTERY_CHANGED -> handleBatteryIntent(intent)
                    ACTION_QUICK_CHARGE_TYPE -> {
                        lastMaxWattage = intent.getIntExtra(EXTRA_POWER_MAX, lastMaxWattage)
                        lastQuickChargeType = intent.getIntExtra(EXTRA_QUICK_CHARGE_TYPE, lastQuickChargeType)
                        refreshChargingCard(forcePulse = false)
                        syncToView()
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        overlayView?.collapseIfExpanded()
                        dismissedIds.clear()
                        syncToView()
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        overlayView?.collapseIfExpanded()
                        dismissedIds.clear()
                        restoreTopDynamicIslands()
                        syncToView()
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        if (lastPlugged) refreshChargingCard(forcePulse = false)
                        syncToView()
                    }
                }
            }
        }
        systemReceiver = receiver
        val sticky = runCatching {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        }.getOrNull()
        if (sticky != null && sticky.action == Intent.ACTION_BATTERY_CHANGED) {
            handleBatteryIntent(sticky)
        }
    }

    private fun unregisterSystemReceiver() {
        val r = systemReceiver ?: return
        runCatching { hostContext?.unregisterReceiver(r) }
        systemReceiver = null
    }

    private fun handleBatteryIntent(intent: Intent) {
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val voltage = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)

        val isCharging = plugged != 0 &&
            (status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
        val pct = if (level >= 0) ((level * 100f) / scale).toInt().coerceIn(0, 100) else lastBatteryLevel

        val justPluggedIn = !wasPlugged && isCharging
        wasPlugged = isCharging
        lastPlugged = isCharging
        lastBatteryPluggedType = plugged
        lastBatteryLevel = pct
        lastBatteryVoltageMv = voltage

        if (!isCharging) {
            lastMaxWattage = -1
            lastQuickChargeType = 0
            chargingPulseUntilMs = 0L
            chargingCard = null
            main.removeCallbacks(pulseEndRunnable)
            main.removeCallbacks(chargingTickRunnable)
            syncToView()
            return
        }

        if (justPluggedIn) {
            dismissedIds.remove("charging")
            chargingPulseUntilMs = SystemClock.elapsedRealtime() + CHARGING_PULSE_DURATION_MS
            main.removeCallbacks(pulseEndRunnable)
            main.postDelayed(pulseEndRunnable, CHARGING_PULSE_DURATION_MS)
        }
        refreshChargingCard(forcePulse = justPluggedIn)
        syncToView()
        main.removeCallbacks(chargingTickRunnable)
        main.postDelayed(chargingTickRunnable, CHARGING_REFRESH_MS)
    }

    private fun refreshChargingCard(forcePulse: Boolean) {
        if (!lastPlugged || lastBatteryLevel < 0) {
            chargingCard = null
            return
        }
        val host = hostContext ?: return
        val bm = host.getSystemService(BatteryManager::class.java)
        val currentUa = runCatching {
            bm?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: Long.MIN_VALUE
        }.getOrDefault(Long.MIN_VALUE)
        val remainingMs = runCatching { bm?.computeChargeTimeRemaining() ?: -1L }.getOrDefault(-1L)

        val watts = LockscreenNowBar.estimateChargingWatts(
            voltageMv = lastBatteryVoltageMv,
            currentUa = currentUa,
            maxWattageFallback = lastMaxWattage,
        )
        val isWireless = lastBatteryPluggedType == BatteryManager.BATTERY_PLUGGED_WIRELESS
        val isFast = lastQuickChargeType >= 1 || (watts != null && watts >= 18f)
        val subtitle = LockscreenNowBar.formatChargingSubtitle(
            watts = watts,
            remainingMs = remainingMs,
            isFastCharge = isFast,
            isWireless = isWireless,
        )

        val inPulse = forcePulse || SystemClock.elapsedRealtime() < chargingPulseUntilMs
        val title = when {
            lastBatteryLevel >= 100 -> "已充满"
            inPulse && isFast -> "快速充电中"
            else -> "正在充电"
        }

        chargingCard = NowBarCard(
            id = "charging",
            kind = if (inPulse) LockscreenNowBar.CardKind.CHARGING_PULSE else LockscreenNowBar.CardKind.CHARGING,
            title = title,
            subtitle = subtitle,
            badgeText = "${lastBatteryLevel}%",
            accentColor = Color.parseColor("#22C55E"),
            progress = (lastBatteryLevel / 100f).coerceIn(0f, 1f),
        )
    }

    // ── 4. 计时器 / 录音 / 实况通知源（MiuiNotificationListener） ──────────

    private fun hookNotificationListener(ctx: HookContext, missing: MutableList<String>) {
        val listenerCls = LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_NOTIF_LISTENER)
            ?: LockscreenCompat.loadClassOrNull(ctx.classLoader, LockscreenCompat.CLS_NOTIF_LISTENER_AOSP)
        if (listenerCls == null) {
            missing += LockscreenCompat.CLS_NOTIF_LISTENER
            return
        }

        val posted = runCatching {
            listenerCls.getDeclaredMethod(
                "onNotificationPosted",
                StatusBarNotification::class.java,
                NotificationListenerService.RankingMap::class.java,
            )
        }.getOrNull()
        if (posted == null) {
            missing += "${listenerCls.name}#onNotificationPosted"
        } else {
            track(ctx.module.hook(posted).intercept { chain ->
                runCatching { onNotificationPosted(chain.getArg(0) as? StatusBarNotification) }
                chain.proceed()
            })
        }

        val removed = listenerCls.declaredMethods.firstOrNull {
            it.name == "onNotificationRemoved" &&
                it.parameterTypes.size >= 2 &&
                it.parameterTypes[0] == StatusBarNotification::class.java
        }
        if (removed == null) {
            missing += "${listenerCls.name}#onNotificationRemoved"
        } else {
            track(ctx.module.hook(removed).intercept { chain ->
                runCatching { onNotificationRemoved(chain.getArg(0) as? StatusBarNotification) }
                chain.proceed()
            })
        }
    }

    private fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val n = sbn.notification ?: return
        val extras = n.extras ?: Bundle.EMPTY
        val pkg = sbn.packageName.orEmpty()
        val cardId = "notif:${sbn.key}"

        val isTimerRec = LockscreenNowBar.isTimerOrRecorderPackage(pkg) && (
            (n.flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
                extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false)
            )
        val isFocusIsland = !extras.getString("miui.focus.param").isNullOrBlank()
        val isPromoted = (n.flags and FLAG_PROMOTED_ONGOING) != 0 ||
            !extras.getCharSequence("android.shortCriticalText").isNullOrBlank()
        val isTsuzuriIsland = pkg == PasscodeIsland.SYSTEM_UI_PACKAGE &&
            (n.channelId?.startsWith("tsuzuri_") == true)

        val kind = when {
            isTimerRec -> LockscreenNowBar.CardKind.TIMER_RECORDER
            isFocusIsland || isPromoted || isTsuzuriIsland -> LockscreenNowBar.CardKind.LIVE_ISLAND
            else -> {
                if (notifCards.remove(cardId) != null) main.post { syncToView() }
                return
            }
        }

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: resolveAppLabel(pkg)
        val body = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()

        val sensitive = n.visibility == Notification.VISIBILITY_PRIVATE ||
            n.visibility == Notification.VISIBILITY_SECRET ||
            n.channelId?.contains("otp", ignoreCase = true) == true ||
            title.contains("验证码") ||
            body.contains("验证码")

        val usesChrono = extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false)
        val chronoDown = extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN, false)
        val chronoBase = if (usesChrono && n.`when` > 0L) {
            SystemClock.elapsedRealtime() + (n.`when` - System.currentTimeMillis())
        } else {
            0L
        }

        val prog = extras.getInt(Notification.EXTRA_PROGRESS, -1)
        val progMax = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
        val progress = if (prog >= 0 && progMax > 0) (prog.toFloat() / progMax.toFloat()).coerceIn(0f, 1f) else null

        val targetPkg = extras.getString("miui.targetPkg")?.takeIf { it.isNotBlank() } ?: pkg
        val iconBitmap = loadAppIconBitmap(targetPkg, 96)

        val actions = n.actions?.take(2)?.mapNotNull { act ->
            val label = act.title?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val pi: PendingIntent? = act.actionIntent
            NowBarAction(label = label, iconKind = NowBarIconKind.TEXT) {
                runCatching { pi?.send() }
            }
        }.orEmpty()

        val contentIntent = n.contentIntent
        val card = NowBarCard(
            id = cardId,
            kind = kind,
            title = title,
            subtitle = body,
            badgeText = extras.getCharSequence("android.shortCriticalText")?.toString()?.take(8),
            accentColor = if (kind == LockscreenNowBar.CardKind.TIMER_RECORDER) {
                Color.parseColor("#F59E0B")
            } else {
                Color.parseColor("#38BDF8")
            },
            icon = iconBitmap,
            sensitive = sensitive,
            progress = progress,
            chronometerBase = chronoBase,
            chronometerCountDown = chronoDown,
            actions = actions,
            onContentTap = contentIntent?.let { pi -> { runCatching { pi.send() } } },
        )
        notifCards[cardId] = card
        main.post { syncToView() }
    }

    private fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn ?: return
        val cardId = "notif:${sbn.key}"
        if (notifCards.remove(cardId) != null) {
            dismissedIds.remove(cardId)
            main.post { syncToView() }
        }
    }

    // ── 5. 汇聚、刷新视图与顶部超级岛联动 ─────────────────────────────────

    private fun syncToView() {
        val cfg = currentConfig()
        val host = hostContext
        val locked = LockscreenCompat.isKeyguardLocked(host)

        val visibleCards = if (!cfg.enabled) {
            emptyList()
        } else {
            buildList {
                if (cfg.charging) chargingCard?.let { add(it) }
                if (cfg.media) mediaCard?.let { add(it) }
                for (c in notifCards.values) {
                    if (c.kind == LockscreenNowBar.CardKind.TIMER_RECORDER && cfg.timerRecorder) add(c)
                    if (c.kind == LockscreenNowBar.CardKind.LIVE_ISLAND && cfg.liveIslands) add(c)
                }
            }
                .filterNot { it.id in dismissedIds }
                .sortedWith(
                    compareByDescending<NowBarCard> { it.kind.priority }
                        .thenByDescending { it.updatedAt },
                )
        }

        overlayView?.updateState(
            newConfig = cfg,
            newSensor = cachedSensor,
            locked = locked,
            newCards = visibleCards,
        )

        val shouldHideTopIsland = cfg.enabled && cfg.hideTopIsland && locked && visibleCards.isNotEmpty()
        if (shouldHideTopIsland) {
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

    private fun scaleBitmap(src: Bitmap, maxSizePx: Int): Bitmap {
        if (src.width <= maxSizePx && src.height <= maxSizePx) return src
        val ratio = maxSizePx.toFloat() / maxOf(src.width, src.height).toFloat()
        val nw = (src.width * ratio).toInt().coerceAtLeast(1)
        val nh = (src.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, nw, nh, true)
    }
}
