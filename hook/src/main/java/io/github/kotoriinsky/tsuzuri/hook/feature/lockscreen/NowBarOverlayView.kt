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
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.github.kotoriinsky.tsuzuri.core.LockscreenNowBar
import io.github.kotoriinsky.tsuzuri.core.geometry.FingerSensor
import io.github.kotoriinsky.tsuzuri.core.geometry.LockscreenNowBarGeometry
import io.github.kotoriinsky.tsuzuri.core.geometry.LockscreenNowBarLayout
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
    val badgeText: String? = null,
    val accentColor: Int = Color.parseColor("#3B82F6"),
    val icon: Bitmap? = null,
    val sensitive: Boolean = false,
    val progress: Float? = null,
    val isPlaying: Boolean = false,
    val chronometerBase: Long = 0L,
    val chronometerCountDown: Boolean = false,
    val actions: List<NowBarAction> = emptyList(),
    val onContentTap: (() -> Unit)? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)

/**
 * 锁屏实时窗（三星 Now Bar 风格）同进程原生视图。
 *
 * 挂载在 `KeyguardBottomAreaView` 内部，随系统锁屏/密码页/息屏生命周期自动显隐；
 * 纯 Android View + Canvas 实现，不依赖 Compose，避免在 SystemUI 引入额外运行时开销。
 */
