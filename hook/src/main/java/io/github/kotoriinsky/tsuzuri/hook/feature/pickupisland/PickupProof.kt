package io.github.kotoriinsky.tsuzuri.hook.feature.pickupisland

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import io.github.kotoriinsky.tsuzuri.core.PickupReturn
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.feature.gesture.TrustedOverlay
import io.github.kotoriinsky.tsuzuri.hook.feature.portal.LocalQrScanner
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 取码岛的现场凭证（docs/103 §11）：原 Task 和 system_server 重放都回不去时，点岛弹出这张卡。
 *
 * - **留图**：每次上岛 / 原地更新都在 SystemUI 里拍一张原 Task（前台现拍，后台取缓存快照，
 *   [TaskSnapshots.forProof]），压成 JPEG 放内存，顺手找二维码定好预览裁剪框（[PickupReturn.proofCrop]）。
 *   **不落盘**；点「已取」、撤岛、SystemUI 重启就没了。
 * - **展示**（2026-11-30 用户定：Miuix 规范、像卡片一样从底部弹出；原型 docs/prototype/2026-11-30-pickup-proof.html）：
 *   Miuix `SuperDialog` 的样子 —— 圆角 32、离屏幕边 12、内边距 24、背后压暗；
 *   从上到下：品牌图标 + 品牌名 /「状态 · 门店」+「截于 HH:mm」胶囊 → 48 sp 码号 → 码与二维码附近的预览（点开看整页）
 *   → 「已取」+「打开 xx」；点预览进 [ProofViewer] 看整页（可缩放）。配色、圆角、字号都取自 Miuix 0.9.4（hook 侧不能引 Compose，用 View 按同样的值画）。
 * - **动画**：同 Miuix 手机上的对话框 —— 进场卡片弹簧上滑（阻尼 0.88、刚度 450），压暗 300 ms 淡入；
 *   退场 200 ms 减速下滑，压暗 250 ms 淡出（减速系数 1.5）。
 * - 点压暗处 / 返回键 / 切走都带动画收起；灭屏立刻收起；锁着屏不展示（悬浮窗在锁屏之上）。亮度拉满。
 * - **下拉关闭**（2026-11-30）：系统边缘返回手势由启动器原生进程判定，对没有 Task 的悬浮窗一律
 *   `BackGesture BLOCKED by classic nav: invoke_back_enable=false` → 取消（docs/06 §12，挂不进去）。
 *   所以学 Miuix 底部面板：卡片跟手下拉，过 1/4 高或快速下甩就收起，否则弹簧回位。
 * - **返回手势**（2026-11-30 用户要求默认提供）：卡片显示期间在模块里垫一个透明 Activity
 *   （[PickupReturn.PROOF_BACK_ACTIVITY]）当返回目标 —— 启动器只把返回交给有 Task 的窗口。
 *   它把返回转成 [PickupReturn.ACTION_PROOF_BACK] 发回来（整页 → 卡片，卡片 → 收起）；卡片收起就让它结束。
 *   垫上了就把悬浮窗设成不可聚焦，焦点（返回键 / 手势）落到它身上；拉不起来就保留悬浮窗自己接返回键。
 */
internal object PickupProof {

    private const val TAG = "FP-PickupIsland"
    /** 1080 宽足够扫码（原图 1220），JPEG 约 200–400KB。 */
    private const val MAX_WIDTH = 1080
    private const val JPEG_QUALITY = 90
    private const val CLOSE_GRACE_MS = 600L
    private const val MODULE_PACKAGE = "io.github.kotoriinsky.tsuzuri"

    /** [crop]：预览裁剪框（JPEG 像素坐标），null 就整页。 */
    private class Shot(val jpeg: ByteArray, val at: Long, val crop: IntArray?)

    /** 卡片上的内容，由 [PickupIslandPresenter] 拼好。 */
    class Card(
        val icon: Bitmap?,
        val brand: String,
        val summary: String,
        val code: String,
        val codeLabel: String,
        /** 主按钮文字；null = 没有可回的地方（短信来源），只留「已取」。 */
        val action: String?,
        /** 同一条短信里的其余码（岛上的「+N」），列在码号下面。 */
        val more: List<String> = emptyList(),
    )

