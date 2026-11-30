package io.github.kotoriinsky.tsuzuri.hook.feature.pickupisland

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import io.github.kotoriinsky.tsuzuri.core.PickupReturn
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.feature.gesture.TrustedOverlay
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * 取码岛的现场凭证（docs/103 §10）：原 Task 拉不起来时（被划掉、被回收），点岛就展示识别那一刻的原页截图。
 *
 * 用户点岛是为了给店员看码，回不到原页也要看得到。所以：
 *  - **留图**：每次上岛 / 原地更新都在 SystemUI 里拍一张原 Task（前台现拍，后台取缓存快照，
 *    [TaskSnapshots.forProof]），压成 JPEG 放内存。**不落盘**；点「已取」、撤岛、SystemUI 重启就没了。
 *  - **展示**：SystemUI 的全屏悬浮窗：黑底、原图、亮度拉满，顶上「截于 HH:mm」（状态可能已经变了），
 *    底部一个打开来源的按钮（支付宝小程序直接回小程序）。点任意处、返回、锁屏、切走都收起。
 *  - 锁着屏时不展示：悬浮窗在锁屏之上，不能把订单页亮给没解锁的人。
 */
internal object PickupProof {

    private const val TAG = "FP-PickupIsland"
    /** 1080 宽足够扫码（原图 1220），JPEG 约 200–400KB。 */
    private const val MAX_WIDTH = 1080
    private const val JPEG_QUALITY = 90
    private const val CLOSE_GRACE_MS = 600L

    private class Shot(val jpeg: ByteArray, val at: Long)

    /** 岛 id → 凭证。 */
    private val shots = ConcurrentHashMap<Int, Shot>()
    /** 每个岛最新一次拍图的序号：岛原地更新得快时，旧的那次拍完不覆盖新的。 */
    private val seqs = ConcurrentHashMap<Int, Int>()

    private val main = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var worker: Handler? = null

    var hookCtx: HookContext? = null

