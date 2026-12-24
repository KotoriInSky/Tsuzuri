package io.github.kotoriinsky.tsuzuri.hook.feature.lockscreen

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.TouchDelegate
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import io.github.kotoriinsky.tsuzuri.core.LockscreenNowBar
import io.github.kotoriinsky.tsuzuri.core.geometry.FingerSensor
import io.github.kotoriinsky.tsuzuri.core.geometry.FingerprintQuickGeometry
import io.github.kotoriinsky.tsuzuri.core.geometry.LockscreenNowBarGeometry
import io.github.kotoriinsky.tsuzuri.core.geometry.LockscreenNowBarLayout
import io.github.kotoriinsky.tsuzuri.core.geometry.ScreenRect
import io.github.kotoriinsky.tsuzuri.core.geometry.ShortcutMetrics
import io.github.kotoriinsky.tsuzuri.hook.compat.LockscreenCompat
import io.github.kotoriinsky.tsuzuri.hook.compat.NativeMediaPlayerCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal enum class NowBarIconKind {
    PREV,
    PLAY,
    PAUSE,
    NEXT,
    STOP,
    HANG_UP,
    SNOOZE,
    TEXT,
}

internal data class NowBarAction(
    val label: String,
    val iconKind: NowBarIconKind = NowBarIconKind.TEXT,
    val longPress: Boolean = false,
    val onClick: () -> Unit,
)

internal data class NowBarCard(
    val id: String,
    val kind: LockscreenNowBar.CardKind,
    val activityLevel: LockscreenNowBar.ActivityLevel = LockscreenNowBar.ActivityLevel.NOTIFICATION,
    val firstSeenAt: Long = 0L,
    val packageName: String = "",
    val title: String,
    val subtitle: String,
    val fullBody: String = subtitle,
    val sourceAppName: String = "",
    val badgeText: String? = null,
    val accentColor: Int = Color.parseColor("#3B82F6"),
    val icon: Bitmap? = null,
    /** 来源应用图标（敏感脱敏时两侧缩略图只显示它）。 */
    val sourceAppIcon: Bitmap? = null,
    val appBadgeIcon: Bitmap? = null,
    val rightIcon: Bitmap? = null,
    val bigPicture: Bitmap? = null,
    val sensitive: Boolean = false,
    val progress: Float? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = -1L,
    val durationMs: Long = 0L,
    val playbackSpeed: Float = 1f,
    val positionUpdateTimeMs: Long = 0L,
    val chronometerBase: Long = 0L,
    val chronometerCountDown: Boolean = false,
    val detailChips: List<String> = emptyList(),
    val actions: List<NowBarAction> = emptyList(),
    val quickAction: NowBarAction? = null,
    val groupChildren: List<NowBarCard> = emptyList(),
    val onContentTap: (() -> Unit)? = null,
    val onSeekTo: ((Long) -> Unit)? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)

/**
 * 锁屏实时窗（HyperOS 4 双层 MiuiX 硬件材质 + 120Hz 物理弹簧 + 选区翻页 + 跑马灯 + 通知中心原生规范展开）。
 *
 * - **选区翻页**：多卡时底部指示条支持按住横向实时滑选切页（带触觉刻度）；非媒体卡支持左选区点按上一卡、
 *   右选区点按下一卡、中间点按展开全屏；全卡片通用左右轻划、点顶部叠边切卡与上滑展开全屏；
 * - **两侧活动图标**：媒体 / 计时 / 实况岛在主岛两侧各显示一个圆形缩略图，点按切过去；此时左右选区停用，整岛点按 = 展开；
 * - **平滑跑马灯**：标题与内容在亮屏态自动平滑滚动并带 14dp 渐隐边缘，进入息屏 / AOD 或展开全屏自动静止省电；
 * - **通知中心样式展开**：严格对照 HyperOS 4 通知中心实测规范（14dp 边距、24dp 圆角、8dp 间距、38dp 图标 + 63dp 正文对齐、
 *   15sp 标题/正文、右侧联系人头像与 145dp 大图预览、29dp 操作胶囊、单卡横滑消除与底部 51dp 硬件玻璃圆形清除钮）。
 */
/** 主岛两侧缩略图标命中标识。 */
private const val SIDE_NONE = 0
private const val SIDE_LEFT = -1
private const val SIDE_RIGHT = 1

/** 两侧缩略图标占圆底直径的比例，与主岛一致（50dp 胶囊里放 32dp 图标）。 */
private const val SIDE_ICON_SHARE = 0.64f

/** 图标圆角占边长的比例，与主岛一致（32dp 图标配 10dp 圆角）。 */
private const val SIDE_ICON_CORNER_SHARE = 0.3125f

/** SystemUI `NotificationStackScrollLayout.AnimationEvent.LENGTHS[GROUP_EXPANSION_CHANGED]`。 */
private const val GROUP_EXPAND_DURATION_MS = 360L

/** SystemUI `LENGTHS[REMOVE_SWIPED_OUT]`：划掉后剩余卡片补位时长。 */
private const val STACK_EVENT_DURATION_MS = 360L

/**
 * `com.miui.utils.animation.PhysicBasedInterpolator(damping = 0.99, response = 0.2)` 原式：
 * 以归一化时间直接代入弹簧解析解。
 */
private fun groupHandoffCurve(t: Float): Float {
    val damping = 0.99
    val response = 0.2
    val c = damping * 4.0 * Math.PI / response
    val k = Math.pow(2.0 * Math.PI / response, 2.0)
    val w = Math.sqrt(4.0 * k - c * c) / 2.0
    val r = -c / 2.0
    val c2 = -r / w
    val x = t.toDouble()
    val v = (Math.sin(w * x) * c2 - Math.cos(w * x)) * Math.exp(r * x) + 1.0
    return v.toFloat().coerceIn(0f, 1f)
}

