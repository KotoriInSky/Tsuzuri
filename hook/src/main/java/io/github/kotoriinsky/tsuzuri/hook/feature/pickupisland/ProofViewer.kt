package io.github.kotoriinsky.tsuzuri.hook.feature.pickupisland

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 凭证卡「查看原页」（2026-11-30 用户要求美化）：沉浸黑底，像相册看图。
 *
 * - 顶栏：圆形返回键 + 品牌名 /「截于 HH:mm」；
 * - 中间：原页截图按比例放进可用区域，圆角 16（Miuix Card），两侧留 16；
 * - 手势：双指缩放、双击放大 / 复原（2.5 倍，以点按处为中心）、放大后拖动；没放大时下拉跟手、黑底变淡，
 *   过 15% 高或快速下甩回到卡片（系统边缘返回手势对悬浮窗无效，见 [PickupProof]）；点黑底、返回键 / 返回按钮也回到卡片；
 * - 动画：同 Miuix 大屏对话框 —— 淡入 + 0.9 → 1 缩放的弹簧（阻尼 0.9、刚度 438.6）；
 *   退场 200 ms 减速淡出并缩到 0.95。
 */
@SuppressLint("ViewConstructor")
internal class ProofViewer(
    context: Context,
    page: Bitmap,
    title: String,
    subtitle: String,
    private val onClose: () -> Unit,
) : FrameLayout(context) {

    private val d = context.resources.displayMetrics.density
    private fun dp(v: Int) = (v * d + 0.5f).toInt()

    private val bar: LinearLayout
    private val frame: PageFrame
    private val zoom: ZoomImageView
    private var closing = false

    init {
        setBackgroundColor(Color.BLACK)
        isClickable = true
        setOnClickListener { close() }

        val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        // 顶栏：圆形返回键（白 15%）+ 标题两行
        bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        bar.addView(
            BackButton(context).apply { setOnClickListener { close() } },
            LinearLayout.LayoutParams(dp(40), dp(40)),
        )
        val titles = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(label(title, 17f, Color.WHITE, bold = true))
        if (subtitle.isNotEmpty()) titles.addView(label(subtitle, 13f, 0x99FFFFFF.toInt()))
        bar.addView(
            titles,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) },
        )
        col.addView(bar)

        // 中间：按比例放好的圆角页面
        val area = FrameLayout(context).apply { setPadding(dp(16), dp(8), dp(16), dp(16)) }
        zoom = ZoomImageView(context, page, ::onPull, ::onPullEnd)
        frame = PageFrame(context, page.width, page.height).apply {
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(16).toFloat())
                }
            }
            addView(zoom, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        area.addView(frame, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        col.addView(area, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            col.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        visibility = GONE
    }

    /** 进场：黑底淡入，页面 0.9 → 1 弹簧放大，顶栏跟着淡入。 */
    fun open() {
        closing = false
        zoom.reset()
        visibility = VISIBLE
        alpha = 0f
        background?.alpha = 255
        bar.alpha = 1f
        frame.translationY = 0f
        frame.scaleX = 0.9f
        frame.scaleY = 0.9f
        animate().alpha(1f).setDuration(SPRING.durationMs).setInterpolator(SPRING).setListener(null).start()
        frame.animate().scaleX(1f).scaleY(1f).setDuration(SPRING.durationMs).setInterpolator(SPRING).start()
    }

    /** 退场：200 ms 减速淡出、缩到 0.95，结束后藏起来再回调。 */
    fun close() {
        if (closing || visibility != VISIBLE) return
        closing = true
        val out = DecelerateInterpolator(1.5f)
        frame.animate().scaleX(0.95f).scaleY(0.95f).setDuration(200).setInterpolator(out).start()
        animate().alpha(0f).setDuration(200).setInterpolator(out).setListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                visibility = GONE
                closing = false
                onClose()
            }
        }).start()
    }

    val showing: Boolean get() = visibility == VISIBLE && !closing

    /** 没放大时下拉：页面跟手下移并略缩小，黑底与顶栏变淡。 */
    private fun onPull(dy: Float) {
        val f = (dy / height.coerceAtLeast(1)).coerceIn(0f, 1f)
        frame.translationY = dy
        frame.scaleX = 1f - f * 0.2f
        frame.scaleY = 1f - f * 0.2f
        background?.alpha = (255 * (1f - f * 1.5f)).toInt().coerceIn(0, 255)
        bar.alpha = 1f - (f * 3f).coerceAtMost(1f)
    }

    /** 松手：过 15% 高或下甩够快就回到卡片，否则弹回原位。 */
    private fun onPullEnd(dy: Float, vy: Float) {
        if (dy > height * 0.15f || vy > 1000f * d) {
            close()
            return
        }
        frame.animate().translationY(0f).scaleX(1f).scaleY(1f).setDuration(SPRING.durationMs).setInterpolator(SPRING).start()
        bar.animate().alpha(1f).setDuration(200).start()
        ValueAnimator.ofInt(background?.alpha ?: 255, 255).apply {
            duration = 200
            addUpdateListener { background?.alpha = it.animatedValue as Int }
            start()
        }
    }

    private fun label(s: String, sp: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        text = s
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        includeFontPadding = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, 600, false)
    }

    /** 按图片比例在可用区域里取最大尺寸（fitCenter 的外框），圆角裁在它上面。 */
    private class PageFrame(context: Context, private val bw: Int, private val bh: Int) : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val aw = MeasureSpec.getSize(widthMeasureSpec)
            val ah = MeasureSpec.getSize(heightMeasureSpec)
            val s = min(aw.toFloat() / bw.coerceAtLeast(1), ah.toFloat() / bh.coerceAtLeast(1))
            val w = (bw * s).toInt().coerceAtLeast(1)
            val h = (bh * s).toInt().coerceAtLeast(1)
            super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        }
    }

    /** 能缩放的图：双指缩放（1–4 倍）、双击 2.5 倍 / 复原、放大后拖动，始终铺满外框不露边。 */
    private class ZoomImageView(
        context: Context,
        private val bmp: Bitmap,
        private val onPull: (Float) -> Unit,
        private val onPullEnd: (Float, Float) -> Unit,
    ) : ImageView(context) {
        private val m = Matrix()
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var pulling = false
        private var multi = false
        private var vt: VelocityTracker? = null
        private val values = FloatArray(9)
        private var base = 1f
        private var anim: ValueAnimator? = null

        private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val target = (current() * detector.scaleFactor).coerceIn(1f, MAX)
                val f = target / current()
                m.postScale(f, f, detector.focusX, detector.focusY)
                clamp()
                return true
            }
        })

        private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (current() <= 1.01f) return false
                m.postTranslate(-dx, -dy)
                clamp()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                animateTo(if (current() > 1.01f) 1f else DOUBLE, e.x, e.y)
                return true
            }
        })

        init {
            setImageBitmap(bmp)
            scaleType = ScaleType.MATRIX
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            reset()
        }

        fun reset() {
            anim?.cancel()
            if (width == 0 || height == 0) return
            base = max(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
            m.setScale(base, base)
            imageMatrix = m
        }

        /** 相对铺满时的倍数。 */
        private fun current(): Float {
            m.getValues(values)
            return values[Matrix.MSCALE_X] / base
        }

        private fun clamp() {
            val r = RectF(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat())
            m.mapRect(r)
            var dx = 0f
            var dy = 0f
            if (r.left > 0) dx = -r.left else if (r.right < width) dx = width - r.right
            if (r.top > 0) dy = -r.top else if (r.bottom < height) dy = height - r.bottom
            m.postTranslate(dx, dy)
            imageMatrix = m
        }

        private fun animateTo(target: Float, fx: Float, fy: Float) {
            anim?.cancel()
            val from = current()
            anim = ValueAnimator.ofFloat(from, target).apply {
                duration = 260
                interpolator = DecelerateInterpolator(1.5f)
                addUpdateListener {
                    val f = (it.animatedValue as Float) / current()
                    m.postScale(f, f, fx, fy)
                    clamp()
                }
                start()
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            parent?.requestDisallowInterceptTouchEvent(true)
            val copy = MotionEvent.obtain(event).apply { setLocation(event.rawX, event.rawY) }
            (vt ?: VelocityTracker.obtain().also { vt = it }).addMovement(copy)
            copy.recycle()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    pulling = false
                    multi = false
                }
                MotionEvent.ACTION_POINTER_DOWN -> multi = true
                MotionEvent.ACTION_MOVE -> {
                    val dy = event.rawY - downY
                    // 没放大、单指、竖向为主地往下拖：交给外层做下拉返回
                    if (!pulling && !multi && current() <= 1.01f && dy > slop && dy > kotlin.math.abs(event.rawX - downX) * 1.5f) {
                        pulling = true
                        downY = event.rawY
                    }
                    if (pulling) {
                        onPull((event.rawY - downY).coerceAtLeast(0f))
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (pulling) {
                        val v = vt?.let { it.computeCurrentVelocity(1000); it.yVelocity } ?: 0f
                        pulling = false
                        onPullEnd((event.rawY - downY).coerceAtLeast(0f), v)
                        vt?.recycle()
                        vt = null
                        return true
                    }
                    vt?.recycle()
                    vt = null
                }
            }
            if (pulling) return true
            scaler.onTouchEvent(event)
            gestures.onTouchEvent(event)
            return true
        }

        companion object {
            const val MAX = 4f
            const val DOUBLE = 2.5f
        }
    }

    /** 圆形返回键：白 15% 底 + 左箭头。 */
    private class BackButton(context: Context) : View(context) {
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x26FFFFFF }
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()

        init {
            isClickable = true
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            canvas.drawCircle(w / 2, h / 2, min(w, h) / 2, bg)
            line.strokeWidth = w / 16
            path.reset()
            path.moveTo(w * 0.56f, h * 0.32f)
            path.lineTo(w * 0.38f, h * 0.5f)
            path.lineTo(w * 0.56f, h * 0.68f)
            canvas.drawPath(path, line)
        }
    }

    /** 弹簧插值（质量 1，欠阻尼），时长取到包络衰减到 0.1%，最后一帧落到 1。 */
    private class Spring(private val damping: Float, stiffness: Float) : TimeInterpolator {
        private val w0 = sqrt(stiffness.toDouble())
        private val wd = w0 * sqrt(1.0 - damping * damping)
        private val seconds = ln(1000.0) / (damping * w0)
        val durationMs: Long = (seconds * 1000).toLong()

        override fun getInterpolation(input: Float): Float {
            if (input >= 1f) return 1f
            val t = input * seconds
            val decay = exp(-damping * w0 * t)
            return (1.0 - decay * (cos(wd * t) + damping * w0 / wd * sin(wd * t))).toFloat()
        }
    }

    private companion object {
        /** Miuix 大屏对话框的进场弹簧：阻尼 0.9、刚度 438.6。 */
        val SPRING = Spring(0.9f, 438.6f)
    }
}