    private var window: View? = null
    private var screenReceiver: BroadcastReceiver? = null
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
                val jpeg = compress(src)
                if (seqs[id] != my || !alive(id)) return@post
                shots[id] = Shot(jpeg, System.currentTimeMillis())
                hookCtx?.log(
                    Log.INFO,
                    "[$TAG] 凭证：id=$id task=$taskId ${src.width}x${src.height} ${jpeg.size / 1024}KB via=${TaskSnapshots.route} fresh=$fresh",
                )
            } catch (t: Throwable) {
                hookCtx?.log(Log.WARN, "[$TAG] 凭证：留图失败 task=$taskId", t)
            } finally {
                bmp?.recycle()
            }
        }
    }

    private fun compress(src: Bitmap): ByteArray {
        val scaled = if (src.width > MAX_WIDTH) {
            Bitmap.createScaledBitmap(src, MAX_WIDTH, src.height * MAX_WIDTH / src.width, true)
        } else {
            src
        }
        return try {
            ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }.toByteArray()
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
     * 展示岛 [id] 的凭证，**主线程**。没有凭证、锁着屏、窗口加不上都返回 false（调用方照旧打开 App）。
     * [action] 是底部按钮的字，点了先收起再 [onAction]。
     */
    fun show(context: Context, id: Int, action: String, onAction: () -> Unit): Boolean {
        val shot = shots[id] ?: return false
        if (context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) {
            hookCtx?.log(Log.INFO, "[$TAG] 凭证：锁屏中，不展示")
            return false
        }
        val bmp = BitmapFactory.decodeByteArray(shot.jpeg, 0, shot.jpeg.size) ?: return false
        dismiss()
        val wm = context.getSystemService(WindowManager::class.java) ?: return false
        val root = buildView(context, bmp, shot.at, action, onAction)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // 要收返回键所以可聚焦；ALT_FOCUSABLE_IM：不当输入法目标
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.OPAQUE,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            screenBrightness = 1f
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
            title = "TsuzuriPickupProof"
        }
        TrustedOverlay.mark(lp)
        if (runCatching { wm.addView(root, lp) }.onFailure { hookCtx?.log(Log.WARN, "[$TAG] 凭证：加窗口失败", it) }.isFailure) {
            return false
        }
        window = root
        listen(context)
        root.post { registerBack(root) }
        hookCtx?.log(Log.INFO, "[$TAG] 凭证：展示 id=$id")
        return true
    }

    /** 收起凭证页。任何线程都可以调。 */
    fun dismiss() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { dismiss() }
            return
        }
        val v = window ?: return
        window = null
        backCallback?.let { cb -> runCatching { v.findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(cb) } }
        backCallback = null
        screenReceiver?.let { r -> runCatching { v.context.unregisterReceiver(r) } }
        screenReceiver = null
        runCatching { v.context.getSystemService(WindowManager::class.java)?.removeViewImmediate(v) }
    }

    fun clear() {
        dismiss()
        shots.clear()
        seqs.clear()
        thread?.quitSafely()
        thread = null
        worker = null
    }

    /**
     * 灭屏（马上要锁屏）和「关闭系统对话框」（按 Home、看最近任务等）都收起。
     * 点岛时 SystemUI 自己会收起面板，可能紧跟着发一条关闭对话框 —— 展示后 [CLOSE_GRACE_MS] 内的不算。
     */
    private fun listen(context: Context) {
        val shownAt = android.os.SystemClock.uptimeMillis()
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.action != Intent.ACTION_SCREEN_OFF &&
                    android.os.SystemClock.uptimeMillis() - shownAt < CLOSE_GRACE_MS
                ) {
                    return
                }
                hookCtx?.log(Log.INFO, "[$TAG] 凭证：收起 ${intent.action?.substringAfterLast('.')} reason=${intent.getStringExtra("reason")}")
                dismiss()
            }
        }
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            @Suppress("DEPRECATION")
            addAction(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
        }
        runCatching {
            context.registerReceiver(r, f, null, main, Context.RECEIVER_EXPORTED)
            screenReceiver = r
        }.onFailure { hookCtx?.log(Log.WARN, "[$TAG] 凭证：注册收起广播失败", it) }
    }

    /** SystemUI 开了预测性返回时返回键不进 dispatchKeyEvent，两条都接。 */
    private fun registerBack(root: View) {
        if (Build.VERSION.SDK_INT < 33 || window !== root) return
        runCatching {
            val cb = OnBackInvokedCallback { dismiss() }
            root.findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, cb)
            backCallback = cb
        }
    }

    private fun buildView(context: Context, bmp: Bitmap, at: Long, action: String, onAction: () -> Unit): View {
        val root = object : FrameLayout(context) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    if (event.action == KeyEvent.ACTION_UP) dismiss()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }
        root.setBackgroundColor(Color.BLACK)
        root.isFocusable = true
        root.isFocusableInTouchMode = true
        root.setOnClickListener { dismiss() }

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val now = System.currentTimeMillis()
        column.addView(
            TextView(context).apply {
                text = PickupReturn.proofTime(at, java.util.TimeZone.getDefault().getOffset(now))
                setTextColor(0x99FFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(context, 8); bottomMargin = dp(context, 8) },
        )
        column.addView(
            ImageView(context).apply {
                setImageBitmap(bmp)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setOnClickListener { dismiss() }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        column.addView(
            TextView(context).apply {
                text = action
                setTextColor(Color.BLACK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                gravity = Gravity.CENTER
                minWidth = dp(context, 160)
                setPadding(dp(context, 28), 0, dp(context, 28), 0)
                background = GradientDrawable().apply {
                    cornerRadius = dp(context, 24).toFloat()
                    setColor(Color.WHITE)
                }
                setOnClickListener {
                    dismiss()
                    onAction()
                }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(context, 48))
                .apply { topMargin = dp(context, 16); bottomMargin = dp(context, 16) },
        )
        root.addView(column, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        return root
    }

    private fun dp(context: Context, v: Int): Int = (v * context.resources.displayMetrics.density + 0.5f).toInt()
}
