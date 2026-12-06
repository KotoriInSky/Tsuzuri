package io.github.kotoriinsky.tsuzuri.hook.feature.lockscreen

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.kotoriinsky.tsuzuri.core.LockscreenNowBar
import io.github.kotoriinsky.tsuzuri.core.geometry.FingerSensor
import io.github.kotoriinsky.tsuzuri.core.geometry.FingerprintQuickGeometry
import io.github.kotoriinsky.tsuzuri.core.geometry.LockscreenNowBarGeometry
import io.github.kotoriinsky.tsuzuri.core.geometry.LockscreenNowBarLayout
import io.github.kotoriinsky.tsuzuri.core.geometry.ShortcutMetrics
import io.github.kotoriinsky.tsuzuri.hook.compat.LockscreenCompat
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal enum class NowBarIconKind {
    PREV,
    PLAY,
    PAUSE,
    NEXT,
    TEXT,
}

internal data class NowBarAction(
    val label: String,
    val iconKind: NowBarIconKind = NowBarIconKind.TEXT,
    val onClick: () -> Unit,
)

internal data class NowBarCard(
    val id: String,
    val kind: LockscreenNowBar.CardKind,
    val title: String,
    val subtitle: String,
    val fullBody: String = subtitle,
    val sourceAppName: String = "",
    val badgeText: String? = null,
    val accentColor: Int = Color.parseColor("#3B82F6"),
    val icon: Bitmap? = null,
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
    val onContentTap: (() -> Unit)? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)