internal class NowBarOverlayView(
    context: Context,
    private val onDismissCard: (String) -> Unit,
    private val onLayoutBoundsChanged: (avoidBottomPx: Float) -> Unit,
) : FrameLayout(context) {

    private val density = context.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val main = Handler(Looper.getMainLooper())

    private var config: LockscreenNowBar.Config = LockscreenNowBar.Config(
        enabled = false,
        media = LockscreenNowBar.DEFAULT_MEDIA,
        charging = LockscreenNowBar.DEFAULT_CHARGING,
        timerRecorder = LockscreenNowBar.DEFAULT_TIMER_RECORDER,
        liveIslands = LockscreenNowBar.DEFAULT_LIVE_ISLANDS,
        hideTopIsland = LockscreenNowBar.DEFAULT_HIDE_TOP_ISLAND,
        privacyRedact = LockscreenNowBar.DEFAULT_PRIVACY_REDACT,
        material = LockscreenNowBar.DEFAULT_MATERIAL,
        widthPercent = LockscreenNowBar.DEFAULT_WIDTH_PERCENT,
        heightDp = LockscreenNowBar.DEFAULT_HEIGHT_DP,
        bottomOffsetDp = LockscreenNowBar.DEFAULT_BOTTOM_OFFSET_DP,
        cornerRadiusDp = LockscreenNowBar.DEFAULT_CORNER_RADIUS_DP,
        avoidNotifications = LockscreenNowBar.DEFAULT_AVOID_NOTIFICATIONS,
    )
    private var sensor: FingerSensor? = null
    private var deviceLocked: Boolean = true
    private var cards: List<NowBarCard> = emptyList()
    private var activeIndex: Int = 0
    private var expanded: Boolean = false
    private var expandFraction: Float = 0f
    private var expandAnimator: ValueAnimator? = null
    private var pulsePhase: Float = 0f
    private var pulseAnimator: ValueAnimator? = null

    private var layoutSolved: LockscreenNowBarLayout? = null
    private val activeCardRect = RectF()
    private val stackBackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stackStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }

    // ── 主卡片容器与子视图 ────────────────────────────────────────────────
    private val cardShell: PillShellView
    private val collapsedRow: LinearLayout
    private val collapsedIconView: ImageView
    private val collapsedBadgeDot: AccentGlyphView
    private val collapsedTitle: TextView
    private val collapsedSubtitle: TextView
    private val collapsedRightSlot: FrameLayout
    private val collapsedPlayBtn: TransportGlyphButton
    private val collapsedRightText: TextView

    private val expandedCol: LinearLayout
    private val expIconView: ImageView
    private val expBadgeDot: AccentGlyphView
    private val expTitle: TextView
    private val expSubtitle: TextView
    private val expRightChip: TextView
    private val expProgressTrack: ProgressPillView
    private val expActionRow: LinearLayout

    // ── 手势追踪状态 ──────────────────────────────────────────────────────
    private var downRawX = 0f
    private var downRawY = 0f
    private var draggingAxis = 0 // 0=none, 1=horizontal, 2=vertical
    private var gestureStartedInCard = false

    private val ticker = object : Runnable {
        override fun run() {
            if (isAttachedToWindow && visibility == View.VISIBLE && cards.isNotEmpty()) {
                val card = currentCard()
                if (card != null && card.chronometerBase > 0L) {
                    updateChronometerTexts(card)
                    main.postDelayed(this, 1000L)
                }
            }
        }
    }

    init {
        clipChildren = false
        clipToPadding = false
        setWillNotDraw(false)
        visibility = View.GONE

        cardShell = PillShellView(context).apply {
            clipChildren = true
            clipToPadding = true
            elevation = dp(12f)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                }
            }
            clipToOutline = true
        }
        addView(cardShell, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        // ── 收起态单行 ──
        collapsedRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpInt(10f), dpInt(6f), dpInt(10f), dpInt(6f))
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
        collapsedIconHost.addView(collapsedIconView, LayoutParams(dpInt(32f), dpInt(32f), Gravity.CENTER))
        collapsedIconHost.addView(collapsedBadgeDot, LayoutParams(dpInt(32f), dpInt(32f), Gravity.CENTER))
        collapsedRow.addView(
            collapsedIconHost,
            LinearLayout.LayoutParams(dpInt(32f), dpInt(32f)).apply { marginEnd = dpInt(10f) },
        )

        val collapsedTextCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        collapsedTitle = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        collapsedSubtitle = TextView(context).apply {
            setTextColor(Color.argb(190, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        collapsedTextCol.addView(collapsedTitle)
        collapsedTextCol.addView(collapsedSubtitle)
        collapsedRow.addView(
            collapsedTextCol,
            LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f),
        )

        collapsedRightSlot = FrameLayout(context)
        collapsedPlayBtn = TransportGlyphButton(context).apply {
            visibility = View.GONE
            setOnClickListener {
                val card = currentCard() ?: return@setOnClickListener
                val toggle = card.actions.firstOrNull {
                    it.iconKind == NowBarIconKind.PLAY || it.iconKind == NowBarIconKind.PAUSE
                }
                toggle?.onClick?.invoke()
            }
        }
        collapsedRightText = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        collapsedRightSlot.addView(collapsedPlayBtn, LayoutParams(dpInt(32f), dpInt(32f), Gravity.CENTER))
        collapsedRightSlot.addView(collapsedRightText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        collapsedRow.addView(
            collapsedRightSlot,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dpInt(8f)
            },
        )

        // ── 展开态面板 ──
        expandedCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpInt(16f), dpInt(14f), dpInt(16f), dpInt(14f))
            visibility = View.GONE
            alpha = 0f
        }

        val expHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener {
                currentCard()?.onContentTap?.invoke()
            }
        }
        val expIconHost = FrameLayout(context)
        expIconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(12f))
                }
            }
            clipToOutline = true
        }
        expBadgeDot = AccentGlyphView(context)
        expIconHost.addView(expIconView, LayoutParams(dpInt(44f), dpInt(44f), Gravity.CENTER))
        expIconHost.addView(expBadgeDot, LayoutParams(dpInt(44f), dpInt(44f), Gravity.CENTER))
        expHeader.addView(
            expIconHost,
            LinearLayout.LayoutParams(dpInt(44f), dpInt(44f)).apply { marginEnd = dpInt(12f) },
        )

        val expTextCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        expTitle = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        expSubtitle = TextView(context).apply {
            setTextColor(Color.argb(198, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        expTextCol.addView(expTitle)
        expTextCol.addView(expSubtitle)
        expHeader.addView(expTextCol, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        expRightChip = TextView(context).apply {
            setTextColor(Color.argb(230, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dpInt(10f), dpInt(4f), dpInt(10f), dpInt(4f))
            background = GradientDrawable().apply {
                setColor(Color.argb(40, 255, 255, 255))
                cornerRadius = dp(12f)
            }
            setOnClickListener { setExpanded(false, animate = true) }
        }
        expHeader.addView(
            expRightChip,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dpInt(8f)
            },
        )
        expandedCol.addView(expHeader, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        expProgressTrack = ProgressPillView(context).apply {
            visibility = View.GONE
        }
        expandedCol.addView(
            expProgressTrack,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dpInt(5f)).apply {
                topMargin = dpInt(12f)
            },
        )

        expActionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        expandedCol.addView(
            expActionRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dpInt(44f)).apply {
                topMargin = dpInt(12f)
            },
        )

        cardShell.addView(collapsedRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        cardShell.addView(expandedCol, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun updateState(
        newConfig: LockscreenNowBar.Config,
        newSensor: FingerSensor?,
        locked: Boolean,
        newCards: List<NowBarCard>,
    ) {
        val prevCardId = currentCard()?.id
        config = newConfig
        sensor = newSensor
        deviceLocked = locked
        cards = newCards

        if (!config.enabled || cards.isEmpty()) {
            expanded = false
            expandFraction = 0f
            stopPulse()
            main.removeCallbacks(ticker)
            visibility = View.GONE
            onLayoutBoundsChanged(0f)
            return
        }

        val keptIndex = if (prevCardId != null) cards.indexOfFirst { it.id == prevCardId } else -1
        activeIndex = when {
            cards.firstOrNull()?.kind == LockscreenNowBar.CardKind.CHARGING_PULSE -> 0
            keptIndex >= 0 -> keptIndex
            else -> activeIndex.coerceIn(0, cards.lastIndex)
        }

        visibility = View.VISIBLE
        bindCurrentCard()
        recomputeLayout(forceRequest = true)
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
        val pad = dp(8f)
        return localX >= activeCardRect.left - pad &&
            localX <= activeCardRect.right + pad &&
            localY >= activeCardRect.top - pad &&
            localY <= activeCardRect.bottom + pad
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
        stopPulse()
        main.removeCallbacks(ticker)
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (visibility == View.VISIBLE && cards.size > 1 && expandFraction < 0.85f) {
            val fade = 1f - (expandFraction / 0.85f).coerceIn(0f, 1f)
            val layers = min(2, cards.size - 1)
            for (layer in layers downTo 1) {
                val insetX = activeCardRect.width() * (0.045f * layer)
                val shiftY = dp(4.5f * layer)
                val rect = RectF(
                    activeCardRect.left + insetX,
                    activeCardRect.top - shiftY,
                    activeCardRect.right - insetX,
                    activeCardRect.bottom - shiftY,
                )
                val r = cardShell.cornerRadiusPx * (1f - 0.06f * layer)
                stackBackPaint.color = Color.argb((72 * fade / layer).roundToInt(), 20, 23, 32)
                stackStrokePaint.color = Color.argb((48 * fade / layer).roundToInt(), 255, 255, 255)
                canvas.drawRoundRect(rect, r, r, stackBackPaint)
                canvas.drawRoundRect(rect, r, r, stackStrokePaint)
            }
        }
        super.dispatchDraw(canvas)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (visibility != View.VISIBLE || cards.isEmpty()) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                draggingAxis = 0
                gestureStartedInCard = isInsideActiveCard(ev.x, ev.y)
                if (expanded && !gestureStartedInCard) {
                    setExpanded(false, animate = true)
                    return false
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!gestureStartedInCard) return false
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                    draggingAxis = if (abs(dx) > abs(dy) * 1.15f) 1 else 2
                    if (!expanded || draggingAxis == 2) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                }
            }
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (visibility != View.VISIBLE || cards.isEmpty()) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                draggingAxis = 0
                gestureStartedInCard = isInsideActiveCard(ev.x, ev.y)
                if (expanded && !gestureStartedInCard) {
                    setExpanded(false, animate = true)
                    return false
                }
                return gestureStartedInCard
            }
            MotionEvent.ACTION_MOVE -> {
                if (!gestureStartedInCard) return false
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (draggingAxis == 0 && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                    draggingAxis = if (abs(dx) > abs(dy) * 1.15f) 1 else 2
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (draggingAxis == 1 && !expanded) {
                    cardShell.translationX = dx * 0.72f
                    val frac = (abs(dx) / max(1f, activeCardRect.width())).coerceIn(0f, 1f)
                    cardShell.alpha = 1f - frac * 0.55f
                } else if (draggingAxis == 2 && !expanded && cards.size > 1) {
                    cardShell.translationY = (dy * 0.25f).coerceIn(-dp(18f), dp(18f))
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!gestureStartedInCard) return false
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                val cancelled = ev.actionMasked == MotionEvent.ACTION_CANCEL
                parent?.requestDisallowInterceptTouchEvent(false)

                if (!cancelled && draggingAxis == 0 && abs(dx) <= touchSlop && abs(dy) <= touchSlop) {
                    if (!expanded) {
                        setExpanded(true, animate = true)
                    } else {
                        setExpanded(false, animate = true)
                    }
                } else if (!cancelled && draggingAxis == 1 && !expanded && abs(dx) > activeCardRect.width() * 0.28f) {
                    val dismissed = currentCard()
                    animateResetShell()
                    if (dismissed != null) {
                        onDismissCard(dismissed.id)
                    }
                } else if (!cancelled && draggingAxis == 2) {
                    if (!expanded && cards.size > 1 && abs(dy) > dp(24f)) {
                        cycleCard(if (dy < 0f) 1 else -1)
                    } else if (expanded && dy > dp(36f)) {
                        setExpanded(false, animate = true)
                    }
                    animateResetShell()
                } else {
                    animateResetShell()
                }
                gestureStartedInCard = false
                draggingAxis = 0
                return true
            }
        }
        return false
    }

    private fun animateResetShell() {
        cardShell.animate().translationX(0f).translationY(0f).alpha(1f).setDuration(180L).start()
    }

    private fun cycleCard(delta: Int) {
        if (cards.size <= 1) return
        activeIndex = (activeIndex + delta + cards.size) % cards.size
        bindCurrentCard()
        cardShell.translationY = if (delta > 0) dp(12f) else -dp(12f)
        cardShell.alpha = 0.72f
        cardShell.animate().translationY(0f).alpha(1f).setDuration(190L).start()
        invalidate()
    }

    private fun setExpanded(target: Boolean, animate: Boolean) {
        if (expanded == target && (!animate || (expandFraction == if (target) 1f else 0f))) return
        expanded = target
        expandAnimator?.cancel()
        val end = if (target) 1f else 0f
        if (!animate) {
            expandFraction = end
            applyShellGeometry()
            return
        }
        expandAnimator = ValueAnimator.ofFloat(expandFraction, end).apply {
            duration = 240L
            interpolator = DecelerateInterpolator(1.7f)
            addUpdateListener { anim ->
                expandFraction = anim.animatedValue as Float
                applyShellGeometry()
            }
            start()
        }
    }

    private fun currentCard(): NowBarCard? =
        cards.getOrNull(activeIndex) ?: cards.firstOrNull()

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

        collapsedTitle.text = titleText
        collapsedSubtitle.text = subText
        collapsedSubtitle.visibility = if (subText.isBlank()) View.GONE else View.VISIBLE

        expTitle.text = titleText
        expSubtitle.text = subText
        expSubtitle.visibility = if (subText.isBlank()) View.GONE else View.VISIBLE

        if (card.icon != null) {
            collapsedIconView.setImageBitmap(card.icon)
            collapsedIconView.visibility = View.VISIBLE
            collapsedBadgeDot.visibility = View.GONE
            expIconView.setImageBitmap(card.icon)
            expIconView.visibility = View.VISIBLE
            expBadgeDot.visibility = View.GONE
        } else {
            collapsedIconView.visibility = View.GONE
            collapsedBadgeDot.visibility = View.VISIBLE
            collapsedBadgeDot.configure(card.kind, card.accentColor)
            expIconView.visibility = View.GONE
            expBadgeDot.visibility = View.VISIBLE
            expBadgeDot.configure(card.kind, card.accentColor)
        }

        // 右侧收起态控件：媒体直接可点播/暂停，其余展示徽章或堆叠序号
        val mediaToggle = if (card.kind == LockscreenNowBar.CardKind.MEDIA) {
            card.actions.firstOrNull { it.iconKind == NowBarIconKind.PLAY || it.iconKind == NowBarIconKind.PAUSE }
        } else {
            null
        }
        if (mediaToggle != null) {
            collapsedPlayBtn.visibility = View.VISIBLE
            collapsedPlayBtn.iconKind = mediaToggle.iconKind
            collapsedPlayBtn.accentFill = true
            collapsedRightText.visibility = View.GONE
        } else {
            collapsedPlayBtn.visibility = View.GONE
            val badge = card.badgeText ?: if (cards.size > 1) "${activeIndex + 1}/${cards.size}" else null
            if (!badge.isNullOrBlank()) {
                collapsedRightText.text = badge
                collapsedRightText.setTextColor(
                    if (card.kind == LockscreenNowBar.CardKind.CHARGING || card.kind == LockscreenNowBar.CardKind.CHARGING_PULSE) {
                        Color.parseColor("#4ADE80")
                    } else {
                        Color.argb(235, 255, 255, 255)
                    },
                )
                collapsedRightText.visibility = View.VISIBLE
            } else {
                collapsedRightText.visibility = View.GONE
            }
        }

        // 展开态右上角标签
        expRightChip.text = if (cards.size > 1) "${activeIndex + 1}/${cards.size} · 收起" else "收起"

        // 进度条
        if (card.progress != null) {
            expProgressTrack.visibility = View.VISIBLE
            expProgressTrack.setProgress(card.progress, card.accentColor)
        } else {
            expProgressTrack.visibility = View.GONE
        }

        // 展开态动作行
        bindExpandedActions(card)

        // 材质与充电脉冲动画
        cardShell.material = config.material
        cardShell.accentColor = card.accentColor
        cardShell.chargingPulse = card.kind == LockscreenNowBar.CardKind.CHARGING_PULSE
        cardShell.chargingProgress = card.progress ?: 0f
        if (card.kind == LockscreenNowBar.CardKind.CHARGING_PULSE) {
            startPulse()
        } else {
            stopPulse()
        }

        // 计时器每秒刷新
        main.removeCallbacks(ticker)
        if (card.chronometerBase > 0L) {
            updateChronometerTexts(card)
            main.postDelayed(ticker, 1000L)
        }
    }

    private fun bindExpandedActions(card: NowBarCard) {
        expActionRow.removeAllViews()
        if (card.actions.isEmpty()) {
            val openBtn = buildTextActionButton(if (card.onContentTap != null) "打开" else "收起") {
                if (card.onContentTap != null) card.onContentTap.invoke() else setExpanded(false, animate = true)
            }
            expActionRow.addView(openBtn)
            return
        }

        val isMediaTransport = card.kind == LockscreenNowBar.CardKind.MEDIA
        for ((idx, action) in card.actions.take(3).withIndex()) {
            if (isMediaTransport && action.iconKind != NowBarIconKind.TEXT) {
                val primary = action.iconKind == NowBarIconKind.PLAY || action.iconKind == NowBarIconKind.PAUSE
                val size = if (primary) dpInt(44f) else dpInt(38f)
                val btn = TransportGlyphButton(context).apply {
                    iconKind = action.iconKind
                    accentFill = primary
                    setOnClickListener { action.onClick() }
                }
                expActionRow.addView(
                    btn,
                    LinearLayout.LayoutParams(size, size).apply {
                        if (idx > 0) marginStart = dpInt(18f)
                    },
                )
            } else {
                val btn = buildTextActionButton(action.label) { action.onClick() }
                expActionRow.addView(
                    btn,
                    LinearLayout.LayoutParams(0, dpInt(38f), 1f).apply {
                        if (idx > 0) marginStart = dpInt(10f)
                    },
                )
            }
        }
    }

    private fun buildTextActionButton(label: String, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dpInt(14f), dpInt(6f), dpInt(14f), dpInt(6f))
            background = GradientDrawable().apply {
                setColor(Color.argb(46, 255, 255, 255))
                cornerRadius = dp(18f)
                setStroke(dpInt(0.75f), Color.argb(56, 255, 255, 255))
            }
            setOnClickListener { onClick() }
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
        if (card.subtitle.isBlank()) {
            collapsedSubtitle.text = formatted
            collapsedSubtitle.visibility = View.VISIBLE
            expSubtitle.text = formatted
            expSubtitle.visibility = View.VISIBLE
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

    private fun recomputeLayout(forceRequest: Boolean) {
        val dm = context.resources.displayMetrics
        val sw = (if (width > 0) width else dm.widthPixels).toFloat()
        val sh = (if (height > 0) height else dm.heightPixels).toFloat()
        val solved = LockscreenNowBarGeometry.solve(
            screenWidthPx = sw,
            screenHeightPx = sh,
            density = density,
            widthPercent = config.widthPercent,
            heightDp = config.heightDp,
            bottomOffsetDp = config.bottomOffsetDp,
            cornerRadiusDp = config.cornerRadiusDp,
            sensor = sensor ?: io.github.kotoriinsky.tsuzuri.core.geometry.FingerprintQuickGeometry.resolveFingerSensor(sw, sh),
        )
        layoutSolved = solved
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
        val e = solved.expandedRect

        val left = lerp(c.left, e.left, f)
        val top = lerp(c.top, e.top, f)
        val right = lerp(c.right, e.right, f)
        val bottom = lerp(c.bottom, e.bottom, f)
        val radius = lerp(solved.collapsedRadiusPx, solved.expandedRadiusPx, f)

        activeCardRect.set(left, top, right, bottom)
        cardShell.cornerRadiusPx = radius

        val lp = (cardShell.layoutParams as? LayoutParams) ?: LayoutParams(0, 0)
        lp.width = (right - left).roundToInt().coerceAtLeast(1)
        lp.height = (bottom - top).roundToInt().coerceAtLeast(1)
        lp.leftMargin = left.roundToInt()
        lp.topMargin = top.roundToInt()
        lp.gravity = Gravity.TOP or Gravity.START
        cardShell.layoutParams = lp
        cardShell.invalidateOutline()
        cardShell.invalidate()

        val collapsedAlpha = (1f - f * 2.2f).coerceIn(0f, 1f)
        val expandedAlpha = ((f - 0.35f) / 0.65f).coerceIn(0f, 1f)
        collapsedRow.alpha = collapsedAlpha
        collapsedRow.visibility = if (collapsedAlpha > 0.02f) View.VISIBLE else View.GONE
        expandedCol.alpha = expandedAlpha
        expandedCol.visibility = if (expandedAlpha > 0.02f) View.VISIBLE else View.GONE
        invalidate()
    }

    private fun isInsideActiveCard(x: Float, y: Float): Boolean {
        val pad = dp(6f)
        return x >= activeCardRect.left - pad &&
            x <= activeCardRect.right + pad &&
            y >= activeCardRect.top - pad &&
            y <= activeCardRect.bottom + pad
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
    private fun dp(v: Float): Float = v * density
    private fun dpInt(v: Float): Int = (v * density).roundToInt()

    // ── 自绘子组件 ────────────────────────────────────────────────────────

    private class PillShellView(context: Context) : FrameLayout(context) {
        private val density = context.resources.displayMetrics.density
        var cornerRadiusPx: Float = 25f * density
        var material: String = LockscreenNowBar.DEFAULT_MATERIAL
        var accentColor: Int = Color.parseColor("#3B82F6")
        var chargingPulse: Boolean = false
        var chargingProgress: Float = 0f
        var pulsePhase: Float = 0f

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
        }
        private val rect = RectF()

        init {
            setWillNotDraw(false)
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            rect.set(0f, 0f, w, h)

            when (material) {
                LockscreenNowBar.MATERIAL_GLASS -> {
                    bgPaint.shader = LinearGradient(
                        0f, 0f, 0f, h,
                        Color.argb(170, 42, 48, 66),
                        Color.argb(145, 22, 26, 36),
                        Shader.TileMode.CLAMP,
                    )
                    strokePaint.color = Color.argb(110, 255, 255, 255)
                }
                LockscreenNowBar.MATERIAL_SOLID -> {
                    bgPaint.shader = null
                    bgPaint.color = Color.argb(242, 20, 22, 29)
                    strokePaint.color = Color.argb(46, 255, 255, 255)
                }
                else -> { // MATERIAL_BLUR
                    bgPaint.shader = LinearGradient(
                        0f, 0f, 0f, h,
                        Color.argb(214, 28, 32, 44),
                        Color.argb(202, 16, 18, 25),
                        Shader.TileMode.CLAMP,
                    )
                    strokePaint.color = Color.argb(72, 255, 255, 255)
                }
            }
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, bgPaint)

            // 三星风格插电绿色药丸充电波纹填充
            if (chargingPulse) {
                val fillW = (w * chargingProgress.coerceIn(0.18f, 1f)).coerceAtLeast(h)
                val alphaBoost = (115 + 45 * pulsePhase).roundToInt()
                pulsePaint.shader = LinearGradient(
                    0f, 0f, fillW, 0f,
                    Color.argb(alphaBoost, 22, 163, 74),
                    Color.argb((alphaBoost * 0.65f).roundToInt(), 52, 211, 153),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRoundRect(RectF(0f, 0f, fillW, h), cornerRadiusPx, cornerRadiusPx, pulsePaint)
            }

            val halfStroke = strokePaint.strokeWidth * 0.5f
            rect.inset(halfStroke, halfStroke)
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, strokePaint)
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
            val cx = w * 0.5f
            val cy = h * 0.5f
            val r = min(w, h) * 0.5f
            bgPaint.color = Color.argb(225, Color.red(color), Color.green(color), Color.blue(color))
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
        var accentFill: Boolean = false
            set(value) {
                field = value
                invalidate()
            }

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w * 0.5f
            val cy = h * 0.5f
            val r = min(w, h) * 0.5f
            bgPaint.color = if (accentFill) Color.argb(56, 255, 255, 255) else Color.argb(30, 255, 255, 255)
            canvas.drawCircle(cx, cy, r, bgPaint)

            val s = r * 0.42f
            when (iconKind) {
                NowBarIconKind.PLAY -> {
                    path.reset()
                    path.moveTo(cx - s * 0.65f, cy - s)
                    path.lineTo(cx + s, cy)
                    path.lineTo(cx - s * 0.65f, cy + s)
                    path.close()
                    canvas.drawPath(path, fgPaint)
                }
                NowBarIconKind.PAUSE -> {
                    val barW = s * 0.52f
                    val gap = s * 0.32f
                    canvas.drawRoundRect(cx - gap - barW, cy - s, cx - gap, cy + s, barW * 0.3f, barW * 0.3f, fgPaint)
                    canvas.drawRoundRect(cx + gap, cy - s, cx + gap + barW, cy + s, barW * 0.3f, barW * 0.3f, fgPaint)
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
        private var progress = 0f
        private var color = Color.parseColor("#22C55E")
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(46, 255, 255, 255) }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        fun setProgress(value: Float, accentColor: Int) {
            progress = value.coerceIn(0f, 1f)
            color = accentColor
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val r = h * 0.5f
            canvas.drawRoundRect(0f, 0f, w, h, r, r, trackPaint)
            fillPaint.color = color
            val fillW = max(h, w * progress)
            canvas.drawRoundRect(0f, 0f, fillW, h, r, r, fillPaint)
        }
    }
}
