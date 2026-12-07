package io.github.kotoriinsky.tsuzuri.hook.feature.island

import android.animation.ValueAnimator
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.TextView

/**
 * 超级岛胶囊态文字「限宽 + 无缝循环滚动」，地铁岛与取码岛共用（原在 TransitIslandFeature 里，2026-12-07 抽出）。
 *
 * 为什么不用系统 MARQUEE：超级岛窗口是 FLAG_NOT_FOCUSABLE，`hasWindowFocus()==false`，
 * TextView.MARQUEE 永远不启动（2026-12-07 取码岛实测：开了 MARQUEE + selected 仍不滚）。
 * 这里改为双份文本拼接 + ValueAnimator 驱动 scrollTo，只作用于胶囊态的 TimerTextEffectView，
 * 按文字匹配（含系统截断后的前缀）认出要处理的那一个。
 */
internal class IslandCapsuleMarquee(
    private val tag: String,
    private val log: (Int, String) -> Unit,
) {

    private companion object {
        const val CAPSULE_TEXT_SIZE_SP = 14f
        const val MARQUEE_GAP = "     "
    }

    private val main = Handler(Looper.getMainLooper())

    private data class MarqueeState(
        val fullText: String,
        val targetSizePx: Float,
        val animator: ValueAnimator?,
    )

    /**
     * 大岛弹出后与缩回胶囊后分几次巡检：胶囊左 / 右文字超过限宽就无缝循环滚动。
     * [enforceSize] = 是否把字号钉在 14sp（地铁岛要，取码岛保留系统字号）。
     */
    fun schedule(
        host: Context,
        leftText: String,
        rightText: String,
        leftMaxDp: Float = 56f,
        rightMaxDp: Float = 64f,
        enforceSize: Boolean = true,
    ) {
        val density = host.resources.displayMetrics.density
        val leftMaxPx = (leftMaxDp * density).toInt()
        val rightMaxPx = (rightMaxDp * density).toInt()
        val fadePx = (8f * density).toInt()
        val delays = longArrayOf(200L, 800L, 2500L, 4500L)
        for (delay in delays) {
            main.postDelayed({
                applyIslandMarquee(leftText, rightText, leftMaxPx, rightMaxPx, fadePx, enforceSize)
            }, delay)
        }
    }

    private fun applyIslandMarquee(
        leftText: String,
        rightText: String,
        leftMaxPx: Int,
        rightMaxPx: Int,
        fadePx: Int,
        enforceSize: Boolean,
    ) {
        val islandRoots = getDynamicIslandRoots()
        var matched = 0
        for (root in islandRoots) {
            walkTextViews(root) { tv ->
                // 只作用于小米胶囊态专用的 TimerTextEffectView，绝不压缩展开态大岛标题
                if (!tv.javaClass.name.contains("TimerTextEffectView")) return@walkTextViews
                val raw = tv.text?.toString()?.trim().orEmpty()
                if (raw.isEmpty()) return@walkTextViews
                val cleanRaw = raw.trimEnd('…', '.')
                val prevState = tv.tag as? MarqueeState
                val (fullText, limitPx) = when {
                    leftText.isNotEmpty() && matchesCapsuleText(raw, cleanRaw, prevState?.fullText, leftText) ->
                        leftText to leftMaxPx
                    rightText.isNotEmpty() && matchesCapsuleText(raw, cleanRaw, prevState?.fullText, rightText) ->
                        rightText to rightMaxPx
                    else -> return@walkTextViews
                }

                val beforePx = tv.textSize
                val beforeGravity = tv.gravity
                val beforeFilters = tv.filters?.size ?: 0
                val targetPx = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP,
                    CAPSULE_TEXT_SIZE_SP,
                    tv.resources.displayMetrics,
                )
                // 系统官方模板的展开态大标题（~55px）也复用 TimerTextEffectView，高于胶囊字号 1.15 倍的一律跳过不压字号
                if (tv.textSize > targetPx * 1.15f) return@walkTextViews
                if (enforceSize) enforceCapsuleFontSize(tv, targetPx)

                val singlePx = tv.paint.measureText(fullText)
                if (singlePx > limitPx) {
                    val loopText = "$fullText$MARQUEE_GAP$fullText"
                    val cyclePx = tv.paint.measureText("$fullText$MARQUEE_GAP").toInt().coerceAtLeast(1)
                    // 先清字数限制与右对齐，再开启单行水平滚动并写入双份循环文本，避免被截断或右对齐偏移
                    if (tv.filters.isNotEmpty()) tv.filters = emptyArray()
                    tv.maxWidth = limitPx
                    tv.maxEms = Int.MAX_VALUE
                    tv.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    tv.isSingleLine = true
                    tv.setHorizontallyScrolling(true)
                    tv.ellipsize = null
                    tv.isHorizontalFadingEdgeEnabled = true
                    tv.setFadingEdgeLength(fadePx)
                    if (tv.text?.toString() != loopText || tv.text !is String) {
                        tv.text = loopText
                    }
                    tv.requestLayout()
                    startSeamlessLoopScroll(tv, fullText, cyclePx, targetPx.takeIf { enforceSize })
                    matched++
                    log(
                        Log.INFO,
                        "$tag: 胶囊循环滚动 text=$fullText beforePx=${beforePx.toInt()} targetPx=${targetPx.toInt()} beforeGrav=$beforeGravity filters=$beforeFilters actualLen=${tv.text?.length}/${loopText.length} singlePx=${singlePx.toInt()} limitPx=$limitPx cyclePx=$cyclePx",
                    )
                } else {
                    prevState?.animator?.cancel()
                    if (tv.scrollX != 0) tv.scrollTo(0, 0)
                    if (tv.text?.toString() != fullText || tv.text !is String) {
                        tv.text = fullText
                    }
                    tv.tag = MarqueeState(fullText, targetPx, null)
                }
            }
        }
        if (matched > 0) {
            log(Log.INFO, "$tag: 已启用胶囊循环滚动 matched=$matched left=$leftText right=$rightText")
        }
    }

    private fun matchesCapsuleText(
        raw: String,
        cleanRaw: String,
        prevFullText: String?,
        target: String,
    ): Boolean =
        raw == target ||
            prevFullText == target ||
            raw.startsWith("$target$MARQUEE_GAP") ||
            (cleanRaw.length >= 2 && target.startsWith(cleanRaw))

    private fun enforceCapsuleFontSize(tv: TextView, targetPx: Float) {
        runCatching { tv.setAutoSizeTextTypeWithDefaults(TextView.AUTO_SIZE_TEXT_TYPE_NONE) }
        if (kotlin.math.abs(tv.textSize - targetPx) > 0.5f) {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, targetPx)
        }
        if (tv.textScaleX != 1f) tv.textScaleX = 1f
        if (tv.scaleX != 1f) tv.scaleX = 1f
        if (tv.scaleY != 1f) tv.scaleY = 1f
    }

    /**
     * 超级岛窗口为 FLAG_NOT_FOCUSABLE，系统 TextView.MARQUEE 因 hasWindowFocus()==false 不会启动。
     * 改用「双份拼接 + ValueAnimator(RESTART) 驱动 scrollTo」实现不依赖窗口焦点的单向无缝循环滚动，
     * 每帧同时守护 14sp 字号不被系统缩回小号，视图脱离时自动停止。
     */
    private fun startSeamlessLoopScroll(
        tv: TextView,
        fullText: String,
        cyclePx: Int,
        targetPx: Float?,
    ) {
        if (cyclePx <= 4) return
        val existing = tv.tag as? MarqueeState
        if (existing != null && existing.fullText == fullText && existing.animator?.isRunning == true) {
            targetPx?.let { enforceCapsuleFontSize(tv, it) }
            return
        }
        existing?.animator?.cancel()
        tv.scrollTo(0, 0)

        val pxPerSec = 32f * tv.resources.displayMetrics.density
        val moveMs = ((cyclePx / pxPerSec) * 1000f).toLong().coerceIn(1800L, 9000L)
        val anim = ValueAnimator.ofInt(0, cyclePx).apply {
            duration = moveMs
            startDelay = 800L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            interpolator = LinearInterpolator()
            addUpdateListener { a ->
                if (!tv.isAttachedToWindow) {
                    a.cancel()
                    tv.scrollTo(0, 0)
                    return@addUpdateListener
                }
                targetPx?.let { enforceCapsuleFontSize(tv, it) }
                tv.scrollTo(a.animatedValue as Int, 0)
            }
        }
        tv.tag = MarqueeState(fullText, targetPx ?: tv.textSize, anim)
        anim.start()
    }

    private fun getDynamicIslandRoots(): List<View> = runCatching {
        val wmgCls = Class.forName("android.view.WindowManagerGlobal")
        val instance = wmgCls.getMethod("getInstance").invoke(null)
        val views = wmgCls.getDeclaredField("mViews").apply { isAccessible = true }.get(instance) as? List<*>
            ?: return emptyList()
        val params = wmgCls.getDeclaredField("mParams").apply { isAccessible = true }.get(instance) as? List<*>
            ?: return emptyList()
        buildList {
            for (i in views.indices) {
                val root = views[i] as? View ?: continue
                val lp = params.getOrNull(i) as? android.view.WindowManager.LayoutParams ?: continue
                val title = lp.title?.toString().orEmpty()
                if (title.contains("DynamicIsland", ignoreCase = true) ||
                    title.contains("Island", ignoreCase = true)
                ) {
                    add(root)
                }
            }
        }
    }.getOrDefault(emptyList())

    private fun walkTextViews(view: View, onTextView: (TextView) -> Unit) {
        if (view is TextView) {
            onTextView(view)
            return
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                walkTextViews(view.getChildAt(i), onTextView)
            }
        }
    }
}
