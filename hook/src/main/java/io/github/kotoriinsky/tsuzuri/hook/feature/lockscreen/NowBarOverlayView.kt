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
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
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
 * 锁屏实时窗（锁屏直读形态 + HyperOS 4 原生双层 MiuiX 硬件材质 + 120Hz 全屏息屏连续过渡）。
 *
 * - 无冗余展开大框与全屏遮罩：直接在底部快捷方式之间展示可读的实时通知、媒体、充电、计时与实况；
 * - 严格遵循 HyperOS 4 双层硬件模糊契约：父容器 `blurHost` 负责 `100dp` 容器模糊，
 *   子卡片独立 `backdropView` 负责元素混色（mode 107/106）与液态玻璃（42 参数），文字图标完全不受混色污染；
 * - 直接交互：点按卡片解锁并跳转目标应用、媒体卡片右侧直接点击播放/暂停、
 *   多卡支持上下/左右滑动或点按顶部露边/计数角标切卡，单卡横滑可临时划掉。
 */
internal class NowBarOverlayView(
    context: Context,
    private val onDismissCard: (String) -> Unit,
    private val onLayoutBoundsChanged: (avoidBottomPx: Float) -> Unit,
) : FrameLayout(context) {

    private val density = context.resources.displayMetrics.density
    private val miuiTokens = LockscreenCompat.resolveMaterialTokens(context)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val main = Handler(Looper.getMainLooper())
    private val springEase = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)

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

    // ── 展开全部通知抽屉状态 ──────────────────────────────────────────────
    private var drawerOpen: Boolean = false
    private var drawerFraction: Float = 0f
    private var drawerAnimator: ValueAnimator? = null
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val drawerBounds = RectF()
    private val drawerShells = ArrayList<MiuiCardShellView>()

    private var layoutSolved: LockscreenNowBarLayout? = null
    private val activeCardRect = RectF()
    private val stack1Rect = RectF()
    private val stack2Rect = RectF()

    // ── 双层硬件模糊层级：blurHost(容器模糊) -> cards(backdropView 元素混色 + 内容) ─
    private val blurHost: FrameLayout
    private val stackCard2: MiuiCardShellView
    private val stackCard1: MiuiCardShellView
    private val cardShell: MiuiCardShellView

    // ── MiuiX 全部通知列表抽屉（复用同一 blurHost，零单层模糊冲突） ────────
    private val drawerRoot: LinearLayout
    private val drawerHeaderRow: LinearLayout
    private val drawerHeaderTitle: TextView
    private val drawerCloseBtn: TextView
    private val drawerScrollView: android.widget.ScrollView
    private val drawerListContainer: LinearLayout

    // ── 主胶囊直读内容行 ──────────────────────────────────────────────────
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

    // ── 手势追踪 ──────────────────────────────────────────────────────────
    private var downRawX = 0f
    private var downRawY = 0f
    private var draggingAxis = 0 // 0=none, 1=horizontal, 2=vertical
    private var gestureStartedInCard = false
    private var gestureStartedInStackPeek = false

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
        setWillNotDraw(false)
        visibility = View.GONE

        blurHost = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
        }
        addView(blurHost, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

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
                if (dozeAmount <= 0.65f) {
                    setDrawerOpen(true, animate = true)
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

        // ── MiuiX 全部通知列表抽屉 ────────────────────────────────────────
        drawerRoot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            visibility = View.GONE
            alpha = 0f
        }
        drawerHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpInt(4f), dpInt(0f), dpInt(4f), dpInt(8f))
        }
        drawerHeaderTitle = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
        }
        drawerCloseBtn = TextView(context).apply {
            text = "收起"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            setPadding(dpInt(12f), dpInt(5f), dpInt(12f), dpInt(5f))
            setOnClickListener { setDrawerOpen(false, animate = true) }
        }
        drawerHeaderRow.addView(drawerHeaderTitle, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        drawerHeaderRow.addView(drawerCloseBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        drawerRoot.addView(drawerHeaderRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        drawerListContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        drawerScrollView = android.widget.ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            clipToPadding = false
            addView(
                drawerListContainer,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
            )
        }
        drawerRoot.addView(drawerScrollView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        blurHost.addView(drawerRoot, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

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
            setDrawerOpen(false, animate = false)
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
        if (drawerOpen) {
            rebuildDrawerCards()
        }
        recomputeLayout(forceRequest = true)
        if (!wasVisible || materialChanged) {
            applySurfaceAndForeground(fullSurfaceReset = true)
        }

        if (switchedByNewEvent && dozeAmount < 0.5f) {
            cardShell.translationY = dp(8f)
            cardShell.alpha = 0.80f
            cardShell.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(200L)
                .setInterpolator(springEase)
                .start()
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

        if (clampedDoze > 0.35f && drawerOpen) {
            setDrawerOpen(false, animate = false)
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

        if (dozeAmount > 0.35f && drawerOpen) {
            setDrawerOpen(false, animate = false)
        }
        applySurfaceAndForeground(fullSurfaceReset = false)
    }

    fun closeDrawerIfOpen() {
        if (drawerOpen) setDrawerOpen(false, animate = false)
    }

    fun containsRawPoint(rawX: Float, rawY: Float): Boolean {
        if (visibility != View.VISIBLE || cards.isEmpty()) return false
        if (drawerOpen) return true
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val localX = rawX - loc[0]
        val localY = rawY - loc[1]
        if (isInsideRect(activeCardRect, localX, localY, dp(6f))) return true
        if (cards.size > 1 && isInsideRect(stack1Rect, localX, localY, dp(4f))) return true
        return false
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (visibility == View.VISIBLE && drawerFraction > 0.01f) {
            scrimPaint.color = Color.argb((72 * drawerFraction).roundToInt(), 0, 0, 0)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
        }
        super.dispatchDraw(canvas)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            recomputeLayout(forceRequest = true)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        drawerAnimator?.cancel()
        toneAnimator?.cancel()
        main.removeCallbacks(ticker)
        clearAllHardwareMaterials()
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (visibility != View.VISIBLE || cards.isEmpty() || dozeAmount > 0.65f) return false
        if (drawerOpen) {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN && !isInsideRect(drawerBounds, ev.x, ev.y, dp(6f))) {
                setDrawerOpen(false, animate = true)
                return true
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
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!gestureStartedInCard) return false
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
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (visibility != View.VISIBLE || cards.isEmpty() || dozeAmount > 0.65f) return false
        if (drawerOpen) {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN && !isInsideRect(drawerBounds, ev.x, ev.y, dp(6f))) {
                setDrawerOpen(false, animate = true)
                return true
            }
            return true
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
                return gestureStartedInCard || gestureStartedInStackPeek
            }
            MotionEvent.ACTION_MOVE -> {
                if (!gestureStartedInCard) return gestureStartedInStackPeek
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (draggingAxis == 0 && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                    draggingAxis = if (abs(dx) > abs(dy) * 1.15f) 1 else 2
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (draggingAxis == 1) {
                    cardShell.translationX = dx * (if (cards.size > 1) 0.58f else 0.72f)
                    val frac = (abs(dx) / max(1f, activeCardRect.width() * 0.65f)).coerceIn(0f, 1f)
                    if (cards.size > 1) {
                        cardShell.rotation = (dx / max(1f, activeCardRect.width())) * 3.8f
                        cardShell.alpha = 1f - frac * 0.22f
                        updateStackDeckDragProgress(frac)
                    } else {
                        cardShell.alpha = 1f - frac * 0.55f
                    }
                } else if (draggingAxis == 2) {
                    cardShell.translationY = (dy * 0.30f).coerceIn(-dp(24f), dp(20f))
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

                if (gestureStartedInStackPeek) {
                    if (!cancelled && abs(dx) <= touchSlop * 2f && abs(dy) <= touchSlop * 2f && cards.size > 1) {
                        setDrawerOpen(true, animate = true)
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
                        // 点按通知/实况/状态胶囊展开全部通知完整正文抽屉
                        setDrawerOpen(true, animate = true)
                    }
                } else if (!cancelled && draggingAxis == 1 && cards.size > 1 && abs(dx) > dp(34f)) {
                    cycleCard(if (dx < 0f) 1 else -1, vertical = false)
                } else if (!cancelled && draggingAxis == 1 && cards.size == 1 && abs(dx) > activeCardRect.width() * 0.28f) {
                    val dismissed = currentCard()
                    animateResetShell()
                    if (dismissed != null) onDismissCard(dismissed.id)
                } else if (!cancelled && draggingAxis == 2 && dy < -dp(26f)) {
                    animateResetShell()
                    setDrawerOpen(true, animate = true)
                } else if (!cancelled && draggingAxis == 2 && dy > dp(20f) && cards.size > 1) {
                    cycleCard(-1, vertical = true)
                } else {
                    animateResetShell()
                }
                gestureStartedInCard = false
                gestureStartedInStackPeek = false
                draggingAxis = 0
                return true
            }
        }
        return false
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

    private fun animateResetShell() {
        cardShell.animate()
            .translationX(0f)
            .translationY(0f)
            .rotation(0f)
            .alpha(1f)
            .setDuration(190L)
            .setInterpolator(springEase)
            .start()
        if (cards.size > 1) {
            stackCard1.animate().scaleX(1f).translationY(0f).setDuration(190L).start()
            if (cards.size >= 3) {
                stackCard2.animate().scaleX(1f).translationY(0f).setDuration(190L).start()
            }
        }
    }

    private fun cycleCard(delta: Int, vertical: Boolean) {
        if (cards.size <= 1) return
        activeIndex = (activeIndex + delta + cards.size) % cards.size
        bindCurrentCard()
        recomputeLayout(forceRequest = true)
        cardShell.rotation = 0f
        cardShell.translationX = if (!vertical) (if (delta > 0) dp(28f) else -dp(28f)) else 0f
        cardShell.translationY = if (vertical) (if (delta > 0) -dp(14f) else dp(14f)) else 0f
        cardShell.scaleX = 0.96f
        cardShell.scaleY = 0.96f
        cardShell.alpha = 0.74f
        cardShell.animate()
            .translationX(0f)
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(220L)
            .setInterpolator(springEase)
            .start()
        stackCard1.animate().scaleX(1f).translationY(0f).setDuration(180L).start()
        if (cards.size >= 3) {
            stackCard2.animate().scaleX(1f).translationY(0f).setDuration(180L).start()
        }
    }

    // ── 数据绑定（锁屏直读形态） ──────────────────────────────────────────

    private fun currentCard(): NowBarCard? = cards.getOrNull(activeIndex)

    private fun bindCurrentCard() {
        val card = currentCard() ?: return
        val redacted = config.privacyRedact && card.sensitive && deviceLocked

        val titleText = if (redacted) {
            card.sourceAppName.takeIf { it.isNotBlank() } ?: "新通知"
        } else {
            card.title.ifBlank { card.sourceAppName.ifBlank { "实时活动" } }
        }
        val subtitleText = when {
            redacted -> "解锁后查看通知内容"
            card.subtitle.isNotBlank() -> card.subtitle
            card.sourceAppName.isNotBlank() && card.sourceAppName != titleText -> card.sourceAppName
            else -> ""
        }

        // 胶囊高度 ≥ 52dp 时允许通知正文展示 2 行，提升锁屏直读体验；媒体/充电保持紧凑 1 行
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

        // 右侧区按卡片类型精准排布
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

        // 媒体卡右侧已放三键，多卡计数仅在非媒体卡展示（背后叠边同样提示多卡可切换）
        if (cards.size > 1 && card.kind != LockscreenNowBar.CardKind.MEDIA) {
            stackCountPill.text = "${activeIndex + 1}/${cards.size}"
            stackCountPill.visibility = View.VISIBLE
        } else {
            stackCountPill.visibility = View.GONE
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

    // ── MiuiX 全部通知列表抽屉（展开查看全部通知 + 长文本完整正文） ───────

    private fun setDrawerOpen(open: Boolean, animate: Boolean) {
        val targetOpen = open && cards.isNotEmpty() && dozeAmount <= 0.5f
        if (drawerOpen == targetOpen && !animate) {
            applyDrawerFraction(if (targetOpen) 1f else 0f)
            return
        }
        drawerOpen = targetOpen
        drawerAnimator?.cancel()
        if (targetOpen) {
            rebuildDrawerCards()
            recomputeLayout(forceRequest = true)
            drawerRoot.visibility = View.VISIBLE
            drawerScrollView.scrollTo(0, 0)
        }
        val targetFrac = if (targetOpen) 1f else 0f
        if (!animate) {
            applyDrawerFraction(targetFrac)
            if (!targetOpen) clearDrawerCards()
            return
        }
        drawerAnimator = ValueAnimator.ofFloat(drawerFraction, targetFrac).apply {
            duration = if (targetOpen) 240L else 190L
            interpolator = springEase
            addUpdateListener { anim ->
                applyDrawerFraction(anim.animatedValue as Float)
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!drawerOpen) {
                        clearDrawerCards()
                    }
                }
            })
            start()
        }
    }

    private fun applyDrawerFraction(frac: Float) {
        drawerFraction = frac.coerceIn(0f, 1f)
        val pillAlpha = (1f - drawerFraction * 1.4f).coerceIn(0f, 1f)
        cardShell.alpha = pillAlpha
        cardShell.visibility = if (pillAlpha > 0.02f) View.VISIBLE else View.INVISIBLE
        if (cards.size > 1) {
            stackCard1.alpha = lerp(0.84f, 0.52f, dozeAmount) * pillAlpha
            stackCard1.visibility = if (pillAlpha > 0.02f) View.VISIBLE else View.INVISIBLE
        }
        if (cards.size >= 3) {
            stackCard2.alpha = lerp(0.56f, 0.30f, dozeAmount) * pillAlpha
            stackCard2.visibility = if (pillAlpha > 0.02f) View.VISIBLE else View.INVISIBLE
        }
        if (drawerFraction > 0.01f) {
            drawerRoot.visibility = View.VISIBLE
            drawerRoot.alpha = drawerFraction
            drawerRoot.translationY = dp(20f) * (1f - drawerFraction)
        } else {
            drawerRoot.visibility = View.GONE
            drawerRoot.alpha = 0f
            drawerRoot.translationY = 0f
        }
        invalidate()
    }

    private fun clearDrawerCards() {
        for (shell in drawerShells) {
            shell.clearHardwareMaterial()
        }
        drawerShells.clear()
        drawerListContainer.removeAllViews()
        drawerRoot.visibility = View.GONE
    }

    private fun rebuildDrawerCards() {
        for (shell in drawerShells) {
            shell.clearHardwareMaterial()
        }
        drawerShells.clear()
        drawerListContainer.removeAllViews()

        val effDark = (systemDarkProgress + (1f - systemDarkProgress) * dozeAmount).coerceIn(0f, 1f)
        val primaryFg = lerpColor(0xFF121417.toInt(), 0xFFF8FAFC.toInt(), effDark)
        val secondaryFg = lerpColor(0xB8121417.toInt(), 0xBDFFFFFF.toInt(), effDark)
        val tertiaryFg = lerpColor(0x88121417.toInt(), 0x8AFFFFFF.toInt(), effDark)
        val chipBg = lerpColor(0x16000000, 0x22FFFFFF, effDark)

        drawerHeaderTitle.text = "锁屏通知 · ${cards.size}"
        drawerHeaderTitle.setTextColor(0xF0FFFFFF.toInt())
        drawerCloseBtn.setTextColor(0xF0FFFFFF.toInt())
        drawerCloseBtn.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14f)
            setColor(0x38FFFFFF)
        }

        val cardRadius = miuiTokens.cardRadiusPx.coerceIn(dp(18f), dp(26f))

        for ((idx, card) in cards.withIndex()) {
            val redacted = config.privacyRedact && card.sensitive && deviceLocked
            val shell = MiuiCardShellView(context, isStackPeek = false).apply {
                setCornerRadius(cardRadius)
                elevation = dp(6f)
            }
            drawerShells += shell

            val bodyCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dpInt(14f), dpInt(12f), dpInt(14f), dpInt(12f))
                setOnClickListener {
                    val tap = card.onContentTap
                    if (tap != null) {
                        setDrawerOpen(false, animate = false)
                        tap.invoke()
                    }
                }
            }

            // 顶行：应用图标 + 应用名 + 右侧时间/数值 + 关闭钮
            val headerRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val miniIconHost = FrameLayout(context)
            if (card.icon != null) {
                val iv = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setImageBitmap(card.icon)
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, dp(7f))
                        }
                    }
                    clipToOutline = true
                }
                miniIconHost.addView(iv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            } else {
                val dot = AccentGlyphView(context).apply { setStyle(card.kind, card.accentColor) }
                miniIconHost.addView(dot, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            }
            headerRow.addView(
                miniIconHost,
                LinearLayout.LayoutParams(dpInt(22f), dpInt(22f)).apply { marginEnd = dpInt(8f) },
            )

            val appNameTv = TextView(context).apply {
                text = card.sourceAppName.ifBlank {
                    when (card.kind) {
                        LockscreenNowBar.CardKind.CHARGING,
                        LockscreenNowBar.CardKind.CHARGING_PULSE -> "充电状态"
                        LockscreenNowBar.CardKind.TIMER_RECORDER -> "计时与录音"
                        else -> "实时通知"
                    }
                }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(secondaryFg)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            headerRow.addView(appNameTv, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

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
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setTextColor(
                        if (card.kind == LockscreenNowBar.CardKind.CHARGING || card.kind == LockscreenNowBar.CardKind.CHARGING_PULSE) {
                            lerpColor(0xFF16A34A.toInt(), 0xFF4ADE80.toInt(), effDark)
                        } else {
                            tertiaryFg
                        },
                    )
                    includeFontPadding = false
                }
                headerRow.addView(
                    metaTv,
                    LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dpInt(8f)
                    },
                )
            }

            if (card.kind == LockscreenNowBar.CardKind.NOTIFICATION || card.kind == LockscreenNowBar.CardKind.LIVE_ISLAND) {
                val dismissBtn = TextView(context).apply {
                    text = "×"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setTextColor(tertiaryFg)
                    gravity = Gravity.CENTER
                    setPadding(dpInt(8f), dpInt(0f), dpInt(2f), dpInt(0f))
                    setOnClickListener { onDismissCard(card.id) }
                }
                headerRow.addView(
                    dismissBtn,
                    LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dpInt(4f)
                    },
                )
            }
            bodyCol.addView(headerRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

            // 标题行
            val titleText = if (redacted) {
                card.sourceAppName.takeIf { it.isNotBlank() } ?: "敏感通知"
            } else {
                card.title.ifBlank { card.sourceAppName }
            }
            val titleTv = TextView(context).apply {
                text = titleText
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(primaryFg)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            bodyCol.addView(
                titleTv,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dpInt(6f)
                },
            )

            // 完整多行正文（不截断长文本）
            val bodyText = when {
                redacted -> "包含验证码等敏感信息，解锁后查看"
                card.fullBody.isNotBlank() -> card.fullBody
                else -> card.subtitle
            }
            if (bodyText.isNotBlank()) {
                val bodyTv = TextView(context).apply {
                    text = bodyText
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.2f)
                    typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                    setTextColor(secondaryFg)
                    setLineSpacing(dp(2.5f), 1f)
                    maxLines = 8
                    ellipsize = TextUtils.TruncateAt.END
                    includeFontPadding = false
                }
                bodyCol.addView(
                    bodyTv,
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dpInt(4f)
                    },
                )
            }

            // 媒体卡在抽屉内同样提供三键控播；普通通知提供原生快捷操作按钮
            if (card.kind == LockscreenNowBar.CardKind.MEDIA && card.actions.isNotEmpty()) {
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
                ctrlRow.addView(pBtn, LinearLayout.LayoutParams(dpInt(34f), dpInt(34f)))
                ctrlRow.addView(
                    tBtn,
                    LinearLayout.LayoutParams(dpInt(36f), dpInt(36f)).apply {
                        marginStart = dpInt(8f)
                        marginEnd = dpInt(8f)
                    },
                )
                ctrlRow.addView(nBtn, LinearLayout.LayoutParams(dpInt(34f), dpInt(34f)))
                bodyCol.addView(
                    ctrlRow,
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
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setTextColor(primaryFg)
                        setPadding(dpInt(12f), dpInt(6f), dpInt(12f), dpInt(6f))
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
                bodyCol.addView(
                    actRow,
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dpInt(8f)
                    },
                )
            }

            shell.addView(bodyCol, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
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

            drawerListContainer.addView(
                shell,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) topMargin = dpInt(10f)
                },
            )
        }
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
        cardShell.clearHardwareMaterial()
        stackCard1.clearHardwareMaterial()
        stackCard2.clearHardwareMaterial()
        for (shell in drawerShells) {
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

        if (drawerOpen) {
            for (shell in drawerShells) {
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

        // 息屏态仅做温和整体亮度收敛（保持通知清晰可读）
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
    }

    // ── 几何求解与布局（与左右快捷方式对齐） ────────────────────────────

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

        // 主卡片尺寸与位置
        val targetW = activeCardRect.width().roundToInt().coerceAtLeast(1)
        val targetH = activeCardRect.height().roundToInt().coerceAtLeast(1)
        cardShell.setCornerRadius(cornerR)
        applyShellBounds(cardShell, activeCardRect.left, activeCardRect.top, targetW, targetH)
        cardShell.updateSdfSize(targetW.toFloat(), targetH.toFloat())

        // 背后真实硬件模糊叠边（多卡时柔和露出上方两层）
        if (cards.size > 1) {
            val w1 = (targetW * 0.92f).roundToInt().coerceAtLeast(1)
            val l1 = activeCardRect.centerX() - w1 * 0.5f
            val t1 = activeCardRect.top - dp(5.5f)
            stack1Rect.set(l1, t1, l1 + w1, t1 + targetH)
            stackCard1.visibility = View.VISIBLE
            stackCard1.setCornerRadius((cornerR - dp(2f)).coerceAtLeast(dp(12f)))
            applyShellBounds(stackCard1, l1, t1, w1, targetH)
            stackCard1.alpha = lerp(0.84f, 0.52f, dozeAmount)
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
            stackCard2.visibility = View.VISIBLE
            stackCard2.setCornerRadius((cornerR - dp(4f)).coerceAtLeast(dp(10f)))
            applyShellBounds(stackCard2, l2, t2, w2, targetH)
            stackCard2.alpha = lerp(0.56f, 0.30f, dozeAmount)
            stackCard2.updateSdfSize(w2.toFloat(), targetH.toFloat())
        } else {
            stackCard2.visibility = View.GONE
            stack2Rect.setEmpty()
        }

        // 根据胶囊实际高度微调图标尺寸
        val iconSize = (targetH - dp(18f)).roundToInt().coerceIn(dpInt(26f), dpInt(36f))
        val iconLp = iconHost.layoutParams
        if (iconLp.width != iconSize || iconLp.height != iconSize) {
            iconLp.width = iconSize
            iconLp.height = iconSize
            iconHost.layoutParams = iconLp
        }

        // 全部通知抽屉锚定在底部快捷方式上方，按 HyperOS 4 原生 14dp 边距排布
        val sidePad = miuiTokens.sidePaddingPx.coerceIn(dp(12f), dp(20f))
        val drawerW = (w - sidePad * 2f).roundToInt().coerceAtLeast(1)
        val drawerBottom = min(activeCardRect.bottom, solved.shortcutCenterY - solved.shortcutRadiusPx - dp(16f))
        val maxDrawerH = (drawerBottom - h * 0.24f).coerceAtLeast(dp(200f)).coerceAtMost(h * 0.56f)
        val maxScrollH = (maxDrawerH - dp(36f)).roundToInt().coerceAtLeast(dpInt(140f))
        val scrollLp = drawerScrollView.layoutParams as LinearLayout.LayoutParams
        if (scrollLp.height != LayoutParams.WRAP_CONTENT) {
            scrollLp.height = LayoutParams.WRAP_CONTENT
            drawerScrollView.layoutParams = scrollLp
        }
        drawerRoot.measure(
            MeasureSpec.makeMeasureSpec(drawerW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(maxDrawerH.roundToInt(), MeasureSpec.AT_MOST),
        )
        val measuredDrawerH = drawerRoot.measuredHeight.coerceIn(dpInt(96f), maxDrawerH.roundToInt())
        val drawerTop = (drawerBottom - measuredDrawerH).coerceAtLeast(h * 0.22f)
        val drawerLp = drawerRoot.layoutParams as LayoutParams
        val drawerLeftInt = sidePad.roundToInt()
        val drawerTopInt = drawerTop.roundToInt()
        if (drawerLp.width != drawerW ||
            drawerLp.height != measuredDrawerH ||
            drawerLp.leftMargin != drawerLeftInt ||
            drawerLp.topMargin != drawerTopInt
        ) {
            drawerLp.width = drawerW
            drawerLp.height = measuredDrawerH
            drawerLp.leftMargin = drawerLeftInt
            drawerLp.topMargin = drawerTopInt
            drawerRoot.layoutParams = drawerLp
        }
        drawerBounds.set(sidePad, drawerTop, sidePad + drawerW, drawerTop + measuredDrawerH)
        for (shell in drawerShells) {
            shell.updateSdfSize(drawerW.toFloat(), max(dp(72f), shell.measuredHeight.toFloat()))
        }
        if (scrollLp.height == LayoutParams.WRAP_CONTENT && measuredDrawerH >= maxDrawerH.roundToInt() - dpInt(2f)) {
            scrollLp.height = maxScrollH
            drawerScrollView.layoutParams = scrollLp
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

        /** 第二层独立背景视图：承载 `setMiViewBlurMode(1)`、元素混色与液态玻璃，完全隔离文字前景。 */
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

    /** 媒体卡片内联三键按钮（上一首 / 播放暂停 / 下一首，锁屏直接控播切歌）。 */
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
}