    /** 岛 id → 凭证。 */
    private val shots = ConcurrentHashMap<Int, Shot>()
    /** 每个岛最新一次拍图的序号：岛原地更新得快时，旧的那次拍完不覆盖新的。 */
    private val seqs = ConcurrentHashMap<Int, Int>()

    private val main = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var worker: Handler? = null

    var hookCtx: HookContext? = null

    private class Ui(val root: View, val dim: View, val sheet: View, val viewer: ProofViewer?)

    private var ui: Ui? = null
    private var closing = false
    private var screenReceiver: BroadcastReceiver? = null
    /** 返回手势代理拉起来了：收起时要让它结束。 */
    private var proxyStarted = false
    private var backCallback: OnBackInvokedCallback? = null

    private fun worker(): Handler = worker ?: HandlerThread("fp-pickup-proof").let { t ->
        t.start()
        thread = t
        Handler(t.looper).also { worker = it }
    }

    // ── 留图 ──────────────────────────────────────────────────────────

    /** 给岛 [id] 拍一张 [taskId] 的凭证。[fresh]：Task 在前台（现拍）。[alive]：拍完时岛还在不在。 */
    fun capture(id: Int, taskId: Int, fresh: Boolean, alive: (Int) -> Boolean) {
        val my = (seqs[id] ?: 0) + 1
        seqs[id] = my
        worker().post {
            var bmp: Bitmap? = null
            try {
                bmp = TaskSnapshots.forProof(taskId, fresh) { msg, t -> hookCtx?.log(Log.WARN, "[$TAG] 凭证：$msg", t) }
                val src = bmp
                if (src == null) {
                    hookCtx?.log(Log.WARN, "[$TAG] 凭证：拍不到 task=$taskId")
                    return@post
                }
                val (jpeg, scale) = compress(src)
                val qr = runCatching { LocalQrScanner.scanAll(src).mapNotNull { it.bounds }.maxByOrNull { it.width() * it.height() } }
                    .getOrNull()
                val crop = qr?.let {
                    PickupReturn.proofCrop(
                        (it.left * scale).toInt(), (it.top * scale).toInt(), (it.right * scale).toInt(), (it.bottom * scale).toInt(),
                        (src.width * scale).toInt(), (src.height * scale).toInt(),
                    )
                }
                if (seqs[id] != my || !alive(id)) return@post
                shots[id] = Shot(jpeg, System.currentTimeMillis(), crop)
                hookCtx?.log(
                    Log.INFO,
                    "[$TAG] 凭证：id=$id task=$taskId ${src.width}x${src.height} ${jpeg.size / 1024}KB " +
                        "qr=${crop?.joinToString(",") ?: "-"} via=${TaskSnapshots.route} fresh=$fresh",
                )
            } catch (t: Throwable) {
                hookCtx?.log(Log.WARN, "[$TAG] 凭证：留图失败 task=$taskId", t)
            } finally {
                bmp?.recycle()
            }
        }
    }

