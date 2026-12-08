package io.github.kotoriinsky.tsuzuri.hook.feature.portal

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.ContentCapabilities
import io.github.kotoriinsky.tsuzuri.core.Prefs
import io.github.kotoriinsky.tsuzuri.core.ScopeTarget
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import java.util.concurrent.atomic.AtomicInteger

/**
 * 传送门「编辑所选文本」不进整页，改弹底部浮动卡片。
 *
 * 原逻辑：剪贴板胶囊的编辑格用 Application context 打开自家 `clipboard.EditActivity`
 * （整屏输入框 + 标题栏取消/确定），确定后把文字写回剪贴板。这里拦截打开这个页面的那一次
 * `ContextWrapper.startActivity(Intent)`，在传送门进程里开一张可输入的浮窗卡片，
 * 「完成」按原页面同样的方式写剪贴板（带 `clipboard=true` 标记，传送门据此不再弹胶囊）。
 * 浮窗开不出来就放行原页面。
 */
object PortalEditCard : Feature(Catalog.require(Catalog.SCREEN_TEXT)) {

    override val installId: String get() = "screen_text:edit_card"

    override fun supportsProcess(processName: String, isSystemServer: Boolean) =
        !isSystemServer && processName == ScopeTarget.CONTENT_EXTENSION.packageName

    override fun wanted(prefs: Prefs) = ContentCapabilities.on(prefs, Catalog.SCREEN_TEXT, SUB_ITEM)

    const val SUB_ITEM = "edit_card"

    private const val EDIT_ACTIVITY = "com.miui.contentextension.clipboard.EditActivity"
    private const val EXTRA_TEXT = "clipboard_data"

    private val main = Handler(Looper.getMainLooper())
    private val shown = AtomicInteger(0)
    private val failed = AtomicInteger(0)

    @Volatile
    private var hookCtx: HookContext? = null
    private var card: EditCardWindow? = null

    override fun install(ctx: HookContext): InstallReport {
        hookCtx = ctx
        val start = runCatching {
            ContextWrapper::class.java.getDeclaredMethod("startActivity", Intent::class.java)
        }.getOrNull() ?: return InstallReport(hooked = 0, missing = listOf("ContextWrapper.startActivity(Intent)"))
        return try {
            track(
                ctx.module.hook(start).intercept { chain ->
                    val intent = chain.args.getOrNull(0) as? Intent
                    val context = chain.thisObject as? Context
                    if (intent == null || context == null || intent.component?.className != EDIT_ACTIVITY) {
                        return@intercept chain.proceed()
                    }
                    val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                    if (Looper.myLooper() != Looper.getMainLooper() || !open(context, text)) {
                        val n = failed.incrementAndGet()
                        ctx.log(Log.WARN, "编辑卡片没开出来，放行原页面（第 $n 次）")
                        return@intercept chain.proceed()
                    }
                    val n = shown.incrementAndGet()
                    if (n <= DIAG_LIMIT || n % DIAG_EVERY == 0) {
                        ctx.log(Log.INFO, "编辑所选文本已改弹卡片（第 $n 次，len=${text.length}）")
                    }
                    null
                },
            )
            ctx.log(Log.INFO, "已挂上 ContextWrapper.startActivity：编辑所选文本改弹卡片")
            InstallReport(hooked = 1, notes = listOf("runtimeCounters=shown/failed"))
        } catch (t: Throwable) {
            ctx.log(Log.ERROR, "hook ContextWrapper.startActivity 失败", t)
            InstallReport(hooked = 0, missing = listOf("ContextWrapper.startActivity"), notes = listOf("exception=${t.javaClass.simpleName}"))
        }
    }

    private fun open(context: Context, text: String): Boolean = try {
        card?.dismiss(animate = false)
        val app = context.applicationContext ?: context
        EditCardWindow(app, text).also { w ->
            if (!w.show()) return false
            card = w
        }
        true
    } catch (t: Throwable) {
        hookCtx?.log(Log.WARN, "编辑卡片构造失败", t)
        false
    }

    override fun uninstall() {
        main.post { card?.dismiss(animate = false); card = null }
        hookCtx = null
        super.uninstall()
    }

    /** 传送门自己的文案（跟随系统语言），取不到用中文兜底。 */
    private fun hostString(context: Context, name: String, fallback: String): String = runCatching {
        val id = context.resources.getIdentifier(name, "string", context.packageName)
        if (id != 0) context.getString(id) else fallback
    }.getOrDefault(fallback)

    private class EditCardWindow(private val context: Context, initial: String) {
        private val wm = context.getSystemService(WindowManager::class.java)
        private val d = context.resources.displayMetrics.density
        private val dark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        private val ink = if (dark) 0xF2FFFFFF.toInt() else 0xE6000000.toInt()
        private val sub = if (dark) 0x99FFFFFF.toInt() else 0x80000000.toInt()
        private val cardBg = if (dark) 0xFF242424.toInt() else Color.WHITE
        private val fieldBg = if (dark) 0xFF333333.toInt() else 0xFFF3F3F3.toInt()
        private val accent = 0xFF3482FF.toInt()

        private val root = object : FrameLayout(context) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    if (event.action == KeyEvent.ACTION_UP) dismiss(animate = true)
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }
        private val panel = LinearLayout(context)
        private val editor = EditText(context)
        private var done: TextView? = null
        private var attached = false
        private var closing = false