/**
 * 锁屏实时窗（HyperOS 4 双层 MiuiX 硬件材质 + 120Hz MiuiX 物理弹簧 + 全屏一致展开）。
 *
 * - 底部直读胶囊：与底部左右快捷方式齐平，媒体自带上一首/播放暂停/下一首三键，普通通知直读；
 * - 全屏一致展开：点按通知胶囊、角标或上滑胶囊后，以 MiuiX 物理弹簧平滑展开为全屏磨砂通知中心，
 *   全屏页眉与每张卡片严格复用底部胶囊的圆角、图标、混色/液态玻璃及浅深色自适应体系，完整展示长文本与多条消息；
 * - 退出自愈：任意方式退出（锁屏、息屏、解锁、下拉关闭、未点收起）均无条件重置全屏弹簧并恢复底部胶囊显隐与透明度，绝不消失。
 */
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

    private var config: LockscreenNowBar.Config = LockscreenNowBar.Config(
        enabled = false,
        media = LockscreenNowBar.DEFAULT_MEDIA,
        charging = LockscreenNowBar.DEFAULT_CHARGING,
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

    // ── 全屏展开状态与 120Hz MiuiX 物理弹簧组 ──────────────────────────────
    private var fullscreenOpen: Boolean = false
    private val fullscreenShells = ArrayList<MiuiCardShellView>()
    private val fullscreenCardItems = ArrayList<View>()
    private var fullscreenPulling: Boolean = false
    private var pullDownStartY: Float = 0f

    private val expandSpring: MiuiSpring
    private val pillOffsetXSpring: MiuiSpring
    private val pillOffsetYSpring: MiuiSpring
    private val pillScaleSpring: MiuiSpring

    private var layoutSolved: LockscreenNowBarLayout? = null
    private val activeCardRect = RectF()
    private val stack1Rect = RectF()
    private val stack2Rect = RectF()

    // ── 双层硬件模糊层级：blurHost(100dp容器模糊) -> 全屏幕层 / 底部胶囊 / 全屏面板 ─
    private val blurHost: FrameLayout
    private val fullscreenBackdropView: View
    private val stackCard2: MiuiCardShellView
    private val stackCard1: MiuiCardShellView
    private val cardShell: MiuiCardShellView

    // ── 底部直读胶囊内容行 ────────────────────────────────────────────────
    private val contentRow: LinearLayout
    private val iconHost: FrameLayout
    private val iconView: ImageView
    private val badgeDot: AccentGlyphView
    private val titleView: TextView
    private val subtitleView: TextView
    private val rightSlot: LinearLayout
    private val mediaControlsRow: LinearLayout
    private val mediaPrevBtn: MediaControlButtonView
    private val mediaPlayBtn: MediaControlButtonView
    private val mediaNextBtn: MediaControlButtonView
    private val rightValueText: TextView
    private val stackCountPill: TextView
    /** 底部微圆点多卡指示器（含媒体卡在内，所有多卡场景一目了然可左右划切卡）。 */
    private val pillPageDots: PillPageDotsView

    // ── 全屏一致 MiuiX 通知面板 ───────────────────────────────────────────
    private val fullscreenSheet: LinearLayout
    private val grabHandleView: View
    private val fullscreenHeaderRow: LinearLayout
    private val fullscreenTitleText: TextView
    private val fullscreenSubText: TextView
    private val fullscreenClearBtn: TextView
    private val fullscreenCloseBtn: TextView
    private val fullscreenScrollView: ScrollView
    private val fullscreenListContainer: LinearLayout

    // ── 手势追踪 ──────────────────────────────────────────────────────────
    private var downRawX = 0f
    private var downRawY = 0f
    private var draggingAxis = 0 // 0=none, 1=horizontal, 2=vertical
    private var gestureStartedInCard = false
    private var gestureStartedInStackPeek = false
    private var velocityTracker: VelocityTracker? = null

    private val ticker = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow || visibility != View.VISIBLE || cards.isEmpty()) return
            val card = currentCard() ?: return
            if (card.chronometerBase > 0L) {
                updateChronometerText(card)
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
                }
            },
        )

        blurHost = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
        }
        addView(blurHost, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 0. 全屏展开磨砂背景幕层（点按空白区平滑收起）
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
            setPadding(dpInt(10f), dpInt(6f), dpInt(10f), dpInt(6f))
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

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.8f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        subtitleView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            maxLines = 1
            includeFontPadding = false
            visibility = View.GONE
        }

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
            LayoutParams(LayoutParams.WRAP_CONTENT, dpInt(4f), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dpInt(2.5f)
            },
        )

        // 2. 全屏一致 MiuiX 通知面板（MATCH_PARENT × MATCH_PARENT）
        val statusBarH = resolveSystemBarHeight("status_bar_height", dpInt(38f))
        val navBarH = resolveSystemBarHeight("navigation_bar_height", dpInt(24f))
        val sidePad = miuiTokens.sidePaddingPx.roundToInt().coerceIn(dpInt(12f), dpInt(18f))

        fullscreenSheet = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(sidePad, statusBarH + dpInt(10f), sidePad, navBarH + dpInt(18f))
            visibility = View.GONE
            alpha = 0f
        }

        // 顶部下拉提示条
        grabHandleView = View(context)
        fullscreenSheet.addView(
            grabHandleView,
            LinearLayout.LayoutParams(dpInt(38f), dpInt(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dpInt(16f)
            },
        )

        // 自适应浅/深色 MiuiX 全屏标题栏
        fullscreenHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpInt(4f), 0, dpInt(4f), dpInt(14f))
        }
        val headerTitleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        fullscreenTitleText = TextView(context).apply {
            text = "锁屏通知"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 25f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
        }
        fullscreenSubText = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            includeFontPadding = false
        }
        headerTitleCol.addView(fullscreenTitleText)
        headerTitleCol.addView(
            fullscreenSubText,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dpInt(4f)
            },
        )
        fullscreenHeaderRow.addView(headerTitleCol, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        fullscreenClearBtn = TextView(context).apply {
            text = "清除"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            setPadding(dpInt(13f), dpInt(7f), dpInt(13f), dpInt(7f))
            setOnClickListener {
                onDismissAllNotifications()
                if (cards.isEmpty()) setFullscreenOpen(false, animate = true)
            }
        }
        fullscreenCloseBtn = TextView(context).apply {
            text = "收起"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            setPadding(dpInt(14f), dpInt(7f), dpInt(14f), dpInt(7f))
            setOnClickListener { setFullscreenOpen(false, animate = true) }
        }
        fullscreenHeaderRow.addView(
            fullscreenClearBtn,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dpInt(8f)
            },
        )
        fullscreenHeaderRow.addView(
            fullscreenCloseBtn,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT),
        )
        fullscreenSheet.addView(
            fullscreenHeaderRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )

        fullscreenListContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(0, dpInt(2f), 0, dpInt(28f))
            // 点按列表下方空白处即可收起全屏面板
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
        fullscreenSheet.addView(
            fullscreenScrollView,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f),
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
            main.removeCallbacks(ticker)
            stackCard1.visibility = View.GONE
            stackCard2.visibility = View.GONE
            visibility = View.GONE
            clearAllHardwareMaterials()
            onLayoutBoundsChanged(0f)
            return
        }

        val focusIndex = if (focusCardId != null) cards.indexOfFirst { it.id == focusCardId } else -1
        val keptIndex = if (prevCardId != null) cards.indexOfFirst { it.id == prevCardId } else -1
        val nextIndex = when {
            cards.firstOrNull()?.kind == LockscreenNowBar.CardKind.CHARGING_PULSE -> 0
            focusIndex >= 0 -> focusIndex
            keptIndex >= 0 -> keptIndex
            else -> activeIndex.coerceIn(0, cards.lastIndex)
        }
        val switchedByNewEvent = wasVisible && focusIndex >= 0 && cards.getOrNull(nextIndex)?.id != prevCardId
        activeIndex = nextIndex

        visibility = View.VISIBLE
        ensureBlurHostMaterial(force = !wasVisible || materialChanged)
        bindCurrentCard()
        if (fullscreenOpen) {
            rebuildFullscreenCards()
        } else if (!expandSpring.isRunning) {
            // 自愈守卫：未展开且无展开弹簧运行时，强制确保底部胶囊完全可见，绝不卡死在 INVISIBLE
            ensurePillRestored()
        }
        recomputeLayout(forceRequest = true)
        if (!wasVisible || materialChanged) {
            applySurfaceAndForeground(fullSurfaceReset = true)
        }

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

    /**
     * 静态或非全屏息屏动画期的深浅/息屏同步。
     */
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

    /**
     * 接收 HyperOS 4 `INotifiFullAodListener.updateFullAodAnimState` 120Hz 逐帧混色与液态玻璃参数，
     * 仅做轻量元素混色刷新与前景文字连续插值，杜绝任何中段跳变。
     */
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
        applySurfaceAndForeground(fullSurfaceReset = false)
    }

    /**
     * 无条件立即收起全屏面板并完整恢复底部胶囊（修复「展开一次后未点收起直接退出导致胶囊消失」）。
     */
    fun closeFullscreenImmediate() {
        val hadFullscreen = fullscreenOpen ||
            expandSpring.value > 0.001f ||
            expandSpring.isRunning ||
            fullscreenSheet.visibility == View.VISIBLE ||
            fullscreenBackdropView.visibility == View.VISIBLE
        fullscreenOpen = false
        fullscreenPulling = false
        expandSpring.cancel()
        pillOffsetXSpring.cancel()
        pillOffsetYSpring.cancel()
        pillScaleSpring.cancel()
        if (hadFullscreen) {
            expandSpring.snapTo(0f, notifyEnd = false)
            clearFullscreenCards()
        }
        ensurePillRestored()
    }

    private fun ensurePillRestored() {
        fullscreenSheet.visibility = View.GONE
        fullscreenSheet.alpha = 0f
        fullscreenSheet.translationY = 0f
        fullscreenBackdropView.visibility = View.GONE
        LockscreenCompat.updateFullscreenBlurBackdrop(fullscreenBackdropView, false, 1f, 0f)

        cardShell.visibility = View.VISIBLE
        cardShell.alpha = 1f
        cardShell.translationX = 0f
        cardShell.translationY = 0f
        cardShell.rotation = 0f
        cardShell.scaleX = 1f
        cardShell.scaleY = 1f

        if (cards.size > 1) {
            stackCard1.visibility = View.VISIBLE
            stackCard1.alpha = lerp(0.84f, 0.52f, dozeAmount)
            stackCard1.translationY = 0f
            stackCard1.scaleX = 1f
        } else {
            stackCard1.visibility = View.GONE
        }
        if (cards.size >= 3) {
            stackCard2.visibility = View.VISIBLE
            stackCard2.alpha = lerp(0.56f, 0.30f, dozeAmount)
            stackCard2.translationY = 0f
            stackCard2.scaleX = 1f
        } else {
            stackCard2.visibility = View.GONE
        }
    }

    fun containsRawPoint(rawX: Float, rawY: Float): Boolean {
        if (visibility != View.VISIBLE || cards.isEmpty()) return false
        if (fullscreenOpen || expandSpring.value > 0.05f) return true
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val localX = rawX - loc[0]
        val localY = rawY - loc[1]
        if (isInsideRect(activeCardRect, localX, localY, dp(6f))) return true
        if (cards.size > 1 && isInsideRect(stack1Rect, localX, localY, dp(4f))) return true
        return false
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            recomputeLayout(forceRequest = true)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        expandSpring.cancel()
        pillOffsetXSpring.cancel()
        pillOffsetYSpring.cancel()
        pillScaleSpring.cancel()
        toneAnimator?.cancel()
        recycleVelocityTracker()
        main.removeCallbacks(ticker)
        clearAllHardwareMaterials()
    }

    // ── 手势：底部直读手势 + 全屏下拉跟手回弹关闭 ─────────────────────────

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (visibility != View.VISIBLE || cards.isEmpty() || dozeAmount > 0.65f) return false
        if (fullscreenOpen || expandSpring.value > 0.1f) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    pullDownStartY = ev.rawY
                    fullscreenPulling = false
                    obtainVelocityTracker(ev)
                }
                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(ev)
                    val dy = ev.rawY - downRawY
                    val dx = ev.rawX - downRawX
                    if (dy > touchSlop && dy > abs(dx) * 1.2f && fullscreenScrollView.scrollY <= 0) {
                        fullscreenPulling = true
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
                draggingAxis = 0
                gestureStartedInCard = isInsideRect(activeCardRect, ev.x, ev.y, dp(6f))
                gestureStartedInStackPeek = !gestureStartedInCard &&
                    cards.size > 1 &&
                    isInsideRect(stack1Rect, ev.x, ev.y, dp(6f))
                if (gestureStartedInCard) {
                    obtainVelocityTracker(ev)
                    pillScaleSpring.animateTo(0.965f, MiuiSpring.PRESS_DAMPING, MiuiSpring.PRESS_RESPONSE)
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!gestureStartedInCard) return false
                velocityTracker?.addMovement(ev)
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                    draggingAxis = if (abs(dx) > abs(dy) * 1.15f) 1 else 2
                    if (draggingAxis == 1 || (draggingAxis == 2 && (dy < 0f || cards.size > 1))) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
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

        // 全屏展开态：支持顶部下拉实时跟手缩回底部胶囊（松手带速度接管 MiuiX 弹簧）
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
                        val dy = (ev.rawY - pullDownStartY).coerceAtLeast(0f)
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
                    val dy = (ev.rawY - pullDownStartY).coerceAtLeast(0f)
                    val shouldClose = ev.actionMasked != MotionEvent.ACTION_CANCEL &&
                        fullscreenPulling &&
                        (dy > dp(88f) || vy > 750f)
                    fullscreenPulling = false
                    if (shouldClose) {
                        val span = max(dp(260f), height * 0.42f)
                        setFullscreenOpen(false, animate = true, initialVelocity = -(vy / span).coerceIn(0f, 6f))
                    } else if (fullscreenOpen) {
                        expandSpring.animateTo(1f, MiuiSpring.OPEN_DAMPING, MiuiSpring.OPEN_RESPONSE)
                    }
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
                draggingAxis = 0
                gestureStartedInCard = isInsideRect(activeCardRect, ev.x, ev.y, dp(6f))
                gestureStartedInStackPeek = !gestureStartedInCard &&
                    cards.size > 1 &&
                    isInsideRect(stack1Rect, ev.x, ev.y, dp(6f))
                if (gestureStartedInCard) {
                    obtainVelocityTracker(ev)
                    pillScaleSpring.animateTo(0.965f, MiuiSpring.PRESS_DAMPING, MiuiSpring.PRESS_RESPONSE)
                }
                return gestureStartedInCard || gestureStartedInStackPeek
            }
            MotionEvent.ACTION_MOVE -> {
                if (!gestureStartedInCard) return gestureStartedInStackPeek
                velocityTracker?.addMovement(ev)
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (draggingAxis == 0 && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                    draggingAxis = if (abs(dx) > abs(dy) * 1.15f) 1 else 2
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (draggingAxis == 1) {
                    val tx = dx * (if (cards.size > 1) 0.58f else 0.72f)
                    pillOffsetXSpring.snapTo(tx, notifyEnd = false)
                    val frac = (abs(dx) / max(1f, activeCardRect.width() * 0.65f)).coerceIn(0f, 1f)
                    if (cards.size > 1) {
                        cardShell.alpha = 1f - frac * 0.20f
                        updateStackDeckDragProgress(frac)
                    } else {
                        cardShell.alpha = 1f - frac * 0.55f
                    }
                } else if (draggingAxis == 2) {
                    val ty = (dy * 0.32f).coerceIn(-dp(30f), dp(20f))
                    pillOffsetYSpring.snapTo(ty, notifyEnd = false)
                    if (cards.size > 1) {
                        val frac = (abs(dy) / dp(44f)).coerceIn(0f, 1f)
                        updateStackDeckDragProgress(frac)
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                val cancelled = ev.actionMasked == MotionEvent.ACTION_CANCEL
                parent?.requestDisallowInterceptTouchEvent(false)
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.xVelocity ?: 0f
                val vy = velocityTracker?.yVelocity ?: 0f
                recycleVelocityTracker()
                pillScaleSpring.animateTo(1f, MiuiSpring.PRESS_DAMPING, MiuiSpring.PRESS_RESPONSE)

                if (gestureStartedInStackPeek) {
                    if (!cancelled && abs(dx) <= touchSlop * 2f && abs(dy) <= touchSlop * 2f && cards.size > 1) {
                        // 点按顶部露出叠边一键快速切换到下一张卡片（含媒体 ↔ 通知瞬切）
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
                        card.onContentTap?.invoke()
                    } else {
                        setFullscreenOpen(true, animate = true)
                    }
                } else if (!cancelled && draggingAxis == 1 && cards.size > 1 && (abs(dx) > dp(22f) || abs(vx) > 380f)) {
                    cycleCard(if (dx < 0f) 1 else -1, vertical = false)
                } else if (!cancelled && draggingAxis == 1 && cards.size == 1 && abs(dx) > activeCardRect.width() * 0.28f) {
                    val dismissed = currentCard()
                    springResetPill(vx, vy)
                    if (dismissed != null) onDismissCard(dismissed.id)
                } else if (!cancelled && draggingAxis == 2 && (dy < -dp(26f) || vy < -650f)) {
                    springResetPill(0f, 0f)
                    val openVel = (-vy / max(dp(260f), height * 0.42f)).coerceIn(0f, 5f)
                    setFullscreenOpen(true, animate = true, initialVelocity = openVel)
                } else if (!cancelled && draggingAxis == 2 && dy > dp(18f) && cards.size > 1) {
                    cycleCard(1, vertical = true)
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

    private fun obtainVelocityTracker(ev: MotionEvent) {
        velocityTracker?.recycle()
        velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private fun updateStackDeckDragProgress(frac: Float) {
        if (cards.size <= 1) return
        val k = frac.coerceIn(0f, 1f)
        stackCard1.scaleX = lerp(0.94f, 0.99f, k)
        stackCard1.translationY = dp(5f) * k
        if (cards.size >= 3) {
            stackCard2.scaleX = lerp(0.88f, 0.94f, k)
            stackCard2.translationY = dp(4f) * k
        }
    }

    private fun springResetPill(vx: Float, vy: Float) {
        cardShell.alpha = 1f
        pillOffsetXSpring.animateTo(0f, MiuiSpring.FLIP_DAMPING, MiuiSpring.FLIP_RESPONSE, initialVelocity = vx * 0.25f)
        pillOffsetYSpring.animateTo(0f, MiuiSpring.FLIP_DAMPING, MiuiSpring.FLIP_RESPONSE, initialVelocity = vy * 0.25f)
        if (cards.size > 1) {
            stackCard1.animate().scaleX(1f).translationY(0f).setDuration(180L).start()
            if (cards.size >= 3) {
                stackCard2.animate().scaleX(1f).translationY(0f).setDuration(180L).start()
            }
        }
    }

    private fun cycleCard(delta: Int, vertical: Boolean) {
        if (cards.size <= 1) return
        activeIndex = (activeIndex + delta + cards.size) % cards.size
        bindCurrentCard()
        recomputeLayout(forceRequest = true)
        cardShell.alpha = 1f
        if (!vertical) {
            pillOffsetXSpring.snapTo(if (delta > 0) dp(34f) else -dp(34f), notifyEnd = false)
            pillOffsetXSpring.animateTo(0f, MiuiSpring.FLIP_DAMPING, MiuiSpring.FLIP_RESPONSE)
            pillOffsetYSpring.snapTo(0f, notifyEnd = false)
        } else {
            pillOffsetYSpring.snapTo(if (delta > 0) -dp(18f) else dp(18f), notifyEnd = false)
            pillOffsetYSpring.animateTo(0f, MiuiSpring.FLIP_DAMPING, MiuiSpring.FLIP_RESPONSE)
            pillOffsetXSpring.snapTo(0f, notifyEnd = false)
        }
        pillScaleSpring.snapTo(0.95f, notifyEnd = false)
        pillScaleSpring.animateTo(1f, MiuiSpring.FLIP_DAMPING, MiuiSpring.FLIP_RESPONSE)
        stackCard1.animate().scaleX(1f).translationY(0f).setDuration(180L).start()
        if (cards.size >= 3) {
            stackCard2.animate().scaleX(1f).translationY(0f).setDuration(180L).start()
        }
    }

    // ── 全屏一致 MiuiX 展开/收起物理弹簧驱动 ───────────────────────────────

    private fun setFullscreenOpen(open: Boolean, animate: Boolean, initialVelocity: Float? = null) {
        val targetOpen = open && cards.isNotEmpty() && dozeAmount <= 0.35f
        fullscreenOpen = targetOpen
        if (targetOpen) {
            rebuildFullscreenCards()
            fullscreenBackdropView.visibility = View.VISIBLE
            fullscreenSheet.visibility = View.VISIBLE
            fullscreenScrollView.scrollTo(0, 0)
            recomputeLayout(forceRequest = true)
        }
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

        // 1. 全屏背景磨砂面纱随弹簧平滑淡入/淡出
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

        // 2. 底部胶囊上浮变形并让位于全屏通知面板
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

        // 3. 全屏面板 + 标题栏 + 逐张卡片 MiuiX 错峰波浪弹簧入场
        if (clamped > 0.01f) {
            if (fullscreenSheet.visibility != View.VISIBLE) {
                fullscreenSheet.visibility = View.VISIBLE
            }
            fullscreenSheet.alpha = (clamped * 1.35f).coerceIn(0f, 1f)
            fullscreenHeaderRow.translationY = dp(24f) * (1f - p)
            grabHandleView.alpha = clamped

            for (i in fullscreenCardItems.indices) {
                val item = fullscreenCardItems[i]
                val delay = min(i * 0.055f, 0.28f)
                val localRaw = ((p - delay) / (1f - delay)).coerceIn(0f, 1.12f)
                val localAlpha = localRaw.coerceIn(0f, 1f)
                item.alpha = localAlpha
                item.translationY = dp(48f + i * 14f) * (1f - localRaw)
                val s = 0.93f + 0.07f * localRaw
                item.scaleX = s
                item.scaleY = s
            }
        } else {
            fullscreenSheet.visibility = View.GONE
            fullscreenSheet.alpha = 0f
        }
    }

    private fun clearFullscreenCards() {
        for (shell in fullscreenShells) {
            shell.clearHardwareMaterial()
        }
        fullscreenShells.clear()
        fullscreenCardItems.clear()
        fullscreenListContainer.removeAllViews()
        fullscreenSheet.visibility = View.GONE
        fullscreenBackdropView.visibility = View.GONE
        LockscreenCompat.updateFullscreenBlurBackdrop(fullscreenBackdropView, false, 1f, 0f)
    }

    private fun rebuildFullscreenCards() {
        for (shell in fullscreenShells) {
            shell.clearHardwareMaterial()
        }
        fullscreenShells.clear()
        fullscreenCardItems.clear()
        fullscreenListContainer.removeAllViews()

        val effDark = (systemDarkProgress + (1f - systemDarkProgress) * dozeAmount).coerceIn(0f, 1f)
        val primaryFg = lerpColor(0xFF121417.toInt(), 0xFFF8FAFC.toInt(), effDark)
        val secondaryFg = lerpColor(0xB8121417.toInt(), 0xBDFFFFFF.toInt(), effDark)
        val tertiaryFg = lerpColor(0x88121417.toInt(), 0x8AFFFFFF.toInt(), effDark)
        val chipBg = lerpColor(0x18000000, 0x24FFFFFF, effDark)
        val headerBtnBg = lerpColor(0x1C000000, 0x28FFFFFF, effDark)

        // 顶部提示条与全屏标题栏严格随浅/深色一致
        grabHandleView.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(2f)
            setColor(lerpColor(0x36000000, 0x48FFFFFF, effDark))
        }
        fullscreenTitleText.setTextColor(primaryFg)
        fullscreenSubText.text = "${cards.size} 条实时内容"
        fullscreenSubText.setTextColor(secondaryFg)

        val hasDismissible = cards.any {
            it.kind == LockscreenNowBar.CardKind.NOTIFICATION || it.kind == LockscreenNowBar.CardKind.LIVE_ISLAND
        }
        fullscreenClearBtn.visibility = if (hasDismissible) View.VISIBLE else View.GONE
        fullscreenClearBtn.setTextColor(primaryFg)
        fullscreenClearBtn.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16f)
            setColor(headerBtnBg)
        }
        fullscreenCloseBtn.setTextColor(primaryFg)
        fullscreenCloseBtn.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16f)
            setColor(headerBtnBg)
        }

        val cardRadius = miuiTokens.cardRadiusPx.coerceIn(dp(18f), dp(26f))
        val targetCardW = (width - fullscreenSheet.paddingLeft - fullscreenSheet.paddingRight).coerceAtLeast(dpInt(240f))

        for ((idx, card) in cards.withIndex()) {
            val redacted = config.privacyRedact && card.sensitive && deviceLocked
            val shell = MiuiCardShellView(context, isStackPeek = false).apply {
                setCornerRadius(cardRadius)
                elevation = dp(6f)
            }
            fullscreenShells += shell
            fullscreenCardItems += shell

            // 与底部胶囊一致的卡片内构：左侧 34dp 统一圆角图标 + 右侧完整信息与操作
            val rootRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
                setPadding(dpInt(14f), dpInt(14f), dpInt(14f), dpInt(14f))
                setOnClickListener {
                    val tap = card.onContentTap
                    if (tap != null) {
                        closeFullscreenImmediate()
                        tap.invoke()
                    }
                }
            }

            // 左侧统一圆角图标（与底部胶囊一致：10dp 圆角）
            val iconSize = if (card.kind == LockscreenNowBar.CardKind.MEDIA) dpInt(44f) else dpInt(36f)
            val cardIconHost = FrameLayout(context)
            if (card.icon != null) {
                val iv = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setImageBitmap(card.icon)
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, dp(11f))
                        }
                    }
                    clipToOutline = true
                }
                cardIconHost.addView(iv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            } else {
                val dot = AccentGlyphView(context).apply { setStyle(card.kind, card.accentColor) }
                cardIconHost.addView(dot, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            }
            rootRow.addView(
                cardIconHost,
                LinearLayout.LayoutParams(iconSize, iconSize).apply {
                    marginEnd = dpInt(12f)
                    topMargin = dpInt(2f)
                },
            )

            val rightCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }

            // 第一行：标题 + 右侧数值/时间 + 关闭钮
            val topLine = LinearLayout(context).apply {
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
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.8f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(primaryFg)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            topLine.addView(titleTv, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

            val metaLabel = when (card.kind) {
                LockscreenNowBar.CardKind.CHARGING,
                LockscreenNowBar.CardKind.CHARGING_PULSE -> card.badgeText.orEmpty()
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
                val metaTv = TextView(context).apply {
                    text = metaLabel
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, if (card.kind == LockscreenNowBar.CardKind.CHARGING || card.kind == LockscreenNowBar.CardKind.CHARGING_PULSE) 14f else 11.5f)
                    typeface = Typeface.create("sans-serif-medium", if (card.kind == LockscreenNowBar.CardKind.CHARGING || card.kind == LockscreenNowBar.CardKind.CHARGING_PULSE) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(
                        when (card.kind) {
                            LockscreenNowBar.CardKind.CHARGING,
                            LockscreenNowBar.CardKind.CHARGING_PULSE -> lerpColor(0xFF16A34A.toInt(), 0xFF4ADE80.toInt(), effDark)
                            LockscreenNowBar.CardKind.TIMER_RECORDER -> lerpColor(0xFFD97706.toInt(), 0xFFFBBF24.toInt(), effDark)
                            else -> tertiaryFg
                        },
                    )
                    includeFontPadding = false
                }
                topLine.addView(
                    metaTv,
                    LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dpInt(8f)
                    },
                )
            }

            if (card.kind == LockscreenNowBar.CardKind.NOTIFICATION || card.kind == LockscreenNowBar.CardKind.LIVE_ISLAND) {
                val dismissBtn = TextView(context).apply {
                    text = "×"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    setTextColor(tertiaryFg)
                    gravity = Gravity.CENTER
                    setPadding(dpInt(8f), 0, dpInt(2f), 0)
                    setOnClickListener { onDismissCard(card.id) }
                }
                topLine.addView(
                    dismissBtn,
                    LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dpInt(4f)
                    },
                )
            }
            rightCol.addView(topLine, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

            // 应用来源副标（当标题与来源应用名不同时轻展示，保持与系统通知一致的层级）
            if (!redacted && card.sourceAppName.isNotBlank() && card.sourceAppName != titleText && card.kind == LockscreenNowBar.CardKind.NOTIFICATION) {
                val appSubTv = TextView(context).apply {
                    text = card.sourceAppName
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTextColor(tertiaryFg)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    includeFontPadding = false
                }
                rightCol.addView(
                    appSubTv,
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dpInt(2f)
                    },
                )
            }

            // 完整多行正文（最多 10 行，完整显示长文本与多条聊天记录）
            val bodyText = when {
                redacted -> "包含验证码等敏感信息，解锁后查看"
                card.fullBody.isNotBlank() -> card.fullBody
                else -> card.subtitle
            }
            if (bodyText.isNotBlank()) {
                val bodyTv = TextView(context).apply {
                    text = bodyText
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                    setTextColor(secondaryFg)
                    setLineSpacing(dp(3f), 1f)
                    maxLines = 10
                    ellipsize = TextUtils.TruncateAt.END
                    includeFontPadding = false
                }
                rightCol.addView(
                    bodyTv,
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dpInt(5f)
                    },
                )
            }

            // 充电状态信息胶囊 / 媒体进度条与三键控播 / 普通通知原生快捷操作
            if (card.kind == LockscreenNowBar.CardKind.MEDIA && card.actions.isNotEmpty()) {
                if (card.progress != null) {
                    val progBar = ProgressBarStripView(context).apply {
                        setProgress(card.progress, card.accentColor, lerpColor(0x1E000000, 0x26FFFFFF, effDark))
                    }
                    rightCol.addView(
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
                    setColors(Color.TRANSPARENT, primaryFg)
                    setOnClickListener { prevAct?.onClick?.invoke() }
                }
                val tBtn = MediaControlButtonView(
                    context,
                    if (card.isPlaying) NowBarIconKind.PAUSE else NowBarIconKind.PLAY,
                    showCircleBg = true,
                ).apply {
                    setColors(chipBg, primaryFg)
                    setOnClickListener { toggleAct?.onClick?.invoke() }
                }
                val nBtn = MediaControlButtonView(context, NowBarIconKind.NEXT, showCircleBg = false).apply {
                    setColors(Color.TRANSPARENT, primaryFg)
                    setOnClickListener { nextAct?.onClick?.invoke() }
                }
                ctrlRow.addView(pBtn, LinearLayout.LayoutParams(dpInt(36f), dpInt(36f)))
                ctrlRow.addView(
                    tBtn,
                    LinearLayout.LayoutParams(dpInt(38f), dpInt(38f)).apply {
                        marginStart = dpInt(10f)
                        marginEnd = dpInt(10f)
                    },
                )
                ctrlRow.addView(nBtn, LinearLayout.LayoutParams(dpInt(36f), dpInt(36f)))
                rightCol.addView(
                    ctrlRow,
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dpInt(10f)
                    },
                )
            } else if (card.detailChips.isNotEmpty()) {
                val chipRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                for ((cIdx, chip) in card.detailChips.take(2).withIndex()) {
                    val chipTv = TextView(context).apply {
                        text = chip
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setTextColor(secondaryFg)
                        setPadding(dpInt(10f), dpInt(4f), dpInt(10f), dpInt(4f))
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dp(10f)
                            setColor(chipBg)
                        }
                    }
                    chipRow.addView(
                        chipTv,
                        LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                            if (cIdx > 0) marginStart = dpInt(6f)
                        },
                    )
                }
                rightCol.addView(
                    chipRow,
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dpInt(8f)
                    },
                )
            } else if (!redacted && card.actions.isNotEmpty()) {
                val actRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                }
                for ((aIdx, act) in card.actions.take(2).withIndex()) {
                    val actBtn = TextView(context).apply {
                        text = act.label
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setTextColor(primaryFg)
                        setPadding(dpInt(13f), dpInt(6f), dpInt(13f), dpInt(6f))
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dp(12f)
                            setColor(chipBg)
                        }
                        setOnClickListener { act.onClick.invoke() }
                    }
                    actRow.addView(
                        actBtn,
                        LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                            if (aIdx > 0) marginStart = dpInt(8f)
                        },
                    )
                }
                rightCol.addView(
                    actRow,
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dpInt(10f)
                    },
                )
            }

            rootRow.addView(rightCol, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            shell.addView(rootRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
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
            shell.updateSdfSize(targetCardW.toFloat(), dp(96f))

            fullscreenListContainer.addView(
                shell,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) topMargin = dpInt(10f)
                },
            )
        }
    }

    // ── 数据绑定（底部直读胶囊） ──────────────────────────────────────────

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

        val allowTwoLineBody = card.kind == LockscreenNowBar.CardKind.NOTIFICATION &&
            !redacted &&
            subtitleText.isNotEmpty() &&
            config.heightDp >= 52f
        subtitleView.maxLines = if (allowTwoLineBody) 2 else 1

        titleView.text = titleText
        subtitleView.text = subtitleText
        subtitleView.visibility = if (subtitleText.isEmpty()) View.GONE else View.VISIBLE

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
            LockscreenNowBar.CardKind.CHARGING,
            LockscreenNowBar.CardKind.CHARGING_PULSE -> {
                rightValueText.text = card.badgeText ?: ""
                rightValueText.visibility = if (rightValueText.text.isNotEmpty()) View.VISIBLE else View.GONE
            }
            LockscreenNowBar.CardKind.TIMER_RECORDER -> {
                if (card.chronometerBase > 0L) {
                    updateChronometerText(card)
                } else {
                    rightValueText.text = card.badgeText ?: ""
                }
                rightValueText.visibility = if (rightValueText.text.isNotEmpty()) View.VISIBLE else View.GONE
            }
            LockscreenNowBar.CardKind.LIVE_ISLAND,
            LockscreenNowBar.CardKind.NOTIFICATION -> {
                val tag = card.badgeText?.takeIf { it.isNotBlank() }
                    ?: if (card.kind == LockscreenNowBar.CardKind.NOTIFICATION) formatRelativeTime(card.updatedAt) else null
                if (!tag.isNullOrBlank()) {
                    rightValueText.text = tag
                    rightValueText.visibility = View.VISIBLE
                }
            }
        }

        if (cards.size > 1 && card.kind != LockscreenNowBar.CardKind.MEDIA) {
            stackCountPill.text = "${activeIndex + 1}/${cards.size}"
            stackCountPill.visibility = View.VISIBLE
        } else {
            stackCountPill.visibility = View.GONE
        }

        val hasMulti = cards.size > 1
        pillPageDots.visibility = if (hasMulti) View.VISIBLE else View.GONE
        if (hasMulti) {
            pillPageDots.setPage(activeIndex, cards.size)
        }
        val padB = if (hasMulti) dpInt(8f) else dpInt(6f)
        if (contentRow.paddingBottom != padB) {
            contentRow.setPadding(dpInt(10f), dpInt(5.5f), dpInt(10f), padB)
        }

        applyForegroundColors()

        main.removeCallbacks(ticker)
        if (card.chronometerBase > 0L) {
            main.postDelayed(ticker, 1000L)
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
        applyForegroundColors(effDark)
    }

    private fun applyForegroundColors(
        effDark: Float = (systemDarkProgress + (1f - systemDarkProgress) * dozeAmount).coerceIn(0f, 1f),
    ) {
        val card = currentCard()
        val awakePrimary = lerpColor(0xFF121417.toInt(), 0xFFF8FAFC.toInt(), effDark)
        val awakeSecondary = lerpColor(0xB8121417.toInt(), 0xB8FFFFFF.toInt(), effDark)
        val aodPrimary = 0xE0FFFFFF.toInt()
        val aodSecondary = 0x99FFFFFF.toInt()

        val primaryFg = lerpColor(awakePrimary, aodPrimary, dozeAmount)
        val secondaryFg = lerpColor(awakeSecondary, aodSecondary, dozeAmount)

        titleView.setTextColor(primaryFg)
        subtitleView.setTextColor(secondaryFg)

        when (card?.kind) {
            LockscreenNowBar.CardKind.CHARGING,
            LockscreenNowBar.CardKind.CHARGING_PULSE -> {
                val green = lerpColor(0xFF16A34A.toInt(), 0xFF4ADE80.toInt(), effDark)
                rightValueText.setTextColor(lerpColor(green, 0xCC4ADE80.toInt(), dozeAmount))
                rightValueText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            }
            LockscreenNowBar.CardKind.TIMER_RECORDER -> {
                val amber = lerpColor(0xFFD97706.toInt(), 0xFFFBBF24.toInt(), effDark)
                rightValueText.setTextColor(lerpColor(amber, 0xCCFBBF24.toInt(), dozeAmount))
                rightValueText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            }
            else -> {
                rightValueText.setTextColor(secondaryFg)
                rightValueText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
            }
        }

        val btnBg = lerpColor(0x16000000, 0x24FFFFFF, effDark)
        val finalBtnBg = lerpColor(btnBg, 0x16FFFFFF, dozeAmount)
        mediaPrevBtn.setColors(bgColor = Color.TRANSPARENT, fgColor = primaryFg)
        mediaPlayBtn.setColors(bgColor = finalBtnBg, fgColor = primaryFg)
        mediaNextBtn.setColors(bgColor = Color.TRANSPARENT, fgColor = primaryFg)

        val pillBg = lerpColor(0x16000000, 0x22FFFFFF, effDark)
        stackCountPill.setTextColor(secondaryFg)
        stackCountPill.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(8f)
            setColor(lerpColor(pillBg, 0x14FFFFFF, dozeAmount))
        }
        pillPageDots.setColors(
            activeColor = lerpColor(primaryFg, 0xCCFFFFFF.toInt(), dozeAmount),
            inactiveColor = lerpColor(
                lerpColor(0x38000000, 0x45FFFFFF, effDark),
                0x33FFFFFF,
                dozeAmount,
            ),
        )
    }

    // ── 几何求解与布局（底部快捷对齐） ────────────────────────────────────

    private fun recomputeLayout(forceRequest: Boolean) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || cards.isEmpty()) return

        val resolvedSensor = sensor ?: FingerprintQuickGeometry.resolveFingerSensor(w, h)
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
        )
        layoutSolved = solved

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
            stackCard2.updateSdfSize(w2.toFloat(), targetH.toFloat())
        } else {
            stackCard2.visibility = View.GONE
            stack2Rect.setEmpty()
        }

        val iconSize = (targetH - dp(18f)).roundToInt().coerceIn(dpInt(26f), dpInt(36f))
        val iconLp = iconHost.layoutParams
        if (iconLp.width != iconSize || iconLp.height != iconSize) {
            iconLp.width = iconSize
            iconLp.height = iconSize
            iconHost.layoutParams = iconLp
        }

        if (fullscreenOpen) {
            val cardW = (w - fullscreenSheet.paddingLeft - fullscreenSheet.paddingRight).coerceAtLeast(dp(240f))
            for (shell in fullscreenShells) {
                val hPx = shell.height.takeIf { it > 0 }?.toFloat() ?: dp(96f)
                shell.updateSdfSize(cardW, hPx)
            }
        }

        onLayoutBoundsChanged(if (config.avoidNotifications) solved.notificationMaxBottomPx else 0f)
        if (forceRequest) {
            requestLayout()
            invalidate()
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
            diffMin < 60L -> "${diffMin}m"
            diffMin < 1440L -> "${diffMin / 60L}h"
            else -> "${diffMin / 1440L}d"
        }
    }

    // ── 子视图：双层 MiuiX 卡片壳（独立 backdropView + 前景内容） ──────────

    private inner class MiuiCardShellView(
        context: Context,
        private val isStackPeek: Boolean,
    ) : FrameLayout(context) {

        private var cornerRadiusPx: Float = dp(24f)
        private var hardwareActive: Boolean = false
        private var currentMaterial: String = LockscreenNowBar.DEFAULT_MATERIAL
        private var currentEffDark: Float = 1f
        private var currentDoze: Float = 0f

        private val backdropView: View = View(context).apply {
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

    /** 媒体进度轻窄条（全屏卡片内与 MiuiX 媒体卡统一）。 */
    private inner class ProgressBarStripView(context: Context) : View(context) {
        private var fraction = 0f
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        fun setProgress(p: Float, fillColor: Int, trackColor: Int) {
            fraction = p.coerceIn(0f, 1f)
            fillPaint.color = fillColor
            trackPaint.color = trackColor
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val r = h * 0.5f
            canvas.drawRoundRect(0f, 0f, w, h, r, r, trackPaint)
            val fw = (w * fraction).coerceAtLeast(h)
            canvas.drawRoundRect(0f, 0f, min(w, fw), h, r, r, fillPaint)
        }
    }

    /** 媒体卡片内联三键按钮（上一首 / 播放暂停 / 下一首，胶囊与全屏共用）。 */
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
                NowBarIconKind.TEXT -> Unit
            }
        }
    }

    /** 左侧状态图标（无应用/专辑位图时渲染纯净 MiuiX 风格图标）。 */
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
                LockscreenNowBar.CardKind.CHARGING,
                LockscreenNowBar.CardKind.CHARGING_PULSE -> {
                    path.moveTo(cx + u * 0.16f, cy - u * 1.05f)
                    path.lineTo(cx - u * 0.72f, cy + u * 0.12f)
                    path.lineTo(cx - u * 0.04f, cy + u * 0.12f)
                    path.lineTo(cx - u * 0.24f, cy + u * 1.05f)
                    path.lineTo(cx + u * 0.72f, cy - u * 0.12f)
                    path.lineTo(cx + u * 0.04f, cy - u * 0.12f)
                    path.close()
                    canvas.drawPath(path, fgPaint)
                }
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

    /** 底部胶囊内微圆点多卡指示器（占用零水平宽度，媒体卡也能直观提示可左右滑动切卡）。 */
    private inner class PillPageDotsView(context: Context) : View(context) {
        private var count = 0
        private var index = 0
        private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val inactivePaint = Paint(Paint.ANTI_ALIAS_FLAG)

        fun setPage(activeIdx: Int, totalCount: Int) {
            val clampedCount = totalCount.coerceAtMost(5)
            val mappedIdx = if (totalCount <= 5) {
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
            val dotD = dp(3.2f)
            val activeW = dp(9.5f)
            val gap = dp(3.5f)
            val totalW = if (count <= 1) 0 else (activeW + (count - 1) * dotD + (count - 1) * gap).roundToInt() + 2
            val h = MeasureSpec.getSize(heightMeasureSpec).coerceAtLeast(dpInt(4f))
            setMeasuredDimension(totalW, h)
        }

        override fun onDraw(canvas: Canvas) {
            if (count <= 1) return
            val dotD = dp(3.2f)
            val activeW = dp(9.5f)
            val gap = dp(3.5f)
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