    /** 压成 JPEG；返回 (字节, 原图 → JPEG 的缩放比)。 */
    private fun compress(src: Bitmap): Pair<ByteArray, Float> {
        val scaled = if (src.width > MAX_WIDTH) {
            Bitmap.createScaledBitmap(src, MAX_WIDTH, src.height * MAX_WIDTH / src.width, true)
        } else {
            src
        }
        return try {
            ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }.toByteArray() to
                scaled.width.toFloat() / src.width
        } finally {
            if (scaled !== src) scaled.recycle()
        }
    }

    fun has(id: Int): Boolean = shots.containsKey(id)

    fun forget(id: Int) {
        shots.remove(id)
        seqs.remove(id)
    }

    // ── 展示 ──────────────────────────────────────────────────────────

    /**
     * 弹出岛 [id] 的凭证卡，**主线程**。锁着屏、窗口加不上返回 false（调用方照旧打开 App）。
     * 没拍到图也照样弹，只是没有预览。[onAction]：主按钮（先收起再调）；[onDone]：「已取」。
     */
    fun show(context: Context, id: Int, card: Card, onAction: () -> Unit, onDone: () -> Unit): Boolean {
        if (context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) {
            hookCtx?.log(Log.INFO, "[$TAG] 凭证：锁屏中，不展示")
            return false
        }
        val shot = shots[id]
        val page = shot?.let { BitmapFactory.decodeByteArray(it.jpeg, 0, it.jpeg.size) }
        dismiss(animate = false)
        val wm = context.getSystemService(WindowManager::class.java) ?: return false
        val built = build(context, card, shot, page, onAction, onDone)
        val proxy = startBackProxy(context)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // 要收返回键所以可聚焦；ALT_FOCUSABLE_IM：不当输入法目标
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                // 有返回代理时焦点让给它（返回键 / 手势都落到它身上），否则自己接返回键
                (if (proxy) WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE else 0),
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            screenBrightness = 1f
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
            title = "TsuzuriPickupProof"
        }
        TrustedOverlay.mark(lp)
        if (runCatching { wm.addView(built.root, lp) }.onFailure { hookCtx?.log(Log.WARN, "[$TAG] 凭证：加窗口失败", it) }.isFailure) {
            if (proxy) finishBackProxy(context)
            return false
        }
        proxyStarted = proxy
        ui = built
        closing = false
        listen(context)
        built.root.post { registerBack(built.root) }
        enter(built)
        hookCtx?.log(Log.INFO, "[$TAG] 凭证：展示 id=$id preview=${page != null} crop=${shot?.crop != null} backProxy=$proxy")
        return true
    }

    /** 收起凭证卡。任何线程都可以调；[animate] = false 立刻移除（灭屏、换一张）。 */
    fun dismiss(animate: Boolean = true) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { dismiss(animate) }
            return
        }
        val u = ui ?: return
        if (!animate) {
            remove(u)
            return
        }
        if (closing) return
        closing = true
        // 退场：卡片 200 ms 减速下滑，压暗 250 ms 淡出（Miuix DialogDimExit / slideOutVertically）
        val out = DecelerateInterpolator(1.5f)
        u.sheet.animate().translationY(offscreen(u)).setDuration(200).setInterpolator(out).start()
        u.dim.animate().alpha(0f).setDuration(250).setInterpolator(out)
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (ui === u) remove(u)
                }
            }).start()
        u.viewer?.takeIf { it.visibility == View.VISIBLE }?.animate()?.alpha(0f)?.setDuration(150)?.start()
    }

    private fun remove(u: Ui) {
        if (ui === u) ui = null
        closing = false
        u.sheet.animate().cancel()
        u.dim.animate().cancel()
        val v = u.root
        backCallback?.let { cb -> runCatching { v.findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(cb) } }
        backCallback = null
        screenReceiver?.let { r -> runCatching { v.context.unregisterReceiver(r) } }
        screenReceiver = null
        if (proxyStarted) {
            proxyStarted = false
            finishBackProxy(v.context)
        }
        runCatching { v.context.getSystemService(WindowManager::class.java)?.removeViewImmediate(v) }
    }

    fun clear() {
        dismiss(animate = false)
        shots.clear()
        seqs.clear()
        thread?.quitSafely()
        thread = null
        worker = null
    }

    /** 垫上返回手势代理（模块里的透明 Activity）。拉不起来返回 false。 */
    private fun startBackProxy(context: Context): Boolean = runCatching {
        val i = Intent()
            .setComponent(ComponentName(MODULE_PACKAGE, PickupReturn.PROOF_BACK_ACTIVITY))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        context.startActivity(i, ActivityOptions.makeCustomAnimation(context, 0, 0).toBundle())
    }.onFailure { hookCtx?.log(Log.WARN, "[$TAG] 凭证：拉不起返回手势代理，只能用返回键", it) }.isSuccess

    private fun finishBackProxy(context: Context) {
        runCatching {
            context.sendBroadcast(Intent(PickupReturn.ACTION_PROOF_FINISH).setPackage(MODULE_PACKAGE))
        }.onFailure { hookCtx?.log(Log.WARN, "[$TAG] 凭证：结束返回手势代理失败", it) }
    }

    /** 这个 Task 是不是返回手势代理（Task 切换时不当成「用户切走了」）。 */
    fun isBackProxy(className: String?): Boolean = className == PickupReturn.PROOF_BACK_ACTIVITY

    /** 卡片完全移出屏幕底边需要的位移。 */
    private fun offscreen(u: Ui): Float {
        val lp = u.sheet.layoutParams as? FrameLayout.LayoutParams
        return (u.sheet.height + (lp?.bottomMargin ?: 0)).toFloat().coerceAtLeast(1f)
    }

    /** 进场：等卡片量好高度，从屏幕底边外弹上来（Miuix slideInVertically 的弹簧），压暗 300 ms 淡入。 */
    private fun enter(u: Ui) {
        u.dim.alpha = 0f
        u.sheet.visibility = View.INVISIBLE
        u.sheet.post {
            if (ui !== u) return@post
            val from = offscreen(u)
            u.sheet.translationY = from
            u.sheet.visibility = View.VISIBLE
            u.dim.animate().alpha(1f).setDuration(300).setInterpolator(DecelerateInterpolator(1.5f)).start()
            u.sheet.animate().translationY(0f).setDuration(SPRING.durationMs).setInterpolator(SPRING).start()
        }
    }

    /**
     * 弹簧（质量 1）：`x(t) = 1 − e^{−ζω₀t}(cos ω_d t + ζω₀/ω_d · sin ω_d t)`，ω₀ = √刚度。
     * 时长取到包络衰减到 0.1%，最后一帧强制落到 1。参数同 Miuix 对话框：阻尼比 0.88、刚度 450。
     */
    private class SpringInterpolator(private val damping: Float, stiffness: Float) : TimeInterpolator {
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

    private val SPRING = SpringInterpolator(0.88f, 450f)

    /** 快速下甩算关闭的速度（dp/s）。 */
    private const val FLING_DP_PER_S = 1000f

    /**
     * 能下拉的卡片：竖向下拖过 touch slop（且竖向为主）就接管，跟手平移（不能往上拖）；
     * 松手交给 [onRelease]（当前位移、卡片高、下行速度 px/s）。子 View 的点击不受影响。
     */
    private class DragSheet(
        context: Context,
        private val onDrag: (Float, Float) -> Unit,
        private val onRelease: (Float, Float, Float) -> Unit,
    ) : LinearLayout(context) {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var startTy = 0f
        private var dragging = false
        private var vt: VelocityTracker? = null

        private fun track(ev: MotionEvent) {
            val copy = MotionEvent.obtain(ev)
            copy.setLocation(ev.rawX, ev.rawY)
            (vt ?: VelocityTracker.obtain().also { vt = it }).addMovement(copy)
            copy.recycle()
        }

        private fun begins(ev: MotionEvent): Boolean {
            val dy = ev.rawY - downY
            return dy > slop && dy > kotlin.math.abs(ev.rawX - downX) * 1.5f
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    dragging = false
                    vt?.clear()
                    track(ev)
                }
                MotionEvent.ACTION_MOVE -> {
                    track(ev)
                    if (begins(ev)) {
                        dragging = true
                        startTy = translationY
                        downY = ev.rawY
                        animate().cancel()
                        return true
                    }
                }
            }
            return false
        }

        @android.annotation.SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(ev: MotionEvent): Boolean {
            track(ev)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging && begins(ev)) {
                        dragging = true
                        startTy = translationY
                        downY = ev.rawY
                        animate().cancel()
                    }
                    if (dragging) {
                        translationY = (startTy + ev.rawY - downY).coerceAtLeast(0f)
                        onDrag(translationY, height.toFloat())
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        val v = vt?.let { it.computeCurrentVelocity(1000); it.yVelocity } ?: 0f
                        dragging = false
                        onRelease(translationY, height.toFloat(), v)
                    }
                    vt?.recycle()
                    vt = null
                }
            }
            return true
        }
    }

    /**
     * 灭屏（马上要锁屏）立刻收起；「关闭系统对话框」（按 Home、看最近任务等）带动画收起。
     * 点岛时 SystemUI 自己会收起面板，可能紧跟着发一条关闭对话框 —— 展示后 [CLOSE_GRACE_MS] 内的不算。
     */
    private fun listen(context: Context) {
        val shownAt = SystemClock.uptimeMillis()
        val moduleUid = runCatching { context.packageManager.getPackageUid(MODULE_PACKAGE, 0) }.getOrDefault(-1)
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.action == PickupReturn.ACTION_PROOF_BACK) {
                    // 只认模块（返回手势代理）发来的
                    val sender = if (Build.VERSION.SDK_INT >= 34) sentFromUid else moduleUid
                    if (sender == moduleUid) back()
                    return
                }
                val screenOff = intent.action == Intent.ACTION_SCREEN_OFF
                if (!screenOff && SystemClock.uptimeMillis() - shownAt < CLOSE_GRACE_MS) return
                hookCtx?.log(Log.INFO, "[$TAG] 凭证：收起 ${intent.action?.substringAfterLast('.')} reason=${intent.getStringExtra("reason")}")
                dismiss(animate = !screenOff)
            }
        }
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            @Suppress("DEPRECATION")
            addAction(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
            addAction(PickupReturn.ACTION_PROOF_BACK)
        }
        runCatching {
            context.registerReceiver(r, f, null, main, Context.RECEIVER_EXPORTED)
            screenReceiver = r
        }.onFailure { hookCtx?.log(Log.WARN, "[$TAG] 凭证：注册收起广播失败", it) }
    }

    /** SystemUI 开了预测性返回时返回键不进 dispatchKeyEvent，两条都接。 */
    private fun registerBack(root: View) {
        if (Build.VERSION.SDK_INT < 33 || ui?.root !== root) return
        runCatching {
            val cb = OnBackInvokedCallback { back() }
            root.findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, cb)
            backCallback = cb
        }
    }

    /** 返回：看整页时先回到卡片，否则收起。 */
    private fun back() {
        val u = ui ?: return
        val v = u.viewer
        if (v != null && v.showing) v.close() else dismiss()
    }

    // ── 画卡片 ────────────────────────────────────────────────────────

    /** Miuix 0.9.4 默认配色（`lightColorScheme` / `darkColorScheme`）里用到的几项。 */
    private class Palette(
        val dim: Int,
        val container: Int,
        val surface: Int,
        val onSurface: Int,
        val summary: Int,
        val primary: Int,
        val onPrimary: Int,
        val secondary: Int,
        val onSecondary: Int,
        val tertiary: Int,
        val onTertiary: Int,
        val ripple: Int,
    ) {
        companion object {
            fun of(context: Context): Palette {
                val dark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
                return if (dark) {
                    Palette(
                        dim = 0x99000000.toInt(), container = 0xFF242424.toInt(), surface = Color.BLACK,
                        onSurface = 0xFFF2F2F2.toInt(), summary = 0x80FFFFFF.toInt(),
                        primary = 0xFF277AF7.toInt(), onPrimary = Color.WHITE,
                        secondary = 0xFF434343.toInt(), onSecondary = 0xFFD9D9D9.toInt(),
                        tertiary = 0xFF2B3B54.toInt(), onTertiary = 0xFF4788FF.toInt(), ripple = 0x33FFFFFF,
                    )
                } else {
                    Palette(
                        dim = 0x4D000000, container = Color.WHITE, surface = 0xFFF7F7F7.toInt(),
                        onSurface = Color.BLACK, summary = 0x99000000.toInt(),
                        primary = 0xFF3482FF.toInt(), onPrimary = Color.WHITE,
                        secondary = 0xFFF0F0F0.toInt(), onSecondary = 0xFF303030.toInt(),
                        tertiary = 0xFFEAF2FF.toInt(), onTertiary = 0xFF3482FF.toInt(), ripple = 0x1F000000,
                    )
                }
            }
        }
    }

    private fun build(
        context: Context,
        card: Card,
        shot: Shot?,
        page: Bitmap?,
        onAction: () -> Unit,
        onDone: () -> Unit,
    ): Ui {
        val p = Palette.of(context)
        val d = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * d + 0.5f).toInt()
        val screenW = context.resources.displayMetrics.widthPixels

        lateinit var u: Ui
        val root = object : FrameLayout(context) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    if (event.action == KeyEvent.ACTION_UP) back()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }
        root.isFocusable = true
        root.isFocusableInTouchMode = true

        val dim = View(context).apply {
            setBackgroundColor(p.dim)
            setOnClickListener { dismiss() }
        }
        root.addView(dim, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        // Miuix SuperDialog：圆角 32、外边距 12、内边距 24、最大宽 420
        val sheetW = min(screenW - dp(24), dp(420))
        val sheet = DragSheet(
            context,
            onDrag = { ty, h -> dim.alpha = (1f - ty / h.coerceAtLeast(1f)).coerceIn(0f, 1f) },
            onRelease = { ty, h, vy ->
                if (ty > h / 4 || vy > FLING_DP_PER_S * d) {
                    dismiss()
                } else {
                    ui?.let { u ->
                        u.sheet.animate().translationY(0f).setDuration(SPRING.durationMs).setInterpolator(SPRING).start()
                        u.dim.animate().alpha(1f).setDuration(200).setListener(null).start()
                    }
                }
            },
        ).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
            background = GradientDrawable().apply {
                cornerRadius = dp(32).toFloat()
                setColor(p.container)
            }
            isClickable = true // 吃掉点击，免得点卡片空白处也收起
        }

        // ① 来源：品牌图标 + 品牌名 /「状态 · 门店」+「截于」胶囊
        val head = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        card.icon?.let { icon ->
            head.addView(
                ImageView(context).apply {
                    setImageBitmap(icon)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    clipToOutline = true
                    outlineProvider = rounded(dp(13).toFloat())
                },
                LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(12) },
            )
        }
        val titles = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(text(context, card.brand, 17f, p.onSurface, bold = true))
        if (card.summary.isNotEmpty()) titles.addView(text(context, card.summary, 14f, p.summary))
        head.addView(titles, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        shot?.let {
            val offset = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis())
            head.addView(
                text(context, PickupReturn.proofTime(it.at, offset), 13f, p.onTertiary).apply {
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(12).toFloat()
                        setColor(p.tertiary)
                    }
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginStart = dp(8) },
            )
        }
        sheet.addView(head)

        // ② 码号：数字码不会过期，放最大；太长就缩字号
        val codeSp = when {
            card.code.length > 12 -> 28f
            card.code.length > 8 -> 36f
            else -> 48f
        }
        val codeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            isBaselineAligned = true
        }
        codeRow.addView(
            text(context, card.code, codeSp, p.onSurface, bold = true).apply {
                fontFeatureSettings = "tnum"
                letterSpacing = 0.02f
            },
        )
        codeRow.addView(
            text(context, card.codeLabel, 14f, p.summary),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = dp(10) },
        )
        sheet.addView(
            codeRow,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(20) },
        )
        // 一条短信多个码：其余的码排在下面
        if (card.more.isNotEmpty()) {
            sheet.addView(
                text(context, card.more.joinToString("   "), 20f, p.onSurface, bold = true).apply {
                    fontFeatureSettings = "tnum"
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(6) },
            )
        }

        // ③ 预览：码与二维码附近（没找到二维码就整页），点开看整页
        var viewer: ProofViewer? = null
        if (page != null) {
            val c = shot?.crop
            val preview = if (c != null && c[2] - c[0] > 0 && c[3] - c[1] > 0 && c[2] <= page.width && c[3] <= page.height) {
                Bitmap.createBitmap(page, c[0], c[1], c[2] - c[0], c[3] - c[1])
            } else {
                page
            }
            val innerW = sheetW - dp(48)
            val h = min(dp(300), innerW * preview.height / preview.width.coerceAtLeast(1))
            val box = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(p.surface)
                }
                clipToOutline = true
                outlineProvider = rounded(dp(16).toFloat())
                setOnClickListener { u.viewer?.open() }
            }
            box.addView(
                ImageView(context).apply {
                    setImageBitmap(preview)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                },
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
            )
            box.addView(
                ExpandBadge(context),
                FrameLayout.LayoutParams(dp(30), dp(30), Gravity.END or Gravity.BOTTOM).apply {
                    marginEnd = dp(10)
                    bottomMargin = dp(10)
                },
            )
            sheet.addView(
                box,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, h).apply { topMargin = dp(16) },
            )
            val offset = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis())
            viewer = ProofViewer(
                context, page, card.brand,
                shot?.let { PickupReturn.proofTime(it.at, offset) }.orEmpty(),
            ) {}
        }

        // ④ 操作：「已取」（次按钮）+「打开 xx」（主按钮），Miuix TextButton：圆角 16、17 sp
        val btns = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        // 没有主按钮时「已取」独占一行并升为主按钮
        val alone = card.action == null
        btns.addView(
            button(
                context, "已取",
                if (alone) p.primary else p.secondary, if (alone) p.onPrimary else p.onSecondary,
                p.ripple, dp(16).toFloat(),
            ) {
                dismiss()
                onDone()
            },
            LinearLayout.LayoutParams(0, dp(50), 1f),
        )
        card.action?.let { label ->
            btns.addView(
                button(context, label, p.primary, p.onPrimary, p.ripple, dp(16).toFloat()) {
                    dismiss(animate = false)
                    onAction()
                },
                LinearLayout.LayoutParams(0, dp(50), 1f).apply { marginStart = dp(12) },
            )
        }
        sheet.addView(
            btns,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(20) },
        )

        val sheetLp = FrameLayout.LayoutParams(sheetW, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            .apply { bottomMargin = dp(12) }
        root.addView(sheet, sheetLp)
        viewer?.let { root.addView(it, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)) }

        // 底部留出手势条 / 导航栏
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            (sheet.layoutParams as FrameLayout.LayoutParams).bottomMargin = dp(12) + bars.bottom
            sheet.requestLayout()
            insets
        }
        u = Ui(root, dim, sheet, viewer)
        return u
    }

    private fun text(context: Context, s: String, sp: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        text = s
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        includeFontPadding = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, if (sp >= 28f) 700 else 600, false)
    }

    private fun button(context: Context, label: String, bg: Int, fg: Int, ripple: Int, radius: Float, onClick: () -> Unit) =
        text(context, label, 17f, fg).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, 500, false)
            val shape = GradientDrawable().apply {
                cornerRadius = radius
                setColor(bg)
            }
            background = RippleDrawable(ColorStateList.valueOf(ripple), shape, null)
            setOnClickListener { onClick() }
        }

    private fun rounded(radius: Float) = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radius)
        }
    }

    /** 预览右下角的「展开」角标：半透明黑底圆角块 + 两道对角箭头。 */
    private class ExpandBadge(context: Context) : View(context) {
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x73000000 }
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            canvas.drawRoundRect(0f, 0f, w, h, w / 3, h / 3, bg)
            line.strokeWidth = w / 15
            val a = w * 0.3f
            val b = w * 0.7f
            val k = w * 0.14f
            path.reset()
            // 右上箭头
            path.moveTo(b - k, a); path.lineTo(b, a); path.lineTo(b, a + k)
            path.moveTo(b, a); path.lineTo(w * 0.56f, h * 0.44f)
            // 左下箭头
            path.moveTo(a + k, b); path.lineTo(a, b); path.lineTo(a, b - k)
            path.moveTo(a, b); path.lineTo(w * 0.44f, h * 0.56f)
            canvas.drawPath(path, line)
        }
    }
}
