package io.github.kotoriinsky.tsuzuri.hook.feature.lockscreen

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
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
import kotlin.math.sin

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
 * 锁屏实时窗（完全遵循 HyperOS 4 MiuiX 材质与卡片规范 + 全屏息屏显示同步）。
 *
 * - 收起态：与底部左右快捷方式齐平，紧凑 MiuiX 胶囊 + 多卡硬件模糊叠边；
 * - 展开态：位于快捷方式上方，按 HyperOS 4 原生 `notification_item_bg_radius`（24dp）与
 *   `notification_side_paddings`（14dp）构建 MiuiX 堆叠卡片栈，支持点按顶部露边切卡、左右/上滑翻页与下滑/点空白收起；
 * - 材质与息屏：100% 复用 HyperOS 4 原生硬件背景模糊（100dp）、元素混色（mode 107/106）与液态玻璃参数，
 *   全屏息屏 / 普通 AOD 期间保持通知可见并同步小米原生深浅/息屏过渡曲线。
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
    private val expandInterpolator = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)
    private val collapseInterpolator = PathInterpolator(0.30f, 0.0f, 0.20f, 1.0f)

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
    private var expanded: Boolean = false
    private var expandFraction: Float = 0f
    private var expandAnimator: ValueAnimator? = null
    private var pulsePhase: Float = 0f
    private var pulseAnimator: ValueAnimator? = null

    // ── 小米原生深浅色 + 息屏/亮屏过渡状态 ────────────────────────────────
    /** 1f = 系统深色模式，0f = 系统浅色模式。 */
    private var systemDarkMode: Boolean = true
    private var systemDarkProgress: Float = 1f
    private var toneAnimator: ValueAnimator? = null
    /** 0f = 亮屏，1f = 完全息屏 / Full AOD。 */
    private var dozeAmount: Float = 0f

    private var layoutSolved: LockscreenNowBarLayout? = null
    private val activeCardRect = RectF()
    private val computedExpandedRect = RectF()
    private val stack1Rect = RectF()
    private val stack2Rect = RectF()
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // ── 多卡堆叠背后预览卡（真实 MiuiX 硬件模糊层，展开态可点按切卡） ──────
    private val stackCard2: PillShellView
    private val stackCard1: PillShellView
    private val stack1PreviewRow: LinearLayout
    private val stack1IconView: ImageView
    private val stack1BadgeDot: AccentGlyphView
    private val stack1Title: TextView
    private val stack1CountBadge: TextView

    // ── 主卡片外壳 ────────────────────────────────────────────────────────
    private val cardShell: PillShellView

    // ── 收起态（Collapsed Pill） ──────────────────────────────────────────
    private val collapsedRow: LinearLayout
    private val collapsedIconView: ImageView
    private val collapsedBadgeDot: AccentGlyphView
    private val collapsedTitle: TextView
    private val collapsedSubtitle: TextView
    private val collapsedRightSlot: FrameLayout
    private val collapsedEqBars: EqualizerBarsView
    private val collapsedRightText: TextView

    // ── 展开态（One UI 7/8 专属大卡） ─────────────────────────────────────
    private val expandedRoot: LinearLayout
    // 顶部头行（左图标 + 标题/应用名 + 右上来源/时间/大计时器）
    private val expHeaderRow: LinearLayout
    private val expIconHost: FrameLayout
    private val expIconView: ImageView
    private val expBadgeDot: AccentGlyphView
    private val expTitle: TextView
    private val expSubtitle: TextView
    private val expMetaTag: TextView
    private val expBigValueText: TextView

    // 通知多行正文区（普通通知 / 实况卡专属）
    private val expBodyText: TextView

    // 进度区（媒体带时间刻度 / 充电粗光泽条）
    private val expProgressBox: LinearLayout
    private val expProgressTrack: ProgressPillView
    private val expTimeRow: LinearLayout
    private val expElapsedText: TextView
    private val expDurationText: TextView

    // 充电双信息胶囊 / 操作按钮行
    private val expActionRow: LinearLayout
    // 底部多卡圆点指示器 + 页码行
    private val expPageFooter: LinearLayout
    private val expPageDots: PageDotsView
    private val expPageCounter: TextView

    // ── 手势追踪 ──────────────────────────────────────────────────────────
    private var downRawX = 0f
    private var downRawY = 0f
    private var draggingAxis = 0 // 0=none, 1=horizontal, 2=vertical
    private var gestureStartedInCard = false
    private var gestureStartedInStackPeek = false
    private var dragFraction = 0f

    private val ticker = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow || visibility != View.VISIBLE || cards.isEmpty()) return
            val card = currentCard() ?: return
            var keepTicking = false
            if (card.chronometerBase > 0L) {
                updateChronometerTexts(card)
                keepTicking = true
            }
            if (card.kind == LockscreenNowBar.CardKind.MEDIA && card.isPlaying && card.durationMs > 0L && expanded) {
                updateLiveMediaProgress(card)
                keepTicking = true
            }
            if (keepTicking) {
                main.postDelayed(this, 1000L)
            }
        }
    }

    init {
        clipChildren = false
        clipToPadding = false
        setWillNotDraw(false)
        visibility = View.GONE

        stackCard2 = PillShellView(context).apply {
            isStackPeekCard = true
            clipChildren = true
            clipToPadding = true
            visibility = View.GONE
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                }
            }
            clipToOutline = true
        }
        addView(stackCard2, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        stackCard1 = PillShellView(context).apply {
            isStackPeekCard = true
            clipChildren = true
            clipToPadding = true
            visibility = View.GONE
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                }
            }
            clipToOutline = true
            setOnClickListener {
                if (expanded && cards.size > 1) {
                    cycleCard(1, vertical = true)
                }
            }
        }
        stack1PreviewRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpInt(14f), dpInt(5f), dpInt(14f), dpInt(5f))
            alpha = 0f
        }
        val stack1IconHost = FrameLayout(context)
        stack1IconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(6f))
                }
            }
            clipToOutline = true
        }
        stack1BadgeDot = AccentGlyphView(context)
        stack1IconHost.addView(stack1IconView, LayoutParams(dpInt(18f), dpInt(18f), Gravity.CENTER))
        stack1IconHost.addView(stack1BadgeDot, LayoutParams(dpInt(18f), dpInt(18f), Gravity.CENTER))
        stack1PreviewRow.addView(
            stack1IconHost,
            LinearLayout.LayoutParams(dpInt(18f), dpInt(18f)).apply { marginEnd = dpInt(8f) },
        )
        stack1Title = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        stack1CountBadge = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
        }
        stack1PreviewRow.addView(stack1Title, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        stack1PreviewRow.addView(
            stack1CountBadge,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dpInt(8f)
            },
        )
        stackCard1.addView(stack1PreviewRow, LayoutParams(LayoutParams.MATCH_PARENT, dpInt(30f), Gravity.TOP))
        addView(stackCard1, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        cardShell = PillShellView(context).apply {
            clipChildren = true
            clipToPadding = true
            elevation = dp(10f)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                }
            }
            clipToOutline = true
        }
        addView(cardShell, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        // ── 1. 收起态紧凑药丸 ─────────────────────────────────────────────
        collapsedRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpInt(9f), dpInt(6f), dpInt(11f), dpInt(6f))
        }

        val collapsedIconHost = FrameLayout(context)
        collapsedIconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(10f))
                }
            }
            clipToOutline = true
        }
        collapsedBadgeDot = AccentGlyphView(context)
        collapsedIconHost.addView(collapsedIconView, LayoutParams(dpInt(30f), dpInt(30f), Gravity.CENTER))
        collapsedIconHost.addView(collapsedBadgeDot, LayoutParams(dpInt(30f), dpInt(30f), Gravity.CENTER))
        collapsedRow.addView(
            collapsedIconHost,
            LinearLayout.LayoutParams(dpInt(30f), dpInt(30f)).apply { marginEnd = dpInt(9f) },
        )

        val collapsedTextCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        collapsedTitle = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        collapsedSubtitle = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        collapsedTextCol.addView(collapsedTitle)
        collapsedTextCol.addView(collapsedSubtitle)
        collapsedRow.addView(collapsedTextCol, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        collapsedRightSlot = FrameLayout(context)
        collapsedEqBars = EqualizerBarsView(context).apply {
            visibility = View.GONE
        }
        collapsedRightText = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        collapsedRightSlot.addView(collapsedEqBars, LayoutParams(dpInt(20f), dpInt(16f), Gravity.CENTER))
        collapsedRightSlot.addView(collapsedRightText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        collapsedRow.addView(
            collapsedRightSlot,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dpInt(8f)
            },
        )

        // ── 2. 展开态 MiuiX 规范卡片 ──────────────────────────────────────
        expandedRoot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpInt(16f), dpInt(14f), dpInt(16f), dpInt(12f))
            visibility = View.GONE
            alpha = 0f
        }

        expHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener { currentCard()?.onContentTap?.invoke() }
        }
        expIconHost = FrameLayout(context)
        expIconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(14f))
                }
            }
            clipToOutline = true
        }
        expBadgeDot = AccentGlyphView(context)
        expIconHost.addView(expIconView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        expIconHost.addView(expBadgeDot, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        expHeaderRow.addView(
            expIconHost,
            LinearLayout.LayoutParams(dpInt(52f), dpInt(52f)).apply { marginEnd = dpInt(14f) },
        )

        val expTextCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val expTitleLine = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        expTitle = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        expMetaTag = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dpInt(4f), dpInt(1f), dpInt(2f), dpInt(1f))
            visibility = View.GONE
        }
        expTitleLine.addView(expTitle, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        expTitleLine.addView(
            expMetaTag,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dpInt(8f)
            },
        )
        expSubtitle = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        expTextCol.addView(expTitleLine, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        expTextCol.addView(
            expSubtitle,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dpInt(3f)
            },
        )
        expHeaderRow.addView(expTextCol, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        expBigValueText = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 23f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        expHeaderRow.addView(
            expBigValueText,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dpInt(10f)
            },
        )
        expandedRoot.addView(expHeaderRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 通知/实况多行正文区
        expBodyText = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setLineSpacing(dp(2.5f), 1f)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
            setOnClickListener { currentCard()?.onContentTap?.invoke() }
        }
        expandedRoot.addView(
            expBodyText,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dpInt(10f)
            },
        )

        // 进度条 + 时间刻度行
        expProgressBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        expProgressTrack = ProgressPillView(context)
        expTimeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        expElapsedText = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }
        expDurationText = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.END
        }
        expTimeRow.addView(expElapsedText, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        expTimeRow.addView(expDurationText, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        expProgressBox.addView(expProgressTrack, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dpInt(10f)))
        expProgressBox.addView(
            expTimeRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dpInt(3f)
            },
        )
        expandedRoot.addView(
            expProgressBox,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dpInt(12f)
            },
        )

        // 操作按钮 / 信息胶囊行
        expActionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        expandedRoot.addView(
            expActionRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dpInt(52f)).apply {
                topMargin = dpInt(10f)
            },
        )

        // 多卡底部胶囊圆点指示器 + 页码（点按快速翻页）
        expPageFooter = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setOnClickListener {
                if (cards.size > 1) cycleCard(1, vertical = false)
            }
        }
        expPageDots = PageDotsView(context)
        expPageCounter = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        expPageFooter.addView(expPageDots, LinearLayout.LayoutParams(dpInt(84f), dpInt(14f)))
        expPageFooter.addView(
            expPageCounter,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dpInt(6f)
            },
        )
        expandedRoot.addView(
            expPageFooter,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dpInt(18f)).apply {
                topMargin = dpInt(6f)
            },
        )

        cardShell.addView(collapsedRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        cardShell.addView(expandedRoot, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        applyToneColors()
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
        config = newConfig
        sensor = newSensor
        if (newShortcuts != null) shortcutMetrics = newShortcuts
        deviceLocked = locked
        cards = newCards

        if (!config.enabled || cards.isEmpty()) {
            expanded = false
            expandFraction = 0f
            dragFraction = 0f
            stopPulse()
            collapsedEqBars.setAnimating(false)
            main.removeCallbacks(ticker)
            stackCard1.visibility = View.GONE
            stackCard2.visibility = View.GONE
            visibility = View.GONE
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
        bindCurrentCard()
        recomputeLayout(forceRequest = true)

        if (switchedByNewEvent && dozeAmount < 0.5f) {
            cardShell.translationY = dp(10f)
            cardShell.alpha = 0.78f
            cardShell.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(220L)
                .setInterpolator(expandInterpolator)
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
     * 同步小米原生深浅色模式与全屏息屏/亮屏过渡进度。
     *
     * @param isSystemDark `true` = 系统深色模式（`UI_MODE_NIGHT_YES`），`false` = 系统浅色模式。
     * @param doze `0f` = 亮屏，`1f` = 全屏息屏 / AOD。
     */
    fun setSurfaceTone(isSystemDark: Boolean, doze: Float, animateTheme: Boolean = true) {
        val clampedDoze = doze.coerceIn(0f, 1f)
        val dozeChanged = abs(dozeAmount - clampedDoze) > 0.004f
        dozeAmount = clampedDoze

        if (clampedDoze > 0.5f) {
            collapsedEqBars.setAnimating(false)
        } else if (currentCard()?.kind == LockscreenNowBar.CardKind.MEDIA && currentCard()?.isPlaying == true) {
            collapsedEqBars.setAnimating(true)
        }

        if (systemDarkMode != isSystemDark) {
            systemDarkMode = isSystemDark
            val target = if (isSystemDark) 1f else 0f
            toneAnimator?.cancel()
            if (!animateTheme) {
                systemDarkProgress = target
                applyToneColors()
            } else {
                toneAnimator = ValueAnimator.ofFloat(systemDarkProgress, target).apply {
                    duration = 260L
                    interpolator = DecelerateInterpolator()
                    addUpdateListener { anim ->
                        systemDarkProgress = anim.animatedValue as Float
                        applyToneColors()
                    }
                    start()
                }
            }
            return
        }
        if (dozeChanged) {
            applyToneColors()
        }
    }

    fun collapseIfExpanded() {
        if (expanded) setExpanded(false, animate = false)
    }

    fun containsRawPoint(rawX: Float, rawY: Float): Boolean {
        if (visibility != View.VISIBLE || cards.isEmpty()) return false
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val localX = rawX - loc[0]
        val localY = rawY - loc[1]
        if (isInsideRect(activeCardRect, localX, localY, dp(6f))) return true
        if (expanded && cards.size > 1 && isInsideRect(stack1Rect, localX, localY, dp(4f))) return true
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
        expandAnimator?.cancel()
        toneAnimator?.cancel()
        stopPulse()
        collapsedEqBars.setAnimating(false)
        main.removeCallbacks(ticker)
        cardShell.clearHardwareMaterial()
        stackCard1.clearHardwareMaterial()
        stackCard2.clearHardwareMaterial()
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (visibility == View.VISIBLE && expandFraction > 0.01f) {
            // 展开态柔和全屏微暗遮罩（聚焦堆叠卡片，避免抢锁屏壁纸色彩）
            scrimPaint.color = Color.argb((76 * expandFraction).roundToInt(), 0, 0, 0)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
        }
        super.dispatchDraw(canvas)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (visibility != View.VISIBLE || cards.isEmpty() || dozeAmount > 0.65f) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                draggingAxis = 0
                gestureStartedInCard = isInsideActiveCard(ev.x, ev.y)
                gestureStartedInStackPeek = !gestureStartedInCard &&
                    expanded &&
                    cards.size > 1 &&
                    isInsideRect(stack1Rect, ev.x, ev.y, dp(6f))
                if (expanded && !gestureStartedInCard && !gestureStartedInStackPeek) {
                    setExpanded(false, animate = true)
                    return true
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!gestureStartedInCard) return false
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                    draggingAxis = if (abs(dx) > abs(dy) * 1.15f) 1 else 2
                    if (!expanded ||
                        (draggingAxis == 1 && cards.size > 1) ||
                        (draggingAxis == 2 && (dy > 0f || cards.size > 1))
                    ) {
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
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                draggingAxis = 0
                gestureStartedInCard = isInsideActiveCard(ev.x, ev.y)
                gestureStartedInStackPeek = !gestureStartedInCard &&
                    expanded &&
                    cards.size > 1 &&
                    isInsideRect(stack1Rect, ev.x, ev.y, dp(6f))
                if (expanded && !gestureStartedInCard && !gestureStartedInStackPeek) {
                    setExpanded(false, animate = true)
                    return true
                }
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
                if (!expanded) {
                    if (draggingAxis == 1) {
                        cardShell.translationX = dx * 0.72f
                        val frac = (abs(dx) / max(1f, activeCardRect.width())).coerceIn(0f, 1f)
                        cardShell.alpha = 1f - frac * 0.55f
                    } else if (draggingAxis == 2 && cards.size > 1) {
                        cardShell.translationY = (dy * 0.28f).coerceIn(-dp(20f), dp(20f))
                    }
                } else {
                    if (draggingAxis == 1 && cards.size > 1) {
                        cardShell.translationX = dx * 0.65f
                        val frac = (abs(dx) / max(1f, activeCardRect.width() * 0.55f)).coerceIn(0f, 1f)
                        dragFraction = frac
                        cardShell.rotation = (dx / max(1f, activeCardRect.width())) * 5.5f
                        cardShell.alpha = 1f - frac * 0.24f
                        updateStackDeckDragProgress(frac)
                    } else if (draggingAxis == 2) {
                        if (dy > 0f) {
                            cardShell.translationY = dy * 0.50f
                        } else if (cards.size > 1) {
                            cardShell.translationY = (dy * 0.32f).coerceIn(-dp(36f), 0f)
                            val frac = (abs(dy) / dp(72f)).coerceIn(0f, 1f)
                            dragFraction = frac
                            updateStackDeckDragProgress(frac)
                        }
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
                        cycleCard(1, vertical = true)
                    }
                    gestureStartedInStackPeek = false
                    draggingAxis = 0
                    return true
                }
                if (!gestureStartedInCard) return false

                if (!cancelled && draggingAxis == 0 && abs(dx) <= touchSlop && abs(dy) <= touchSlop) {
                    if (!expanded) {
                        setExpanded(true, animate = true)
                    } else {
                        currentCard()?.onContentTap?.invoke()
                    }
                } else if (!cancelled && !expanded && draggingAxis == 1 && abs(dx) > activeCardRect.width() * 0.28f) {
                    val dismissed = currentCard()
                    animateResetShell()
                    if (dismissed != null) onDismissCard(dismissed.id)
                } else if (!cancelled && !expanded && draggingAxis == 2 && cards.size > 1 && abs(dy) > dp(22f)) {
                    cycleCard(if (dy < 0f) 1 else -1, vertical = true)
                } else if (!cancelled && expanded && draggingAxis == 1 && cards.size > 1 && abs(dx) > dp(42f)) {
                    cycleCard(if (dx < 0f) 1 else -1, vertical = false)
                } else if (!cancelled && expanded && draggingAxis == 2 && dy < -dp(34f) && cards.size > 1) {
                    cycleCard(1, vertical = true)
                } else if (!cancelled && expanded && draggingAxis == 2 && dy > dp(42f)) {
                    animateResetShell()
                    setExpanded(false, animate = true)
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
        if (cards.size <= 1 || !expanded) return
        val k = frac.coerceIn(0f, 1f)
        stackCard1.scaleX = lerp(0.93f, 0.99f, k)
        stackCard1.scaleY = lerp(0.95f, 0.995f, k)
        stackCard1.translationY = dp(18f) * k
        if (cards.size >= 3) {
            stackCard2.scaleX = lerp(0.86f, 0.93f, k)
            stackCard2.translationY = dp(12f) * k
        }
    }

    private fun animateResetShell() {
        dragFraction = 0f
        cardShell.animate()
            .translationX(0f)
            .translationY(0f)
            .rotation(0f)
            .alpha(1f)
            .setDuration(190L)
            .setInterpolator(expandInterpolator)
            .start()
        if (expanded && cards.size > 1) {
            stackCard1.animate()
                .scaleX(0.93f)
                .scaleY(0.95f)
                .translationY(0f)
                .setDuration(190L)
                .start()
            if (cards.size >= 3) {
                stackCard2.animate()
                    .scaleX(0.86f)
                    .translationY(0f)
                    .setDuration(190L)
                    .start()
            }
        }
    }

    private fun cycleCard(delta: Int, vertical: Boolean) {
        if (cards.size <= 1) return
        dragFraction = 0f
        activeIndex = (activeIndex + delta + cards.size) % cards.size
        bindCurrentCard()
        recomputeLayout(forceRequest = true)
        cardShell.rotation = 0f
        cardShell.translationX = if (!vertical) (if (delta > 0) dp(34f) else -dp(34f)) else 0f
        cardShell.translationY = if (vertical) (if (delta > 0) -dp(22f) else dp(22f)) else 0f
        cardShell.scaleX = 0.95f
        cardShell.scaleY = 0.95f
        cardShell.alpha = 0.72f
        cardShell.animate()
            .translationX(0f)
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(240L)
            .setInterpolator(expandInterpolator)
            .start()
        if (expanded) {
            stackCard1.translationY = -dp(8f)
            stackCard1.scaleX = 0.89f
            stackCard1.animate()
                .translationY(0f)
                .scaleX(0.93f)
                .scaleY(0.95f)
                .setDuration(240L)
                .setInterpolator(expandInterpolator)
                .start()
        }
        invalidate()
    }

    private fun setExpanded(target: Boolean, animate: Boolean) {
        if (expanded == target && (!animate || (expandFraction == if (target) 1f else 0f))) return
        expanded = target
        expandAnimator?.cancel()
        val end = if (target) 1f else 0f
        if (target) {
            recomputeLayout(forceRequest = false)
            main.removeCallbacks(ticker)
            main.postDelayed(ticker, 500L)
        }
        if (!animate) {
            expandFraction = end
            applyShellGeometry()
            return
        }
        expandAnimator = ValueAnimator.ofFloat(expandFraction, end).apply {
            duration = if (target) 280L else 210L
            interpolator = if (target) expandInterpolator else collapseInterpolator
            addUpdateListener { anim ->
                expandFraction = anim.animatedValue as Float
                applyShellGeometry()
            }
            start()
        }
    }

    private fun currentCard(): NowBarCard? =
        cards.getOrNull(activeIndex) ?: cards.firstOrNull()

    private fun effectiveDarkFactor(): Float =
        lerp(systemDarkProgress, 1f, dozeAmount).coerceIn(0f, 1f)

    private fun applyToneColors() {
        val dark = effectiveDarkFactor()
        val aod = dozeAmount.coerceIn(0f, 1f)

        val titleColor = blendArgb(
            blendArgb(Color.argb(230, 0, 0, 0), Color.argb(242, 255, 255, 255), dark),
            Color.argb(204, 255, 255, 255),
            aod,
        )
        val subColor = blendArgb(
            blendArgb(Color.argb(140, 0, 0, 0), Color.argb(153, 255, 255, 255), dark),
            Color.argb(128, 255, 255, 255),
            aod,
        )
        val bodyColor = blendArgb(
            blendArgb(Color.argb(191, 0, 0, 0), Color.argb(204, 255, 255, 255), dark),
            Color.argb(158, 255, 255, 255),
            aod,
        )
        val metaColor = blendArgb(
            blendArgb(Color.argb(112, 0, 0, 0), Color.argb(128, 255, 255, 255), dark),
            Color.argb(102, 255, 255, 255),
            aod,
        )

        collapsedTitle.setTextColor(titleColor)
        collapsedSubtitle.setTextColor(subColor)
        expTitle.setTextColor(titleColor)
        expSubtitle.setTextColor(subColor)
        expBodyText.setTextColor(bodyColor)
        expElapsedText.setTextColor(metaColor)
        expDurationText.setTextColor(metaColor)
        expMetaTag.setTextColor(metaColor)
        expMetaTag.background = null

        val card = currentCard()
        val isCharging = card?.kind == LockscreenNowBar.CardKind.CHARGING ||
            card?.kind == LockscreenNowBar.CardKind.CHARGING_PULSE
        val greenText = blendArgb(
            blendArgb(Color.parseColor("#16A34A"), Color.parseColor("#34D399"), dark),
            Color.parseColor("#34D399"),
            aod,
        )
        collapsedRightText.setTextColor(if (isCharging) greenText else titleColor)
        expBigValueText.setTextColor(if (isCharging) greenText else titleColor)

        collapsedEqBars.barColor = blendArgb(
            blendArgb(Color.argb(196, 0, 0, 0), Color.argb(232, 255, 255, 255), dark),
            Color.argb(176, 255, 255, 255),
            aod,
        )
        expProgressTrack.darkProgress = dark
        expPageDots.darkProgress = dark
        expPageCounter.setTextColor(metaColor)
        stack1Title.setTextColor(titleColor)
        stack1CountBadge.setTextColor(metaColor)

        // MiuiX 中性胶囊按钮：浅色 #12000000 / 深色 #1AFFFFFF，无多余描边
        for (i in 0 until expActionRow.childCount) {
            when (val child = expActionRow.getChildAt(i)) {
                is TransportGlyphButton -> {
                    child.darkProgress = dark
                    child.aodDim = aod
                }
                is TextView -> {
                    val isChip = child.tag == "chip"
                    child.setTextColor(if (isChip) subColor else titleColor)
                    child.background = GradientDrawable().apply {
                        setColor(
                            blendArgb(
                                if (isChip) Color.argb(15, 0, 0, 0) else Color.argb(20, 0, 0, 0),
                                if (isChip) Color.argb(22, 255, 255, 255) else Color.argb(30, 255, 255, 255),
                                dark,
                            ),
                        )
                        cornerRadius = dp(18f)
                    }
                }
            }
        }

        cardShell.applySurfaceAppearance(
            material = config.material,
            dark = dark,
            aod = aod,
            expand = expandFraction,
            shadowScale = 1f,
        )
        stackCard1.applySurfaceAppearance(
            material = config.material,
            dark = dark,
            aod = aod,
            expand = expandFraction,
            shadowScale = 0.55f,
        )
        stackCard2.applySurfaceAppearance(
            material = config.material,
            dark = dark,
            aod = aod,
            expand = expandFraction,
            shadowScale = 0.30f,
        )
        invalidate()
    }

    private fun bindCurrentCard() {
        val card = currentCard() ?: return
        val titleText = LockscreenNowBar.redactIfNeeded(
            rawText = card.title,
            sensitive = card.sensitive,
            privacyRedactEnabled = config.privacyRedact,
            deviceLocked = deviceLocked,
            fallbackLabel = card.title,
        )
        val subText = LockscreenNowBar.redactIfNeeded(
            rawText = card.subtitle,
            sensitive = card.sensitive,
            privacyRedactEnabled = config.privacyRedact,
            deviceLocked = deviceLocked,
            fallbackLabel = "解锁后查看内容",
        )

        // ── 收起态绑定 ────────────────────────────────────────────────────
        collapsedTitle.text = titleText
        collapsedSubtitle.text = subText
        collapsedSubtitle.visibility = if (subText.isBlank()) View.GONE else View.VISIBLE

        if (card.icon != null) {
            collapsedIconView.setImageBitmap(card.icon)
            collapsedIconView.visibility = View.VISIBLE
            collapsedBadgeDot.visibility = View.GONE
        } else {
            collapsedIconView.visibility = View.GONE
            collapsedBadgeDot.visibility = View.VISIBLE
            collapsedBadgeDot.configure(card.kind, card.accentColor)
        }

        if (card.kind == LockscreenNowBar.CardKind.MEDIA) {
            collapsedEqBars.visibility = View.VISIBLE
            collapsedEqBars.setAnimating(card.isPlaying && dozeAmount <= 0.5f)
            collapsedRightText.visibility = View.GONE
        } else {
            collapsedEqBars.visibility = View.GONE
            collapsedEqBars.setAnimating(false)
            val badge = card.badgeText
            if (!badge.isNullOrBlank()) {
                collapsedRightText.text = badge
                collapsedRightText.visibility = View.VISIBLE
            } else {
                collapsedRightText.visibility = View.GONE
            }
        }

        // ── 展开态按卡片类型精雕绑定 ──────────────────────────────────────
        val isMedia = card.kind == LockscreenNowBar.CardKind.MEDIA
        val isCharging = card.kind == LockscreenNowBar.CardKind.CHARGING ||
            card.kind == LockscreenNowBar.CardKind.CHARGING_PULSE
        val isTimer = card.kind == LockscreenNowBar.CardKind.TIMER_RECORDER
        val isNotif = card.kind == LockscreenNowBar.CardKind.NOTIFICATION ||
            card.kind == LockscreenNowBar.CardKind.LIVE_ISLAND

        val expIconSize = when {
            isMedia -> dpInt(54f)
            isNotif -> dpInt(38f)
            else -> dpInt(44f)
        }
        (expIconHost.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.width = expIconSize
            lp.height = expIconSize
            expIconHost.layoutParams = lp
        }
        if (card.icon != null) {
            expIconView.setImageBitmap(card.icon)
            expIconView.visibility = View.VISIBLE
            expBadgeDot.visibility = View.GONE
        } else {
            expIconView.visibility = View.GONE
            expBadgeDot.visibility = View.VISIBLE
            expBadgeDot.configure(card.kind, card.accentColor)
        }

        when {
            isMedia -> {
                expTitle.text = titleText
                expSubtitle.text = subText
                expSubtitle.visibility = if (subText.isBlank()) View.GONE else View.VISIBLE
                expMetaTag.text = card.sourceAppName
                expMetaTag.visibility = if (card.sourceAppName.isNotBlank()) View.VISIBLE else View.GONE
                expBigValueText.visibility = View.GONE
                expBodyText.visibility = View.GONE
            }
            isCharging -> {
                expTitle.text = titleText
                expSubtitle.text = subText
                expSubtitle.visibility = if (subText.isBlank()) View.GONE else View.VISIBLE
                expMetaTag.visibility = View.GONE
                expBigValueText.text = card.badgeText.orEmpty()
                expBigValueText.visibility = if (!card.badgeText.isNullOrBlank()) View.VISIBLE else View.GONE
                expBodyText.visibility = View.GONE
            }
            isTimer -> {
                expTitle.text = titleText
                expSubtitle.text = card.sourceAppName.ifBlank { subText }
                expSubtitle.visibility = if (expSubtitle.text.isNullOrBlank()) View.GONE else View.VISIBLE
                expMetaTag.visibility = View.GONE
                expBigValueText.visibility = View.VISIBLE
                expBodyText.visibility = View.GONE
            }
            else -> { // NOTIFICATION / LIVE_ISLAND
                expTitle.text = titleText
                val appLabel = card.sourceAppName.takeIf { it.isNotBlank() && it != titleText }.orEmpty()
                expSubtitle.text = appLabel
                expSubtitle.visibility = if (appLabel.isNotBlank()) View.VISIBLE else View.GONE
                val relTime = formatRelativeTime(card.updatedAt)
                expMetaTag.text = card.badgeText?.takeIf { it.isNotBlank() } ?: relTime
                expMetaTag.visibility = if (expMetaTag.text.isNotEmpty()) View.VISIBLE else View.GONE
                expBigValueText.visibility = View.GONE
                expBodyText.text = subText
                expBodyText.visibility = if (subText.isNotBlank()) View.VISIBLE else View.GONE
            }
        }

        // 进度区绑定
        if (isMedia && card.durationMs > 0L) {
            expProgressBox.visibility = View.VISIBLE
            expTimeRow.visibility = View.VISIBLE
            expProgressTrack.showThumb = true
            expProgressTrack.barHeightDp = 4f
            updateLiveMediaProgress(card)
        } else if (card.progress != null) {
            expProgressBox.visibility = View.VISIBLE
            expTimeRow.visibility = View.GONE
            expProgressTrack.showThumb = false
            expProgressTrack.barHeightDp = if (isCharging) 7f else 5f
            expProgressTrack.setProgress(card.progress, card.accentColor)
        } else {
            expProgressBox.visibility = View.GONE
        }

        // 底部动作 / 充电信息胶囊
        bindExpandedActions(card)

        // 多卡底部胶囊圆点 + 页码与堆叠背后预览卡绑定
        if (cards.size > 1) {
            expPageFooter.visibility = View.VISIBLE
            expPageDots.setPage(activeIndex, cards.size)
            expPageCounter.text = "${activeIndex + 1} / ${cards.size}"

            val nextIdx = (activeIndex + 1) % cards.size
            val nextCard = cards[nextIdx]
            val nextTitle = LockscreenNowBar.redactIfNeeded(
                rawText = nextCard.title,
                sensitive = nextCard.sensitive,
                privacyRedactEnabled = config.privacyRedact,
                deviceLocked = deviceLocked,
                fallbackLabel = nextCard.sourceAppName.ifBlank { "新通知" },
            )
            stack1Title.text = nextTitle
            stack1CountBadge.text = if (cards.size > 2) "+${cards.size - 1} 张" else "点按切换"
            if (nextCard.icon != null) {
                stack1IconView.setImageBitmap(nextCard.icon)
                stack1IconView.visibility = View.VISIBLE
                stack1BadgeDot.visibility = View.GONE
            } else {
                stack1IconView.visibility = View.GONE
                stack1BadgeDot.visibility = View.VISIBLE
                stack1BadgeDot.configure(nextCard.kind, nextCard.accentColor)
            }
            stackCard1.accentColor = nextCard.accentColor
        } else {
            expPageFooter.visibility = View.GONE
        }

        // 外壳材质与主色氛围光晕
        cardShell.accentColor = card.accentColor
        cardShell.chargingPulse = card.kind == LockscreenNowBar.CardKind.CHARGING_PULSE
        cardShell.chargingProgress = card.progress ?: 0f
        if (card.kind == LockscreenNowBar.CardKind.CHARGING_PULSE) {
            startPulse()
        } else {
            stopPulse()
        }

        main.removeCallbacks(ticker)
        if (card.chronometerBase > 0L) {
            updateChronometerTexts(card)
            main.postDelayed(ticker, 1000L)
        } else if (isMedia && card.isPlaying && card.durationMs > 0L && expanded) {
            main.postDelayed(ticker, 1000L)
        }

        applyToneColors()
        cardShell.requestLayout()
    }

    private fun bindExpandedActions(card: NowBarCard) {
        expActionRow.removeAllViews()
        val isCharging = card.kind == LockscreenNowBar.CardKind.CHARGING ||
            card.kind == LockscreenNowBar.CardKind.CHARGING_PULSE
        if (isCharging && card.detailChips.isNotEmpty()) {
            (expActionRow.layoutParams as? LinearLayout.LayoutParams)?.height = dpInt(36f)
            for ((idx, chip) in card.detailChips.take(2).withIndex()) {
                val tv = buildTextActionButton(chip, isChip = true) {}
                expActionRow.addView(
                    tv,
                    LinearLayout.LayoutParams(0, dpInt(34f), 1f).apply {
                        if (idx > 0) marginStart = dpInt(10f)
                    },
                )
            }
            return
        }

        val isMedia = card.kind == LockscreenNowBar.CardKind.MEDIA
        (expActionRow.layoutParams as? LinearLayout.LayoutParams)?.height = dpInt(if (isMedia) 54f else 40f)

        if (card.actions.isEmpty()) {
            if (card.onContentTap != null) {
                val openBtn = buildTextActionButton("打开", isChip = false) { card.onContentTap.invoke() }
                expActionRow.addView(openBtn, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dpInt(36f)))
                expActionRow.visibility = View.VISIBLE
            } else {
                expActionRow.visibility = View.GONE
            }
            return
        }
        expActionRow.visibility = View.VISIBLE

        for ((idx, action) in card.actions.take(3).withIndex()) {
            if (isMedia && action.iconKind != NowBarIconKind.TEXT) {
                val primary = action.iconKind == NowBarIconKind.PLAY || action.iconKind == NowBarIconKind.PAUSE
                val size = if (primary) dpInt(52f) else dpInt(42f)
                val btn = TransportGlyphButton(context).apply {
                    iconKind = action.iconKind
                    primarySolid = primary
                    setOnClickListener {
                        animateTapBounce(this)
                        action.onClick()
                    }
                }
                expActionRow.addView(
                    btn,
                    LinearLayout.LayoutParams(size, size).apply {
                        if (idx > 0) marginStart = dpInt(24f)
                    },
                )
            } else {
                val btn = buildTextActionButton(action.label, isChip = false) {
                    animateTapBounce(it)
                    action.onClick()
                }
                expActionRow.addView(
                    btn,
                    LinearLayout.LayoutParams(0, dpInt(38f), 1f).apply {
                        if (idx > 0) marginStart = dpInt(10f)
                    },
                )
            }
        }
    }

    private fun animateTapBounce(view: View) {
        view.animate().scaleX(0.88f).scaleY(0.88f).setDuration(75L).withEndAction {
            view.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
        }.start()
    }

    private fun buildTextActionButton(label: String, isChip: Boolean, onClick: (View) -> Unit): TextView =
        TextView(context).apply {
            tag = if (isChip) "chip" else "action"
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isChip) 12f else 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dpInt(14f), dpInt(6f), dpInt(14f), dpInt(6f))
            if (!isChip) {
                setOnClickListener { onClick(this) }
            }
        }

    private fun updateLiveMediaProgress(card: NowBarCard) {
        if (card.durationMs <= 0L) return
        val elapsedSinceUpdate = if (card.isPlaying && card.positionUpdateTimeMs > 0L) {
            ((SystemClock.elapsedRealtime() - card.positionUpdateTimeMs) * card.playbackSpeed).toLong().coerceAtLeast(0L)
        } else {
            0L
        }
        val currentPos = (card.positionMs.coerceAtLeast(0L) + elapsedSinceUpdate).coerceIn(0L, card.durationMs)
        val frac = (currentPos.toFloat() / card.durationMs.toFloat()).coerceIn(0f, 1f)
        expProgressTrack.setProgress(frac, card.accentColor)
        expElapsedText.text = formatMediaTime(currentPos)
        expDurationText.text = formatMediaTime(card.durationMs)
    }

    private fun updateChronometerTexts(card: NowBarCard) {
        val now = SystemClock.elapsedRealtime()
        val deltaMs = if (card.chronometerCountDown) {
            max(0L, card.chronometerBase - now)
        } else {
            max(0L, now - card.chronometerBase)
        }
        val totalSec = deltaMs / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        val formatted = if (h > 0L) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
        collapsedRightText.text = formatted
        collapsedRightText.visibility = View.VISIBLE
        if (card.kind == LockscreenNowBar.CardKind.TIMER_RECORDER) {
            expBigValueText.text = formatted
            expBigValueText.visibility = View.VISIBLE
        }
    }

    private fun startPulse() {
        if (pulseAnimator?.isRunning == true) return
        pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1200L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            addUpdateListener {
                pulsePhase = it.animatedValue as Float
                cardShell.pulsePhase = pulsePhase
                cardShell.invalidate()
            }
            start()
        }
    }

    private fun stopPulse() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        pulsePhase = 0f
        cardShell.pulsePhase = 0f
    }

    private fun desiredExpandedHeightPx(card: NowBarCard?): Float {
        val hasDots = cards.size > 1
        val dotsExtra = if (hasDots) 18f else 0f
        val baseDp = when (card?.kind) {
            LockscreenNowBar.CardKind.MEDIA -> if (card.durationMs > 0L) 192f else 156f
            LockscreenNowBar.CardKind.CHARGING, LockscreenNowBar.CardKind.CHARGING_PULSE -> 164f
            LockscreenNowBar.CardKind.TIMER_RECORDER -> 148f
            LockscreenNowBar.CardKind.NOTIFICATION, LockscreenNowBar.CardKind.LIVE_ISLAND -> {
                val hasBody = card.subtitle.isNotBlank()
                val hasActions = card.actions.isNotEmpty() || card.onContentTap != null
                when {
                    hasBody && hasActions -> 182f
                    hasBody -> 148f
                    else -> 136f
                }
            }
            null -> 160f
        }
        return dp(baseDp + dotsExtra)
    }

    private fun recomputeLayout(forceRequest: Boolean) {
        val dm = context.resources.displayMetrics
        val sw = (if (width > 0) width else dm.widthPixels).toFloat()
        val sh = (if (height > 0) height else dm.heightPixels).toFloat()
        val shortcuts = shortcutMetrics ?: LockscreenNowBarGeometry.defaultShortcuts(sw, sh, density)
        val solved = LockscreenNowBarGeometry.solve(
            screenWidthPx = sw,
            screenHeightPx = sh,
            density = density,
            widthPercent = config.widthPercent,
            heightDp = config.heightDp,
            bottomOffsetDp = config.bottomOffsetDp,
            cornerRadiusDp = config.cornerRadiusDp,
            alignShortcuts = config.alignShortcuts,
            sensor = sensor ?: FingerprintQuickGeometry.resolveFingerSensor(sw, sh),
            shortcuts = shortcuts,
        )
        layoutSolved = solved

        // HyperOS 4 MiuiX 展开堆叠卡片：左右对齐 notification_side_paddings（14dp），底边抬升至快捷方式上方
        val sidePad = miuiTokens.sidePaddingPx
        val expW = (sw - sidePad * 2f).coerceAtLeast(solved.collapsedRect.width)
        val expH = desiredExpandedHeightPx(currentCard())
        val stackHeadroom = if (cards.size > 1) dp(48f) else dp(24f)
        val liftedBottom = min(
            solved.collapsedRect.bottom,
            shortcuts.centerY - shortcuts.iconRadiusPx - dp(16f),
        ).coerceAtLeast(expH + stackHeadroom)
        val expLeft = (sw - expW) * 0.5f
        computedExpandedRect.set(expLeft, liftedBottom - expH, expLeft + expW, liftedBottom)

        applyShellGeometry()

        val avoid = if (config.enabled && config.avoidNotifications && cards.isNotEmpty()) {
            solved.notificationMaxBottomPx
        } else {
            0f
        }
        onLayoutBoundsChanged(avoid)
        if (forceRequest) {
            requestLayout()
            invalidate()
        }
    }

    private fun applyShellGeometry() {
        val solved = layoutSolved ?: return
        val f = expandFraction.coerceIn(0f, 1f)
        val c = solved.collapsedRect

        val left = lerp(c.left, computedExpandedRect.left, f)
        val top = lerp(c.top, computedExpandedRect.top, f)
        val right = lerp(c.right, computedExpandedRect.right, f)
        val bottom = lerp(c.bottom, computedExpandedRect.bottom, f)
        val radius = lerp(solved.collapsedRadiusPx, miuiTokens.cardRadiusPx, f)

        activeCardRect.set(left, top, right, bottom)
        cardShell.cornerRadiusPx = radius
        cardShell.expandFraction = f

        val lp = (cardShell.layoutParams as? LayoutParams) ?: LayoutParams(0, 0)
        val cardW = (right - left).roundToInt().coerceAtLeast(1)
        val cardH = (bottom - top).roundToInt().coerceAtLeast(1)
        lp.width = cardW
        lp.height = cardH
        lp.leftMargin = left.roundToInt()
        lp.topMargin = top.roundToInt()
        lp.gravity = Gravity.TOP or Gravity.START
        cardShell.layoutParams = lp
        cardShell.invalidateOutline()
        cardShell.syncGlassSdfSize(cardW.toFloat(), cardH.toFloat())
        cardShell.invalidate()

        // 多卡堆叠背后预览卡几何（收起态露边，展开态在快捷方式上方扇形叠放并展示下一张标题条）
        val aodFade = (1f - dozeAmount * 0.72f).coerceIn(0.15f, 1f)
        if (cards.size > 1) {
            val s1ShiftY = lerp(dp(5f), dp(30f), f)
            val s1InsetX = activeCardRect.width() * lerp(0.048f, 0.035f, f)
            val s1Left = left + s1InsetX
            val s1Right = right - s1InsetX
            val s1Top = top - s1ShiftY
            val s1Height = max(dp(36f), min(bottom - top, dp(lerp(46f, 64f, f))))
            stack1Rect.set(s1Left, s1Top, s1Right, s1Top + s1Height)

            val s1Lp = (stackCard1.layoutParams as? LayoutParams) ?: LayoutParams(0, 0)
            s1Lp.width = stack1Rect.width().roundToInt().coerceAtLeast(1)
            s1Lp.height = stack1Rect.height().roundToInt().coerceAtLeast(1)
            s1Lp.leftMargin = stack1Rect.left.roundToInt()
            s1Lp.topMargin = stack1Rect.top.roundToInt()
            s1Lp.gravity = Gravity.TOP or Gravity.START
            stackCard1.layoutParams = s1Lp
            stackCard1.cornerRadiusPx = radius * 0.92f
            stackCard1.expandFraction = f
            stackCard1.scaleX = if (f > 0.5f) lerp(1f, 0.93f, dragFraction.let { 1f - it }) else 1f
            stackCard1.scaleY = if (f > 0.5f) lerp(1f, 0.95f, dragFraction.let { 1f - it }) else 1f
            stackCard1.alpha = lerp(0.76f, 0.92f, f) * aodFade
            stackCard1.visibility = View.VISIBLE
            stackCard1.invalidateOutline()
            stackCard1.syncGlassSdfSize(stack1Rect.width(), stack1Rect.height())
            stack1PreviewRow.alpha = ((f - 0.45f) / 0.55f).coerceIn(0f, 1f)
        } else {
            stack1Rect.setEmpty()
            stackCard1.visibility = View.GONE
        }

        if (cards.size >= 3) {
            val s2ShiftY = lerp(dp(9.5f), dp(46f), f)
            val s2InsetX = activeCardRect.width() * lerp(0.095f, 0.072f, f)
            val s2Left = left + s2InsetX
            val s2Right = right - s2InsetX
            val s2Top = top - s2ShiftY
            val s2Height = max(dp(32f), dp(lerp(42f, 52f, f)))
            stack2Rect.set(s2Left, s2Top, s2Right, s2Top + s2Height)

            val s2Lp = (stackCard2.layoutParams as? LayoutParams) ?: LayoutParams(0, 0)
            s2Lp.width = stack2Rect.width().roundToInt().coerceAtLeast(1)
            s2Lp.height = stack2Rect.height().roundToInt().coerceAtLeast(1)
            s2Lp.leftMargin = stack2Rect.left.roundToInt()
            s2Lp.topMargin = stack2Rect.top.roundToInt()
            s2Lp.gravity = Gravity.TOP or Gravity.START
            stackCard2.layoutParams = s2Lp
            stackCard2.cornerRadiusPx = radius * 0.86f
            stackCard2.expandFraction = f
            stackCard2.alpha = lerp(0.52f, 0.68f, f) * aodFade
            stackCard2.visibility = View.VISIBLE
            stackCard2.invalidateOutline()
            stackCard2.syncGlassSdfSize(stack2Rect.width(), stack2Rect.height())
        } else {
            stack2Rect.setEmpty()
            stackCard2.visibility = View.GONE
        }

        val collapsedAlpha = (1f - f * 2.6f).coerceIn(0f, 1f)
        val expandedAlpha = ((f - 0.30f) / 0.70f).coerceIn(0f, 1f)
        collapsedRow.alpha = collapsedAlpha
        collapsedRow.visibility = if (collapsedAlpha > 0.02f) View.VISIBLE else View.GONE
        expandedRoot.alpha = expandedAlpha
        expandedRoot.translationY = dp(10f) * (1f - expandedAlpha)
        expandedRoot.visibility = if (expandedAlpha > 0.02f) View.VISIBLE else View.GONE
        invalidate()
    }

    private fun isInsideActiveCard(x: Float, y: Float): Boolean =
        isInsideRect(activeCardRect, x, y, dp(6f))

    private fun isInsideRect(rect: RectF, x: Float, y: Float, pad: Float): Boolean {
        if (rect.isEmpty) return false
        return x >= rect.left - pad &&
            x <= rect.right + pad &&
            y >= rect.top - pad &&
            y <= rect.bottom + pad
    }

    private fun dp(v: Float): Float = v * density
    private fun dpInt(v: Float): Int = (v * density).roundToInt()

    // ── 自绘与小米原生 MiuiX 硬件材质外壳 ──────────────────────────────────

    private class PillShellView(context: Context) : FrameLayout(context) {
        private val density = context.resources.displayMetrics.density
        var isStackPeekCard: Boolean = false
        var cornerRadiusPx: Float = 25f * density
        var material: String = LockscreenNowBar.DEFAULT_MATERIAL
        var accentColor: Int = Color.parseColor("#3B82F6")
        var chargingPulse: Boolean = false
        var chargingProgress: Float = 0f
        var pulsePhase: Float = 0f
        var darkProgress: Float = 1f
        var aodDim: Float = 0f
        var expandFraction: Float = 0f

        private var hardwareMaterialActive: Boolean = false
        private var lastAppliedMaterial: String = ""
        private var lastAppliedDark: Float = -1f
        private var lastAppliedAod: Float = -1f

        private val tokens = LockscreenCompat.resolveMaterialTokens(context)
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.67f * density
        }
        private val rect = RectF()

        init {
            setWillNotDraw(false)
        }

        fun applySurfaceAppearance(
            material: String,
            dark: Float,
            aod: Float,
            expand: Float,
            shadowScale: Float,
        ) {
            this.material = material
            this.darkProgress = dark
            this.aodDim = aod
            this.expandFraction = expand

            val needReapply = material != lastAppliedMaterial ||
                abs(dark - lastAppliedDark) > 0.015f ||
                abs(aod - lastAppliedAod) > 0.015f
            if (needReapply) {
                lastAppliedMaterial = material
                lastAppliedDark = dark
                lastAppliedAod = aod
                hardwareMaterialActive = LockscreenCompat.applyMiuiSurfaceMaterial(
                    view = this,
                    material = material,
                    darkProgress = dark,
                    dozeAmount = aod,
                    shadowAlphaScale = shadowScale,
                )
            }
            // 原生硬件阴影由 setMiShadow 负责；自绘降级或纯色模式补轻量 elevation
            elevation = if (hardwareMaterialActive) {
                0f
            } else {
                density * lerp(lerp(8f, 18f, expand), 0f, aod) * shadowScale
            }
            invalidate()
        }

        fun syncGlassSdfSize(w: Float, h: Float) {
            if (hardwareMaterialActive && material == LockscreenNowBar.MATERIAL_GLASS) {
                LockscreenCompat.updateMiuiGlassSdfSize(this, w, h)
            }
        }

        fun clearHardwareMaterial() {
            hardwareMaterialActive = false
            lastAppliedMaterial = ""
            LockscreenCompat.clearMiuiSurfaceMaterial(this)
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && h > 0) {
                syncGlassSdfSize(w.toFloat(), h.toFloat())
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            rect.set(0f, 0f, w, h)

            val dark = darkProgress.coerceIn(0f, 1f)
            val aod = aodDim.coerceIn(0f, 1f)

            // 仅在纯色模式或非 MiuiX 硬件模糊降级时铺 MiuiX 原生 notification_bg_color 底色；
            // 硬件模糊/液态玻璃开启时保持背景完全透明，让 HyperOS 原生模糊与混色/折射完整透出
            if (!hardwareMaterialActive) {
                val awakeBg = blendArgb(tokens.solidLightBg, tokens.solidDarkBg, dark)
                val finalBg = blendArgb(awakeBg, Color.argb(168, 20, 20, 20), aod)
                bgPaint.shader = null
                bgPaint.color = finalBg
                canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, bgPaint)
            }

            // 插电瞬态绿色药丸脉冲（仅在插电前 6 秒轻柔提示，平时保持纯粹 MiuiX 表面）
            if (!isStackPeekCard && chargingPulse) {
                val fillW = (w * chargingProgress.coerceIn(0.18f, 1f)).coerceAtLeast(h)
                val alphaBoost = ((96 + 34 * pulsePhase) * (1f - aod * 0.45f)).roundToInt()
                pulsePaint.shader = LinearGradient(
                    0f, 0f, fillW, 0f,
                    Color.argb(alphaBoost, 22, 163, 74),
                    Color.argb((alphaBoost * 0.55f).roundToInt(), 52, 211, 153),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRoundRect(RectF(0f, 0f, fillW, h), cornerRadiusPx, cornerRadiusPx, pulsePaint)
            }

            // MiuiX 极细边缘线（硬件玻璃仅保留微弱高光，磨砂与纯色极度克制）
            val awakeStroke = when {
                hardwareMaterialActive && material == LockscreenNowBar.MATERIAL_GLASS ->
                    blendArgb(Color.argb(88, 255, 255, 255), Color.argb(56, 255, 255, 255), dark)
                hardwareMaterialActive ->
                    blendArgb(Color.argb(24, 255, 255, 255), Color.argb(32, 255, 255, 255), dark)
                else ->
                    blendArgb(Color.argb(22, 0, 0, 0), Color.argb(30, 255, 255, 255), dark)
            }
            strokePaint.color = blendArgb(awakeStroke, Color.argb(36, 255, 255, 255), aod)
            val halfStroke = strokePaint.strokeWidth * 0.5f
            rect.inset(halfStroke, halfStroke)
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, strokePaint)
        }
    }

    /** One UI 媒体收起态右侧动态三柱波形。 */
    private class EqualizerBarsView(context: Context) : View(context) {
        var barColor: Int = Color.WHITE
            set(value) {
                field = value
                paint.color = value
                invalidate()
            }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private var phase = 0f
        private var animator: ValueAnimator? = null
        private var animating = false

        fun setAnimating(active: Boolean) {
            if (animating == active) return
            animating = active
            if (active) {
                animator?.cancel()
                animator = ValueAnimator.ofFloat(0f, (Math.PI * 2.0).toFloat()).apply {
                    duration = 1100L
                    repeatCount = ValueAnimator.INFINITE
                    addUpdateListener {
                        phase = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            } else {
                animator?.cancel()
                animator = null
                invalidate()
            }
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            animator?.cancel()
            animator = null
            animating = false
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val barW = w * 0.20f
            val gap = (w - barW * 3f) * 0.5f
            val r = barW * 0.5f
            val heights = if (animating) {
                floatArrayOf(
                    0.35f + 0.55f * ((sin(phase.toDouble()) + 1.0) * 0.5).toFloat(),
                    0.35f + 0.62f * ((sin(phase.toDouble() + 2.1) + 1.0) * 0.5).toFloat(),
                    0.35f + 0.52f * ((sin(phase.toDouble() + 4.2) + 1.0) * 0.5).toFloat(),
                )
            } else {
                floatArrayOf(0.32f, 0.52f, 0.32f)
            }
            for (i in 0..2) {
                val left = i * (barW + gap)
                val bh = h * heights[i]
                val top = (h - bh) * 0.5f
                canvas.drawRoundRect(left, top, left + barW, top + bh, r, r, paint)
            }
        }
    }

    /** One UI 展开态底部胶囊页码指示点。 */
    private class PageDotsView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private var current = 0
        private var total = 1
        var darkProgress: Float = 1f
            set(value) {
                field = value
                invalidate()
            }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        fun setPage(index: Int, count: Int) {
            current = index.coerceIn(0, max(0, count - 1))
            total = max(1, count)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (total <= 1) return
            val shown = min(total, 6)
            val activeW = 14f * density
            val dotD = 5f * density
            val gap = 5f * density
            val totalW = activeW + (shown - 1) * dotD + (shown - 1) * gap
            var x = (width - totalW) * 0.5f
            val cy = height * 0.5f
            val dark = darkProgress.coerceIn(0f, 1f)
            val activeColor = blendArgb(Color.argb(190, 17, 19, 24), Color.argb(220, 255, 255, 255), dark)
            val idleColor = blendArgb(Color.argb(56, 17, 19, 24), Color.argb(72, 255, 255, 255), dark)
            val activeSlot = current % shown

            for (i in 0 until shown) {
                val w = if (i == activeSlot) activeW else dotD
                paint.color = if (i == activeSlot) activeColor else idleColor
                val r = dotD * 0.5f
                canvas.drawRoundRect(x, cy - r, x + w, cy + r, r, r, paint)
                x += w + gap
            }
        }
    }

    private class AccentGlyphView(context: Context) : View(context) {
        private var kind = LockscreenNowBar.CardKind.LIVE_ISLAND
        private var color = Color.parseColor("#3B82F6")
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val path = Path()

        fun configure(kind: LockscreenNowBar.CardKind, accentColor: Int) {
            this.kind = kind
            this.color = accentColor
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w * 0.5f
            val cy = h * 0.5f
            val r = min(w, h) * 0.5f
            bgPaint.color = Color.argb(232, Color.red(color), Color.green(color), Color.blue(color))
            canvas.drawCircle(cx, cy, r, bgPaint)

            when (kind) {
                LockscreenNowBar.CardKind.CHARGING,
                LockscreenNowBar.CardKind.CHARGING_PULSE -> {
                    path.reset()
                    path.moveTo(cx + r * 0.08f, cy - r * 0.55f)
                    path.lineTo(cx - r * 0.34f, cy + r * 0.05f)
                    path.lineTo(cx - r * 0.02f, cy + r * 0.05f)
                    path.lineTo(cx - r * 0.12f, cy + r * 0.56f)
                    path.lineTo(cx + r * 0.36f, cy - r * 0.06f)
                    path.lineTo(cx + r * 0.04f, cy - r * 0.06f)
                    path.close()
                    canvas.drawPath(path, fgPaint)
                }
                LockscreenNowBar.CardKind.TIMER_RECORDER -> {
                    fgPaint.style = Paint.Style.STROKE
                    fgPaint.strokeWidth = r * 0.16f
                    canvas.drawCircle(cx, cy, r * 0.44f, fgPaint)
                    canvas.drawLine(cx, cy, cx, cy - r * 0.28f, fgPaint)
                    canvas.drawLine(cx, cy, cx + r * 0.22f, cy + r * 0.12f, fgPaint)
                    fgPaint.style = Paint.Style.FILL
                }
                LockscreenNowBar.CardKind.MEDIA -> {
                    path.reset()
                    path.moveTo(cx - r * 0.22f, cy - r * 0.34f)
                    path.lineTo(cx + r * 0.36f, cy)
                    path.lineTo(cx - r * 0.22f, cy + r * 0.34f)
                    path.close()
                    canvas.drawPath(path, fgPaint)
                }
                LockscreenNowBar.CardKind.NOTIFICATION -> {
                    val bw = r * 0.88f
                    val bh = r * 0.64f
                    canvas.drawRoundRect(
                        cx - bw * 0.5f,
                        cy - bh * 0.52f,
                        cx + bw * 0.5f,
                        cy + bh * 0.48f,
                        bh * 0.32f,
                        bh * 0.32f,
                        fgPaint,
                    )
                }
                LockscreenNowBar.CardKind.LIVE_ISLAND -> {
                    canvas.drawCircle(cx, cy, r * 0.28f, fgPaint)
                }
            }
        }
    }

    private class TransportGlyphButton(context: Context) : View(context) {
        var iconKind: NowBarIconKind = NowBarIconKind.PLAY
            set(value) {
                field = value
                invalidate()
            }
        var primarySolid: Boolean = false
            set(value) {
                field = value
                invalidate()
            }
        var darkProgress: Float = 1f
            set(value) {
                field = value
                invalidate()
            }
        var aodDim: Float = 0f
            set(value) {
                field = value
                invalidate()
            }

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w * 0.5f
            val cy = h * 0.5f
            val r = min(w, h) * 0.5f
            val dark = darkProgress.coerceIn(0f, 1f)
            val aod = aodDim.coerceIn(0f, 1f)

            // MiuiX 媒体播控圆钮：中性半透明容器 + 高对比前景图标，遵循 HyperOS 4 播控克制层次
            if (primarySolid) {
                val bg = blendArgb(
                    blendArgb(Color.argb(30, 0, 0, 0), Color.argb(46, 255, 255, 255), dark),
                    Color.argb(30, 255, 255, 255),
                    aod,
                )
                val fg = blendArgb(
                    blendArgb(Color.argb(230, 0, 0, 0), Color.argb(242, 255, 255, 255), dark),
                    Color.argb(204, 255, 255, 255),
                    aod,
                )
                bgPaint.color = bg
                fgPaint.color = fg
            } else {
                val bg = blendArgb(
                    blendArgb(Color.argb(16, 0, 0, 0), Color.argb(24, 255, 255, 255), dark),
                    Color.argb(16, 255, 255, 255),
                    aod,
                )
                val fg = blendArgb(
                    blendArgb(Color.argb(204, 0, 0, 0), Color.argb(230, 255, 255, 255), dark),
                    Color.argb(180, 255, 255, 255),
                    aod,
                )
                bgPaint.color = bg
                fgPaint.color = fg
            }

            canvas.drawCircle(cx, cy, r, bgPaint)

            val s = r * 0.38f
            when (iconKind) {
                NowBarIconKind.PLAY -> {
                    path.reset()
                    path.moveTo(cx - s * 0.62f, cy - s)
                    path.lineTo(cx + s, cy)
                    path.lineTo(cx - s * 0.62f, cy + s)
                    path.close()
                    canvas.drawPath(path, fgPaint)
                }
                NowBarIconKind.PAUSE -> {
                    val barW = s * 0.50f
                    val gap = s * 0.30f
                    canvas.drawRoundRect(cx - gap - barW, cy - s, cx - gap, cy + s, barW * 0.35f, barW * 0.35f, fgPaint)
                    canvas.drawRoundRect(cx + gap, cy - s, cx + gap + barW, cy + s, barW * 0.35f, barW * 0.35f, fgPaint)
                }
                NowBarIconKind.PREV -> {
                    val barW = s * 0.32f
                    canvas.drawRoundRect(cx - s, cy - s * 0.85f, cx - s + barW, cy + s * 0.85f, barW * 0.3f, barW * 0.3f, fgPaint)
                    path.reset()
                    path.moveTo(cx + s, cy - s * 0.85f)
                    path.lineTo(cx - s + barW * 1.1f, cy)
                    path.lineTo(cx + s, cy + s * 0.85f)
                    path.close()
                    canvas.drawPath(path, fgPaint)
                }
                NowBarIconKind.NEXT -> {
                    val barW = s * 0.32f
                    canvas.drawRoundRect(cx + s - barW, cy - s * 0.85f, cx + s, cy + s * 0.85f, barW * 0.3f, barW * 0.3f, fgPaint)
                    path.reset()
                    path.moveTo(cx - s, cy - s * 0.85f)
                    path.lineTo(cx + s - barW * 1.1f, cy)
                    path.lineTo(cx - s, cy + s * 0.85f)
                    path.close()
                    canvas.drawPath(path, fgPaint)
                }
                NowBarIconKind.TEXT -> Unit
            }
        }
    }

    private class ProgressPillView(context: Context) : View(context) {
        private val density = context.resources.displayMetrics.density
        private var progress = 0f
        private var color = Color.parseColor("#22C55E")
        var barHeightDp: Float = 5f
            set(value) {
                field = value
                invalidate()
            }
        var showThumb: Boolean = false
            set(value) {
                field = value
                invalidate()
            }
        var darkProgress: Float = 1f
            set(value) {
                field = value
                invalidate()
            }
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        fun setProgress(value: Float, accentColor: Int) {
            progress = value.coerceIn(0f, 1f)
            color = accentColor
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val bh = (barHeightDp * density).coerceAtMost(h)
            val top = (h - bh) * 0.5f
            val r = bh * 0.5f
            val dark = darkProgress.coerceIn(0f, 1f)
            trackPaint.color = blendArgb(
                Color.argb(26, 0, 0, 0),
                Color.argb(42, 255, 255, 255),
                dark,
            )
            canvas.drawRoundRect(0f, top, w, top + bh, r, r, trackPaint)

            val fillW = max(bh, w * progress)
            // MiuiX 平滑纯色进度条（媒体走主色/前景中性，充电走绿，不做浮夸渐变）
            fillPaint.shader = null
            fillPaint.color = if (showThumb) {
                blendArgb(Color.argb(214, 0, 0, 0), Color.argb(236, 255, 255, 255), dark)
            } else {
                color
            }
            canvas.drawRoundRect(0f, top, fillW, top + bh, r, r, fillPaint)

            if (showThumb) {
                thumbPaint.color = blendArgb(Color.argb(230, 0, 0, 0), Color.WHITE, dark)
                val thumbR = (bh * 1.15f).coerceAtMost(h * 0.48f)
                val thumbX = fillW.coerceIn(thumbR, w - thumbR)
                canvas.drawCircle(thumbX, h * 0.5f, thumbR, thumbPaint)
            }
        }
    }

    companion object {
        private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

        private fun blendArgb(from: Int, to: Int, ratio: Float): Int {
            val t = ratio.coerceIn(0f, 1f)
            val a = (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * t).roundToInt().coerceIn(0, 255)
            val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * t).roundToInt().coerceIn(0, 255)
            val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * t).roundToInt().coerceIn(0, 255)
            val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).roundToInt().coerceIn(0, 255)
            return Color.argb(a, r, g, b)
        }

        private fun formatMediaTime(ms: Long): String {
            val totalSec = (ms / 1000L).coerceAtLeast(0L)
            val m = totalSec / 60L
            val s = totalSec % 60L
            return "%d:%02d".format(m, s)
        }

        private fun formatRelativeTime(timestampMs: Long): String {
            if (timestampMs <= 0L) return ""
            val diffSec = ((System.currentTimeMillis() - timestampMs) / 1000L).coerceAtLeast(0L)
            return when {
                diffSec < 60L -> "刚刚"
                diffSec < 3600L -> "${diffSec / 60L} 分钟前"
                else -> "${diffSec / 3600L} 小时前"
            }
        }
    }
}