        init {
            root.setBackgroundColor(SCRIM)
            root.isFocusableInTouchMode = true
            root.setOnClickListener { dismiss(animate = true) }

            panel.orientation = LinearLayout.VERTICAL
            panel.isClickable = true // 吃掉卡片内的点击，不落到遮罩上
            val pad = (16 * d).toInt()
            panel.setPadding(pad, (14 * d).toInt(), pad, pad)
            panel.background = GradientDrawable().apply {
                cornerRadius = 24 * d
                setColor(cardBg)
            }

            val bar = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            bar.addView(action(context.getString(android.R.string.cancel), primary = false) { dismiss(animate = true) })
            bar.addView(
                TextView(context).apply {
                    text = hostString(context, "edit_text", "编辑所选文本")
                    setTextColor(ink)
                    textSize = 16f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    isSingleLine = true
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            done = action("完成", primary = true) { commit() }
            bar.addView(done)
            panel.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            editor.apply {
                setText(initial)
                setSelection(length())
                setTextColor(ink)
                setHintTextColor(sub)
                textSize = 16f
                setLineSpacing(0f, 1.3f)
                gravity = Gravity.START or Gravity.TOP
                minLines = 3
                maxLines = 10
                isVerticalScrollBarEnabled = true
                background = GradientDrawable().apply {
                    cornerRadius = 16 * d
                    setColor(fieldBg)
                }
                val p = (14 * d).toInt()
                setPadding(p, p, p, p)
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) = syncDone()
                })
            }
            panel.addView(
                editor,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = (12 * d).toInt()
                },
            )
            syncDone()

            val margin = (12 * d).toInt()
            root.addView(
                panel,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
                    setMargins(margin, margin, margin, margin)
                },
            )
            // 自己处理键盘与导航栏：卡片始终贴在它们上方
            root.setOnApplyWindowInsetsListener { v, insets ->
                val bottom = insets.getInsets(WindowInsets.Type.ime() or WindowInsets.Type.navigationBars()).bottom
                val top = insets.getInsets(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
                v.setPadding(0, top, 0, bottom)
                WindowInsets.CONSUMED
            }
        }

        private fun action(label: String, primary: Boolean, onClick: () -> Unit) = TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 15f
            typeface = if (primary) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            setTextColor(if (primary) accent else ink)
            val h = (12 * d).toInt()
            setPadding(h, (8 * d).toInt(), h, (8 * d).toInt())
            setOnClickListener { onClick() }
        }

        private fun syncDone() {
            val ok = editor.text?.isNotBlank() == true
            done?.isEnabled = ok
            done?.alpha = if (ok) 1f else 0.35f
        }

        @Suppress("DEPRECATION")
        fun show(): Boolean {
            for (type in intArrayOf(WindowManager.LayoutParams.TYPE_PHONE, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)) {
                val lp = WindowManager.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    type,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    fitInsetsTypes = 0
                    softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                        WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                    title = "FP-PortalEditCard"
                }
                try {
                    wm.addView(root, lp)
                    attached = true
                    break
                } catch (t: Throwable) {
                    hookCtx?.log(Log.WARN, "编辑卡片窗口 type=$type 打开失败：$t")
                }
            }
            if (!attached) return false
            enter()
            return true
        }

        private fun enter() {
            root.alpha = 0f
            panel.translationY = 80 * d
            root.animate().alpha(1f).setDuration(ANIM_IN_MS).setInterpolator(EASE).start()
            panel.animate().translationY(0f).setDuration(ANIM_IN_MS).setInterpolator(EASE).start()
            editor.requestFocus()
            editor.post {
                runCatching {
                    context.getSystemService(InputMethodManager::class.java)
                        .showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }

        private fun commit() {
            val text = editor.text?.toString().orEmpty()
            if (text.isBlank()) return
            try {
                val desc = ClipDescription("contentextension", arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN)).apply {
                    extras = PersistableBundle().apply { putBoolean("clipboard", true) }
                }
                context.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData(desc, ClipData.Item(text)))
                runCatching {
                    Toast.makeText(context, hostString(context, "clipboard_already_update", "剪贴板内容已更新"), Toast.LENGTH_SHORT).show()
                }
            } catch (t: Throwable) {
                hookCtx?.log(Log.WARN, "编辑卡片写剪贴板失败", t)
            }
            dismiss(animate = true)
        }

        fun dismiss(animate: Boolean) {
            if (closing) return
            closing = true
            runCatching {
                context.getSystemService(InputMethodManager::class.java)
                    .hideSoftInputFromWindow(editor.windowToken, 0)
            }
            val remove = {
                if (attached) runCatching { wm.removeViewImmediate(root) }
                attached = false
                if (card === this) card = null
            }
            if (!animate || !root.isAttachedToWindow) {
                remove()
                return
            }
            panel.animate().translationY(60 * d).setDuration(ANIM_OUT_MS).setInterpolator(EASE).start()
            root.animate().alpha(0f).setDuration(ANIM_OUT_MS).setInterpolator(EASE)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) = remove()
                }).start()
        }
    }

    private const val SCRIM = 0x66000000
    private const val ANIM_IN_MS = 240L
    private const val ANIM_OUT_MS = 200L
    private val EASE = PathInterpolator(0.25f, 0.1f, 0.25f, 1f)

    private const val DIAG_LIMIT = 10
    private const val DIAG_EVERY = 100
}