internal class NowBarOverlayView(
    context: Context,
    private val onDismissCard: (String) -> Unit,
    private val onDismissAllNotifications: () -> Unit,
    private val onLayoutBoundsChanged: (avoidBottomPx: Float) -> Unit,
) : FrameLayout(context) {

    private val density = context.resources.displayMetrics.density
    private val miuiTokens = LockscreenCompat.resolveMaterialTokens(context)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val main = Handler(Looper.getMainLooper())
    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dateFormat = SimpleDateFormat("M月d日 EEEE", Locale.CHINA)

    private var config: LockscreenNowBar.Config = LockscreenNowBar.Config(
        enabled = false,
        media = LockscreenNowBar.DEFAULT_MEDIA,
        timerRecorder = LockscreenNowBar.DEFAULT_TIMER_RECORDER,
        liveIslands = LockscreenNowBar.DEFAULT_LIVE_ISLANDS,
        normalNotifications = LockscreenNowBar.DEFAULT_NORMAL_NOTIFICATIONS,
        hideTopIsland = LockscreenNowBar.DEFAULT_HIDE_TOP_ISLAND,
        privacyRedact = LockscreenNowBar.DEFAULT_PRIVACY_REDACT,
        material = LockscreenNowBar.DEFAULT_MATERIAL,
        alignShortcuts = LockscreenNowBar.DEFAULT_ALIGN_SHORTCUTS,
        widthPercent = LockscreenNowBar.DEFAULT_WIDTH_PERCENT,
        heightDp = LockscreenNowBar.DEFAULT_HEIGHT_DP,
        bottomOffsetDp = LockscreenNowBar.DEFAULT_BOTTOM_OFFSET_DP,
        cornerRadiusDp = LockscreenNowBar.DEFAULT_CORNER_RADIUS_DP,
        avoidNotifications = LockscreenNowBar.DEFAULT_AVOID_NOTIFICATIONS,
    )
    private var sensor: FingerSensor? = null
    private var shortcutMetrics: ShortcutMetrics? = null
    private var deviceLocked: Boolean = true
    private var cards: List<NowBarCard> = emptyList()
    private var activeIndex: Int = 0
    /** 主岛占用规则状态机（纯逻辑在 core，这里只负责计时与执行）。 */
    private val occupancy = LockscreenNowBar.IslandOccupancy()

    // ── 小米原生深浅色与 120Hz 全屏息屏连续状态 ────────────────────────────
    private var systemDarkMode: Boolean = true
    private var systemDarkProgress: Float = 1f
    private var toneAnimator: ValueAnimator? = null
    /** `0f` = 亮屏，`1f` = 全屏息屏 / AOD。 */
    private var dozeAmount: Float = 0f
    private var nativeBlendColor1: Int? = null
    private var nativeBlendMode1: Int? = null
    private var nativeBlendColor2: Int? = null
    private var nativeBlendMode2: Int? = null
    private var nativeGlassParams: FloatArray? = null
    private var blurHostConfiguredForMaterial: String? = null

    // ── 全屏通知中心状态与 120Hz MiuiX 物理弹簧组 ──────────────────────────
    private var fullscreenOpen: Boolean = false
    private val expandedGroupIds = HashSet<String>()
    private val fullscreenShells = ArrayList<MiuiCardShellView>()
    private val fullscreenCardItems = ArrayList<View>()
    private var fullscreenPulling: Boolean = false
    private var pullDownStartY: Float = 0f
    /** 全屏面板关闭手势方向：true = 上滑退出（列表已到底），false = 顶部下拉。 */
    private var fullscreenPullUp: Boolean = false

    private val expandSpring: MiuiSpring
    private val pillOffsetXSpring: MiuiSpring
    private val pillOffsetYSpring: MiuiSpring
    private val pillScaleSpring: MiuiSpring

    private var layoutSolved: LockscreenNowBarLayout? = null
    private val deferredRecompute = Runnable { recomputeLayout(forceRequest = true) }
    private val activeCardRect = RectF()
    private val stack1Rect = RectF()
    /** 拖动时叠卡往主卡下收拢的进度（0 静止 → 1 完全收拢）。 */
    private var deckLift = 0f
    /** 叠卡淡出进度（0 正常 → 1 完全隐去），横滑删除时用。 */
    private var deckFade = 0f
    private var deckLiftAnimator: ValueAnimator? = null
    private val stack2Rect = RectF()

    // ── 双层硬件模糊层级：blurHost(100dp容器模糊) -> 全屏幕层 / 底部胶囊 / 全屏通知中心 ─
    private val blurHost: FrameLayout
    private val fullscreenBackdropView: View
    private val stackCard2: MiuiCardShellView
    private val stackCard1: MiuiCardShellView
    private val cardShell: MiuiCardShellView

    // ── 底部直读胶囊内容行（含平滑跑马灯 + 媒体三键 + 可交互底部选区指示条） ─
    private val contentRow: LinearLayout
    private val iconHost: FrameLayout
    private val iconView: ImageView
    private val badgeDot: AccentGlyphView
    private val textCol: LinearLayout
    private val titleView: MarqueeTextView
    private val subtitleView: MarqueeTextView
    private val rightSlot: LinearLayout
    private val mediaControlsRow: LinearLayout
    private val mediaPrevBtn: MediaControlButtonView
    private val mediaPlayBtn: MediaControlButtonView
    private val mediaNextBtn: MediaControlButtonView
    private val rightValueText: TextView
    private val stackCountPill: TextView
    private val quickActionButton: QuickActionButtonView
    private val pillPageDots: PillPageDotsView

    // ── 主岛两侧活动缩略图标 ────────────────────────────────────────────
    private val leftSideIcon: SideIconBubble
    private val rightSideIcon: SideIconBubble
    /** 主岛是否为两侧图标让过位（变窄后隐藏「1/3」计数、收紧内边距）。 */
    private var pillNarrowed: Boolean = false

    // ── 全屏 HyperOS 4 通知中心面板（顶部时钟头 + 原生规范卡片流 + 底部 51dp 圆形清除钮） ─
    private val fullscreenSheet: FrameLayout
    private val fullscreenColumn: LinearLayout
    private val grabHandleView: View
    private val fullscreenHeaderRow: LinearLayout
    private val fullscreenClockText: TextView
    private val fullscreenDateText: TextView
    private val fullscreenCloseBtn: TextView
    private val fullscreenScrollView: ScrollView
    private val fullscreenListContainer: LinearLayout
    private val clearAllCircleShell: MiuiCardShellView
    private val clearAllCrossView: ClearCrossIconView

    // ── 手势与选区翻页追踪 ────────────────────────────────────────────────
    private var downRawX = 0f
    private var downRawY = 0f
    private var downLocalX = 0f
    private var downLocalY = 0f
    private var draggingAxis = 0 // 0=none, 1=horizontal, 2=vertical
    private var gestureStartedInCard = false
    private var gestureStartedInStackPeek = false
    private var scrubbingZoneActive = false
    private var longPressTriggered = false
    private var velocityTracker: VelocityTracker? = null
    /** 按下点中的两侧缩略图：`SIDE_NONE` / `SIDE_LEFT` / `SIDE_RIGHT`。 */
    private var gestureStartedInSideIcon: Int = SIDE_NONE
    private var sideIconPressCancelled: Boolean = false
    private var sideIconTargetId: String? = null
    /** 主岛右侧快捷按钮按压 / 600ms 长按进度状态。 */
    private var gestureStartedInQuickAction: Boolean = false
    private var quickActionPressed: Boolean = false
    private var quickActionTriggered: Boolean = false
    private var quickActionPressTarget: NowBarAction? = null
    private var quickActionPressCardId: String? = null
    /** 当前卡有快捷按钮（窄到放不下时仍为真，只是按钮隐藏）。 */
    private var quickActionBound: Boolean = false
    private var rightValueBaseTextPx: Float = 0f
    private var quickActionPressAnimator: ValueAnimator? = null

    private val autoReturnRunnable = Runnable {
        if (!isAttachedToWindow || visibility != View.VISIBLE || cards.isEmpty() || fullscreenOpen) return@Runnable
        val before = occupancy.activeId
        occupancy.onPeekTimeout(SystemClock.elapsedRealtime())
        if (occupancy.activeId != before) {
            val idx = occupancy.activeId?.let { id -> cards.indexOfFirst { it.id == id } }
                ?.takeIf { it >= 0 } ?: return@Runnable
            activeIndex = idx
            bindCurrentCard()
            recomputeLayout(forceRequest = true)
            cardShell.alpha = 1f
            pillOffsetXSpring.cancel()
            pillOffsetYSpring.cancel()
            pillOffsetXSpring.snapTo(0f, notifyEnd = false)
            pillOffsetYSpring.snapTo(0f, notifyEnd = false)
            pillScaleSpring.snapTo(1f, notifyEnd = false)
            animateDeckLiftToZero()
        }
        scheduleAutoReturn()
    }

    private val longPressExpandRunnable = Runnable {
        if (gestureStartedInCard && !scrubbingZoneActive && draggingAxis == 0 && !fullscreenOpen && dozeAmount <= 0.35f) {
            longPressTriggered = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            pillScaleSpring.animateTo(1f, MiuiSpring.PRESS_DAMPING, MiuiSpring.PRESS_RESPONSE)
            setFullscreenOpen(true, animate = true)
        }
    }

    private var mediaProgressUpdater: (() -> Unit)? = null
    private val mediaProgressTicker = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow || !fullscreenOpen) return
            val updater = mediaProgressUpdater ?: return
            updater.invoke()
            main.postDelayed(this, 1000L)
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow || visibility != View.VISIBLE || cards.isEmpty()) return
            val card = currentCard() ?: return
            if (card.chronometerBase > 0L) {
                val before = rightValueText.text.length
                updateChronometerText(card)
                // 位数变了（59:59 → 1:00:00）要重新排版，否则数字会被裁
                if (rightValueText.text.length != before) refreshPillContentMetrics(card)
                main.postDelayed(this, 1000L)
            }
        }
    }

    init {
        clipChildren = false
        clipToPadding = false
        visibility = View.GONE

        expandSpring = MiuiSpring(
            initialValue = 0f,
            valueThreshold = 0.001f,
            velocityThreshold = 0.015f,
            onUpdate = { applyExpandProgress(it) },
            onEnd = { v ->
                if (!fullscreenOpen && v <= 0.01f) {
                    clearFullscreenCards()
                    ensurePillRestored()
                    syncMarqueeState()
                }
            },
        )
        pillOffsetXSpring = MiuiSpring(
            initialValue = 0f,
            valueThreshold = 0.25f,
            velocityThreshold = 2f,
            onUpdate = { x ->
                if (expandSpring.value < 0.05f) {
                    cardShell.translationX = x
                    val w = max(1f, activeCardRect.width())
                    cardShell.rotation = if (cards.size > 1) (x / w) * 3.6f else 0f
                    syncDeckToCard()
                }
            },
        )
        pillOffsetYSpring = MiuiSpring(
            initialValue = 0f,
            valueThreshold = 0.25f,
            velocityThreshold = 2f,
            onUpdate = { y ->
                if (expandSpring.value < 0.05f) {
                    cardShell.translationY = y
                    syncDeckToCard()
                }
            },
        )
        pillScaleSpring = MiuiSpring(
            initialValue = 1f,
            valueThreshold = 0.001f,
            velocityThreshold = 0.01f,
            onUpdate = { s ->
                if (expandSpring.value < 0.05f) {
                    cardShell.scaleX = s
                    cardShell.scaleY = s
                    syncDeckToCard()
                }
            },
        )

        blurHost = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
        }
        addView(blurHost, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 0. 全屏展开磨砂背景幕层
        fullscreenBackdropView = View(context).apply {
            visibility = View.GONE
            setOnClickListener {
                if (fullscreenOpen) setFullscreenOpen(false, animate = true)
            }
        }
        blurHost.addView(fullscreenBackdropView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 1. 底部胶囊与多卡堆叠叠边
        stackCard2 = MiuiCardShellView(context, isStackPeek = true).apply {
            visibility = View.GONE
        }
        blurHost.addView(stackCard2, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        stackCard1 = MiuiCardShellView(context, isStackPeek = true).apply {
            visibility = View.GONE
        }
        blurHost.addView(stackCard1, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        cardShell = MiuiCardShellView(context, isStackPeek = false).apply {
            elevation = dp(8f)
        }
        blurHost.addView(cardShell, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        contentRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpInt(10f), dpInt(6f), dpInt(14f), dpInt(6f))
        }

        iconHost = FrameLayout(context)
        iconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(10f))
                }
            }
            clipToOutline = true
        }
        badgeDot = AccentGlyphView(context)
        iconHost.addView(iconView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        iconHost.addView(badgeDot, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        contentRow.addView(
            iconHost,
            LinearLayout.LayoutParams(dpInt(32f), dpInt(32f)).apply { marginEnd = dpInt(9f) },
        )

        textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleView = MarqueeTextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.8f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        subtitleView = MarqueeTextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        textCol.addView(titleView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        textCol.addView(
            subtitleView,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dpInt(2f)
            },
        )
        contentRow.addView(textCol, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        rightSlot = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        rightValueText = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            visibility = View.GONE
        }
        rightValueBaseTextPx = rightValueText.textSize

        mediaControlsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        mediaPrevBtn = MediaControlButtonView(context, NowBarIconKind.PREV, showCircleBg = false).apply {
            setOnClickListener { invokeMediaAction(NowBarIconKind.PREV) }
        }
        mediaPlayBtn = MediaControlButtonView(context, NowBarIconKind.PLAY, showCircleBg = true).apply {
            setOnClickListener { invokeMediaToggleAction() }
        }
        mediaNextBtn = MediaControlButtonView(context, NowBarIconKind.NEXT, showCircleBg = false).apply {
            setOnClickListener { invokeMediaAction(NowBarIconKind.NEXT) }
        }
        mediaControlsRow.addView(mediaPrevBtn, LinearLayout.LayoutParams(dpInt(26f), dpInt(28f)))
        mediaControlsRow.addView(
            mediaPlayBtn,
            LinearLayout.LayoutParams(dpInt(28f), dpInt(28f)).apply {
                marginStart = dpInt(2f)
                marginEnd = dpInt(2f)
            },
        )
        mediaControlsRow.addView(mediaNextBtn, LinearLayout.LayoutParams(dpInt(26f), dpInt(28f)))

        stackCountPill = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(dpInt(6f), dpInt(2f), dpInt(6f), dpInt(2f))
            visibility = View.GONE
            setOnClickListener {
                if (dozeAmount <= 0.65f && cards.size > 1) {
                    cycleCard(1, vertical = false)
                }
            }
        }
        quickActionButton = QuickActionButtonView(context).apply {
            visibility = View.GONE
        }
        rightSlot.addView(
            rightValueText,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT),
        )
        rightSlot.addView(
            mediaControlsRow,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT),
        )
        rightSlot.addView(
            stackCountPill,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dpInt(5f)
            },
        )
        rightSlot.addView(
            quickActionButton,
            LinearLayout.LayoutParams(dpInt(28f), dpInt(28f)).apply {
                marginStart = dpInt(4f)
            },
        )
        contentRow.addView(
            rightSlot,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dpInt(6f)
            },
        )
        cardShell.addView(contentRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        pillPageDots = PillPageDotsView(context).apply {
            visibility = View.GONE
        }
        cardShell.addView(
            pillPageDots,
            LayoutParams(LayoutParams.WRAP_CONTENT, dpInt(5f), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dpInt(2.5f)
            },
        )

        // 1.5 主岛两侧活动缩略图标（独立圆形，与主岛同一套材质）
        leftSideIcon = SideIconBubble(context)
        blurHost.addView(leftSideIcon, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        rightSideIcon = SideIconBubble(context)
        blurHost.addView(rightSideIcon, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        // 2. 全屏 HyperOS 4 通知中心面板（精确对齐 MiuiSystemUI 实测规范）
        val statusBarH = resolveSystemBarHeight("status_bar_height", dpInt(38f))
        val navBarH = resolveSystemBarHeight("navigation_bar_height", dpInt(24f))
        // notification_side_paddings = 14dp
        val sidePad = miuiTokens.sidePaddingPx.roundToInt().coerceIn(dpInt(12f), dpInt(16f))

        fullscreenSheet = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            visibility = View.GONE
            alpha = 0f
        }

        fullscreenColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(sidePad, statusBarH + dpInt(8f), sidePad, 0)
        }

        grabHandleView = View(context)
        fullscreenColumn.addView(
            grabHandleView,
            LinearLayout.LayoutParams(dpInt(36f), dpInt(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dpInt(14f)
            },
        )

        // 对照 HyperOS 通知中心顶部：左侧实时大时钟 + 日期，右侧轻量收起胶囊
        fullscreenHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(dpInt(4f), 0, dpInt(4f), dpInt(16f))
        }
        val headerClockCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        fullscreenClockText = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 38f)
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            includeFontPadding = false
            letterSpacing = -0.02f
        }
        fullscreenDateText = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
        }
        headerClockCol.addView(fullscreenClockText)
        headerClockCol.addView(
            fullscreenDateText,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dpInt(2f)
            },
        )
        fullscreenHeaderRow.addView(headerClockCol, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        fullscreenCloseBtn = TextView(context).apply {
            text = "收起"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            setPadding(dpInt(14f), dpInt(7f), dpInt(14f), dpInt(7f))
            setOnClickListener { setFullscreenOpen(false, animate = true) }
        }
        fullscreenHeaderRow.addView(
            fullscreenCloseBtn,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dpInt(4f)
            },
        )
        fullscreenColumn.addView(
            fullscreenHeaderRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )

        fullscreenListContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            // 为底部 51dp 圆形清除钮留足滚动安全余量
            setPadding(0, dpInt(2f), 0, navBarH + dpInt(92f))
            setOnClickListener {
                if (fullscreenOpen) setFullscreenOpen(false, animate = true)
            }
        }
        fullscreenScrollView = ScrollView(context).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_ALWAYS
            clipChildren = false
            clipToPadding = false
            addView(
                fullscreenListContainer,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
            )
        }
        fullscreenColumn.addView(
            fullscreenScrollView,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f),
        )
        fullscreenSheet.addView(
            fullscreenColumn,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        // 对照 HyperOS 4 通知中心底部居中圆形清除钮（notification_clear_all_size = 51dp, bottomMargin = 20dp）
        val clearBtnSize = dpInt(51f)
        clearAllCircleShell = MiuiCardShellView(context, isStackPeek = false).apply {
            setCornerRadius(clearBtnSize * 0.5f)
            elevation = dp(8f)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                onDismissAllNotifications()
                setFullscreenOpen(false, animate = true)
            }
        }
        clearAllCrossView = ClearCrossIconView(context)
        clearAllCircleShell.addView(
            clearAllCrossView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
        fullscreenSheet.addView(
            clearAllCircleShell,
            LayoutParams(clearBtnSize, clearBtnSize, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = navBarH + dpInt(20f)
            },
        )

        blurHost.addView(fullscreenSheet, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        applySurfaceAndForeground(fullSurfaceReset = true)
    }

    fun updateState(
        newConfig: LockscreenNowBar.Config,
        newSensor: FingerSensor?,
        newShortcuts: ShortcutMetrics?,
        locked: Boolean,
        newCards: List<NowBarCard>,
        focusCardId: String? = null,
    ) {
        val prevCardId = currentCard()?.id
        val wasVisible = visibility == View.VISIBLE && cards.isNotEmpty()
        val materialChanged = config.material != newConfig.material
        config = newConfig
        sensor = newSensor
        if (newShortcuts != null) shortcutMetrics = newShortcuts
        deviceLocked = locked
        cards = newCards

        if (!config.enabled || cards.isEmpty()) {
            closeFullscreenImmediate()
            main.removeCallbacks(autoReturnRunnable)
            resetQuickActionPress()
            occupancy.reset()
            main.removeCallbacks(ticker)
            stackCard1.visibility = View.GONE
            stackCard2.visibility = View.GONE
            hideSideIcons()
            pillNarrowed = false
            visibility = View.GONE
            syncMarqueeState()
            clearAllHardwareMaterials()
            onLayoutBoundsChanged(0f)
            return
        }

        val eventId = focusCardId?.takeIf { id -> cards.any { it.id == id } }
        val occCards = cards.map { LockscreenNowBar.OccupancyCard(it.id, it.activityLevel) }
        occupancy.update(occCards, eventId, SystemClock.elapsedRealtime())
        val nextId = occupancy.activeId
        val nextIndex = cards.indexOfFirst { it.id == nextId }.takeIf { it >= 0 } ?: 0
        val switchedByNewEvent = wasVisible && eventId != null &&
            cards[nextIndex].id == eventId && cards[nextIndex].id != prevCardId
        activeIndex = nextIndex
        scheduleAutoReturn()

        visibility = View.VISIBLE
        ensureBlurHostMaterial(force = !wasVisible || materialChanged)
        bindCurrentCard()
        if (fullscreenOpen) {
            rebuildFullscreenCards()
        } else if (!expandSpring.isRunning) {
            ensurePillRestored()
        }
        recomputeLayout(forceRequest = true)
        if (!wasVisible || materialChanged) {
            applySurfaceAndForeground(fullSurfaceReset = true)
        }
        syncMarqueeState()

        if (switchedByNewEvent && !fullscreenOpen && dozeAmount < 0.5f) {
            pillOffsetYSpring.snapTo(dp(12f), notifyEnd = false)
            pillScaleSpring.snapTo(0.95f, notifyEnd = false)
            pillOffsetYSpring.animateTo(0f, MiuiSpring.FLIP_DAMPING, MiuiSpring.FLIP_RESPONSE)
            pillScaleSpring.animateTo(1f, MiuiSpring.FLIP_DAMPING, MiuiSpring.FLIP_RESPONSE)
        }
    }

    fun updateShortcutMetrics(newShortcuts: ShortcutMetrics) {
        if (shortcutMetrics == newShortcuts) return
        shortcutMetrics = newShortcuts
        if (visibility == View.VISIBLE && cards.isNotEmpty()) {
            recomputeLayout(forceRequest = true)
        }
    }

    fun setSurfaceTone(isSystemDark: Boolean, doze: Float, animateTheme: Boolean = true) {
        val clampedDoze = doze.coerceIn(0f, 1f)
        val dozeChanged = abs(dozeAmount - clampedDoze) > 0.001f
        dozeAmount = clampedDoze
        nativeBlendColor1 = null
        nativeBlendMode1 = null
        nativeBlendColor2 = null
        nativeBlendMode2 = null
        nativeGlassParams = null

        if (clampedDoze > 0.25f) {
            closeFullscreenImmediate()
        }
        syncMarqueeState()

        if (systemDarkMode != isSystemDark) {
            systemDarkMode = isSystemDark
            val target = if (isSystemDark) 1f else 0f
            toneAnimator?.cancel()
            if (!animateTheme) {
                systemDarkProgress = target
                applySurfaceAndForeground(fullSurfaceReset = false)
            } else {
                toneAnimator = ValueAnimator.ofFloat(systemDarkProgress, target).apply {
                    duration = 260L
                    interpolator = DecelerateInterpolator()
                    addUpdateListener { anim ->
                        systemDarkProgress = anim.animatedValue as Float
                        applySurfaceAndForeground(fullSurfaceReset = false)
                    }
                    start()
                }
            }
            return
        }
        if (dozeChanged) {
            applySurfaceAndForeground(fullSurfaceReset = false)
        }
    }

    fun applyFullAodFrame(
        isSystemDark: Boolean,
        aodDepth: Float,
        color1: Int?,
        mode1: Int?,
        color2: Int?,
        mode2: Int?,
        glassParams: FloatArray?,
    ) {
        toneAnimator?.cancel()
        systemDarkMode = isSystemDark
        systemDarkProgress = if (isSystemDark) 1f else 0f
        dozeAmount = aodDepth.coerceIn(0f, 1f)
        nativeBlendColor1 = color1
        nativeBlendMode1 = mode1
        nativeBlendColor2 = color2
        nativeBlendMode2 = mode2
        nativeGlassParams = glassParams

        if (dozeAmount > 0.25f) {
            closeFullscreenImmediate()
        }
        syncMarqueeState()
        applySurfaceAndForeground(fullSurfaceReset = false)
    }

    fun closeFullscreenImmediate() {
        val hadFullscreen = fullscreenOpen ||
            expandSpring.value > 0.001f ||
            expandSpring.isRunning ||
            fullscreenSheet.visibility == View.VISIBLE ||
            fullscreenBackdropView.visibility == View.VISIBLE
        fullscreenOpen = false
        fullscreenPulling = false
        scrubbingZoneActive = false
        expandedGroupIds.clear()
        main.removeCallbacks(longPressExpandRunnable)
        pillPageDots.setScrubbing(false)
        expandSpring.cancel()
        pillOffsetXSpring.cancel()
        pillOffsetYSpring.cancel()
        pillScaleSpring.cancel()
        if (hadFullscreen) {
            expandSpring.snapTo(0f, notifyEnd = false)
            clearFullscreenCards()
            scheduleAutoReturn(minDelayMs = 600L)
        }
        ensurePillRestored()
        syncMarqueeState()
    }

    private fun ensurePillRestored() {
        fullscreenSheet.visibility = View.GONE
        fullscreenSheet.alpha = 0f
        fullscreenBackdropView.visibility = View.GONE
        LockscreenCompat.updateFullscreenBlurBackdrop(fullscreenBackdropView, false, 1f, 0f)

        cardShell.visibility = View.VISIBLE
        cardShell.alpha = 1f
        cardShell.translationX = 0f
        cardShell.translationY = 0f
        cardShell.rotation = 0f
        cardShell.scaleX = 1f
        cardShell.scaleY = 1f
        cancelDeckLift()
        deckLift = 0f
        deckFade = 0f

        if (cards.size > 1) {
            stackCard1.visibility = View.VISIBLE
            stackCard1.alpha = lerp(0.84f, 0.52f, dozeAmount)
            resetDeckTransform(stackCard1)
        } else {
            stackCard1.visibility = View.GONE
        }
        if (cards.size >= 3) {
            stackCard2.visibility = View.VISIBLE
            stackCard2.alpha = lerp(0.56f, 0.30f, dozeAmount)
            resetDeckTransform(stackCard2)
        } else {
            stackCard2.visibility = View.GONE
        }
        restoreSideIconsVisual()
    }

    private fun syncMarqueeState() {
        val active = isAttachedToWindow &&
            visibility == View.VISIBLE &&
            cards.isNotEmpty() &&
            !fullscreenOpen &&
            dozeAmount <= 0.25f
        titleView.marqueeActive = active
        subtitleView.marqueeActive = active
    }

    fun containsRawPoint(rawX: Float, rawY: Float): Boolean {
        if (visibility != View.VISIBLE || cards.isEmpty()) return false
        if (fullscreenOpen || expandSpring.value > 0.05f) return true
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val localX = rawX - loc[0]
        val localY = rawY - loc[1]
        if (isInsideRect(activeCardRect, localX, localY, dp(6f))) return true
        if (isInStackPeek(localX, localY)) return true
        if (sideIconHitAt(localX, localY) != SIDE_NONE) return true
        return false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncMarqueeState()
    }

    /**
     * 屏幕尺寸第一次确定（或变了）时先求解，再测量子视图。
     *
     * 等到 [onSizeChanged] 才求解就晚了：那时子视图已按「内容多宽就多宽」测量过，新的位置会生效、
     * 新的宽度却不会，主岛被文字撑出屏幕，直到下次换文字才恢复。
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY &&
            MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY
        ) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            val h = MeasureSpec.getSize(heightMeasureSpec)
            if (w > 0 && h > 0 && !isSolvedFor(w, h)) solveLayout(w.toFloat(), h.toFloat())
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0 && !isSolvedFor(w, h)) {
            recomputeLayout(forceRequest = true)
        }
    }

    private fun isSolvedFor(w: Int, h: Int): Boolean =
        layoutSolved?.let { it.screenWidthPx == w.toFloat() && it.screenHeightPx == h.toFloat() } == true

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        expandSpring.cancel()
        pillOffsetXSpring.cancel()
        pillOffsetYSpring.cancel()
        pillScaleSpring.cancel()
        toneAnimator?.cancel()
        recycleVelocityTracker()
        main.removeCallbacks(ticker)
        main.removeCallbacks(mediaProgressTicker)
        mediaProgressUpdater = null
        main.removeCallbacks(longPressExpandRunnable)
        main.removeCallbacks(autoReturnRunnable)
        main.removeCallbacks(deferredRecompute)
        resetQuickActionPress()
        leftSideIcon.cancelSwapAnimator()
        rightSideIcon.cancelSwapAnimator()
        gestureStartedInSideIcon = SIDE_NONE
        titleView.marqueeActive = false
        subtitleView.marqueeActive = false
        clearAllHardwareMaterials()
    }

    // ── 手势：选区翻页（底部圆点滑选 + 左右选区点按）+ 弹性切卡 + 全屏下拉关闭 ─

    private fun isInBottomScrubZone(localX: Float, localY: Float): Boolean {
        if (cards.size <= 1 || activeCardRect.isEmpty) return false
        return localX >= activeCardRect.left &&
            localX <= activeCardRect.right &&
            localY >= activeCardRect.bottom - dp(9f) &&
            localY <= activeCardRect.bottom + dp(10f)
    }

    /** 叠边露出区：只算胶囊上沿以上，向上放宽到 18dp，避免 5.5dp 露边几乎点不中。 */
    private fun isInStackPeek(localX: Float, localY: Float): Boolean {
        if (cards.size <= 1 || stack1Rect.isEmpty || activeCardRect.isEmpty) return false
        val top = (if (cards.size >= 3 && !stack2Rect.isEmpty) stack2Rect.top else stack1Rect.top) - dp(12f)
        return localX >= stack1Rect.left - dp(6f) &&
            localX <= stack1Rect.right + dp(6f) &&
            localY >= top &&
            localY < activeCardRect.top
    }

    private fun scrubToLocalX(localX: Float) {
        if (cards.size <= 1 || activeCardRect.isEmpty) return
        val pad = dp(18f)
        val usableW = (activeCardRect.width() - pad * 2f).coerceAtLeast(1f)
        val ratio = ((localX - (activeCardRect.left + pad)) / usableW).coerceIn(0f, 0.9999f)
        val targetIdx = (ratio * cards.size).toInt().coerceIn(0, cards.lastIndex)
        if (targetIdx != activeIndex) {
            val delta = if (targetIdx > activeIndex) 1 else -1
            occupancy.onManualSelect(cards[targetIdx].id)
            activeIndex = targetIdx
            scheduleAutoReturn()
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            bindCurrentCard()
            recomputeLayout(forceRequest = true)
            pillOffsetXSpring.snapTo(if (delta > 0) dp(14f) else -dp(14f), notifyEnd = false)
            pillOffsetXSpring.animateTo(0f, MiuiSpring.FLIP_DAMPING, MiuiSpring.FLIP_RESPONSE)
            pillScaleSpring.snapTo(0.975f, notifyEnd = false)
            pillScaleSpring.animateTo(1f, MiuiSpring.PRESS_DAMPING, MiuiSpring.PRESS_RESPONSE)
        }
    }

    /** 露出期间用户碰了主岛：取消自动返回并停在当前卡。 */
    private fun notifyIslandUserInteraction() {
        if (!occupancy.isPeeking) return
        occupancy.onUserInteract()
        main.removeCallbacks(autoReturnRunnable)
    }

    /** 按状态机当前截止时刻安排主线程 Handler 自动返回；全屏展开时不安排。 */
    private fun scheduleAutoReturn(minDelayMs: Long = 0L) {
        main.removeCallbacks(autoReturnRunnable)
        if (fullscreenOpen) return
        val deadline = occupancy.returnDeadlineMs ?: return
        val delay = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(minDelayMs)
        main.postDelayed(autoReturnRunnable, delay)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (visibility != View.VISIBLE || cards.isEmpty() || dozeAmount > 0.65f) return false
        if (fullscreenOpen || expandSpring.value > 0.1f) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    pullDownStartY = ev.rawY
                    fullscreenPulling = false
                    fullscreenPullUp = false
                    obtainVelocityTracker(ev)
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(ev)
                    val dy = ev.rawY - downRawY
                    val dx = ev.rawX - downRawX
                    if (dy > touchSlop && dy > abs(dx) * 1.2f && fullscreenScrollView.scrollY <= 0) {
                        fullscreenPulling = true
                        fullscreenPullUp = false
                        pullDownStartY = ev.rawY
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                    if (-dy > touchSlop && -dy > abs(dx) * 1.2f && !fullscreenScrollView.canScrollVertically(1)) {
                        fullscreenPulling = true
                        fullscreenPullUp = true
                        pullDownStartY = ev.rawY
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    recycleVelocityTracker()
                }
            }
            return false
        }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                downLocalX = ev.x
                downLocalY = ev.y
                draggingAxis = 0
                scrubbingZoneActive = false
                longPressTriggered = false
                main.removeCallbacks(longPressExpandRunnable)
                gestureStartedInSideIcon = sideIconHitAt(ev.x, ev.y)
                sideIconPressCancelled = false
                gestureStartedInQuickAction = false
                if (gestureStartedInSideIcon != SIDE_NONE) {
                    gestureStartedInCard = false
                    gestureStartedInStackPeek = false
                    notifyIslandUserInteraction()
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return false
                }
                // 拦下来交给 onTouchEvent 的 DOWN 统一开始按压（拦截后同一个 DOWN 会再派给它）
                if (quickActionHitAt(ev.x, ev.y)) return true
                gestureStartedInCard = isInsideRect(activeCardRect, ev.x, ev.y, dp(6f))
                gestureStartedInStackPeek = !gestureStartedInCard && isInStackPeek(ev.x, ev.y)
                if (gestureStartedInCard || gestureStartedInStackPeek) {
                    notifyIslandUserInteraction()
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (gestureStartedInCard) {
                    obtainVelocityTracker(ev)
                    if (isInBottomScrubZone(ev.x, ev.y)) {
                        scrubbingZoneActive = true
                        pillPageDots.setScrubbing(true)
                        parent?.requestDisallowInterceptTouchEvent(true)
                        scrubToLocalX(ev.x)
                        return true
                    }
                    pillScaleSpring.animateTo(0.965f, MiuiSpring.PRESS_DAMPING, MiuiSpring.PRESS_RESPONSE)
                    main.postDelayed(longPressExpandRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (gestureStartedInSideIcon != SIDE_NONE) {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        sideIconPressCancelled = true
                        sideIconBubble(gestureStartedInSideIcon)?.let {
                            it.scaleX = 1f
                            it.scaleY = 1f
                        }
                    }
                    return false
                }
                if (!gestureStartedInCard) return false
                velocityTracker?.addMovement(ev)
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                    main.removeCallbacks(longPressExpandRunnable)
                    draggingAxis = if (abs(dx) > abs(dy) * 1.15f) 1 else 2
                    if (draggingAxis == 1 || (draggingAxis == 2 && (dy < 0f || cards.size > 1))) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                main.removeCallbacks(longPressExpandRunnable)
                if (gestureStartedInCard) {
                    pillScaleSpring.animateTo(1f, MiuiSpring.PRESS_DAMPING, MiuiSpring.PRESS_RESPONSE)
                }
                recycleVelocityTracker()
            }
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (visibility != View.VISIBLE || cards.isEmpty() || dozeAmount > 0.65f) return false

        // 全屏通知中心顶部下拉关闭
        if (fullscreenOpen || expandSpring.value > 0.1f) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pullDownStartY = ev.rawY
                    obtainVelocityTracker(ev)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(ev)
                    if (fullscreenPulling) {
                        val dy = pullDistance(ev.rawY)
                        val span = max(dp(260f), height * 0.42f)
                        val liveP = (1f - dy / span).coerceIn(0.12f, 1f)
                        expandSpring.snapTo(liveP, notifyEnd = false)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    velocityTracker?.computeCurrentVelocity(1000)
                    val vy = velocityTracker?.yVelocity ?: 0f
                    recycleVelocityTracker()
                    val dy = pullDistance(ev.rawY)
                    // 速度换算到关闭方向（上滑退出时向上为正）
                    val closeVel = if (fullscreenPullUp) -vy else vy
                    val shouldClose = ev.actionMasked != MotionEvent.ACTION_CANCEL &&
                        fullscreenPulling &&
                        (dy > dp(88f) || closeVel > 750f)
                    fullscreenPulling = false
                    fullscreenPullUp = false
                    if (shouldClose) {
                        val span = max(dp(260f), height * 0.42f)
                        setFullscreenOpen(false, animate = true, initialVelocity = -(closeVel / span).coerceIn(0f, 6f))
                    } else if (fullscreenOpen) {
                        expandSpring.animateTo(1f, MiuiSpring.OPEN_DAMPING, MiuiSpring.OPEN_RESPONSE)
                    }
                    return true
                }
            }
            return true
        }

        // 底部指示条选区滑选模式
        if (scrubbingZoneActive) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    scrubToLocalX(ev.x)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    scrubbingZoneActive = false
                    pillPageDots.setScrubbing(false)
                    gestureStartedInCard = false
                    draggingAxis = 0
                    parent?.requestDisallowInterceptTouchEvent(false)
                    recycleVelocityTracker()
                    return true
                }
            }
            return true
        }

        // 底部胶囊直读态手势
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                downLocalX = ev.x
                downLocalY = ev.y
                draggingAxis = 0
                longPressTriggered = false
                main.removeCallbacks(longPressExpandRunnable)
                gestureStartedInSideIcon = sideIconHitAt(ev.x, ev.y)
                sideIconPressCancelled = false
                gestureStartedInQuickAction = false
                if (gestureStartedInSideIcon != SIDE_NONE) {
                    gestureStartedInCard = false
                    gestureStartedInStackPeek = false
                    notifyIslandUserInteraction()
                    val sel = LockscreenNowBar.selectSideIcons(cards.map { it.kind }, activeIndex)
                    val targetIdx = if (gestureStartedInSideIcon == SIDE_LEFT) sel.leftIndex else sel.rightIndex
                    sideIconTargetId = targetIdx?.let { cards.getOrNull(it)?.id }
                    sideIconBubble(gestureStartedInSideIcon)?.let {
                        it.cancelSwapAnimator()
                        it.alpha = 1f
                        it.scaleX = 0.94f
                        it.scaleY = 0.94f
                    }
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                if (quickActionHitAt(ev.x, ev.y)) {
                    gestureStartedInCard = true
                    gestureStartedInStackPeek = false
                    gestureStartedInQuickAction = true
                    notifyIslandUserInteraction()
                    obtainVelocityTracker(ev)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    beginQuickActionPress()
                    return true
                }
                gestureStartedInCard = isInsideRect(activeCardRect, ev.x, ev.y, dp(6f))
                gestureStartedInStackPeek = !gestureStartedInCard && isInStackPeek(ev.x, ev.y)
                if (gestureStartedInCard || gestureStartedInStackPeek) {
                    notifyIslandUserInteraction()
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (gestureStartedInCard) {
                    obtainVelocityTracker(ev)
                    if (isInBottomScrubZone(ev.x, ev.y)) {
                        scrubbingZoneActive = true
                        pillPageDots.setScrubbing(true)
                        parent?.requestDisallowInterceptTouchEvent(true)
                        scrubToLocalX(ev.x)
                        return true
                    }
                    pillScaleSpring.animateTo(0.965f, MiuiSpring.PRESS_DAMPING, MiuiSpring.PRESS_RESPONSE)
                    main.postDelayed(longPressExpandRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                }
                return gestureStartedInCard || gestureStartedInStackPeek
            }
            MotionEvent.ACTION_MOVE -> {
                if (gestureStartedInSideIcon != SIDE_NONE) {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        sideIconPressCancelled = true
                        sideIconBubble(gestureStartedInSideIcon)?.let {
                            it.scaleX = 1f
                            it.scaleY = 1f
                        }
                    }
                    return true
                }
                if (gestureStartedInQuickAction) {
                    if (quickActionTriggered) return true
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (draggingAxis == 0 && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        // 从按钮上开始横划 / 上滑：取消按钮，改由主岛手势接管
                        resetQuickActionPress()
                        gestureStartedInQuickAction = false
                        main.removeCallbacks(longPressExpandRunnable)
                        draggingAxis = if (abs(dx) > abs(dy) * 1.15f) 1 else 2
                        parent?.requestDisallowInterceptTouchEvent(true)
                    } else {
                        if (quickActionPressed && !isInsideQuickButton(ev.x, ev.y, 0f)) {
                            resetQuickActionPress()
                        }
                        return true
                    }
                }
                if (!gestureStartedInCard) return gestureStartedInStackPeek
                velocityTracker?.addMovement(ev)
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (draggingAxis == 0 && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                    main.removeCallbacks(longPressExpandRunnable)
                    draggingAxis = if (abs(dx) > abs(dy) * 1.15f) 1 else 2
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (draggingAxis == 1) {
                    pillOffsetXSpring.snapTo(dx * 0.72f, notifyEnd = false)
                    val frac = (abs(dx) / max(1f, activeCardRect.width() * 0.65f)).coerceIn(0f, 1f)
                    cardShell.alpha = 1f - frac * 0.35f
                    if (cards.size > 1) updateStackDeckDragProgress(frac, fadeDeck = true)
                } else if (draggingAxis == 2) {
                    val ty = (dy * 0.34f).coerceIn(-dp(28f), dp(28f))
                    pillOffsetYSpring.snapTo(ty, notifyEnd = false)
                    if (cards.size > 1) {
                        val frac = (abs(dy) / dp(40f)).coerceIn(0f, 1f)
                        updateStackDeckDragProgress(frac)
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                main.removeCallbacks(longPressExpandRunnable)
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                val cancelled = ev.actionMasked == MotionEvent.ACTION_CANCEL
                parent?.requestDisallowInterceptTouchEvent(false)
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.xVelocity ?: 0f
                val vy = velocityTracker?.yVelocity ?: 0f
                recycleVelocityTracker()

                if (gestureStartedInSideIcon != SIDE_NONE) {
                    val side = gestureStartedInSideIcon
                    sideIconBubble(side)?.let {
                        it.scaleX = 1f
                        it.scaleY = 1f
                    }
                    val isTap = !cancelled && !sideIconPressCancelled &&
                        abs(dx) <= touchSlop && abs(dy) <= touchSlop &&
                        sideIconHitAt(ev.x, ev.y) == side
                    // 只按 id 找：按住期间那张卡没了就当没点，不能按旧下标切到别的卡
                    val target = sideIconTargetId?.let { id -> cards.indexOfFirst { it.id == id } }?.takeIf { it >= 0 }
                    gestureStartedInSideIcon = SIDE_NONE
                    sideIconPressCancelled = false
                    sideIconTargetId = null
                    draggingAxis = 0
                    gestureStartedInCard = false
                    gestureStartedInStackPeek = false
                    if (isTap && target != null) switchToSideIcon(side, target)
                    return true
                }

                if (gestureStartedInQuickAction) {
                    val wasPressed = quickActionPressed
                    gestureStartedInQuickAction = false
                    gestureStartedInCard = false
                    gestureStartedInStackPeek = false
                    draggingAxis = 0
                    if (wasPressed) finishQuickActionPress(cancel = cancelled) else resetQuickActionPress()
                    pillScaleSpring.animateTo(1f, MiuiSpring.PRESS_DAMPING, MiuiSpring.PRESS_RESPONSE)
                    return true
                }

                pillScaleSpring.animateTo(1f, MiuiSpring.PRESS_DAMPING, MiuiSpring.PRESS_RESPONSE)

                if (longPressTriggered) {
                    longPressTriggered = false
                    gestureStartedInCard = false
                    gestureStartedInStackPeek = false
                    draggingAxis = 0
                    return true
                }

                if (gestureStartedInStackPeek) {
                    if (!cancelled && abs(dx) <= touchSlop * 2f && abs(dy) <= touchSlop * 2f && cards.size > 1) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        cycleCard(1, vertical = true)
                    }
                    gestureStartedInStackPeek = false
                    draggingAxis = 0
                    return true
                }
                if (!gestureStartedInCard) return false

                if (!cancelled && draggingAxis == 0 && abs(dx) <= touchSlop && abs(dy) <= touchSlop) {
                    val card = currentCard()
                    if (card?.kind == LockscreenNowBar.CardKind.MEDIA) {
                        // 多卡时点媒体卡左区展开全屏通知中心（含媒体大卡+所有分组通知）；单张媒体卡直接解锁开播放器
                        if (cards.size > 1) {
                            setFullscreenOpen(true, animate = true)
                        } else {
                            card.onContentTap?.invoke()
                        }
                    } else if (cards.size > 1 && !activeCardRect.isEmpty && !hasVisibleSideIcons()) {
                        // 非媒体多卡选区点按：左 24% 选区上一卡 / 右 24% 选区下一卡 / 中间 52% 展开全屏通知中心
                        // （有侧边缩略图可见时左右隐藏切卡区停用，整个主岛点按 = 展开）
                        val relX = ((downLocalX - activeCardRect.left) / max(1f, activeCardRect.width())).coerceIn(0f, 1f)
                        when {
                            relX < 0.24f -> {
                                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                cycleCard(-1, vertical = false)
                            }
                            relX > 0.76f -> {
                                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                cycleCard(1, vertical = false)
                            }
                            else -> setFullscreenOpen(true, animate = true)
                        }
                    } else {
                        setFullscreenOpen(true, animate = true)
                    }
                } else if (!cancelled && draggingAxis == 1 &&
                    (abs(dx) > activeCardRect.width() * 0.28f || (abs(vx) > 900f && abs(dx) > dp(16f)))
                ) {
                    // 左右滑出 = 删除当前卡（与通知中心一致）
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    flyOutAndDismissCurrent(if (dx != 0f) dx else vx)
                } else if (!cancelled && draggingAxis == 2 && cards.size > 1 && (abs(dy) > dp(20f) || abs(vy) > 380f)) {
                    // 上下对称翻页（上滑下一卡 / 下滑上一卡）
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    cycleCard(if (dy < 0f) 1 else -1, vertical = true)
                } else if (!cancelled && draggingAxis == 2 && cards.size == 1 && (dy < -dp(24f) || vy < -450f)) {
                    // 单卡上滑展开全屏通知中心
                    springResetPill(0f, 0f)
                    val openVel = (-vy / max(dp(260f), height * 0.42f)).coerceIn(0f, 5f)
                    setFullscreenOpen(true, animate = true, initialVelocity = openVel)
                } else {
                    springResetPill(vx, vy)
                }
                gestureStartedInCard = false
                gestureStartedInStackPeek = false
                draggingAxis = 0
                return true
            }
        }
        return false
    }

    /** 全屏关闭手势的有效位移（只计关闭方向）。 */
    private fun pullDistance(rawY: Float): Float =
        if (fullscreenPullUp) (pullDownStartY - rawY).coerceAtLeast(0f) else (rawY - pullDownStartY).coerceAtLeast(0f)

    private fun obtainVelocityTracker(ev: MotionEvent) {
        velocityTracker?.recycle()
        velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private fun updateStackDeckDragProgress(frac: Float, fadeDeck: Boolean = false) {
        if (cards.size <= 1) return
        cancelDeckLift()
        deckLift = frac.coerceIn(0f, 1f)
        deckFade = if (fadeDeck) deckLift else 0f
        syncDeckToCard()
    }

    private fun deckBaseAlpha(second: Boolean): Float =
        if (second) lerp(0.56f, 0.30f, dozeAmount) else lerp(0.84f, 0.52f, dozeAmount)

    /**
     * 横滑删除：只有当前卡飞出，叠卡同步淡出（不露出空白叠卡）；
     * 数据更新后新卡从叠卡位置弹入。
     */
    private fun flyOutAndDismissCurrent(direction: Float) {
        val card = currentCard() ?: return
        pillOffsetXSpring.cancel()
        pillOffsetYSpring.cancel()
        cancelDeckLift()
        val target = (if (direction >= 0f) 1f else -1f) * (width.coerceAtLeast(1) * 0.9f)
        val startX = cardShell.translationX
        val startAlpha = cardShell.alpha
        val startFade = deckFade
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 170L
            interpolator = PathInterpolator(0.3f, 0f, 0.8f, 0.15f)
            addUpdateListener {
                val k = it.animatedValue as Float
                cardShell.translationX = lerp(startX, target, k)
                cardShell.rotation = (cardShell.translationX / max(1f, activeCardRect.width())) * 3.6f
                cardShell.alpha = lerp(startAlpha, 0f, k)
                deckFade = lerp(startFade, 1f, k)
                syncDeckToCard(followCard = false)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    deckLift = 0f
                    deckFade = 0f
                    onDismissCard(card.id)
                    if (cards.isEmpty() || visibility != View.VISIBLE) return
                    // 新卡从叠卡位置弹入
                    ensurePillRestored()
                    cardShell.alpha = 0f
                    cardShell.animate().alpha(1f).setDuration(160L).start()
                    pillOffsetYSpring.snapTo(-dp(6f), notifyEnd = false)
                    pillOffsetYSpring.animateTo(0f, MiuiSpring.FLIP_DAMPING, MiuiSpring.FLIP_RESPONSE)
                    pillScaleSpring.snapTo(0.94f, notifyEnd = false)
                    pillScaleSpring.animateTo(1f, MiuiSpring.FLIP_DAMPING, MiuiSpring.FLIP_RESPONSE)
                }
            })
            start()
        }
    }

    /**
     * 叠卡与主卡是一个整体：平移、旋转、按压缩放全部跟随主卡，
     * 只额外叠加拖动时「往主卡下收」的 deckLift 位移。
     * 枢轴在 [recomputeLayout] 里对准主卡中心，旋转/缩放才是刚体效果。
     */
    private fun syncDeckToCard(followCard: Boolean = true) {
        if (cards.size <= 1 || expandSpring.value >= 0.05f) return
        val tx = if (followCard) cardShell.translationX else stackCard1.translationX
        val ty = if (followCard) cardShell.translationY else 0f
        val rot = if (followCard) cardShell.rotation else stackCard1.rotation
        val sc = if (followCard) cardShell.scaleX else 1f
        val keep = (1f - deckFade).coerceIn(0f, 1f)
        stackCard1.translationX = tx
        stackCard1.translationY = ty + dp(5f) * deckLift
        stackCard1.rotation = rot
        stackCard1.scaleX = sc
        stackCard1.scaleY = sc
        stackCard1.alpha = deckBaseAlpha(second = false) * keep
        if (cards.size >= 3) {
            stackCard2.translationX = tx
            stackCard2.translationY = ty + dp(9f) * deckLift
            stackCard2.rotation = rot
            stackCard2.scaleX = sc
            stackCard2.scaleY = sc
            stackCard2.alpha = deckBaseAlpha(second = true) * keep
        }
    }

    private fun animateDeckLiftToZero() {
        cancelDeckLift()
        if (deckLift <= 0f && deckFade <= 0f) {
            syncDeckToCard()
            return
        }
        val startLift = deckLift
        val startFade = deckFade
        deckLiftAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 180L
            addUpdateListener {
                val k = it.animatedValue as Float
                deckLift = startLift * k
                deckFade = startFade * k
                syncDeckToCard()
            }
            start()
        }
    }

    private fun cancelDeckLift() {
        deckLiftAnimator?.cancel()
        deckLiftAnimator = null
    }

    private fun resetDeckTransform(v: View) {
        v.translationX = 0f
        v.translationY = 0f
        v.rotation = 0f
        v.scaleX = 1f
        v.scaleY = 1f
    }

    private fun springResetPill(vx: Float, vy: Float) {
        cardShell.alpha = 1f
        pillOffsetXSpring.animateTo(0f, MiuiSpring.FLIP_DAMPING, MiuiSpring.FLIP_RESPONSE, initialVelocity = vx * 0.25f)
        pillOffsetYSpring.animateTo(0f, MiuiSpring.FLIP_DAMPING, MiuiSpring.FLIP_RESPONSE, initialVelocity = vy * 0.25f)
        if (cards.size > 1) animateDeckLiftToZero()
    }

    private fun cycleCard(delta: Int, vertical: Boolean) {
        if (cards.size <= 1) return
        val next = (activeIndex + delta + cards.size) % cards.size
        occupancy.onManualSelect(cards[next].id)
        activeIndex = next
        scheduleAutoReturn()
        bindCurrentCard()
        recomputeLayout(forceRequest = true)
        cardShell.alpha = 1f
        if (!vertical) {
            pillOffsetXSpring.snapTo(if (delta > 0) dp(34f) else -dp(34f), notifyEnd = false)
            pillOffsetXSpring.animateTo(0f, MiuiSpring.FLIP_DAMPING, MiuiSpring.FLIP_RESPONSE)
            pillOffsetYSpring.snapTo(0f, notifyEnd = false)
        } else {
            pillOffsetYSpring.snapTo(if (delta > 0) dp(18f) else -dp(18f), notifyEnd = false)
            pillOffsetYSpring.animateTo(0f, MiuiSpring.FLIP_DAMPING, MiuiSpring.FLIP_RESPONSE)
            pillOffsetXSpring.snapTo(0f, notifyEnd = false)
        }
        pillScaleSpring.snapTo(0.95f, notifyEnd = false)
        pillScaleSpring.animateTo(1f, MiuiSpring.FLIP_DAMPING, MiuiSpring.FLIP_RESPONSE)
        animateDeckLiftToZero()
    }

    // ── 全屏 HyperOS 4 通知中心展开/收起物理弹簧驱动 ───────────────────────

    private fun setFullscreenOpen(open: Boolean, animate: Boolean, initialVelocity: Float? = null) {
        val targetOpen = open && cards.isNotEmpty() && dozeAmount <= 0.35f
        if (targetOpen) notifyIslandUserInteraction()
        fullscreenOpen = targetOpen
        syncMarqueeState()
        if (targetOpen) {
            rebuildFullscreenCards()
            fullscreenBackdropView.visibility = View.VISIBLE
            fullscreenSheet.visibility = View.VISIBLE
            fullscreenScrollView.scrollTo(0, 0)
            recomputeLayout(forceRequest = true)
        }
        // 展开期间来的普通通知没有安排返回：收起动画走完后补上
        if (!targetOpen) scheduleAutoReturn(minDelayMs = 600L)
        val targetVal = if (targetOpen) 1f else 0f
        if (!animate) {
            expandSpring.snapTo(targetVal, notifyEnd = true)
            if (!targetOpen) {
                clearFullscreenCards()
                ensurePillRestored()
            }
            return
        }
        if (targetOpen) {
            expandSpring.animateTo(
                newTarget = 1f,
                damping = MiuiSpring.OPEN_DAMPING,
                response = MiuiSpring.OPEN_RESPONSE,
                initialVelocity = initialVelocity,
            )
        } else {
            expandSpring.animateTo(
                newTarget = 0f,
                damping = MiuiSpring.CLOSE_DAMPING,
                response = MiuiSpring.CLOSE_RESPONSE,
                initialVelocity = initialVelocity,
            )
        }
    }

    private fun applyExpandProgress(rawProgress: Float) {
        val p = rawProgress.coerceIn(0f, 1.12f)
        val clamped = p.coerceIn(0f, 1f)
        val effDark = (systemDarkProgress + (1f - systemDarkProgress) * dozeAmount).coerceIn(0f, 1f)

        if (clamped > 0.01f) {
            if (fullscreenBackdropView.visibility != View.VISIBLE) {
                fullscreenBackdropView.visibility = View.VISIBLE
            }
            LockscreenCompat.updateFullscreenBlurBackdrop(
                backdrop = fullscreenBackdropView,
                enabled = true,
                effDark = effDark,
                progress = clamped,
            )
        } else {
            LockscreenCompat.updateFullscreenBlurBackdrop(fullscreenBackdropView, false, effDark, 0f)
            fullscreenBackdropView.visibility = View.GONE
        }

        val pillAlpha = (1f - clamped * 2.1f).coerceIn(0f, 1f)
        val pillVisible = pillAlpha > 0.02f
        cardShell.visibility = if (pillVisible) View.VISIBLE else View.INVISIBLE
        cardShell.alpha = pillAlpha
        cardShell.translationY = -dp(26f) * clamped
        val pillScale = 1f + 0.06f * clamped
        cardShell.scaleX = pillScale
        cardShell.scaleY = pillScale

        if (cards.size > 1) {
            stackCard1.visibility = if (pillVisible) View.VISIBLE else View.INVISIBLE
            stackCard1.alpha = lerp(0.84f, 0.52f, dozeAmount) * pillAlpha
            stackCard1.translationY = -dp(18f) * clamped
        }
        if (cards.size >= 3) {
            stackCard2.visibility = if (pillVisible) View.VISIBLE else View.INVISIBLE
            stackCard2.alpha = lerp(0.56f, 0.30f, dozeAmount) * pillAlpha
            stackCard2.translationY = -dp(12f) * clamped
        }
        for (bubble in arrayOf(leftSideIcon, rightSideIcon)) {
            if (!bubble.hasSlot) continue
            bubble.visibility = if (pillVisible) View.VISIBLE else View.INVISIBLE
            bubble.alpha = pillAlpha
            bubble.translationY = -dp(26f) * clamped
        }

        if (clamped > 0.01f) {
            if (fullscreenSheet.visibility != View.VISIBLE) {
                fullscreenSheet.visibility = View.VISIBLE
            }
            fullscreenSheet.alpha = (clamped * 1.35f).coerceIn(0f, 1f)
            fullscreenHeaderRow.translationY = dp(24f) * (1f - p)
            grabHandleView.alpha = clamped

            if (clearAllCircleShell.visibility == View.VISIBLE) {
                val clearScale = 0.80f + 0.20f * p
                clearAllCircleShell.scaleX = clearScale
                clearAllCircleShell.scaleY = clearScale
                clearAllCircleShell.translationY = dp(26f) * (1f - p)
            }

            for (i in fullscreenCardItems.indices) {
                val item = fullscreenCardItems[i]
                val delay = min(i * 0.05f, 0.25f)
                val localRaw = ((p - delay) / (1f - delay)).coerceIn(0f, 1.12f)
                item.alpha = localRaw.coerceIn(0f, 1f)
                item.translationY = dp(44f + i * 12f) * (1f - localRaw)
                val s = 0.94f + 0.06f * localRaw
                item.scaleX = s
                item.scaleY = s
            }
        } else {
            fullscreenSheet.visibility = View.GONE
            fullscreenSheet.alpha = 0f
        }
    }

    private fun clearFullscreenCards() {
        main.removeCallbacks(mediaProgressTicker)
        mediaProgressUpdater = null
        for (shell in fullscreenShells) {
            shell.clearHardwareMaterial()
        }
        clearAllCircleShell.clearHardwareMaterial()
        fullscreenShells.clear()
        fullscreenCardItems.clear()
        fullscreenListContainer.removeAllViews()
        fullscreenSheet.visibility = View.GONE
        fullscreenBackdropView.visibility = View.GONE
        LockscreenCompat.updateFullscreenBlurBackdrop(fullscreenBackdropView, false, 1f, 0f)
    }

    /**
     * 严格对照 HyperOS 4 通知中心原生卡片参数构建全屏列表：
     * - `notification_item_bg_radius = 24dp`，`notification_divider_height = 8dp`，`notification_side_paddings = 14dp`
     * - 卡片内边距 `13dp(上下) / 14dp(左) / 15dp(右)`，左侧 `38dp` 应用图标 + `11dp` 间距（正文左对齐 `63dp`）
     * - 标题 `15sp` medium（浅 `#FF000000` / 深 `#E6FFFFFF`），正文 `14.5sp`（浅 `#99000000` / 深 `#80FFFFFF`），时间 `12sp`
     * - 支持右侧 `38dp` 联系人头像（`mRightIcon`）、`145dp` 最大高大图预览、`29dp` 原生操作按钮、单卡横滑消除与底部 `51dp` 圆形硬件玻璃清除钮。
     */
    private fun rebuildFullscreenCards() {
        main.removeCallbacks(mediaProgressTicker)
        mediaProgressUpdater = null
        for (shell in fullscreenShells) {
            shell.clearHardwareMaterial()
        }
        fullscreenShells.clear()
        fullscreenCardItems.clear()
        fullscreenListContainer.removeAllViews()

        val effDark = (systemDarkProgress + (1f - systemDarkProgress) * dozeAmount).coerceIn(0f, 1f)
        // HyperOS 4 aapt2 实测通知中心原生字色
        val titleFg = lerpColor(0xFF000000.toInt(), 0xE6FFFFFF.toInt(), effDark)
        val bodyFg = lerpColor(0x99000000.toInt(), 0x8CFFFFFF.toInt(), effDark)
        val timeFg = lerpColor(0x4D000000, 0x66FFFFFF, effDark)
        val actionBg = lerpColor(0x0F000000, 0x1AFFFFFF, effDark)
        val actionFg = lerpColor(0xCC000000.toInt(), 0xD9FFFFFF.toInt(), effDark)

        // 顶部通知中心时钟与日期（通透壁纸模糊底上使用清晰浅色字+微阴影，与 HyperOS 4 通知中心一致）
        val now = Date()
        val totalNotifCount = cards.sumOf { if (it.groupChildren.isNotEmpty()) it.groupChildren.size else 1 }
        val wallpaperHeaderFg = 0xF5FFFFFF.toInt()
        val wallpaperSubFg = 0xD9FFFFFF.toInt()
        val wallpaperBtnBg = 0x2EFFFFFF
        grabHandleView.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(2f)
            setColor(0x55FFFFFF)
        }
        fullscreenClockText.text = clockFormat.format(now)
        fullscreenClockText.setTextColor(wallpaperHeaderFg)
        fullscreenClockText.setShadowLayer(dp(4f), 0f, dp(1f), 0x44000000)
        fullscreenDateText.text = "${dateFormat.format(now)} · $totalNotifCount 条通知"
        fullscreenDateText.setTextColor(wallpaperSubFg)
        fullscreenDateText.setShadowLayer(dp(3f), 0f, dp(1f), 0x44000000)

        fullscreenCloseBtn.setTextColor(wallpaperHeaderFg)
        fullscreenCloseBtn.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16f)
            setColor(wallpaperBtnBg)
        }

        // 底部居中 51dp 圆形「清除全部」硬件玻璃钮（对标 NotificationDismissViewGlassEffect）
        val hasDismissible = cards.any {
            it.kind == LockscreenNowBar.CardKind.NOTIFICATION || it.kind == LockscreenNowBar.CardKind.LIVE_ISLAND
        }
        if (hasDismissible) {
            clearAllCircleShell.visibility = View.VISIBLE
            clearAllCrossView.setStrokeColor(titleFg)
            clearAllCircleShell.updateSurface(
                material = config.material,
                darkProgress = systemDarkProgress,
                doze = dozeAmount,
                fullReset = true,
                shadowAlphaScale = 0.85f,
                nativeColor1 = nativeBlendColor1,
                nativeMode1 = nativeBlendMode1,
                nativeColor2 = nativeBlendColor2,
                nativeMode2 = nativeBlendMode2,
                nativeGlassParams = nativeGlassParams,
            )
            val clearSize = dp(51f)
            clearAllCircleShell.updateSdfSize(clearSize, clearSize)
        } else {
            clearAllCircleShell.visibility = View.GONE
            clearAllCircleShell.clearHardwareMaterial()
        }

        val cardRadius = miuiTokens.cardRadiusPx.coerceIn(dp(20f), dp(26f))
        val targetCardW = (width - fullscreenColumn.paddingLeft - fullscreenColumn.paddingRight).coerceAtLeast(dpInt(240f))

        var itemCount = 0
        for (card in cards) {
            val isGroup = card.groupChildren.size >= 2

            if (isGroup) {
                // 同 App 分组：收起/展开两套内容常驻，切换时原地形变，不重建列表
                val host = buildGroupMorphHost(
                    card = card,
                    titleFg = titleFg,
                    bodyFg = bodyFg,
                    timeFg = timeFg,
                    actionBg = actionBg,
                    actionFg = actionFg,
                    effDark = effDark,
                    cardRadius = cardRadius,
                    targetCardW = targetCardW,
                    headerFg = wallpaperHeaderFg,
                    headerSubFg = wallpaperSubFg,
                    headerBtnBg = wallpaperBtnBg,
                )
                fullscreenCardItems += host
                fullscreenListContainer.addView(
                    host,
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                        if (itemCount > 0) topMargin = dpInt(8f)
                    },
                )
                itemCount++
            } else if (card.kind == LockscreenNowBar.CardKind.MEDIA) {
                val mediaShell = buildFullscreenMediaShell(
                    card = card,
                    titleFg = titleFg,
                    bodyFg = bodyFg,
                    timeFg = timeFg,
                    actionBg = actionBg,
                    effDark = effDark,
                    cardRadius = cardRadius,
                    targetCardW = targetCardW,
                )
                fullscreenShells += mediaShell
                fullscreenCardItems += mediaShell
                fullscreenListContainer.addView(
                    mediaShell,
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                        if (itemCount > 0) topMargin = dpInt(8f)
                    },
                )
                itemCount++
            } else {
                val shell = buildFullscreenCardShell(
                    card = card,
                    titleFg = titleFg,
                    bodyFg = bodyFg,
                    timeFg = timeFg,
                    actionBg = actionBg,
                    actionFg = actionFg,
                    effDark = effDark,
                    cardRadius = cardRadius,
                    targetCardW = targetCardW,
                    groupBadgeText = null,
                    onTapOverride = null,
                )
                fullscreenShells += shell
                fullscreenCardItems += shell
                fullscreenListContainer.addView(
                    shell,
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                        if (itemCount > 0) topMargin = dpInt(8f)
                    },
                )
                itemCount++
            }
        }
    }

    private fun buildGroupMorphHost(
        card: NowBarCard,
        titleFg: Int,
        bodyFg: Int,
        timeFg: Int,
        actionBg: Int,
        actionFg: Int,
        effDark: Float,
        cardRadius: Float,
        targetCardW: Int,
        headerFg: Int,
        headerSubFg: Int,
        headerBtnBg: Int,
    ): GroupMorphHost {
        val host = GroupMorphHost(context, initiallyExpanded = card.id in expandedGroupIds)
        host.onExpandedChanged = { expanded ->
            if (expanded) expandedGroupIds.add(card.id) else expandedGroupIds.remove(card.id)
        }

        // 收起态：摘要卡 + 底部露出一层堆叠影卡
        val peekBack = MiuiCardShellView(context, isStackPeek = true).apply {
            setCornerRadius((cardRadius - dp(3f)).coerceAtLeast(dp(16f)))
            alpha = 0.72f
        }
        peekBack.updateSurface(
            material = config.material,
            darkProgress = systemDarkProgress,
            doze = dozeAmount,
            fullReset = true,
            shadowAlphaScale = 0.35f,
            nativeColor1 = nativeBlendColor1,
            nativeMode1 = nativeBlendMode1,
            nativeColor2 = nativeBlendColor2,
            nativeMode2 = nativeBlendMode2,
            nativeGlassParams = nativeGlassParams,
        )
        fullscreenShells += peekBack
        host.collapsedLayer.addView(
            peekBack,
            LayoutParams(LayoutParams.MATCH_PARENT, dpInt(28f), Gravity.BOTTOM).apply {
                leftMargin = dpInt(11f)
                rightMargin = dpInt(11f)
            },
        )
        val summaryShell = buildFullscreenCardShell(
            card = card,
            titleFg = titleFg,
            bodyFg = bodyFg,
            timeFg = timeFg,
            actionBg = actionBg,
            actionFg = actionFg,
            effDark = effDark,
            cardRadius = cardRadius,
            targetCardW = targetCardW,
            groupBadgeText = "${card.groupChildren.size} ▾",
            onTapOverride = null,
            onBadgeTap = {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                host.setExpanded(true)
            },
        )
        fullscreenShells += summaryShell
        host.collapsedLayer.addView(
            summaryShell,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dpInt(7f)
            },
        )

        // 展开态：分组标题栏（应用图标 + 应用名 + 条数 + 收起）+ 逐条独立通知卡
        val groupHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpInt(4f), dpInt(4f), dpInt(4f), dpInt(4f))
        }
        if (card.icon != null) {
            val gIcon = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageBitmap(card.icon)
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(5f))
                    }
                }
                clipToOutline = true
            }
            groupHeader.addView(
                gIcon,
                LinearLayout.LayoutParams(dpInt(18f), dpInt(18f)).apply { marginEnd = dpInt(6f) },
            )
        }
        val gTitle = TextView(context).apply {
            text = "${card.sourceAppName.ifBlank { card.title }} · ${card.groupChildren.size} 条"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(headerSubFg)
            setShadowLayer(dp(3f), 0f, dp(1f), 0x44000000)
            includeFontPadding = false
        }
        val collapseBtn = TextView(context).apply {
            text = "收起 ▴"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(headerFg)
            includeFontPadding = false
            setPadding(dpInt(10f), dpInt(4f), dpInt(10f), dpInt(4f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12f)
                setColor(headerBtnBg)
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                host.setExpanded(false)
            }
        }
        groupHeader.addView(gTitle, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        groupHeader.addView(collapseBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        host.expandedLayer.addView(
            groupHeader,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )
        host.headerView = groupHeader

        for ((idx, child) in card.groupChildren.withIndex()) {
            val childShell = buildFullscreenCardShell(
                card = child,
                titleFg = titleFg,
                bodyFg = bodyFg,
                timeFg = timeFg,
                actionBg = actionBg,
                actionFg = actionFg,
                effDark = effDark,
                cardRadius = cardRadius,
                targetCardW = targetCardW,
                groupBadgeText = null,
                onTapOverride = null,
            )
            fullscreenShells += childShell
            host.childViews += childShell
            host.expandedLayer.addView(
                childShell,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = if (idx == 0) dpInt(2f) else dpInt(6f)
                },
            )
        }
        host.syncVisualState()
        return host
    }

    /** 划掉的卡片若是收起态分组的摘要卡，补位对象是整个分组宿主。 */
    private fun removalTargetOf(shell: View): View {
        val layer = shell.parent as? View
        val host = layer?.parent
        if (host is GroupMorphHost && layer === host.collapsedLayer) return host
        return shell
    }

    /**
     * 划出后把空位收拢，下方卡片随之上移（对照 SystemUI `REMOVE_SWIPED_OUT` 事件 360ms），
     * 收拢完成后才真正移除数据，避免列表重建时整体跳动。
     */
    private fun animateItemRemoval(target: View, onEnd: () -> Unit) {
        val lp = target.layoutParams as? ViewGroup.MarginLayoutParams
        val startH = target.height
        if (lp == null || startH <= 0) {
            onEnd()
            return
        }
        val startTop = lp.topMargin
        val startAlpha = target.alpha
        ValueAnimator.ofFloat(1f, 0f).apply {
            duration = STACK_EVENT_DURATION_MS
            interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
            addUpdateListener {
                val k = it.animatedValue as Float
                lp.height = (startH * k).roundToInt()
                lp.topMargin = (startTop * k).roundToInt()
                target.alpha = min(startAlpha, k)
                target.layoutParams = lp
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    onEnd()
                }
            })
            start()
        }
    }

    private fun buildFullscreenCardShell(
        card: NowBarCard,
        titleFg: Int,
        bodyFg: Int,
        timeFg: Int,
        actionBg: Int,
        actionFg: Int,
        effDark: Float,
        cardRadius: Float,
        targetCardW: Int,
        groupBadgeText: String?,
        onTapOverride: (() -> Unit)?,
        onBadgeTap: (() -> Unit)? = null,
    ): MiuiCardShellView {
        val redacted = config.privacyRedact && card.sensitive && deviceLocked
        val shell = MiuiCardShellView(context, isStackPeek = false).apply {
            setCornerRadius(cardRadius)
            elevation = dp(5f)
        }
        val canSwipeDismiss = card.kind == LockscreenNowBar.CardKind.NOTIFICATION ||
            card.kind == LockscreenNowBar.CardKind.LIVE_ISLAND

        val bodyText = when {
            redacted -> "包含验证码等敏感信息，解锁后查看"
            card.fullBody.isNotBlank() -> card.fullBody
            else -> card.subtitle
        }
        val showRightAvatar = !redacted &&
            groupBadgeText == null &&
            card.rightIcon != null &&
            card.kind == LockscreenNowBar.CardKind.NOTIFICATION
        val hasTallFooter = (card.kind == LockscreenNowBar.CardKind.MEDIA && card.actions.isNotEmpty()) ||
            card.detailChips.isNotEmpty() ||
            (!redacted && groupBadgeText == null && card.actions.isNotEmpty())
        val isCompactSingleCard = groupBadgeText == null &&
            !hasTallFooter &&
            (redacted || card.bigPicture == null) &&
            !bodyText.contains('\n') &&
            bodyText.length <= 36

        // HyperOS 4 通知卡片主行：单条紧凑通知垂直居中对齐，长文/大图/带按钮卡片顶对齐
        val cardRoot = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (isCompactSingleCard) Gravity.CENTER_VERTICAL else Gravity.TOP
            setPadding(dpInt(14f), dpInt(13f), dpInt(15f), dpInt(13f))
        }

        // 统一所有卡片正文左缘到 HyperOS 4 精确 63dp 基线：
        // 普通通知 14 + 38 + 11 = 63dp；媒体封面 14 + 42 + 7 = 63dp
        val isMedia = card.kind == LockscreenNowBar.CardKind.MEDIA
        val iconSize = if (isMedia) dpInt(42f) else dpInt(38f)
        val iconGapEnd = if (isMedia) dpInt(7f) else dpInt(11f)
        val leftIconHost = FrameLayout(context)
        if (card.icon != null) {
            val iv = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageBitmap(card.icon)
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(10f))
                    }
                }
                clipToOutline = true
            }
            leftIconHost.addView(iv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        } else {
            val dot = AccentGlyphView(context).apply { setStyle(card.kind, card.accentColor) }
            leftIconHost.addView(dot, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        cardRoot.addView(
            leftIconHost,
            LinearLayout.LayoutParams(iconSize, iconSize).apply {
                marginEnd = iconGapEnd
                if (!isCompactSingleCard) topMargin = dpInt(1f)
            },
        )

        val mainCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleText = if (redacted) {
            card.sourceAppName.takeIf { it.isNotBlank() } ?: "敏感通知"
        } else {
            card.title.ifBlank { card.sourceAppName.ifBlank { "实时活动" } }
        }
        val titleTv = TextView(context).apply {
            text = titleText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(titleFg)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        titleRow.addView(titleTv, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        if (groupBadgeText != null) {
            val groupPill = TextView(context).apply {
                text = groupBadgeText
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(actionFg)
                includeFontPadding = false
                setPadding(dpInt(8f), dpInt(2.5f), dpInt(8f), dpInt(2.5f))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(10f)
                    setColor(actionBg)
                }
            }
            titleRow.addView(
                groupPill,
                LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dpInt(6f)
                },
            )
            if (onBadgeTap != null) {
                groupPill.setOnClickListener { onBadgeTap() }
                // 角标很小，热区四周各扩 12dp
                titleRow.post {
                    val hit = Rect()
                    groupPill.getHitRect(hit)
                    hit.inset(-dpInt(12f), -dpInt(12f))
                    titleRow.touchDelegate = TouchDelegate(hit, groupPill)
                }
            }
        } else {
            val metaLabel = when (card.kind) {
                LockscreenNowBar.CardKind.TIMER_RECORDER -> if (card.chronometerBase > 0L) {
                    val elapsed = SystemClock.elapsedRealtime()
                    val ms = if (card.chronometerCountDown) {
                        (card.chronometerBase - elapsed).coerceAtLeast(0L)
                    } else {
                        (elapsed - card.chronometerBase).coerceAtLeast(0L)
                    }
                    formatDuration(ms)
                } else {
                    card.badgeText.orEmpty()
                }
                else -> card.badgeText?.takeIf { it.isNotBlank() } ?: formatRelativeTime(card.updatedAt)
            }
            if (metaLabel.isNotBlank()) {
                val isAccentNum = card.kind == LockscreenNowBar.CardKind.TIMER_RECORDER
                val timeTv = TextView(context).apply {
                    text = metaLabel
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isAccentNum) 14f else 12f)
                    typeface = Typeface.create("sans-serif-medium", if (isAccentNum) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(
                        if (card.kind == LockscreenNowBar.CardKind.TIMER_RECORDER) {
                            lerpColor(0xFFD97706.toInt(), 0xFFFBBF24.toInt(), effDark)
                        } else {
                            timeFg
                        },
                    )
                    includeFontPadding = false
                }
                titleRow.addView(
                    timeTv,
                    LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dpInt(6f)
                    },
                )
            }
        }
        mainCol.addView(titleRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        if (bodyText.isNotBlank()) {
            val bodyTv = TextView(context).apply {
                text = bodyText
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.2f)
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                setTextColor(bodyFg)
                setLineSpacing(dp(2.5f), 1f)
                maxLines = if (groupBadgeText != null) 4 else 10
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            mainCol.addView(
                bodyTv,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dpInt(4f)
                },
            )
        }

        if (!redacted && groupBadgeText == null && card.progress != null && card.kind == LockscreenNowBar.CardKind.LIVE_ISLAND) {
            val islandProg = ProgressBarStripView(context).apply {
                setProgress(card.progress, card.accentColor, actionBg)
            }
            mainCol.addView(
                islandProg,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dpInt(4f)).apply {
                    topMargin = dpInt(8f)
                },
            )
        }

        if (!redacted && groupBadgeText == null && card.bigPicture != null) {
            val picIv = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageBitmap(card.bigPicture)
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(14f))
                    }
                }
                clipToOutline = true
            }
            mainCol.addView(
                picIv,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dpInt(145f)).apply {
                    topMargin = dpInt(9f)
                },
            )
        }

        if (card.kind == LockscreenNowBar.CardKind.MEDIA && card.actions.isNotEmpty()) {
            if (card.progress != null) {
                val progBar = ProgressBarStripView(context).apply {
                    setProgress(card.progress, card.accentColor, actionBg)
                }
                mainCol.addView(
                    progBar,
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dpInt(4f)).apply {
                        topMargin = dpInt(10f)
                    },
                )
            }
            val ctrlRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val prevAct = card.actions.firstOrNull { it.iconKind == NowBarIconKind.PREV }
            val toggleAct = card.actions.firstOrNull { it.iconKind == NowBarIconKind.PLAY || it.iconKind == NowBarIconKind.PAUSE }
            val nextAct = card.actions.firstOrNull { it.iconKind == NowBarIconKind.NEXT }
            val pBtn = MediaControlButtonView(context, NowBarIconKind.PREV, showCircleBg = false).apply {
                setColors(Color.TRANSPARENT, titleFg)
                setOnClickListener { prevAct?.onClick?.invoke() }
            }
            val tBtn = MediaControlButtonView(
                context,
                if (card.isPlaying) NowBarIconKind.PAUSE else NowBarIconKind.PLAY,
                showCircleBg = true,
            ).apply {
                setColors(actionBg, titleFg)
                setOnClickListener { toggleAct?.onClick?.invoke() }
            }
            val nBtn = MediaControlButtonView(context, NowBarIconKind.NEXT, showCircleBg = false).apply {
                setColors(Color.TRANSPARENT, titleFg)
                setOnClickListener { nextAct?.onClick?.invoke() }
            }
            ctrlRow.addView(pBtn, LinearLayout.LayoutParams(dpInt(34f), dpInt(34f)))
            ctrlRow.addView(
                tBtn,
                LinearLayout.LayoutParams(dpInt(36f), dpInt(36f)).apply {
                    marginStart = dpInt(10f)
                    marginEnd = dpInt(10f)
                },
            )
            ctrlRow.addView(nBtn, LinearLayout.LayoutParams(dpInt(34f), dpInt(34f)))
            mainCol.addView(
                ctrlRow,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dpInt(8f)
                },
            )
        } else if (card.detailChips.isNotEmpty()) {
            val chipRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            for ((cIdx, chip) in card.detailChips.take(2).withIndex()) {
                val chipTv = TextView(context).apply {
                    text = chip
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(actionFg)
                    gravity = Gravity.CENTER
                    setPadding(dpInt(11f), 0, dpInt(11f), 0)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(13f)
                        setColor(actionBg)
                    }
                }
                chipRow.addView(
                    chipTv,
                    LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dpInt(26f)).apply {
                        if (cIdx > 0) marginStart = dpInt(8f)
                    },
                )
            }
            mainCol.addView(
                chipRow,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dpInt(8f)
                },
            )
        } else if (!redacted && groupBadgeText == null && card.actions.isNotEmpty()) {
            val actRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }
            for ((aIdx, act) in card.actions.take(3).withIndex()) {
                val actBtn = TextView(context).apply {
                    text = act.label
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(actionFg)
                    gravity = Gravity.CENTER
                    setPadding(dpInt(13f), 0, dpInt(13f), 0)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(14.5f)
                        setColor(actionBg)
                    }
                    setOnClickListener { act.onClick.invoke() }
                }
                actRow.addView(
                    actBtn,
                    LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dpInt(29f)).apply {
                        if (aIdx > 0) marginStart = dpInt(12f)
                    },
                )
            }
            mainCol.addView(
                actRow,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dpInt(9f)
                },
            )
        }

        cardRoot.addView(mainCol, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        if (showRightAvatar) {
            val avatarIv = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageBitmap(card.rightIcon)
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(10f))
                    }
                }
                clipToOutline = true
            }
            cardRoot.addView(
                avatarIv,
                LinearLayout.LayoutParams(dpInt(38f), dpInt(38f)).apply {
                    marginStart = dpInt(10f)
                    if (!isCompactSingleCard) topMargin = dpInt(1f)
                },
            )
        }
        shell.addView(cardRoot, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        attachNotificationCardGestures(
            shell = shell,
            card = card,
            allowSwipeDismiss = canSwipeDismiss,
            onTapOverride = onTapOverride,
        )

        shell.updateSurface(
            material = config.material,
            darkProgress = systemDarkProgress,
            doze = dozeAmount,
            fullReset = true,
            shadowAlphaScale = 0.85f,
            nativeColor1 = nativeBlendColor1,
            nativeMode1 = nativeBlendMode1,
            nativeColor2 = nativeBlendColor2,
            nativeMode2 = nativeBlendMode2,
            nativeGlassParams = nativeGlassParams,
        )
        shell.updateSdfSize(targetCardW.toFloat(), dp(92f))
        return shell
    }

    /**
     * 严格对照 HyperOS 4 通知中心 `MiuiMediaHeaderView`（实机 dumpsys 测量）构建全屏媒体卡：
     * - 顶部行：`50dp` 圆角专辑封面（右下角叠 `16dp` 应用角标）+ 垂直居中歌名(`16sp`)/歌手(`13.5sp`) + 右上来源标签；
     * - 中段控播行：全宽居中大尺寸「上一首 / 播放暂停圆形钮 / 下一首」；
     * - 底部进度行：左侧实时已播时长 + 整宽可拖动进度条（松手 `seekTo`）+ 右侧总时长，叠加专辑主色柔光渐变。
     */
    private fun buildFullscreenMediaShell(
        card: NowBarCard,
        titleFg: Int,
        bodyFg: Int,
        timeFg: Int,
        actionBg: Int,
        effDark: Float,
        cardRadius: Float,
        targetCardW: Int,
    ): MiuiCardShellView {
        val shell = MiuiCardShellView(context, isStackPeek = false).apply {
            setCornerRadius(cardRadius)
            elevation = dp(5f)
        }

        // 优先直接复用 SystemUI 原生媒体卡布局；宿主里取不到时才退回下面的自绘版本
        if (bindNativeMediaPlayer(shell, card, cardRadius, targetCardW)) {
            return shell
        }

        // 柔光专辑主色叠层（对标 HyperOS 4 media_bg，浅深色自适应不遮挡字色）
        val tintTopAlpha = if (effDark > 0.5f) 0x26 else 0x16
        val tintBottomAlpha = if (effDark > 0.5f) 0x10 else 0x06
        val rgb = card.accentColor and 0x00FFFFFF
        val mediaRoot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpInt(15f), dpInt(15f), dpInt(15f), dpInt(14f))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(
                    (tintTopAlpha shl 24) or rgb,
                    (tintBottomAlpha shl 24) or rgb,
                ),
            ).apply {
                cornerRadius = cardRadius
            }
        }

        // 1. 顶部行：50dp 封面（含右下角应用角标）+ 歌名/歌手 + 来源标签
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val coverSize = dpInt(50f)
        val coverHost = FrameLayout(context)
        if (card.icon != null) {
            val coverIv = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageBitmap(card.icon)
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(12f))
                    }
                }
                clipToOutline = true
            }
            coverHost.addView(coverIv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        } else {
            val dot = AccentGlyphView(context).apply { setStyle(card.kind, card.accentColor) }
            coverHost.addView(dot, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        if (card.appBadgeIcon != null) {
            val badgeSize = dpInt(17f)
            val badgeRim = FrameLayout(context).apply {
                setPadding(dpInt(1.2f), dpInt(1.2f), dpInt(1.2f), dpInt(1.2f))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(5.5f)
                    setColor(lerpColor(0xE6FFFFFF.toInt(), 0xE61A1C20.toInt(), effDark))
                }
            }
            val badgeIv = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageBitmap(card.appBadgeIcon)
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(4.5f))
                    }
                }
                clipToOutline = true
            }
            badgeRim.addView(badgeIv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            coverHost.addView(
                badgeRim,
                LayoutParams(badgeSize, badgeSize, Gravity.BOTTOM or Gravity.END).apply {
                    rightMargin = dpInt(2f)
                    bottomMargin = dpInt(2f)
                },
            )
        }
        topRow.addView(
            coverHost,
            LinearLayout.LayoutParams(coverSize, coverSize).apply { marginEnd = dpInt(12f) },
        )

        val metaCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(context).apply {
            text = card.title.ifBlank { card.sourceAppName.ifBlank { "媒体播放" } }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.8f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(titleFg)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        metaCol.addView(titleTv, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        if (card.subtitle.isNotBlank()) {
            val artistTv = TextView(context).apply {
                text = card.subtitle
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                setTextColor(bodyFg)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            metaCol.addView(
                artistTv,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dpInt(3.5f)
                },
            )
        }
        topRow.addView(metaCol, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        if (card.sourceAppName.isNotBlank()) {
            val srcPill = TextView(context).apply {
                text = card.sourceAppName
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(bodyFg)
                maxLines = 1
                includeFontPadding = false
                setPadding(dpInt(8f), dpInt(3f), dpInt(8f), dpInt(3f))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(10f)
                    setColor(actionBg)
                }
            }
            topRow.addView(
                srcPill,
                LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dpInt(8f)
                },
            )
        }
        mediaRoot.addView(topRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 2. 中段居中控播行（对标 HyperOS 4 MiuiMediaHeaderView 宽间距大按钮）
        if (card.actions.isNotEmpty()) {
            val ctrlRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            val prevAct = card.actions.firstOrNull { it.iconKind == NowBarIconKind.PREV }
            val toggleAct = card.actions.firstOrNull {
                it.iconKind == NowBarIconKind.PLAY || it.iconKind == NowBarIconKind.PAUSE
            }
            val nextAct = card.actions.firstOrNull { it.iconKind == NowBarIconKind.NEXT }
            val pBtn = MediaControlButtonView(context, NowBarIconKind.PREV, showCircleBg = false).apply {
                setColors(Color.TRANSPARENT, titleFg)
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    prevAct?.onClick?.invoke()
                }
            }
            val tBtn = MediaControlButtonView(
                context,
                if (card.isPlaying) NowBarIconKind.PAUSE else NowBarIconKind.PLAY,
                showCircleBg = true,
            ).apply {
                setColors(actionBg, titleFg)
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    toggleAct?.onClick?.invoke()
                }
            }
            val nBtn = MediaControlButtonView(context, NowBarIconKind.NEXT, showCircleBg = false).apply {
                setColors(Color.TRANSPARENT, titleFg)
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    nextAct?.onClick?.invoke()
                }
            }
            ctrlRow.addView(pBtn, LinearLayout.LayoutParams(dpInt(44f), dpInt(44f)))
            ctrlRow.addView(
                tBtn,
                LinearLayout.LayoutParams(dpInt(48f), dpInt(48f)).apply {
                    marginStart = dpInt(28f)
                    marginEnd = dpInt(28f)
                },
            )
            ctrlRow.addView(nBtn, LinearLayout.LayoutParams(dpInt(44f), dpInt(44f)))
            mediaRoot.addView(
                ctrlRow,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dpInt(13f)
                },
            )
        }

        // 3. 底部实时进度行（左已播时长 + 整宽可拖进度条 + 右总时长）
        if (card.durationMs > 0L) {
            fun livePositionMs(): Long {
                val base = card.positionMs.coerceAtLeast(0L)
                if (!card.isPlaying || card.positionUpdateTimeMs <= 0L) {
                    return base.coerceIn(0L, card.durationMs)
                }
                val dt = (SystemClock.elapsedRealtime() - card.positionUpdateTimeMs).coerceAtLeast(0L)
                return (base + (dt * card.playbackSpeed).toLong()).coerceIn(0L, card.durationMs)
            }

            val initialPos = livePositionMs()
            val progressRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val elapsedTv = TextView(context).apply {
                text = formatDuration(initialPos)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(timeFg)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                includeFontPadding = false
                minWidth = dpInt(36f)
            }
            val totalTv = TextView(context).apply {
                text = formatDuration(card.durationMs)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(timeFg)
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                includeFontPadding = false
                minWidth = dpInt(36f)
            }
            val fillTint = lerpColor(titleFg, card.accentColor, 0.35f)
            val trackTint = lerpColor(0x1E000000, 0x2BFFFFFF, effDark)
            val seekBar = ProgressBarStripView(context).apply {
                setProgress(
                    p = (initialPos.toFloat() / card.durationMs.toFloat()).coerceIn(0f, 1f),
                    fillColor = fillTint,
                    trackColor = trackTint,
                )
                if (card.onSeekTo != null) {
                    enableInteractiveSeek(
                        onScrub = { frac ->
                            elapsedTv.text = formatDuration((card.durationMs * frac).toLong())
                        },
                        onCommit = { frac ->
                            val targetMs = (card.durationMs * frac).toLong().coerceIn(0L, card.durationMs)
                            elapsedTv.text = formatDuration(targetMs)
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            card.onSeekTo.invoke(targetMs)
                        },
                    )
                }
            }
            progressRow.addView(elapsedTv, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            progressRow.addView(
                seekBar,
                LinearLayout.LayoutParams(0, dpInt(24f), 1f).apply {
                    marginStart = dpInt(8f)
                    marginEnd = dpInt(8f)
                },
            )
            progressRow.addView(totalTv, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            mediaRoot.addView(
                progressRow,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dpInt(10f)
                },
            )

            if (card.isPlaying) {
                mediaProgressUpdater = {
                    if (!seekBar.isUserScrubbing) {
                        val posNow = livePositionMs()
                        elapsedTv.text = formatDuration(posNow)
                        seekBar.setProgress(
                            p = (posNow.toFloat() / card.durationMs.toFloat()).coerceIn(0f, 1f),
                            fillColor = fillTint,
                            trackColor = trackTint,
                        )
                    }
                }
                main.postDelayed(mediaProgressTicker, 1000L)
            }
        }

        shell.addView(mediaRoot, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        attachNotificationCardGestures(
            shell = shell,
            card = card,
            allowSwipeDismiss = false,
            onTapOverride = null,
        )

        shell.updateSurface(
            material = config.material,
            darkProgress = systemDarkProgress,
            doze = dozeAmount,
            fullReset = true,
            shadowAlphaScale = 0.85f,
            nativeColor1 = nativeBlendColor1,
            nativeMode1 = nativeBlendMode1,
            nativeColor2 = nativeBlendColor2,
            nativeMode2 = nativeBlendMode2,
            nativeGlassParams = nativeGlassParams,
        )
        shell.updateSdfSize(targetCardW.toFloat(), dp(156f))
        return shell
    }

    /**
     * 为全屏通知中心内的单张通知卡接入 MiuiX 点按微缩与左右横滑消除（绝不抢 ScrollView 纵向滚动）。
     */
    /**
     * 把 [card] 绑定进原生 `miui_media_session`（对照 `MiuiMediaViewControllerImpl.bindMediaData`）。
     * 返回 false 表示宿主布局不可用，调用方需继续走自绘。
     */
    private fun bindNativeMediaPlayer(
        shell: MiuiCardShellView,
        card: NowBarCard,
        cardRadius: Float,
        targetCardW: Int,
    ): Boolean {
        val h = NativeMediaPlayerCompat.inflate(context, shell)
        if (h == null) {
            android.util.Log.w("FP-NowBar", "原生媒体卡 miui_media_session 不可用，退回自绘")
            return false
        }

        // 点卡片空白处交给外壳手势（解锁打开播放器），原生根布局不抢点击
        h.root.setOnClickListener(null)
        h.root.isClickable = false

        // 封面：无封面时与原生一致退回应用图标
        val art = card.icon ?: card.appBadgeIcon
        if (art != null) h.albumImage.setImageBitmap(art) else h.albumImage.setImageDrawable(null)
        h.appIcon?.let { iv ->
            if (card.appBadgeIcon != null && card.icon != null) {
                iv.setImageBitmap(card.appBadgeIcon)
                iv.visibility = View.VISIBLE
            } else {
                iv.visibility = View.GONE
            }
        }
        h.title.text = card.title.ifBlank { card.sourceAppName }
        h.artist?.text = card.subtitle
        // 输出设备切换依赖原生 MediaOutput 链路，锁屏实时窗里不提供
        h.seamless?.visibility = View.GONE

        // 按钮：action1 上一首 / action2 播放暂停 / action3 下一首，图标取宿主原生资源
        fun bindAction(btn: ImageButton?, act: NowBarAction?, drawableName: String) {
            btn ?: return
            if (act == null) {
                btn.setImageDrawable(null)
                btn.isEnabled = false
                btn.setOnClickListener(null)
                return
            }
            btn.setImageDrawable(NativeMediaPlayerCompat.drawable(context, drawableName))
            btn.isEnabled = true
            btn.setOnClickListener { act.onClick.invoke() }
        }
        bindAction(h.prev, card.actions.firstOrNull { it.iconKind == NowBarIconKind.PREV }, "ic_media_prev")
        bindAction(
            h.playPause,
            card.actions.firstOrNull { it.iconKind == NowBarIconKind.PLAY || it.iconKind == NowBarIconKind.PAUSE },
            if (card.isPlaying) "ic_media_pause_animation" else "ic_media_play_animation",
        )
        bindAction(h.next, card.actions.firstOrNull { it.iconKind == NowBarIconKind.NEXT }, "ic_media_next")
        for (b in h.customActions) {
            b.setImageDrawable(null)
            b.isEnabled = false
        }
        NativeMediaPlayerCompat.applyActionScaleTypes(h, context)

        // 进度：原生 HyperProgressSeekBar 是 SeekBar 子类，直接用公开接口
        val sb = h.seekBar
        if (sb != null && card.durationMs > 0L) {
            fun livePositionMs(): Long {
                val base = card.positionMs.coerceAtLeast(0L)
                if (!card.isPlaying || card.positionUpdateTimeMs <= 0L) {
                    return base.coerceIn(0L, card.durationMs)
                }
                val dt = (SystemClock.elapsedRealtime() - card.positionUpdateTimeMs).coerceAtLeast(0L)
                return (base + (dt * card.playbackSpeed).toLong()).coerceIn(0L, card.durationMs)
            }
            var tracking = false
            val durationInt = card.durationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            sb.max = durationInt
            sb.progress = livePositionMs().toInt()
            sb.isEnabled = card.onSeekTo != null
            h.elapsed?.text = formatDuration(livePositionMs())
            h.total?.text = formatDuration(card.durationMs)
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) h.elapsed?.text = formatDuration(progress.toLong())
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) {
                    tracking = true
                }

                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    tracking = false
                    card.onSeekTo?.invoke(seekBar.progress.toLong().coerceIn(0L, card.durationMs))
                }
            })
            if (card.isPlaying) {
                mediaProgressUpdater = {
                    if (!tracking) {
                        val posNow = livePositionMs()
                        sb.progress = posNow.toInt()
                        h.elapsed?.text = formatDuration(posNow)
                    }
                }
                main.postDelayed(mediaProgressTicker, 1000L)
            }
        } else if (sb != null) {
            // 与原生 MiuiSeekBarRenderStateApplier 一致：无时长时禁用并归零
            sb.isEnabled = false
            sb.progress = 0
            h.elapsed?.text = ""
            h.total?.text = ""
        }

        NativeMediaPlayerCompat.applyForegroundColors(
            holder = h,
            context = context,
            forceDark = config.material == LockscreenNowBar.MATERIAL_GLASS,
        )

        shell.addView(h.root, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        attachNotificationCardGestures(
            shell = shell,
            card = card,
            allowSwipeDismiss = false,
            onTapOverride = null,
        )
        shell.updateSurface(
            material = config.material,
            darkProgress = systemDarkProgress,
            doze = dozeAmount,
            fullReset = true,
            shadowAlphaScale = 0.85f,
            nativeColor1 = nativeBlendColor1,
            nativeMode1 = nativeBlendMode1,
            nativeColor2 = nativeBlendColor2,
            nativeMode2 = nativeBlendMode2,
            nativeGlassParams = nativeGlassParams,
        )
        shell.updateSdfSize(targetCardW.toFloat(), dp(156f))
        return true
    }

    private fun attachNotificationCardGestures(
        shell: MiuiCardShellView,
        card: NowBarCard,
        allowSwipeDismiss: Boolean,
        onTapOverride: (() -> Unit)? = null,
    ) {
        var startX = 0f
        var startY = 0f
        var swiping = false
        var vt: VelocityTracker? = null
        val swipeSpring = MiuiSpring(
            initialValue = 0f,
            valueThreshold = 0.5f,
            velocityThreshold = 4f,
            onUpdate = { tx ->
                // 分组摘要卡要连同底下的堆叠影卡一起走，否则影卡留在原地成了残留
                val target = removalTargetOf(shell)
                target.translationX = tx
                val w = max(dp(200f), shell.width.toFloat())
                target.alpha = (1f - (abs(tx) / (w * 0.85f))).coerceIn(0.15f, 1f)
            },
        )

        shell.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    swipeSpring.cancel()
                    startX = ev.rawX
                    startY = ev.rawY
                    swiping = false
                    vt?.recycle()
                    vt = VelocityTracker.obtain().apply { addMovement(ev) }
                    shell.animate().scaleX(0.98f).scaleY(0.98f).setDuration(90L).start()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    vt?.addMovement(ev)
                    val dx = ev.rawX - startX
                    val dy = ev.rawY - startY
                    if (!swiping && allowSwipeDismiss && abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.3f) {
                        swiping = true
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        shell.animate().scaleX(1f).scaleY(1f).setDuration(90L).start()
                    }
                    if (swiping) {
                        swipeSpring.snapTo(dx, notifyEnd = false)
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    shell.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
                    vt?.computeCurrentVelocity(1000)
                    val vx = vt?.xVelocity ?: 0f
                    vt?.recycle()
                    vt = null
                    val dx = ev.rawX - startX
                    val dy = ev.rawY - startY
                    val cancelled = ev.actionMasked == MotionEvent.ACTION_CANCEL

                    if (swiping) {
                        swiping = false
                        val w = max(dp(200f), shell.width.toFloat())
                        if (!cancelled && (abs(dx) > w * 0.34f || abs(vx) > 780f)) {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            val exitTarget = if (dx >= 0f) w * 1.15f else -w * 1.15f
                            removalTargetOf(shell).animate()
                                .translationX(exitTarget)
                                .alpha(0f)
                                .setDuration(180L)
                                .withEndAction {
                                    animateItemRemoval(removalTargetOf(shell)) { onDismissCard(card.id) }
                                }
                                .start()
                        } else {
                            swipeSpring.animateTo(0f, MiuiSpring.FLIP_DAMPING, MiuiSpring.FLIP_RESPONSE, initialVelocity = vx * 0.25f)
                        }
                        true
                    } else if (!cancelled && abs(dx) <= touchSlop && abs(dy) <= touchSlop) {
                        if (onTapOverride != null) {
                            onTapOverride.invoke()
                        } else {
                            val tap = card.onContentTap
                            if (tap != null) {
                                closeFullscreenImmediate()
                                tap.invoke()
                            }
                        }
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }
    }

    // ── 数据绑定（底部直读胶囊 + 跑马灯 + 微圆点选区） ──────────────────────

    private fun currentCard(): NowBarCard? = cards.getOrNull(activeIndex)

    private fun bindCurrentCard() {
        val card = currentCard() ?: return
        val redacted = config.privacyRedact && card.sensitive && deviceLocked

        val titleText = if (redacted) {
            card.sourceAppName.takeIf { it.isNotBlank() } ?: "敏感通知"
        } else {
            card.title.ifBlank { card.sourceAppName.ifBlank { "实时活动" } }
        }
        val subtitleText = when {
            redacted -> "包含敏感信息，解锁后查看"
            card.subtitle.isNotBlank() -> card.subtitle
            card.sourceAppName.isNotBlank() && card.sourceAppName != titleText -> card.sourceAppName
            else -> ""
        }

        // 切卡后重置跑马灯起点，保证新卡片从头顺滑滚入
        val titleChanged = titleView.text?.toString() != titleText
        val subChanged = subtitleView.text?.toString() != subtitleText
        if (titleChanged) {
            titleView.isSelected = false
            titleView.text = titleText
        }
        if (subChanged) {
            subtitleView.isSelected = false
            subtitleView.text = subtitleText
        }
        subtitleView.visibility = if (subtitleText.isEmpty()) View.GONE else View.VISIBLE
        syncMarqueeState()
        if (titleChanged && titleView.marqueeActive) titleView.isSelected = true
        if (subChanged && subtitleView.marqueeActive) subtitleView.isSelected = true

        if (card.icon != null) {
            iconView.setImageBitmap(card.icon)
            iconView.visibility = View.VISIBLE
            badgeDot.visibility = View.GONE
        } else {
            iconView.visibility = View.GONE
            badgeDot.setStyle(card.kind, card.accentColor)
            badgeDot.visibility = View.VISIBLE
        }

        rightValueText.visibility = View.GONE
        mediaControlsRow.visibility = View.GONE

        when (card.kind) {
            LockscreenNowBar.CardKind.MEDIA -> {
                mediaControlsRow.visibility = View.VISIBLE
                mediaPlayBtn.setIconKind(if (card.isPlaying) NowBarIconKind.PAUSE else NowBarIconKind.PLAY)
            }
            LockscreenNowBar.CardKind.TIMER_RECORDER -> {
                if (card.chronometerBase > 0L) {
                    updateChronometerText(card)
                } else {
                    rightValueText.text = card.badgeText ?: ""
                }
                rightValueText.visibility = if (rightValueText.text.isNotEmpty()) View.VISIBLE else View.GONE
            }
            LockscreenNowBar.CardKind.LIVE_ISLAND -> {
                // 实况岛没有徽标但有计时数据（如通话时长）时，与计时卡同一套显示走动时间
                if (card.badgeText.isNullOrBlank() && card.chronometerBase > 0L) {
                    updateChronometerText(card)
                    rightValueText.visibility = View.VISIBLE
                } else {
                    val tag = card.badgeText?.takeIf { it.isNotBlank() }
                    if (!tag.isNullOrBlank()) {
                        rightValueText.text = tag
                        rightValueText.visibility = View.VISIBLE
                    }
                }
            }
            LockscreenNowBar.CardKind.NOTIFICATION -> {
                val tag = card.badgeText?.takeIf { it.isNotBlank() }
                    ?: formatRelativeTime(card.updatedAt)
                if (!tag.isNullOrBlank()) {
                    rightValueText.text = tag
                    rightValueText.visibility = View.VISIBLE
                }
            }
        }

        bindQuickAction(card)

        val hasMulti = cards.size > 1
        pillPageDots.visibility = if (hasMulti) View.VISIBLE else View.GONE
        if (hasMulti) {
            pillPageDots.setPage(activeIndex, cards.size)
        }
        applyForegroundColors()
        refreshPillContentMetrics(card)

        main.removeCallbacks(ticker)
        if (card.chronometerBase > 0L) {
            main.postDelayed(ticker, 1000L)
        }
    }

    /** 绑定 / 清理主岛右侧快捷按钮（敏感卡脱敏时不显示；触发逻辑由触摸层负责）。 */
    private fun bindQuickAction(card: NowBarCard?) {
        val redacted = card != null && config.privacyRedact && card.sensitive && deviceLocked
        val action = card?.quickAction?.takeUnless { redacted }
        // 录音 / 录屏每秒刷新通知都会重绑：同一张卡的同一个按钮正按着时保留按压，只换成最新的动作
        val pressed = quickActionPressTarget
        if (quickActionPressed && pressed != null && action != null && card.id == quickActionPressCardId &&
            action.iconKind == pressed.iconKind && action.longPress == pressed.longPress
        ) {
            quickActionPressTarget = action
            quickActionButton.contentDescription = action.label
            return
        }
        resetQuickActionPress()
        quickActionBound = action != null
        if (action == null) {
            quickActionButton.visibility = View.GONE
            quickActionButton.contentDescription = null
            quickActionButton.setAction(null)
            return
        }
        quickActionButton.visibility = View.VISIBLE
        quickActionButton.contentDescription = action.label
        quickActionButton.setAction(action.iconKind)
        quickActionButton.setProgress(0f)
    }

    private fun resetQuickActionPress() {
        val anim = quickActionPressAnimator
        quickActionPressAnimator = null
        anim?.cancel()
        quickActionPressed = false
        quickActionPressTarget = null
        quickActionPressCardId = null
        quickActionButton.setProgress(0f)
        quickActionButton.scaleX = 1f
        quickActionButton.scaleY = 1f
    }

    private fun beginQuickActionPress() {
        val action = currentCard()?.quickAction
        if (action == null || dozeAmount > 0.35f || visibility != View.VISIBLE) {
            quickActionPressed = false
            gestureStartedInQuickAction = false
            return
        }
        val prev = quickActionPressAnimator
        quickActionPressAnimator = null
        prev?.cancel()
        quickActionPressed = true
        quickActionTriggered = false
        quickActionPressTarget = action
        quickActionPressCardId = currentCard()?.id
        quickActionButton.scaleX = 0.92f
        quickActionButton.scaleY = 0.92f
        quickActionButton.setProgress(0f)
        if (action.longPress) {
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 600L
                interpolator = null
                addUpdateListener { quickActionButton.setProgress(it.animatedValue as Float) }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (quickActionPressAnimator !== animation) return
                        val target = quickActionPressTarget ?: return
                        if (quickActionPressed && !quickActionTriggered && dozeAmount <= 0.35f) {
                            quickActionTriggered = true
                            quickActionButton.setProgress(1f)
                            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            target.onClick.invoke()
                        }
                    }
                })
            }
            quickActionPressAnimator = anim
            anim.start()
        }
    }

    private fun finishQuickActionPress(cancel: Boolean) {
        val target = quickActionPressTarget
        val wasPressed = quickActionPressed
        val triggered = quickActionTriggered
        resetQuickActionPress()
        if (!cancel && wasPressed && !triggered && target != null && !target.longPress && dozeAmount <= 0.35f) {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            target.onClick.invoke()
        }
    }

    private fun isInsideQuickButton(localX: Float, localY: Float, slop: Float): Boolean {
        if (quickActionButton.visibility != View.VISIBLE) return false
        val w = quickActionButton.width
        val h = quickActionButton.height
        if (w <= 0 || h <= 0) return false
        var x = 0f
        var y = 0f
        var v: View? = quickActionButton
        while (v != null && v !== this) {
            x += v.left + v.translationX
            y += v.top + v.translationY
            v = v.parent as? View
        }
        if (v !== this) return false
        val cx = x + w * 0.5f
        val cy = y + h * 0.5f
        val r = max(w, h) * 0.5f + slop
        val dx = localX - cx
        val dy = localY - cy
        return dx * dx + dy * dy <= r * r
    }

    private fun quickActionHitAt(localX: Float, localY: Float): Boolean {
        if (dozeAmount > 0.35f) return false
        if (currentCard()?.quickAction == null) return false
        return isInsideQuickButton(localX, localY, dp(2f))
    }

    /**
     * 主岛内容宽度策略：优先级 图标 → 时间 → 快捷按钮 → 标题。
     * 宽度判定走 core.solvePillContent 纯函数：
     * - 标题列可用宽度小于 48dp 时整列隐藏，图标 / 时间 / 按钮均匀分布；
     * - 媒体卡放不下上一首 + 播放/暂停 + 下一首时只留播放/暂停；
     * - 让位变窄时隐藏「1/3」计数；时间与按钮放不下时先缩字号、再去按钮，保证计时数字完整。
     */
    private fun refreshPillContentMetrics(card: NowBarCard?) {
        if (card == null) return
        val hasMulti = cards.size > 1
        val wantsCount = hasMulti && card.kind != LockscreenNowBar.CardKind.MEDIA && !pillNarrowed
        val timeVisible = rightValueText.visibility == View.VISIBLE
        val quickVisible = quickActionBound
        val mediaVisible = card.kind == LockscreenNowBar.CardKind.MEDIA && mediaControlsRow.visibility == View.VISIBLE
        val padT = if (hasMulti) dpInt(4.5f) else dpInt(6f)
        val padB = if (hasMulti) dpInt(7.5f) else dpInt(6f)
        val prePadL = if (pillNarrowed) dpInt(8f) else dpInt(10f)
        val prePadR = when {
            pillNarrowed -> dpInt(10f)
            card.kind == LockscreenNowBar.CardKind.MEDIA -> dpInt(10f)
            hasMulti -> dpInt(12f)
            else -> dpInt(14f)
        }
        val iconLp = iconHost.layoutParams as LinearLayout.LayoutParams
        val iconWidth = (iconLp.width.takeIf { it > 0 }?.toFloat() ?: dp(32f))
        // 判定一律按标准间距和标准字号算，不读当前值：读当前值会在临界宽度上来回切换
        val timeWidth = if (timeVisible) {
            val text = rightValueText.text?.toString().orEmpty()
            val stable = buildString { for (c in text) append(if (c.isDigit()) '0' else c) }
            val paint = rightValueText.paint
            max(paint.measureText(text), paint.measureText(stable)) *
                (rightValueBaseTextPx / rightValueText.textSize)
        } else {
            0f
        }
        val pillWidth = activeCardRect.width()
        val decision = if (pillWidth > 0f) {
            LockscreenNowBar.solvePillContent(
                pillWidthPx = pillWidth,
                density = density,
                hasIcon = true,
                iconWidthPx = iconWidth,
                iconEndMarginPx = dp(9f),
                padLeftPx = prePadL.toFloat(),
                padRightPx = prePadR.toFloat(),
                hasTime = timeVisible,
                timeWidthPx = timeWidth,
                hasQuickAction = quickVisible,
                quickActionWidthPx = if (quickVisible) dp(32f) else 0f,
                hasStackCount = wantsCount,
                stackCountWidthPx = dp(30f),
                stackCountMarginPx = dp(5f),
                isMedia = mediaVisible,
                mediaFullWidthPx = dp(84f),
                mediaCompactWidthPx = dp(32f),
                rightSlotMarginStartPx = dp(6f),
                titleMinWidthDp = LockscreenNowBar.TITLE_MIN_WIDTH_DP,
            )
        } else {
            LockscreenNowBar.PillContentDecision(
                showTitle = true,
                showStackCount = wantsCount,
                showQuickAction = quickVisible,
                compactMediaControls = false,
                evenlyDistribute = false,
            )
        }

        if (wantsCount && decision.showStackCount) {
            stackCountPill.text = "${activeIndex + 1}/${cards.size}"
            stackCountPill.visibility = View.VISIBLE
        } else {
            stackCountPill.visibility = View.GONE
        }
        if (mediaVisible) {
            mediaPrevBtn.visibility = if (decision.compactMediaControls) View.GONE else View.VISIBLE
            mediaNextBtn.visibility = if (decision.compactMediaControls) View.GONE else View.VISIBLE
        } else {
            mediaPrevBtn.visibility = View.VISIBLE
            mediaNextBtn.visibility = View.VISIBLE
        }
        textCol.visibility = if (decision.showTitle) View.VISIBLE else View.GONE
        quickActionButton.visibility = if (decision.showQuickAction) View.VISIBLE else View.GONE
        val timeTextPx = rightValueBaseTextPx * decision.timeScale
        if (abs(rightValueText.textSize - timeTextPx) > 0.1f) {
            rightValueText.setTextSize(TypedValue.COMPLEX_UNIT_PX, timeTextPx)
        }

        val hasRightSlot = mediaControlsRow.visibility == View.VISIBLE ||
            rightValueText.visibility == View.VISIBLE ||
            stackCountPill.visibility == View.VISIBLE ||
            quickActionButton.visibility == View.VISIBLE
        rightSlot.visibility = if (hasRightSlot) View.VISIBLE else View.GONE

        val rightLp = rightSlot.layoutParams as LinearLayout.LayoutParams
        val valueLp = rightValueText.layoutParams as LinearLayout.LayoutParams
        var padL = prePadL
        var padR = prePadR
        val oldIconMargin = iconLp.marginEnd
        val oldRight = Triple(rightLp.width, rightLp.weight, rightLp.marginStart)
        val oldValue = valueLp.width to valueLp.weight
        if (decision.evenlyDistribute) {
            padL = dpInt(LockscreenNowBar.COMPACT_PAD_DP)
            padR = dpInt(LockscreenNowBar.COMPACT_PAD_DP)
            iconLp.marginEnd = dpInt(LockscreenNowBar.COMPACT_ICON_MARGIN_DP)
            rightLp.width = 0
            rightLp.weight = 1f
            rightLp.marginStart = 0
            rightSlot.gravity = Gravity.CENTER_VERTICAL or Gravity.END
            if (rightValueText.visibility == View.VISIBLE) {
                // 按钮占固定宽度，剩下的全给时间并居中
                valueLp.width = 0
                valueLp.weight = 1f
                rightValueText.gravity = Gravity.CENTER
            } else {
                valueLp.width = LinearLayout.LayoutParams.WRAP_CONTENT
                valueLp.weight = 0f
            }
        } else {
            iconLp.marginEnd = dpInt(9f)
            rightLp.width = LinearLayout.LayoutParams.WRAP_CONTENT
            rightLp.weight = 0f
            rightLp.marginStart = dpInt(6f)
            rightSlot.gravity = Gravity.CENTER_VERTICAL
            valueLp.width = LinearLayout.LayoutParams.WRAP_CONTENT
            valueLp.weight = 0f
            rightValueText.gravity = Gravity.CENTER_VERTICAL or Gravity.END
        }
        // 没变就不重设，避免每次布局都再触发一轮 requestLayout
        if (iconLp.marginEnd != oldIconMargin) iconHost.layoutParams = iconLp
        if (Triple(rightLp.width, rightLp.weight, rightLp.marginStart) != oldRight) rightSlot.layoutParams = rightLp
        if (valueLp.width to valueLp.weight != oldValue) rightValueText.layoutParams = valueLp
        if (contentRow.paddingLeft != padL ||
            contentRow.paddingTop != padT ||
            contentRow.paddingBottom != padB ||
            contentRow.paddingRight != padR
        ) {
            contentRow.setPadding(padL, padT, padR, padB)
        }
    }

    private fun invokeMediaAction(kind: NowBarIconKind) {
        if (dozeAmount > 0.65f) return
        val card = currentCard() ?: return
        card.actions.firstOrNull { it.iconKind == kind }?.onClick?.invoke()
    }

    private fun invokeMediaToggleAction() {
        if (dozeAmount > 0.65f) return
        val card = currentCard() ?: return
        card.actions.firstOrNull {
            it.iconKind == NowBarIconKind.PLAY || it.iconKind == NowBarIconKind.PAUSE
        }?.onClick?.invoke()
    }

    private fun updateChronometerText(card: NowBarCard) {
        val elapsed = SystemClock.elapsedRealtime()
        val ms = if (card.chronometerCountDown) {
            (card.chronometerBase - elapsed).coerceAtLeast(0L)
        } else {
            (elapsed - card.chronometerBase).coerceAtLeast(0L)
        }
        rightValueText.text = formatDuration(ms)
    }

    // ── 双层硬件材质与 120Hz 连续前景色同步 ──────────────────────────────

    private fun ensureBlurHostMaterial(force: Boolean) {
        val needBlur = config.material != LockscreenNowBar.MATERIAL_SOLID
        if (!force && blurHostConfiguredForMaterial == config.material) return
        LockscreenCompat.configureBlurHost(blurHost, enabled = needBlur)
        blurHostConfiguredForMaterial = config.material
    }

    private fun clearAllHardwareMaterials() {
        blurHostConfiguredForMaterial = null
        LockscreenCompat.clearBlurHost(blurHost)
        LockscreenCompat.updateFullscreenBlurBackdrop(fullscreenBackdropView, false, 1f, 0f)
        cardShell.clearHardwareMaterial()
        stackCard1.clearHardwareMaterial()
        stackCard2.clearHardwareMaterial()
        clearAllCircleShell.clearHardwareMaterial()
        leftSideIcon.clearHardwareMaterial()
        rightSideIcon.clearHardwareMaterial()
        leftSideIcon.surfaceApplied = false
        rightSideIcon.surfaceApplied = false
        for (shell in fullscreenShells) {
            shell.clearHardwareMaterial()
        }
    }

    private fun applySurfaceAndForeground(fullSurfaceReset: Boolean) {
        ensureBlurHostMaterial(force = fullSurfaceReset)
        val effDark = (systemDarkProgress + (1f - systemDarkProgress) * dozeAmount).coerceIn(0f, 1f)

        cardShell.updateSurface(
            material = config.material,
            darkProgress = systemDarkProgress,
            doze = dozeAmount,
            fullReset = fullSurfaceReset,
            shadowAlphaScale = 1f,
            nativeColor1 = nativeBlendColor1,
            nativeMode1 = nativeBlendMode1,
            nativeColor2 = nativeBlendColor2,
            nativeMode2 = nativeBlendMode2,
            nativeGlassParams = nativeGlassParams,
        )
        if (cards.size > 1) {
            stackCard1.updateSurface(
                material = config.material,
                darkProgress = systemDarkProgress,
                doze = dozeAmount,
                fullReset = fullSurfaceReset,
                shadowAlphaScale = 0.45f,
                nativeColor1 = nativeBlendColor1,
                nativeMode1 = nativeBlendMode1,
                nativeColor2 = nativeBlendColor2,
                nativeMode2 = nativeBlendMode2,
                nativeGlassParams = nativeGlassParams,
            )
        }
        if (cards.size >= 3) {
            stackCard2.updateSurface(
                material = config.material,
                darkProgress = systemDarkProgress,
                doze = dozeAmount,
                fullReset = fullSurfaceReset,
                shadowAlphaScale = 0.25f,
                nativeColor1 = nativeBlendColor1,
                nativeMode1 = nativeBlendMode1,
                nativeColor2 = nativeBlendColor2,
                nativeMode2 = nativeBlendMode2,
                nativeGlassParams = nativeGlassParams,
            )
        }

        if (fullscreenOpen || expandSpring.value > 0.01f) {
            LockscreenCompat.updateFullscreenBlurBackdrop(
                backdrop = fullscreenBackdropView,
                enabled = true,
                effDark = effDark,
                progress = expandSpring.value.coerceIn(0f, 1f),
            )
            if (clearAllCircleShell.visibility == View.VISIBLE) {
                clearAllCircleShell.updateSurface(
                    material = config.material,
                    darkProgress = systemDarkProgress,
                    doze = dozeAmount,
                    fullReset = fullSurfaceReset,
                    shadowAlphaScale = 0.85f,
                    nativeColor1 = nativeBlendColor1,
                    nativeMode1 = nativeBlendMode1,
                    nativeColor2 = nativeBlendColor2,
                    nativeMode2 = nativeBlendMode2,
                    nativeGlassParams = nativeGlassParams,
                )
            }
            for (shell in fullscreenShells) {
                shell.updateSurface(
                    material = config.material,
                    darkProgress = systemDarkProgress,
                    doze = dozeAmount,
                    fullReset = fullSurfaceReset,
                    shadowAlphaScale = 0.85f,
                    nativeColor1 = nativeBlendColor1,
                    nativeMode1 = nativeBlendMode1,
                    nativeColor2 = nativeBlendColor2,
                    nativeMode2 = nativeBlendMode2,
                    nativeGlassParams = nativeGlassParams,
                )
            }
        }

        contentRow.alpha = lerp(1f, 0.88f, dozeAmount)
        for (bubble in arrayOf(leftSideIcon, rightSideIcon)) {
            if (!bubble.surfaceApplied) continue
            applyBubbleSurface(bubble, fullReset = fullSurfaceReset)
        }
        applyForegroundColors(effDark)
    }

    private fun applyBubbleSurface(bubble: SideIconBubble, fullReset: Boolean) {
        bubble.updateSurface(
            material = config.material,
            darkProgress = systemDarkProgress,
            doze = dozeAmount,
            fullReset = fullReset,
            shadowAlphaScale = 0.55f,
            nativeColor1 = nativeBlendColor1,
            nativeMode1 = nativeBlendMode1,
            nativeColor2 = nativeBlendColor2,
            nativeMode2 = nativeBlendMode2,
            nativeGlassParams = nativeGlassParams,
        )
        bubble.setContentTintAlpha(lerp(1f, 0.88f, dozeAmount))
    }

    private fun applyForegroundColors(
        effDark: Float = (systemDarkProgress + (1f - systemDarkProgress) * dozeAmount).coerceIn(0f, 1f),
    ) {
        val card = currentCard()
        val awakePrimary = lerpColor(0xFF000000.toInt(), 0xE6FFFFFF.toInt(), effDark)
        val awakeSecondary = lerpColor(0x99000000.toInt(), 0x8CFFFFFF.toInt(), effDark)
        val aodPrimary = 0xE0FFFFFF.toInt()
        val aodSecondary = 0x99FFFFFF.toInt()

        val primaryFg = lerpColor(awakePrimary, aodPrimary, dozeAmount)
        val secondaryFg = lerpColor(awakeSecondary, aodSecondary, dozeAmount)

        titleView.setTextColor(primaryFg)
        subtitleView.setTextColor(secondaryFg)

        val timerStyle = card?.kind == LockscreenNowBar.CardKind.TIMER_RECORDER ||
            (card?.kind == LockscreenNowBar.CardKind.LIVE_ISLAND &&
                card.badgeText.isNullOrBlank() && card.chronometerBase > 0L)
        when {
            timerStyle -> {
                val amber = lerpColor(0xFFD97706.toInt(), 0xFFFBBF24.toInt(), effDark)
                rightValueText.setTextColor(lerpColor(amber, 0xCCFBBF24.toInt(), dozeAmount))
                rightValueText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            }
            else -> {
                rightValueText.setTextColor(secondaryFg)
                rightValueText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
            }
        }

        val btnBg = lerpColor(0x12000000, 0x22FFFFFF, effDark)
        val finalBtnBg = lerpColor(btnBg, 0x16FFFFFF, dozeAmount)
        mediaPrevBtn.setColors(bgColor = Color.TRANSPARENT, fgColor = primaryFg)
        mediaPlayBtn.setColors(bgColor = finalBtnBg, fgColor = primaryFg)
        mediaNextBtn.setColors(bgColor = Color.TRANSPARENT, fgColor = primaryFg)
        quickActionButton.setColors(bgColor = finalBtnBg, fgColor = primaryFg, progressColor = primaryFg)

        val pillBg = lerpColor(0x12000000, 0x20FFFFFF, effDark)
        stackCountPill.setTextColor(secondaryFg)
        stackCountPill.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(8f)
            setColor(lerpColor(pillBg, 0x14FFFFFF, dozeAmount))
        }
        pillPageDots.setColors(
            activeColor = lerpColor(primaryFg, 0xCCFFFFFF.toInt(), dozeAmount),
            inactiveColor = lerpColor(
                lerpColor(0x36000000, 0x45FFFFFF, effDark),
                0x33FFFFFF,
                dozeAmount,
            ),
        )
    }

    // ── 几何求解与布局（底部快捷对齐） ────────────────────────────────────

    private fun recomputeLayout(forceRequest: Boolean) {
        main.removeCallbacks(deferredRecompute)
        if (cards.isEmpty()) return
        if (isInLayout) {
            // 排版进行中（如快捷按钮位置变化的回调）改尺寸，重新测量的请求会被系统丢掉：等这次排版结束再算。
            // 要先于宽高判断：首次排版时按钮的回调比本视图拿到宽高更早，直接返回就丢了新位置
            main.post(deferredRecompute)
            return
        }
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        solveLayout(w, h)
        if (forceRequest) {
            requestLayout()
            invalidate()
        }
    }

    /** 按 [w]×[h] 求解，并把结果写进各子视图的布局参数；没有卡片时不动。 */
    private fun solveLayout(w: Float, h: Float) {
        if (cards.isEmpty()) return

        val resolvedSensor = sensor ?: FingerprintQuickGeometry.resolveFingerSensor(w, h)
        val sideSelection = LockscreenNowBar.selectSideIcons(cards.map { it.kind }, activeIndex)
        val solved = LockscreenNowBarGeometry.solve(
            screenWidthPx = w,
            screenHeightPx = h,
            density = density,
            widthPercent = config.widthPercent,
            heightDp = config.heightDp,
            bottomOffsetDp = config.bottomOffsetDp,
            cornerRadiusDp = config.cornerRadiusDp,
            alignShortcuts = config.alignShortcuts,
            sensor = resolvedSensor,
            shortcuts = shortcutMetrics ?: LockscreenNowBarGeometry.defaultShortcuts(w, h, density),
            sideIcons = sideSelection.demand,
        )
        layoutSolved = solved
        pillNarrowed = solved.leftSideIconRect != null || solved.rightSideIconRect != null

        val rect = solved.collapsedRect
        activeCardRect.set(rect.left, rect.top, rect.right, rect.bottom)
        val cornerR = solved.collapsedRadiusPx

        val targetW = activeCardRect.width().roundToInt().coerceAtLeast(1)
        val targetH = activeCardRect.height().roundToInt().coerceAtLeast(1)
        cardShell.setCornerRadius(cornerR)
        applyShellBounds(cardShell, activeCardRect.left, activeCardRect.top, targetW, targetH)
        cardShell.updateSdfSize(targetW.toFloat(), targetH.toFloat())

        if (cards.size > 1) {
            val w1 = (targetW * 0.92f).roundToInt().coerceAtLeast(1)
            val l1 = activeCardRect.centerX() - w1 * 0.5f
            val t1 = activeCardRect.top - dp(5.5f)
            stack1Rect.set(l1, t1, l1 + w1, t1 + targetH)
            if (!fullscreenOpen && expandSpring.value <= 0.02f) {
                stackCard1.visibility = View.VISIBLE
                stackCard1.alpha = lerp(0.84f, 0.52f, dozeAmount)
            }
            stackCard1.setCornerRadius((cornerR - dp(2f)).coerceAtLeast(dp(12f)))
            applyShellBounds(stackCard1, l1, t1, w1, targetH)
            stackCard1.pivotX = w1 * 0.5f
            stackCard1.pivotY = activeCardRect.centerY() - t1
            stackCard1.updateSdfSize(w1.toFloat(), targetH.toFloat())
        } else {
            stackCard1.visibility = View.GONE
            stack1Rect.setEmpty()
        }

        if (cards.size >= 3) {
            val w2 = (targetW * 0.84f).roundToInt().coerceAtLeast(1)
            val l2 = activeCardRect.centerX() - w2 * 0.5f
            val t2 = activeCardRect.top - dp(10.5f)
            stack2Rect.set(l2, t2, l2 + w2, t2 + targetH)
            if (!fullscreenOpen && expandSpring.value <= 0.02f) {
                stackCard2.visibility = View.VISIBLE
                stackCard2.alpha = lerp(0.56f, 0.30f, dozeAmount)
            }
            stackCard2.setCornerRadius((cornerR - dp(4f)).coerceAtLeast(dp(10f)))
            applyShellBounds(stackCard2, l2, t2, w2, targetH)
            stackCard2.pivotX = w2 * 0.5f
            stackCard2.pivotY = activeCardRect.centerY() - t2
            stackCard2.updateSdfSize(w2.toFloat(), targetH.toFloat())
        } else {
            stackCard2.visibility = View.GONE
            stack2Rect.setEmpty()
        }

        val baseIconSize = (targetH - dp(18f)).roundToInt().coerceIn(dpInt(26f), dpInt(36f))
        val iconSize = if (pillNarrowed) min(baseIconSize, dpInt(26f)).coerceAtLeast(dpInt(22f)) else baseIconSize
        val iconLp = iconHost.layoutParams
        if (iconLp.width != iconSize || iconLp.height != iconSize) {
            iconLp.width = iconSize
            iconLp.height = iconSize
            iconHost.layoutParams = iconLp
        }

        syncSideIcons(sideSelection, solved)
        refreshPillContentMetrics(currentCard())

        if (fullscreenOpen) {
            val cardW = (w - fullscreenColumn.paddingLeft - fullscreenColumn.paddingRight).coerceAtLeast(dp(240f))
            for (shell in fullscreenShells) {
                val hPx = shell.height.takeIf { it > 0 }?.toFloat() ?: dp(92f)
                shell.updateSdfSize(cardW, hPx)
            }
        }

        onLayoutBoundsChanged(if (config.avoidNotifications) solved.notificationMaxBottomPx else 0f)
    }

    // ── 两侧活动缩略图标：定位、绑定与显隐 ────────────────────────────────

    private fun syncSideIcons(selection: LockscreenNowBar.SideIcons, solved: LockscreenNowBarLayout) {
        val leftCard = selection.leftIndex?.let { cards.getOrNull(it) }
        val rightCard = selection.rightIndex?.let { cards.getOrNull(it) }
        bindSideBubble(leftSideIcon, solved.leftSideIconRect, leftCard)
        bindSideBubble(rightSideIcon, solved.rightSideIconRect, rightCard)
    }

    private fun bindSideBubble(
        bubble: SideIconBubble,
        rect: ScreenRect?,
        card: NowBarCard?,
    ) {
        if (rect == null || card == null || visibility != View.VISIBLE) {
            hideSideBubble(bubble)
            return
        }
        val sizePx = rect.width.roundToInt().coerceAtLeast(1)
        val leftInt = rect.left.roundToInt()
        val topInt = rect.top.roundToInt()
        val lp = bubble.layoutParams as LayoutParams
        if (lp.width != sizePx || lp.height != sizePx || lp.leftMargin != leftInt || lp.topMargin != topInt) {
            lp.width = sizePx
            lp.height = sizePx
            lp.leftMargin = leftInt
            lp.topMargin = topInt
            bubble.layoutParams = lp
        }
        val wasVisible = bubble.visibility == View.VISIBLE
        bubble.hasSlot = true
        bubble.setCornerRadius(sizePx * 0.5f)
        bubble.setDiameter(sizePx)
        bubble.updateSdfSize(sizePx.toFloat(), sizePx.toFloat())
        // 与主岛同一条件：只对敏感卡脱敏，媒体封面这类照常显示
        bubble.bindCard(card, redacted = config.privacyRedact && card.sensitive && deviceLocked)
        if (!wasVisible) {
            bubble.cancelSwapAnimator()
            bubble.visibility = View.VISIBLE
            bubble.alpha = 1f
            bubble.scaleX = 1f
            bubble.scaleY = 1f
            bubble.translationX = 0f
            bubble.translationY = 0f
            bubble.surfaceApplied = false
        }
        if (!bubble.surfaceApplied) {
            applyBubbleSurface(bubble, fullReset = true)
            bubble.surfaceApplied = true
        }
        if (fullscreenOpen || expandSpring.value > 0.05f) {
            bubble.visibility = View.INVISIBLE
        }
    }

    private fun hideSideBubble(bubble: SideIconBubble) {
        if (bubble.hasSlot) bubble.cancelSwapAnimator()
        bubble.hasSlot = false
        if (bubble.surfaceApplied) {
            bubble.clearHardwareMaterial()
            bubble.surfaceApplied = false
        }
        if (bubble.visibility != View.GONE) bubble.visibility = View.GONE
        bubble.alpha = 1f
        bubble.scaleX = 1f
        bubble.scaleY = 1f
        bubble.translationX = 0f
        bubble.translationY = 0f
    }

    private fun hideSideIcons() {
        hideSideBubble(leftSideIcon)
        hideSideBubble(rightSideIcon)
        gestureStartedInSideIcon = SIDE_NONE
        sideIconPressCancelled = false
        sideIconTargetId = null
    }

    /** 退出全屏 / 恢复胶囊时把两侧图标恢复到正常亮态（不打断正在跑的换内容动画）。 */
    private fun restoreSideIconsVisual() {
        for (bubble in arrayOf(leftSideIcon, rightSideIcon)) {
            if (!bubble.hasSlot || cards.isEmpty() || visibility != View.VISIBLE) {
                if (!bubble.hasSlot) bubble.visibility = View.GONE
                continue
            }
            bubble.visibility = View.VISIBLE
            bubble.translationX = 0f
            bubble.translationY = 0f
            if (!bubble.isSwapAnimating) {
                bubble.alpha = 1f
                bubble.scaleX = 1f
                bubble.scaleY = 1f
            }
        }
    }

    private fun hasVisibleSideIcons(): Boolean =
        leftSideIcon.visibility == View.VISIBLE || rightSideIcon.visibility == View.VISIBLE

    /**
     * 两侧缩略图命中检测：热区比图标外扁 6dp，但不压主岛（靠近主岛一侧截到主岛边缘外）。
     * 返回 `SIDE_NONE` / `SIDE_LEFT` / `SIDE_RIGHT`。
     */
    private fun sideIconHitAt(localX: Float, localY: Float): Int {
        val solved = layoutSolved ?: return SIDE_NONE
        val slop = dp(6f)
        val pill = solved.collapsedRect
        val leftRect = solved.leftSideIconRect
        if (leftRect != null && leftSideIcon.visibility == View.VISIBLE) {
            val left = leftRect.left - slop
            val right = min(leftRect.right + slop, pill.left - 0.5f)
            val top = leftRect.top - slop
            val bottom = leftRect.bottom + slop
            if (localX >= left && localX <= right && localY >= top && localY <= bottom) return SIDE_LEFT
        }
        val rightRect = solved.rightSideIconRect
        if (rightRect != null && rightSideIcon.visibility == View.VISIBLE) {
            val left = max(rightRect.left - slop, pill.right + 0.5f)
            val right = rightRect.right + slop
            val top = rightRect.top - slop
            val bottom = rightRect.bottom + slop
            if (localX >= left && localX <= right && localY >= top && localY <= bottom) return SIDE_RIGHT
        }
        return SIDE_NONE
    }

    private fun sideIconBubble(side: Int): SideIconBubble? = when (side) {
        SIDE_LEFT -> leftSideIcon
        SIDE_RIGHT -> rightSideIcon
        else -> null
    }

    /**
     * 点击侧边缩略图切到那一个活动：主岛沿点击方向滑入（复用现有弹簧），
     * 被点图标做一次缩放 / 淡入换成新内容；快速连点每次重新绑定并取消上一个动画，不留残影。
     */
    private fun switchToSideIcon(side: Int, targetIndex: Int) {
        if (fullscreenOpen || dozeAmount > 0.65f) return
        if (targetIndex !in cards.indices || targetIndex == activeIndex) return
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        val fromRight = side == SIDE_RIGHT
        occupancy.onManualSelect(cards[targetIndex].id)
        activeIndex = targetIndex
        scheduleAutoReturn()
        bindCurrentCard()
        recomputeLayout(forceRequest = true)
        cardShell.alpha = 1f
        pillOffsetXSpring.cancel()
        pillOffsetYSpring.cancel()
        pillOffsetXSpring.snapTo(if (fromRight) dp(34f) else -dp(34f), notifyEnd = false)
        pillOffsetXSpring.animateTo(0f, MiuiSpring.FLIP_DAMPING, MiuiSpring.FLIP_RESPONSE)
        pillOffsetYSpring.snapTo(0f, notifyEnd = false)
        pillScaleSpring.snapTo(0.95f, notifyEnd = false)
        pillScaleSpring.animateTo(1f, MiuiSpring.FLIP_DAMPING, MiuiSpring.FLIP_RESPONSE)
        animateDeckLiftToZero()
        val clicked = sideIconBubble(side)
        if (clicked != null && clicked.hasSlot) {
            clicked.playSwapIn()
        }
    }

    private fun applyShellBounds(shell: MiuiCardShellView, left: Float, top: Float, widthPx: Int, heightPx: Int) {
        val lp = shell.layoutParams as LayoutParams
        val leftInt = left.roundToInt()
        val topInt = top.roundToInt()
        if (lp.width != widthPx || lp.height != heightPx || lp.leftMargin != leftInt || lp.topMargin != topInt) {
            lp.width = widthPx
            lp.height = heightPx
            lp.leftMargin = leftInt
            lp.topMargin = topInt
            shell.layoutParams = lp
        }
    }

    private fun resolveSystemBarHeight(name: String, fallbackPx: Int): Int {
        val id = resources.getIdentifier(name, "dimen", "android")
        return if (id != 0) runCatching { resources.getDimensionPixelSize(id) }.getOrDefault(fallbackPx) else fallbackPx
    }

    // ── 工具函数 ──────────────────────────────────────────────────────────

    private fun isInsideRect(r: RectF, x: Float, y: Float, slop: Float): Boolean =
        !r.isEmpty && x >= r.left - slop && x <= r.right + slop && y >= r.top - slop && y <= r.bottom + slop

    private fun dp(v: Float): Float = v * density
    private fun dpInt(v: Float): Int = (v * density).roundToInt()

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t.coerceIn(0f, 1f)

    private fun lerpColor(from: Int, to: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        val a = (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * k).roundToInt().coerceIn(0, 255)
        val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * k).roundToInt().coerceIn(0, 255)
        val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * k).roundToInt().coerceIn(0, 255)
        val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * k).roundToInt().coerceIn(0, 255)
        return Color.argb(a, r, g, b)
    }

    private fun formatDuration(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    private fun formatRelativeTime(timestampMs: Long): String {
        if (timestampMs <= 0L) return ""
        val diffMin = ((System.currentTimeMillis() - timestampMs) / 60_000L).coerceAtLeast(0L)
        return when {
            diffMin < 1L -> "刚刚"
            diffMin < 60L -> "${diffMin}分钟前"
            diffMin < 1440L -> "${diffMin / 60L}小时前"
            else -> "${diffMin / 1440L}天前"
        }
    }

    // ── 子视图：同 App 分组原地展开/收起宿主 ─────────────────────────────

    /**
     * 对照 HyperOS 4 `NotificationChildrenContainer` + `NotificationChildrenContainerInjectorImpl` 实测：
     * - 展开/收起是 `GROUP_EXPANSION_CHANGED` 事件，时长 360ms，子通知位置/缩放/透明度走 FAST_OUT_SLOW_IN；
     * - 收起态子通知叠在摘要卡下，缩放 `1 - 0.05 × 层级`、透明度 0；
     * - 摘要卡与第一条子通知之间的交接走 `PhysicBasedInterpolator(damping 0.99, response 0.2)`，
     *   在动画最前段完成；
     * - 分组高度随进度连续变化，下方卡片同步补位，不重建列表。
     */
    private inner class GroupMorphHost(
        context: Context,
        initiallyExpanded: Boolean,
    ) : FrameLayout(context) {
        val collapsedLayer = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
        }
        val expandedLayer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        var headerView: View? = null
        val childViews = ArrayList<View>()
        var onExpandedChanged: ((Boolean) -> Unit)? = null

        var expanded: Boolean = initiallyExpanded
            private set
        /** 位置进度：0 = 收起叠放，1 = 完全展开。 */
        private var fraction: Float = if (initiallyExpanded) 1f else 0f
        /** 摘要卡可见度（交接曲线）。 */
        private var summaryAlpha: Float = if (initiallyExpanded) 0f else 1f
        private var animator: ValueAnimator? = null
        private val positionCurve = PathInterpolator(0.4f, 0f, 0.2f, 1f)

        init {
            clipChildren = false
            clipToPadding = false
            addView(expandedLayer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(collapsedLayer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

        fun setExpanded(expand: Boolean) {
            if (expand == expanded) return
            expanded = expand
            onExpandedChanged?.invoke(expand)
            animator?.cancel()
            val fromF = fraction
            val toF = if (expand) 1f else 0f
            val fromSummary = summaryAlpha
            val toSummary = if (expand) 0f else 1f
            // 中途反向时按剩余行程折算时长（对照 ViewState.cancelAnimatorAndGetNewDuration）
            val span = abs(toF - fromF).coerceIn(0f, 1f)
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = (GROUP_EXPAND_DURATION_MS * span).toLong().coerceAtLeast(120L)
                interpolator = null // 线性时间，曲线在下面分别套用
                addUpdateListener {
                    val t = it.animatedFraction
                    fraction = lerp(fromF, toF, positionCurve.getInterpolation(t))
                    summaryAlpha = lerp(fromSummary, toSummary, groupHandoffCurve(t))
                    syncVisualState()
                    requestLayout()
                }
                start()
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            val childW = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY)
            val unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            collapsedLayer.measure(childW, unspecified)
            expandedLayer.measure(childW, unspecified)
            val h = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
                // 删除补位动画会直接给定高度
                MeasureSpec.getSize(heightMeasureSpec)
            } else {
                lerp(
                    collapsedLayer.measuredHeight.toFloat(),
                    expandedLayer.measuredHeight.toFloat(),
                    fraction,
                ).roundToInt()
            }
            setMeasuredDimension(w, h)
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            collapsedLayer.layout(0, 0, collapsedLayer.measuredWidth, collapsedLayer.measuredHeight)
            expandedLayer.layout(0, 0, expandedLayer.measuredWidth, expandedLayer.measuredHeight)
            syncVisualState()
        }

        fun syncVisualState() {
            val f = fraction.coerceIn(0f, 1f)
            val sa = summaryAlpha.coerceIn(0f, 1f)
            collapsedLayer.alpha = sa
            collapsedLayer.visibility = if (sa > 0.01f) View.VISIBLE else View.INVISIBLE
            expandedLayer.visibility = if (f > 0.001f) View.VISIBLE else View.INVISIBLE
            headerView?.let {
                it.alpha = f
                it.translationY = -dp(6f) * (1f - f)
            }
            for ((i, c) in childViews.withIndex()) {
                val depth = min(i, 2)
                c.pivotX = c.width * 0.5f
                c.pivotY = 0f
                // 收起态叠放位置：摘要卡顶部下移 4dp × 层级
                c.translationY = (depth * dp(4f) - c.top) * (1f - f)
                val sc = lerp(1f - depth * 0.05f, 1f, f)
                c.scaleX = sc
                c.scaleY = sc
                c.alpha = f
                c.translationZ = -dp(0.5f) * i * (1f - f)
            }
        }
    }

    // ── 子视图：锁屏安全跑马灯文本（对齐 KeyguardIndicationTextView） ───────

    private inner class MarqueeTextView(context: Context) : TextView(context) {
        var marqueeActive: Boolean = false
            set(value) {
                if (field == value) return
                field = value
                ellipsize = if (value) TextUtils.TruncateAt.MARQUEE else TextUtils.TruncateAt.END
                isSelected = value
                isHorizontalFadingEdgeEnabled = value
                if (value) {
                    setFadingEdgeLength(dpInt(14f))
                }
            }

        init {
            isSingleLine = true
            maxLines = 1
            marqueeRepeatLimit = -1
            includeFontPadding = false
            ellipsize = TextUtils.TruncateAt.END
        }

        override fun isFocused(): Boolean = marqueeActive

        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(if (marqueeActive) true else hasWindowFocus)
        }
    }

    // ── 子视图：双层 MiuiX 卡片壳（独立 backdropView + 前景内容） ──────────

    private open inner class MiuiCardShellView(
        context: Context,
        private val isStackPeek: Boolean,
    ) : FrameLayout(context) {

        private var cornerRadiusPx: Float = dp(24f)
        private var hardwareActive: Boolean = false
        private var currentMaterial: String = LockscreenNowBar.DEFAULT_MATERIAL
        private var currentEffDark: Float = 1f
        private var currentDoze: Float = 0f

        // 材质底板只跟随外壳尺寸，绝不参与 WRAP_CONTENT 测量：
        // 原生 View 在 AT_MOST 下会取满可用高度，全屏列表（ScrollView fillViewport）里
        // 第一张卡会因此被撑成整屏，后面的卡全被挤出视口。
        private val backdropView: View = object : View(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                setMeasuredDimension(exactOrZero(widthMeasureSpec), exactOrZero(heightMeasureSpec))
            }
        }.apply {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                }
            }
            clipToOutline = true
        }

        private val fallbackDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
        }

        init {
            clipChildren = true
            clipToPadding = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                }
            }
            clipToOutline = true
            addView(backdropView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }

        private fun exactOrZero(spec: Int): Int =
            if (MeasureSpec.getMode(spec) == MeasureSpec.EXACTLY) MeasureSpec.getSize(spec) else 0

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            // 外壳高度由内容决定后，再把底板精确铺满外壳
            val mw = measuredWidth
            val mh = measuredHeight
            if (backdropView.measuredWidth != mw || backdropView.measuredHeight != mh) {
                backdropView.measure(
                    MeasureSpec.makeMeasureSpec(mw, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(mh, MeasureSpec.EXACTLY),
                )
            }
        }

        fun setCornerRadius(radiusPx: Float) {
            if (abs(cornerRadiusPx - radiusPx) < 0.5f) return
            cornerRadiusPx = radiusPx
            fallbackDrawable.cornerRadius = radiusPx
            invalidateOutline()
            backdropView.invalidateOutline()
        }

        fun updateSdfSize(w: Float, h: Float) {
            if (hardwareActive && currentMaterial == LockscreenNowBar.MATERIAL_GLASS) {
                LockscreenCompat.updateMiuiGlassSdfSize(backdropView, w, h)
            }
        }

        fun clearHardwareMaterial() {
            hardwareActive = false
            LockscreenCompat.clearElementSurface(backdropView, shadowHost = this)
        }

        fun updateSurface(
            material: String,
            darkProgress: Float,
            doze: Float,
            fullReset: Boolean,
            shadowAlphaScale: Float,
            nativeColor1: Int?,
            nativeMode1: Int?,
            nativeColor2: Int?,
            nativeMode2: Int?,
            nativeGlassParams: FloatArray?,
        ) {
            val materialChanged = currentMaterial != material
            currentMaterial = material
            currentDoze = doze.coerceIn(0f, 1f)
            currentEffDark = (darkProgress.coerceIn(0f, 1f) + (1f - darkProgress.coerceIn(0f, 1f)) * currentDoze)
                .coerceIn(0f, 1f)

            val needFullApply = fullReset || materialChanged || (!hardwareActive && material != LockscreenNowBar.MATERIAL_SOLID)
            if (needFullApply) {
                hardwareActive = LockscreenCompat.applyElementSurface(
                    backdropView = backdropView,
                    material = material,
                    darkProgress = darkProgress,
                    dozeAmount = currentDoze,
                    shadowHost = this,
                    shadowAlphaScale = shadowAlphaScale,
                    nativeColor1 = nativeColor1,
                    nativeMode1 = nativeMode1,
                    nativeColor2 = nativeColor2,
                    nativeMode2 = nativeMode2,
                    nativeGlassParams = nativeGlassParams,
                )
            } else if (hardwareActive) {
                LockscreenCompat.updateElementBlendFrame(
                    backdropView = backdropView,
                    material = material,
                    darkProgress = darkProgress,
                    dozeAmount = currentDoze,
                    shadowHost = this,
                    shadowAlphaScale = shadowAlphaScale,
                    nativeColor1 = nativeColor1,
                    nativeMode1 = nativeMode1,
                    nativeColor2 = nativeColor2,
                    nativeMode2 = nativeMode2,
                    nativeGlassParams = nativeGlassParams,
                )
            }

            if (hardwareActive) {
                if (backdropView.background != null) {
                    backdropView.background = null
                }
            } else {
                val base = lerpColor(miuiTokens.solidLightBg, miuiTokens.solidDarkBg, currentEffDark)
                val fill = if (currentDoze > 0.01f) {
                    lerpColor(base, 0xCC121417.toInt(), currentDoze)
                } else {
                    base
                }
                val strokeColor = if (isStackPeek) {
                    lerpColor(0x1A000000, 0x1EFFFFFF, currentEffDark)
                } else {
                    lerpColor(0x22000000, 0x26FFFFFF, currentEffDark)
                }
                fallbackDrawable.cornerRadius = cornerRadiusPx
                fallbackDrawable.setColor(fill)
                fallbackDrawable.setStroke(max(1, dpInt(0.7f)), strokeColor)
                if (backdropView.background !== fallbackDrawable) {
                    backdropView.background = fallbackDrawable
                } else {
                    fallbackDrawable.invalidateSelf()
                }
            }
        }
    }

    /**
     * 主岛两侧活动缩略图标：与主岛同一套 `MiuiCardShellView` 材质做圆底，中间放原始图标
     * （大小占比与圆角同主岛图标，不裁成圆形、不盖住圆底），无图标时退化为 `AccentGlyphView` 同款字标；
     * 敏感且锁屏时只显来源应用图标。
     */
    private inner class SideIconBubble(context: Context) : MiuiCardShellView(context, isStackPeek = false) {
        private val imageView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, view.width * SIDE_ICON_CORNER_SHARE)
                }
            }
            clipToOutline = true
        }
        private val glyphView = AccentGlyphView(context)
        private var iconSidePx: Int = 0
        private var boundCardId: String? = null
        private var boundRedacted: Boolean = false
        private var boundBitmap: Bitmap? = null
        private var swapAnimator: ValueAnimator? = null
        var hasSlot: Boolean = false
        var surfaceApplied: Boolean = false
        val isSwapAnimating: Boolean get() = swapAnimator?.isRunning == true

        init {
            visibility = View.GONE
            addView(imageView, LayoutParams(0, 0, Gravity.CENTER))
            addView(glyphView, LayoutParams(0, 0, Gravity.CENTER))
        }

        /** 按圆底直径定图标大小；与直径同奇偶，居中时不落在半个像素上。 */
        fun setDiameter(diameterPx: Int) {
            val raw = (diameterPx * SIDE_ICON_SHARE).roundToInt().coerceAtLeast(1)
            val side = if ((diameterPx - raw) % 2 == 0) raw else raw + 1
            if (side == iconSidePx) return
            iconSidePx = side
            imageView.layoutParams = LayoutParams(side, side, Gravity.CENTER)
            glyphView.layoutParams = LayoutParams(side, side, Gravity.CENTER)
        }

        fun bindCard(card: NowBarCard, redacted: Boolean) {
            val bmp = if (redacted) card.sourceAppIcon else card.icon
            if (boundCardId == card.id && boundRedacted == redacted && boundBitmap === bmp) return
            boundCardId = card.id
            boundRedacted = redacted
            boundBitmap = bmp
            if (bmp != null) {
                imageView.setImageBitmap(bmp)
                imageView.visibility = View.VISIBLE
                glyphView.visibility = View.GONE
            } else {
                imageView.setImageDrawable(null)
                imageView.visibility = View.GONE
                glyphView.setStyle(card.kind, card.accentColor)
                glyphView.visibility = View.VISIBLE
            }
            val desc = card.sourceAppName.takeIf { it.isNotBlank() } ?: card.packageName
            contentDescription = desc
            imageView.contentDescription = desc
            glyphView.contentDescription = desc
        }

        fun setContentTintAlpha(a: Float) {
            val c = a.coerceIn(0f, 1f)
            imageView.alpha = c
            glyphView.alpha = c
        }

        fun cancelSwapAnimator() {
            swapAnimator?.cancel()
            swapAnimator = null
        }

        fun playSwapIn() {
            cancelSwapAnimator()
            scaleX = 0.84f
            scaleY = 0.84f
            alpha = 0.35f
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 220L
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    val k = it.animatedValue as Float
                    val s = lerp(0.84f, 1f, k)
                    scaleX = s
                    scaleY = s
                    alpha = lerp(0.35f, 1f, k)
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (swapAnimator === animation) {
                            swapAnimator = null
                            scaleX = 1f
                            scaleY = 1f
                            alpha = 1f
                        }
                    }
                })
            }
            swapAnimator = anim
            anim.start()
        }
    }

    /** 通知中心底部圆形清除按钮的极简 MiuiX 交叉图标（对标 CircleAndTickAnimView）。 */
    private inner class ClearCrossIconView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = dp(1.85f)
            color = Color.WHITE
        }

        fun setStrokeColor(color: Int) {
            paint.color = color
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w * 0.5f
            val cy = h * 0.5f
            val arm = min(w, h) * 0.16f
            canvas.drawLine(cx - arm, cy - arm, cx + arm, cy + arm, paint)
            canvas.drawLine(cx + arm, cy - arm, cx - arm, cy + arm, paint)
        }
    }

    private inner class ProgressBarStripView(context: Context) : View(context) {
        private var fraction = 0f
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var interactive = false
        private var onScrub: ((Float) -> Unit)? = null
        private var onCommit: ((Float) -> Unit)? = null
        var isUserScrubbing: Boolean = false
            private set

        fun setProgress(p: Float, fillColor: Int, trackColor: Int) {
            fraction = p.coerceIn(0f, 1f)
            fillPaint.color = fillColor
            trackPaint.color = trackColor
            invalidate()
        }

        fun enableInteractiveSeek(onScrub: (Float) -> Unit, onCommit: (Float) -> Unit) {
            interactive = true
            this.onScrub = onScrub
            this.onCommit = onCommit
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (!interactive || width <= 0) return super.onTouchEvent(ev)
            val frac = (ev.x / width.toFloat()).coerceIn(0f, 1f)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isUserScrubbing = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    fraction = frac
                    onScrub?.invoke(frac)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    fraction = frac
                    onScrub?.invoke(frac)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    isUserScrubbing = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    fraction = frac
                    onCommit?.invoke(frac)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    isUserScrubbing = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    invalidate()
                    return true
                }
            }
            return super.onTouchEvent(ev)
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val barH = if (interactive) {
                if (isUserScrubbing) dp(6.5f) else dp(4.5f)
            } else {
                h
            }
            val top = (h - barH) * 0.5f
            val r = barH * 0.5f
            canvas.drawRoundRect(0f, top, w, top + barH, r, r, trackPaint)
            val fw = (w * fraction).coerceAtLeast(barH)
            canvas.drawRoundRect(0f, top, min(w, fw), top + barH, r, r, fillPaint)
            if (interactive && isUserScrubbing) {
                val thumbR = dp(6f)
                val cx = (w * fraction).coerceIn(thumbR, w - thumbR)
                canvas.drawCircle(cx, h * 0.5f, thumbR, fillPaint)
            }
        }
    }

    /** 主岛右侧 28dp 圆形快捷按钮：自绘图标 + 长按外圈进度，颜色跟随现有前景色逻辑。 */
    private inner class QuickActionButtonView(context: Context) : View(context) {
        private var kind: NowBarIconKind? = null
        private var progress: Float = 0f
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            color = Color.WHITE
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            color = Color.WHITE
        }
        private val path = Path()

        fun setAction(newKind: NowBarIconKind?) {
            if (kind == newKind) return
            kind = newKind
            invalidate()
        }

        fun setProgress(p: Float) {
            val clamped = p.coerceIn(0f, 1f)
            if (abs(progress - clamped) < 0.001f) return
            progress = clamped
            invalidate()
        }

        fun setColors(bgColor: Int, fgColor: Int, progressColor: Int) {
            bgPaint.color = bgColor
            fgPaint.color = fgColor
            strokePaint.color = fgColor
            ringPaint.color = progressColor
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w * 0.5f
            val cy = h * 0.5f
            val r = min(w, h) * 0.5f
            canvas.drawCircle(cx, cy, r, bgPaint)

            val ir = min(w, h) * 0.22f
            fgPaint.strokeWidth = ir * 0.34f
            strokePaint.strokeWidth = ir * 0.40f
            when (kind) {
                NowBarIconKind.PAUSE -> {
                    val bw = ir * 0.42f
                    val bh = ir * 1.28f
                    val gap = ir * 0.28f
                    val rr = bw * 0.45f
                    canvas.drawRoundRect(cx - gap - bw, cy - bh * 0.5f, cx - gap, cy + bh * 0.5f, rr, rr, fgPaint)
                    canvas.drawRoundRect(cx + gap, cy - bh * 0.5f, cx + gap + bw, cy + bh * 0.5f, rr, rr, fgPaint)
                }
                NowBarIconKind.PLAY -> {
                    val tri = ir * 0.78f
                    path.reset()
                    path.moveTo(cx - tri * 0.62f + ir * 0.10f, cy - tri * 0.85f)
                    path.lineTo(cx + tri * 0.92f + ir * 0.10f, cy)
                    path.lineTo(cx - tri * 0.62f + ir * 0.10f, cy + tri * 0.85f)
                    path.close()
                    canvas.drawPath(path, fgPaint)
                }
                NowBarIconKind.STOP -> {
                    val side = ir * 1.24f
                    val half = side * 0.5f
                    val rr = side * 0.16f
                    canvas.drawRoundRect(cx - half, cy - half, cx + half, cy + half, rr, rr, fgPaint)
                }
                NowBarIconKind.HANG_UP -> {
                    val rr = ir * 1.08f
                    val rect = RectF(cx - rr, cy - rr * 0.42f, cx + rr, cy + rr * 1.18f)
                    canvas.drawArc(rect, 202f, 136f, false, strokePaint)
                    val endY = cy + rr * 0.12f
                    canvas.drawCircle(cx - rr * 0.90f, endY, ir * 0.20f, fgPaint)
                    canvas.drawCircle(cx + rr * 0.90f, endY, ir * 0.20f, fgPaint)
                }
                NowBarIconKind.SNOOZE -> {
                    val cr = ir * 0.92f
                    canvas.drawCircle(cx - ir * 0.16f, cy + ir * 0.16f, cr, strokePaint)
                    val px = cx - ir * 0.16f
                    val py = cy + ir * 0.16f
                    canvas.drawLine(px, py, px, py - cr * 0.56f, strokePaint)
                    canvas.drawLine(px, py, px + cr * 0.40f, py + cr * 0.16f, strokePaint)
                    // 右上角的两个 z 形小折线表示稍后提醒
                    val zx = cx + ir * 0.72f
                    val zy = cy - ir * 0.92f
                    val zs = ir * 0.36f
                    path.reset()
                    path.moveTo(zx, zy)
                    path.lineTo(zx + zs, zy)
                    path.lineTo(zx, zy + zs)
                    path.lineTo(zx + zs, zy + zs)
                    canvas.drawPath(path, strokePaint)
                    val zx2 = zx + zs * 1.05f
                    val zy2 = zy - zs * 0.85f
                    val zs2 = zs * 0.68f
                    path.reset()
                    path.moveTo(zx2, zy2)
                    path.lineTo(zx2 + zs2, zy2)
                    path.lineTo(zx2, zy2 + zs2)
                    path.lineTo(zx2 + zs2, zy2 + zs2)
                    canvas.drawPath(path, strokePaint)
                }
                NowBarIconKind.PREV, NowBarIconKind.NEXT, NowBarIconKind.TEXT, null -> Unit
            }

            if (progress > 0.001f) {
                val ringStroke = dp(2f)
                ringPaint.strokeWidth = ringStroke
                val ringR = r - ringStroke * 0.5f - dp(0.5f)
                val rect = RectF(cx - ringR, cy - ringR, cx + ringR, cy + ringR)
                canvas.drawArc(rect, -90f, 360f * progress, false, ringPaint)
            }
        }
    }

    private inner class MediaControlButtonView(
        context: Context,
        private var kind: NowBarIconKind,
        private val showCircleBg: Boolean,
    ) : View(context) {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val glyphPath = Path()

        fun setIconKind(newKind: NowBarIconKind) {
            if (kind == newKind) return
            kind = newKind
            invalidate()
        }

        fun setColors(bgColor: Int, fgColor: Int) {
            bgPaint.color = bgColor
            fgPaint.color = fgColor
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w * 0.5f
            val cy = h * 0.5f
            val r = min(w, h) * 0.48f
            if (showCircleBg) {
                canvas.drawCircle(cx, cy, r, bgPaint)
            }

            when (kind) {
                NowBarIconKind.PAUSE -> {
                    val bw = r * 0.24f
                    val bh = r * 0.72f
                    val gap = r * 0.16f
                    val rr = bw * 0.45f
                    canvas.drawRoundRect(cx - gap - bw, cy - bh * 0.5f, cx - gap, cy + bh * 0.5f, rr, rr, fgPaint)
                    canvas.drawRoundRect(cx + gap, cy - bh * 0.5f, cx + gap + bw, cy + bh * 0.5f, rr, rr, fgPaint)
                }
                NowBarIconKind.PLAY -> {
                    val tri = r * 0.44f
                    val xOff = r * 0.08f
                    glyphPath.reset()
                    glyphPath.moveTo(cx - tri * 0.62f + xOff, cy - tri * 0.85f)
                    glyphPath.lineTo(cx + tri * 0.92f + xOff, cy)
                    glyphPath.lineTo(cx - tri * 0.62f + xOff, cy + tri * 0.85f)
                    glyphPath.close()
                    canvas.drawPath(glyphPath, fgPaint)
                }
                NowBarIconKind.PREV -> {
                    val u = r * 0.56f
                    val barW = u * 0.24f
                    val barH = u * 1.16f
                    val barLeft = cx - u * 0.66f
                    canvas.drawRoundRect(barLeft, cy - barH * 0.5f, barLeft + barW, cy + barH * 0.5f, barW * 0.45f, barW * 0.45f, fgPaint)
                    glyphPath.reset()
                    glyphPath.moveTo(cx + u * 0.68f, cy - u * 0.60f)
                    glyphPath.lineTo(barLeft + barW + u * 0.06f, cy)
                    glyphPath.lineTo(cx + u * 0.68f, cy + u * 0.60f)
                    glyphPath.close()
                    canvas.drawPath(glyphPath, fgPaint)
                }
                NowBarIconKind.NEXT -> {
                    val u = r * 0.56f
                    val barW = u * 0.24f
                    val barH = u * 1.16f
                    val barRight = cx + u * 0.66f
                    canvas.drawRoundRect(barRight - barW, cy - barH * 0.5f, barRight, cy + barH * 0.5f, barW * 0.45f, barW * 0.45f, fgPaint)
                    glyphPath.reset()
                    glyphPath.moveTo(cx - u * 0.68f, cy - u * 0.60f)
                    glyphPath.lineTo(barRight - barW - u * 0.06f, cy)
                    glyphPath.lineTo(cx - u * 0.68f, cy + u * 0.60f)
                    glyphPath.close()
                    canvas.drawPath(glyphPath, fgPaint)
                }
                NowBarIconKind.STOP,
                NowBarIconKind.HANG_UP,
                NowBarIconKind.SNOOZE,
                NowBarIconKind.TEXT -> Unit
            }
        }
    }

    private inner class AccentGlyphView(context: Context) : View(context) {
        private var kind = LockscreenNowBar.CardKind.MEDIA
        private var accent = Color.parseColor("#3B82F6")
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val path = Path()

        fun setStyle(k: LockscreenNowBar.CardKind, color: Int) {
            kind = k
            accent = color
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val r = min(w, h) * 0.34f
            bgPaint.color = accent
            canvas.drawRoundRect(0f, 0f, w, h, r, r, bgPaint)

            val cx = w * 0.5f
            val cy = h * 0.5f
            val u = min(w, h) * 0.28f
            path.reset()
            when (kind) {
                LockscreenNowBar.CardKind.TIMER_RECORDER -> {
                    fgPaint.style = Paint.Style.STROKE
                    fgPaint.strokeWidth = u * 0.28f
                    fgPaint.strokeCap = Paint.Cap.ROUND
                    canvas.drawCircle(cx, cy + u * 0.10f, u * 0.76f, fgPaint)
                    canvas.drawLine(cx, cy + u * 0.10f, cx, cy - u * 0.30f, fgPaint)
                    canvas.drawLine(cx, cy + u * 0.10f, cx + u * 0.34f, cy + u * 0.26f, fgPaint)
                    fgPaint.style = Paint.Style.FILL
                }
                else -> {
                    canvas.drawCircle(cx, cy, u * 0.52f, fgPaint)
                }
            }
        }
    }

    /** 底部可交互多卡选区指示条（滑选时自动微放大增强视觉反馈）。 */
    private inner class PillPageDotsView(context: Context) : View(context) {
        private var count = 0
        private var index = 0
        private var scrubbing = false
        private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val inactivePaint = Paint(Paint.ANTI_ALIAS_FLAG)

        fun setScrubbing(active: Boolean) {
            if (scrubbing == active) return
            scrubbing = active
            requestLayout()
            invalidate()
        }

        fun setPage(activeIdx: Int, totalCount: Int) {
            val clampedCount = totalCount.coerceAtMost(6)
            val mappedIdx = if (totalCount <= 6) {
                activeIdx.coerceIn(0, (clampedCount - 1).coerceAtLeast(0))
            } else {
                ((activeIdx.toFloat() / (totalCount - 1).coerceAtLeast(1)) * (clampedCount - 1)).roundToInt()
                    .coerceIn(0, clampedCount - 1)
            }
            if (count == clampedCount && index == mappedIdx) return
            count = clampedCount
            index = mappedIdx
            requestLayout()
            invalidate()
        }

        fun setColors(activeColor: Int, inactiveColor: Int) {
            activePaint.color = activeColor
            inactivePaint.color = inactiveColor
            invalidate()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val dotD = dp(if (scrubbing) 4.0f else 3.2f)
            val activeW = dp(if (scrubbing) 12.0f else 9.5f)
            val gap = dp(if (scrubbing) 4.2f else 3.5f)
            val totalW = if (count <= 1) 0 else (activeW + (count - 1) * dotD + (count - 1) * gap).roundToInt() + 2
            val h = MeasureSpec.getSize(heightMeasureSpec).coerceAtLeast(dpInt(5f))
            setMeasuredDimension(totalW, h)
        }

        override fun onDraw(canvas: Canvas) {
            if (count <= 1) return
            val dotD = dp(if (scrubbing) 4.0f else 3.2f)
            val activeW = dp(if (scrubbing) 12.0f else 9.5f)
            val gap = dp(if (scrubbing) 4.2f else 3.5f)
            val cy = height * 0.5f
            val r = dotD * 0.5f
            var x = 1f
            for (i in 0 until count) {
                val w = if (i == index) activeW else dotD
                canvas.drawRoundRect(x, cy - r, x + w, cy + r, r, r, if (i == index) activePaint else inactivePaint)
                x += w + gap
            }
        }
    }
}
