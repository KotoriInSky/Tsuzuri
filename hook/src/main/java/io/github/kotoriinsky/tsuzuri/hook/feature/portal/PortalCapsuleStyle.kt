package io.github.kotoriinsky.tsuzuri.hook.feature.portal

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.text.method.TransformationMethod
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import io.github.kotoriinsky.tsuzuri.core.CapsuleBehavior
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.Keys
import io.github.kotoriinsky.tsuzuri.core.PasscodeIsland
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import io.github.kotoriinsky.tsuzuri.hook.compat.CapsuleCollapseAnimator
import io.github.kotoriinsky.tsuzuri.hook.compat.CapsuleMaterialCompat
import io.github.kotoriinsky.tsuzuri.hook.compat.PortalCapsuleCompat
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.roundToInt

/** 统一收起态材质、入退场、停靠、手势与闲置期限；原生操作和展开内容保留。 */
object PortalCapsuleStyle : Feature(Catalog.require(Catalog.RECOGNITION_LOOK)) {

    override val installId: String get() = "recognition_look:capsule"

    override fun supportsProcess(processName: String, isSystemServer: Boolean) = !isSystemServer && (processName == io.github.kotoriinsky.tsuzuri.core.ScopeTarget.CONTENT_EXTENSION.packageName)

    override fun wanted(prefs: io.github.kotoriinsky.tsuzuri.core.Prefs) = io.github.kotoriinsky.tsuzuri.core.ContentCapabilities.on(prefs, Catalog.RECOGNITION_LOOK, "capsule")
    private val main = Handler(Looper.getMainLooper())
    private val styled = WeakHashMap<ViewGroup, CardState>()
    private val scaffolds = WeakHashMap<View, NodeState>()
    private val sessions = WeakHashMap<Any, Session>()
    @Volatile private var active = false
    private val easing = PathInterpolator(0.2f, 0f, 0f, 1f)
    private data class NodeState(
        val view: WeakReference<View>, val params: ViewGroup.LayoutParams?, val padding: IntArray,
        val background: Drawable?, val outline: ViewOutlineProvider?, val clip: Boolean,
        val minHeight: Int, val elevation: Float, val id: Int, val gravity: Int?, var visibility: Int,
        val textSize: Float?, val colors: android.content.res.ColorStateList?, val font: Typeface?,
        val fontPadding: Boolean?, val maxWidth: Int?,
        val maxLines: Int?, val singleLine: Boolean?, val ellipsize: TextUtils.TruncateAt?,
        val transformation: TransformationMethod?,
        val showDividers: Int?, val baselineAligned: Boolean?,
    )
    private data class CardState(val nodes: List<NodeState>, val observer: WeakReference<ViewTreeObserver>,
        val listener: ViewTreeObserver.OnPreDrawListener, val card: WeakReference<ViewGroup>)
    private class Session(owner: Any, val bridge: PortalCapsuleCompat) {
        val owner = WeakReference(owner)
        val originalWindow = WindowManager.LayoutParams().apply { copyFrom(bridge.params(owner)) }
        var hasResults = false
        var destroyed = false
        var loadingAnimated = false
        var loadingDiameter = 0
        var loadingPop: ValueAnimator? = null
        var loadingPulse: ValueAnimator? = null
        var loadingFadeOut: ValueAnimator? = null
        var insets: PortalCapsuleCompat.InsetsHandle? = null

        /** 窗口根视图能否提供模糊采样；null 表示还没附着、尚未判定。 */
        var material: Boolean? = null

        /** 已被用户滑走的卡，晚到的结果重排时不能再放回来。 */
        val dismissed: MutableSet<View> = Collections.newSetFromMap(WeakHashMap())

        fun clearLoadingAnimators() {
            loadingPop?.let { it.removeAllListeners(); it.cancel() }
            loadingPop = null
            loadingPulse?.let { it.removeAllListeners(); it.cancel() }
            loadingPulse = null
            loadingFadeOut?.let { it.removeAllListeners(); it.cancel() }
            loadingFadeOut = null
        }
    }

    override fun install(ctx: HookContext): InstallReport {
        val bridge = runCatching { PortalCapsuleCompat(ctx.classLoader) }.getOrElse {
            ctx.log(Log.WARN, "传送门胶囊符号降级：${it.message}")
            return InstallReport(0, notes = listOf("传送门小卡符号不兼容"))
        }
        active = true
        var appearance: PortalCapsuleCompat.Appearance? = null
        var configuration: Configuration? = null
        fun style(owner: Any): PortalCapsuleCompat.Appearance {
            val root = bridge.root(owner)
            if (configuration != root.resources.configuration) {
                appearance = bridge.appearance(root.context)
                configuration = Configuration(root.resources.configuration)
            }
            return requireNotNull(appearance)
        }
        /** 胶囊可用的最大宽度；窗口还要在此之外给阴影与横滑留边。 */
        fun contentWidth(root: View, look: PortalCapsuleCompat.Appearance) =
            // 原生传送门窗口较窄；允许主标题使用小爱模板的完整文本宽度。
            minOf(look.maxTextWidth + look.paddingHorizontal * 2 + look.iconSize + look.iconGap,
                root.resources.displayMetrics.widthPixels - look.edge * 2)
        fun anchor(owner: Any, look: PortalCapsuleCompat.Appearance) {
            val root = bridge.root(owner)
            val metrics = root.resources.displayMetrics
            val room = (CapsuleMaterialCompat.SHADOW_ROOM_DP * metrics.density).roundToInt()
            root.getChildAt(0)?.let { outer ->
                scaffolds.getOrPut(outer) { snapshot(outer) }
                // 窗口贴到屏幕右缘并向下多留一段：胶囊位置不变，阴影与横滑不会被窗口边缘切断。
                outer.setPaddingRelative(0, 0, look.edge, room)
                val outerParams = outer.layoutParams as? RelativeLayout.LayoutParams
                if (outerParams != null) outer.layoutParams = RelativeLayout.LayoutParams(outerParams).apply {
                    width = ViewGroup.LayoutParams.MATCH_PARENT
                    height = ViewGroup.LayoutParams.MATCH_PARENT
                    addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                }
            }
            bridge.node(owner, "loading_card")?.let { loading ->
                scaffolds.getOrPut(loading) { snapshot(loading) }
                val loadingParams = loading.layoutParams as? RelativeLayout.LayoutParams
                if (loadingParams != null) loading.layoutParams = RelativeLayout.LayoutParams(loadingParams).apply {
                    addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                    addRule(RelativeLayout.ALIGN_PARENT_END)
                    topMargin = 0
                    bottomMargin = 0
                }
            }
            val params = bridge.params(owner)
            params.gravity = Gravity.BOTTOM or Gravity.END
            params.x = 0
            params.width = minOf(contentWidth(root, look) + look.edge + room, metrics.widthPixels)
            // 选中与复制使用同一固定槽位，避免复制后为小爱让位导致纵向跳动。
            params.y = look.bottom + look.radius * 2 + look.gap - room
            // 避免 WRAP_CONTENT 改高时 Surface 先绘制旧位置、下一帧才完成重排。
            params.height = (metrics.heightPixels - params.y - look.radius * 2)
                .coerceAtLeast(look.radius * 2)
        }
        /** 从下往上的卡片序列，不含已滑走的卡和整组滑空的列表。 */
        fun deckOf(owner: Any): List<View> {
            val dismissed = sessions[owner]?.dismissed.orEmpty()
            if (dismissed.isEmpty()) return bridge.deck(owner)
            return bridge.deck(owner).filterNot { view ->
                view in dismissed || (view is LinearLayout && view.orientation == LinearLayout.VERTICAL &&
                    view.childCount > 0 && (0 until view.childCount).all { view.getChildAt(it) in dismissed })
            }
        }
        fun arrange(owner: Any, look: PortalCapsuleCompat.Appearance) {
            val deck = deckOf(owner)
            val dismissed = sessions[owner]?.dismissed.orEmpty()
            // ABOVE 必须引用有效 ID；动态附加卡的原始 ID 可能是 NO_ID。
            deck.forEach { view ->
                scaffolds.getOrPut(view) { snapshot(view) }
                if (view.id == View.NO_ID) view.id = View.generateViewId()
            }
            deck.forEachIndexed { index, view ->
                scaffolds.getOrPut(view) { snapshot(view) }
                val params = view.layoutParams as? RelativeLayout.LayoutParams ?: return@forEachIndexed
                view.layoutParams = RelativeLayout.LayoutParams(params).apply {
                    width = ViewGroup.LayoutParams.WRAP_CONTENT
                    removeRule(RelativeLayout.BELOW)
                    removeRule(RelativeLayout.ABOVE)
                    removeRule(RelativeLayout.ALIGN_PARENT_TOP)
                    removeRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                    if (index == 0) addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
                    else addRule(RelativeLayout.ABOVE, deck[index - 1].id)
                    addRule(RelativeLayout.ALIGN_PARENT_END)
                    topMargin = 0
                    bottomMargin = if (index == 0) 0 else look.gap
                }
                // 只给纵向推荐列表加卡片间距，横向胶囊里的图标和文字必须保留居中布局。
                if (view is LinearLayout && view.orientation == LinearLayout.VERTICAL) {
                    view.gravity = Gravity.END
                    view.showDividers = LinearLayout.SHOW_DIVIDER_NONE
                    var first = true
                    for (i in 0 until view.childCount) {
                        val child = view.getChildAt(i)
                        if (child in dismissed) continue
                        val isFirst = first
                        first = false
                        scaffolds.getOrPut(child) { snapshot(child) }
                        val childParams = child.layoutParams as? LinearLayout.LayoutParams ?: continue
                        child.layoutParams = LinearLayout.LayoutParams(childParams).apply {
                            gravity = Gravity.END
                            topMargin = if (isFirst) 0 else look.gap
                        }
                    }
                }
            }
        }
        fun collapseTargetsFor(card: ViewGroup): CapsuleCollapseAnimator.Targets? {
            val parts = bridge.parts(card) ?: return null
            if (parts.title == null && parts.description == null && parts.textGroup == null) return null
            val collapsible = buildList {
                if (parts.textGroup != null) {
                    add(parts.textGroup)
                } else {
                    if (parts.title != null) add(parts.title)
                    if (parts.description != null) add(parts.description)
                }
            }
            if (collapsible.isEmpty()) return null
            return CapsuleCollapseAnimator.Targets(
                pill = card,
                anchorIcon = parts.icon,
                collapsibleViews = collapsible,
                zeroStartMarginViews = listOfNotNull(parts.textGroup, parts.title),
            )
        }
        fun startLoadingVisuals(session: Session, card: ViewGroup, icon: View, diameter: Int) {
            if (session.loadingAnimated || !ValueAnimator.areAnimatorsEnabled()) return
            session.loadingAnimated = true
            session.loadingDiameter = diameter
            session.clearLoadingAnimators()

            card.pivotX = diameter.toFloat()
            card.pivotY = diameter * 0.5f
            card.alpha = 0f
            card.scaleX = 0.84f
            card.scaleY = 0.84f
            // 不取消原厂 loadingCard.animate()：原厂靠其 onAnimationEnd 回调 inflate 结果卡片
            val cardRef = WeakReference(card)
            session.loadingPop = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 175L
                interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
                addUpdateListener { va ->
                    val target = cardRef.get() ?: return@addUpdateListener
                    val p = va.animatedValue as Float
                    val s = 0.84f + 0.16f * p
                    target.scaleX = s
                    target.scaleY = s
                    target.alpha = (p * 1.25f).coerceIn(0f, 1f)
                }
                start()
            }
            val iconRef = WeakReference(icon)
            session.loadingPulse = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 850L
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener { va ->
                    val target = iconRef.get() ?: return@addUpdateListener
                    val p = va.animatedValue as Float
                    val s = 0.93f + 0.10f * p
                    target.scaleX = s
                    target.scaleY = s
                    target.alpha = 0.72f + 0.28f * p
                }
                start()
            }
        }
        /** 加载圆标当帧退场，不留淡出。 */
        fun hideLoadingCards(session: Session, loadingCards: List<ViewGroup>) {
            session.clearLoadingAnimators()
            loadingCards.forEach {
                it.visibility = View.GONE
                it.alpha = 1f
                it.scaleX = 1f
                it.scaleY = 1f
            }
        }
        fun fadeOutLoadingCards(session: Session, loadingCards: List<ViewGroup>) {
            session.clearLoadingAnimators()
            if (loadingCards.isEmpty()) return
            if (!ValueAnimator.areAnimatorsEnabled()) {
                hideLoadingCards(session, loadingCards)
                return
            }
            val refs = loadingCards.map { card ->
                val d = card.height.takeIf { it > 0 } ?: session.loadingDiameter.coerceAtLeast(1)
                card.pivotX = d.toFloat()
                card.pivotY = d * 0.5f
                WeakReference(card) to card.alpha
            }
            session.loadingFadeOut = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 70L
                interpolator = easing
                addUpdateListener { va ->
                    val p = va.animatedValue as Float
                    val s = 1f - 0.14f * p
                    for ((ref, startAlpha) in refs) {
                        val c = ref.get() ?: continue
                        c.scaleX = s
                        c.scaleY = s
                        c.alpha = startAlpha * (1f - p)
                    }
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        for ((ref, _) in refs) {
                            val c = ref.get() ?: continue
                            c.visibility = View.GONE
                            c.alpha = 1f
                            c.scaleX = 1f
                            c.scaleY = 1f
                        }
                    }
                })
                start()
            }
        }
        fun present(owner: Any, loading: Boolean): Boolean {
            if (bridge.isFinishing(owner)) return true
            val look = style(owner)
            val root = bridge.root(owner)
            val session = sessions.getOrPut(owner) { Session(owner, bridge) }
            val matching = bridge.smallCards(owner).filter { card ->
                val parts = bridge.parts(card)!!
                if (loading) parts.title == null else bridge.primaryText(card, parts) != null
            }
            if (matching.isEmpty()) return false
            val ready = matching.filter { it !in session.dismissed }
            if (ready.isEmpty()) return true
            if (session.material == null && root.isAttachedToWindow) {
                session.material = CapsuleMaterialCompat.applyHost(root)
            }
            val loadingDiameter = look.iconSize + look.paddingVertical * 2
            var hadLoading = false
            var visibleLoading = emptyList<ViewGroup>()
            // 主胶囊接手原位撑开时，加载圆标等到它的首帧才退场。
            var handedOver = false
            if (!loading) {
                bridge.beginResults(owner)
                visibleLoading = bridge.smallCards(owner).filter {
                    bridge.parts(it)?.title == null && it.visibility == View.VISIBLE
                }
                hadLoading = visibleLoading.isNotEmpty() && !session.hasResults
                if (!hadLoading) {
                    session.clearLoadingAnimators()
                    bridge.smallCards(owner).filter { bridge.parts(it)?.title == null }
                        .forEach { it.visibility = View.GONE }
                }
            }
            anchor(owner, look)
            if (!loading) arrange(owner, look)
            root.alpha = 1f
            root.translationX = 0f
            root.translationY = 0f
            val textWidth = (contentWidth(root, look) - look.paddingHorizontal * 2 - look.iconSize - look.iconGap).coerceAtLeast(look.iconSize)
            val primaryCard = if (loading) null else deckOf(owner).firstOrNull()
            ready.forEachIndexed { index, card ->
                val cardParts = bridge.parts(card)!!
                if (!styled.containsKey(card)) {
                    val material = decorate(card, cardParts, look, textWidth, session.material == true, isLoading = loading)
                    bridge.matchPressScale(card)
                    selectText(card, bridge)
                    ctx.log(Log.INFO, "传送门胶囊样式 styled=1 kind=${card.javaClass.simpleName} material=$material")
                }
                if (loading) {
                    startLoadingVisuals(session, card, cardParts.icon, loadingDiameter)
                } else if (card.visibility != View.VISIBLE) {
                    card.animate().cancel()
                    card.visibility = View.VISIBLE
                    card.translationY = 0f
                    val isPrimary = if (primaryCard != null) card === primaryCard else index == 0
                    if (isPrimary && hadLoading) {
                        // 主结果胶囊从加载圆标原位直接弹簧撑开，消除「加载消失 → 重新滑入」的割裂感
                        card.translationX = 0f
                        card.alpha = 0f
                        handedOver = true
                        val retiring = visibleLoading
                        val cardReference = WeakReference(card)
                        val vto = card.viewTreeObserver
                        val vtoRef = WeakReference(vto)
                        val startDiameter = session.loadingDiameter.takeIf { it > 0 } ?: loadingDiameter
                        vto.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                            override fun onPreDraw(): Boolean {
                                vtoRef.get()?.let { if (it.isAlive) it.removeOnPreDrawListener(this) }
                                val target = cardReference.get()
                                target?.alpha = 1f
                                if (target == null || !active || bridge.isFinishing(owner)) {
                                    hideLoadingCards(session, retiring)
                                    return true
                                }
                                val morphTargets = collapseTargetsFor(target)
                                val morphed = morphTargets != null &&
                                    CapsuleCollapseAnimator.expandFromCircle(morphTargets, startDiameter)
                                ctx.log(Log.INFO, "传送门加载圆标交接 morph=$morphed")
                                if (morphed) {
                                    // 首帧与圆标同位同尺寸同材质，直接换手。再淡出的话，半透明圆标会叠在
                                    // 已撑开的胶囊上，磨砂、光边和描边在中间留下一道弧形分界线。
                                    hideLoadingCards(session, retiring)
                                    // 跳过宽态首帧绘制，直接以正圆标起播弹簧展开
                                    return false
                                }
                                fadeOutLoadingCards(session, retiring)
                                runCatching { bridge.enter(target, look.edge, 0L) }.onFailure {
                                    target.translationX = 0f
                                }
                                return true
                            }
                        })
                    } else {
                        card.alpha = 1f
                        // 其余推荐卡或异步晚到卡：从右侧弹簧滑入；与主卡原地展开形成轻盈错峰
                        card.translationX = root.width.toFloat()
                        val delayMs = if (hadLoading) 55L + (index - 1).coerceAtLeast(0) * 35L else index * 30L
                        val cardReference = WeakReference(card)
                        card.post { cardReference.get()?.let { target ->
                            if (active && !bridge.isFinishing(owner)) {
                                runCatching { bridge.enter(target, look.edge, delayMs) }.onFailure {
                                    target.animate().translationX(0f).setDuration(200L).setInterpolator(easing).start()
                                    ctx.log(Log.WARN, "传送门入场弹簧降级：${it.javaClass.simpleName}")
                                }
                            }
                        } }
                    }
                }
            }
            if (hadLoading && !handedOver) fadeOutLoadingCards(session, visibleLoading)
            bridge.update(owner)
            val rootReference = WeakReference(root)
            val primaryReference = WeakReference(if (loading) ready.first() else deckOf(owner).firstOrNull())
            val observer = root.viewTreeObserver
            val observerReference = WeakReference(observer)
            observer.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    observerReference.get()?.let { if (it.isAlive) it.removeOnPreDrawListener(this) }
                    val primary = primaryReference.get()
                    if (active && rootReference.get()?.isAttachedToWindow == true && primary != null) {
                        val location = IntArray(2)
                        primary.getLocationOnScreen(location)
                        ctx.log(Log.INFO, "传送门胶囊锚点 stage=${if (loading) "loading" else "results"} bottom=${location[1] + primary.height} horizontal=true")
                    }
                    return true
                }
            })
            if (!loading && !session.hasResults) {
                session.hasResults = true
                PortalCapsuleTimer.markResults(owner)
                arm(session, ctx)
                ctx.log(Log.INFO, "传送门胶囊显示 count=${ready.size} anchor=bottom_end timeout=${timeout() / 1000}s")
            }
            return true
        }
        /** 滑走一张：最后一张走完整退场，否则其余卡平滑补位。 */
        fun dismiss(owner: Any, card: ViewGroup) {
            val session = sessions[owner] ?: return
            if (!active || session.destroyed || bridge.isFinishing(owner)) return
            session.dismissed += card
            card.visibility = View.GONE
            val rest = bridge.smallCards(owner).filter {
                it.visibility == View.VISIBLE && bridge.parts(it)?.title != null
            }
            ctx.log(Log.INFO, "传送门胶囊滑动关闭 rest=${rest.size}")
            if (rest.isEmpty()) {
                bridge.hideMethod.invoke(owner, true)
                return
            }
            fun top(view: View) = IntArray(2).also(view::getLocationOnScreen)[1]
            val before = rest.map { WeakReference(it) to top(it) }
            arrange(owner, style(owner))
            val root = bridge.root(owner)
            val observer = root.viewTreeObserver
            observer.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    (if (observer.isAlive) observer else root.viewTreeObserver).removeOnPreDrawListener(this)
                    before.forEach { (reference, old) ->
                        val target = reference.get() ?: return@forEach
                        val offset = old - top(target)
                        if (offset == 0) return@forEach
                        target.translationY += offset
                        target.animate().translationY(0f).setDuration(200L).setInterpolator(easing).start()
                    }
                    return true
                }
            })
            root.requestLayout()
        }
        PortalCapsuleSwipe.attach(object : PortalCapsuleSwipe.Host {
            override fun cards(owner: Any): List<ViewGroup> {
                if (!active || sessions[owner]?.hasResults != true || bridge.isFinishing(owner)) return emptyList()
                return bridge.smallCards(owner).filter { bridge.parts(it)?.title != null }
            }
            override fun edge(owner: Any) = style(owner).edge
            override fun onDragStart(owner: Any, card: ViewGroup) {
                PortalCapsuleTimeout.dropPendingExpand(owner)
                // 入场弹簧还没停就起手时，先停掉它，否则会和手指抢位移。
                bridge.cancelAnimation(card)
                bridge.matchPressScale(card)
            }
            override fun onDismissed(owner: Any, card: ViewGroup) {
                runCatching { dismiss(owner, card) }.onFailure {
                    ctx.log(Log.WARN, "传送门胶囊滑动关闭降级：${it.javaClass.simpleName}")
                }
            }
        })
        bridge.bindingMethods.forEach { (method, device) ->
            track(ctx.module.hook(method).intercept { chain ->
                val card = chain.thisObject as? ViewGroup
                val content = card?.let(bridge::parts)
                val state = card?.let(styled::get)
                // 复用卡片重新绑定前先恢复原生可见性，避免设备名/主标题互相残留。
                if (active && content != null) state?.nodes?.forEach { saved ->
                    saved.view.get()?.takeIf { it === content.title || it === content.description }
                        ?.let { it.visibility = saved.visibility }
                }
                val result = chain.proceed()
                runCatching {
                    if (active && card != null && content != null) {
                        bridge.markBinding(card, device)
                        state?.nodes?.forEach { saved ->
                            saved.view.get()?.takeIf { it === content.title || it === content.description }
                                ?.let { saved.visibility = it.visibility }
                        }
                        if (state != null) selectText(card, bridge)
                    }
                }.onFailure { ctx.log(Log.WARN, "传送门单行内容保留原生：${it.javaClass.simpleName}") }
                result
            })
        }
        track(ctx.module.hook(bridge.initViewMethod).intercept { chain ->
            val result = chain.proceed()
            runCatching {
                if (active) {
                    val owner = chain.thisObject!!
                    val session = sessions.getOrPut(owner) { Session(owner, bridge) }
                    session.insets = bridge.restrictTouches(owner)
                    // 在 addToWindow 之前确定锚点，首帧就位于最终位置。
                    anchor(owner, style(owner))
                }
            }.onFailure { ctx.log(Log.WARN, "传送门初始位置保留原生：${it.javaClass.simpleName}") }
            result
        })
        track(ctx.module.hook(bridge.loadingMethod).intercept { chain ->
            // 原生等待动画的结束回调会 inflate 结果并启动识别/复制分支，必须保留。
            val result = chain.proceed()
            runCatching { if (active) present(chain.thisObject!!, true) }.onFailure {
                ctx.log(Log.WARN, "传送门等待卡样式降级：${it.javaClass.simpleName}")
            }
            result
        })
        bridge.showMethods.forEach { method ->
            track(ctx.module.hook(method).intercept { chain ->
                val handled = active && runCatching { present(chain.thisObject!!, false) }.onFailure {
                    ctx.log(Log.WARN, "传送门胶囊呈现保留原生：${it.javaClass.simpleName} ${it.message}")
                }.getOrDefault(false)
                if (handled) null else chain.proceed()
            })
        }
        track(ctx.module.hook(bridge.hideMethod).intercept { chain ->
            val owner = chain.thisObject!!
            val session = sessions[owner]
            if (!active || session == null) return@intercept chain.proceed()
            PortalCapsuleTimer.cancel(owner)
            if (!bridge.isFinishing(owner)) {
                bridge.beginHide(owner)
                val root = bridge.root(owner)
                val cancelTask = chain.args[0] == true
                root.animate().cancel()
                bridge.smallCards(owner).forEach { runCatching { bridge.cancelAnimation(it) } }
                root.animate().alpha(0f).translationX((root.width + style(owner).edge).toFloat()).setDuration(200L)
                    .setInterpolator(AccelerateDecelerateInterpolator()).withEndAction {
                        // 旧浮窗若已被新一轮识别洗槽销毁，绝不再回调 finish -> cancelTask 误杀新任务
                        if (!session.destroyed) {
                            runCatching { bridge.finish(owner, cancelTask) }
                        }
                    }.start()
            }
            null
        })
        track(ctx.module.hook(bridge.touchMethod).intercept { chain ->
            val owner = chain.thisObject!!
            val session = sessions[owner]
            val event = chain.args[0] as MotionEvent
            if (active && session != null) {
                val swiping = event.actionMasked != MotionEvent.ACTION_OUTSIDE && PortalCapsuleSwipe.onTouch(owner, event)
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> PortalCapsuleTimer.setTouching(owner, true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        PortalCapsuleTimer.setTouching(owner, false)
                        if (session.hasResults) arm(session, ctx)
                    }
                    // 固定停靠，避免原生按旧顶部坐标拖动把底部锚点反向移动。
                    MotionEvent.ACTION_MOVE -> return@intercept swiping || PortalCapsuleTimeout.isPendingExpand(owner)
                }
                if (swiping) return@intercept true
            }
            chain.proceed()
        })
        track(ctx.module.hook(bridge.destroyMethod).intercept { chain ->
            if (bridge.isSplash(chain.thisObject!!)) sessions.remove(chain.thisObject)?.let { session ->
                session.destroyed = true
                session.clearLoadingAnimators()
                runCatching {
                    val root = bridge.root(chain.thisObject!!)
                    root.animate().setListener(null)
                    root.animate().cancel()
                }
                PortalCapsuleTimer.cancel(chain.thisObject!!)
                session.insets?.let { runCatching { bridge.restoreTouches(it) } }
            }
            chain.proceed()
        })
        return InstallReport(installedHooks, notes = listOf("收起组件含动态附加卡，统一材质/单行/动画/手势/右下停靠/复制直达停留时长"))
    }

    private fun timeout(): Long {
        val prefs = HookRegistry.prefs()
        val fallback = PasscodeIsland.timeoutMs(prefs.rawFloatOrNull(Keys.pref(Catalog.PASSCODE_ISLAND, "timeout_seconds")))
        return CapsuleBehavior.effectivePortalTimeoutMs(prefs, fallback)
    }

    private fun arm(session: Session, ctx: HookContext) {
        val owner = session.owner.get() ?: return
        PortalCapsuleTimer.arm(
            owner = owner,
            timeoutMs = timeout(),
            shouldExpire = { current -> active && !session.bridge.isFinishing(current) },
            onExpire = { current ->
                ctx.log(Log.INFO, "传送门胶囊闲置收起 expired=1")
                runCatching { session.bridge.hideMethod.invoke(current, true) }
            },
        )
    }

    private fun copyParams(params: ViewGroup.LayoutParams): ViewGroup.LayoutParams = when (params) {
        is LinearLayout.LayoutParams -> LinearLayout.LayoutParams(params)
        is RelativeLayout.LayoutParams -> RelativeLayout.LayoutParams(params)
        is ViewGroup.MarginLayoutParams -> ViewGroup.MarginLayoutParams(params)
        else -> ViewGroup.LayoutParams(params)
    }
    private fun snapshot(view: View) = NodeState(WeakReference(view), view.layoutParams?.let(::copyParams),
        intArrayOf(view.paddingStart, view.paddingTop, view.paddingEnd, view.paddingBottom), view.background,
        view.outlineProvider, view.clipToOutline, view.minimumHeight, view.elevation, view.id, (view as? LinearLayout)?.gravity,
        view.visibility,
        (view as? TextView)?.textSize, (view as? TextView)?.textColors, (view as? TextView)?.typeface,
        (view as? TextView)?.includeFontPadding, (view as? TextView)?.maxWidth,
        (view as? TextView)?.maxLines, (view as? TextView)?.isSingleLine, (view as? TextView)?.ellipsize,
        (view as? TextView)?.transformationMethod, (view as? LinearLayout)?.showDividers,
        (view as? LinearLayout)?.isBaselineAligned)
    private fun decorate(
        card: ViewGroup,
        parts: PortalCapsuleCompat.Parts,
        look: PortalCapsuleCompat.Appearance,
        textWidth: Int,
        hostReady: Boolean,
        isLoading: Boolean = false,
    ): Boolean {
        val nodes = listOfNotNull(card, parts.icon, parts.textGroup, parts.title, parts.description).distinct().map(::snapshot)
        val material = hostReady && CapsuleMaterialCompat.applyPill(card)
        // 磨砂态必须没有背景图，否则会把模糊盖住；不支持时退回小爱同款的纯色底。
        val background = if (material) null
            else look.background.constantState?.newDrawable(card.resources)?.mutate() ?: look.background.mutate()
        CapsuleMaterialCompat.applyShadow(card)
        val reference = WeakReference(card)
        val listener = ViewTreeObserver.OnPreDrawListener {
            reference.get()?.let { if (active && it.background !== background) it.background = background }
            true
        }
        styled[card] = CardState(nodes, WeakReference(card.viewTreeObserver), listener, reference)
        card.background = background
        card.outlineProvider = if (material) CapsuleMaterialCompat.outline(look.radius) else ViewOutlineProvider.BACKGROUND
        // 原生卡自带 5dp 高度，叠在统一阴影上会比小爱胶囊更重；离场或卸载时由快照还原。
        card.elevation = 0f
        card.clipToOutline = true
        if (isLoading) {
            // 加载卡对齐为与退让圆标同尺寸的贴边正圆标，后续原地弹簧撑开成完整胶囊
            val diameter = look.iconSize + look.paddingVertical * 2
            CapsuleCollapseAnimator.applyEdgeHint(card, 1f)
            (card as? LinearLayout)?.let { row ->
                row.gravity = Gravity.CENTER
                row.isBaselineAligned = false
            }
            card.setPaddingRelative(0, 0, 0, 0)
            card.minimumHeight = 0
            card.layoutParams = copyParams(card.layoutParams).apply {
                width = diameter
                height = diameter
            }
            parts.icon.layoutParams = copyParams(parts.icon.layoutParams).apply {
                width = look.iconSize
                height = look.iconSize
                if (this is ViewGroup.MarginLayoutParams) {
                    marginStart = 0
                    marginEnd = 0
                }
            }
            card.viewTreeObserver.addOnPreDrawListener(listener)
            return material
        }
        CapsuleCollapseAnimator.applyEdgeHint(card, 0f)
        (card as? LinearLayout)?.let { row ->
            row.gravity = Gravity.CENTER_VERTICAL
            // 图标与文字按中心对齐，避免旧文字基线参与单行高度测量。
            row.isBaselineAligned = false
        }
        card.setPaddingRelative(look.paddingHorizontal, look.paddingVertical, look.paddingHorizontal, look.paddingVertical)
        card.minimumHeight = 0
        card.layoutParams = copyParams(card.layoutParams).apply { width = ViewGroup.LayoutParams.WRAP_CONTENT; height = ViewGroup.LayoutParams.WRAP_CONTENT }
        parts.icon.layoutParams = copyParams(parts.icon.layoutParams).apply {
            width = look.iconSize; height = look.iconSize
            if (this is LinearLayout.LayoutParams) marginEnd = look.iconGap
        }
        parts.textGroup?.let { group -> group.layoutParams = copyParams(group.layoutParams).apply {
            if (this is ViewGroup.MarginLayoutParams) marginStart = look.iconGap
        } }
        fun text(view: TextView?) { view ?: return
            view.layoutParams = copyParams(view.layoutParams).apply {
                height = ViewGroup.LayoutParams.WRAP_CONTENT
                if (this is LinearLayout.LayoutParams) { weight = 0f; marginStart = 0 }
            }
            view.setTextSize(TypedValue.COMPLEX_UNIT_PX, look.textSize)
            view.setTextColor(look.textColor)
            view.typeface = look.font
            view.includeFontPadding = look.fontPadding
            view.maxWidth = minOf(look.maxTextWidth, textWidth)
            view.setSingleLine(true)
            view.maxLines = 1
            view.ellipsize = TextUtils.TruncateAt.END
        }
        text(parts.title)
        text(parts.description)
        card.viewTreeObserver.addOnPreDrawListener(listener)
        return material
    }

    private fun selectText(card: ViewGroup, bridge: PortalCapsuleCompat) {
        val parts = bridge.parts(card) ?: return
        val primary = bridge.primaryText(card, parts) ?: return
        listOfNotNull(parts.title, parts.description).forEach { text ->
            text.visibility = if (text === primary) View.VISIBLE else View.GONE
        }
    }

    override fun uninstall() {
        active = false
        PortalCapsuleSwipe.detach()
        val previousSessions = sessions.values.toList()
        previousSessions.forEach {
            it.destroyed = true
            it.owner.get()?.let(PortalCapsuleTimer::cancel)
        }
        sessions.clear()
        val previous = styled.values.toList()
        styled.clear()
        val previousScaffolds = scaffolds.values.toList()
        scaffolds.clear()
        super.uninstall()
        main.post {
            previousSessions.forEach { it.clearLoadingAnimators() }
            previous.forEach { state ->
            state.observer.get()?.let { if (it.isAlive) it.removeOnPreDrawListener(state.listener) }
            state.card.get()?.let(CapsuleMaterialCompat::clearPill)
            }
            previousSessions.forEach { session ->
                if (session.material == true) session.owner.get()?.let { owner ->
                    runCatching { CapsuleMaterialCompat.clearHost(session.bridge.root(owner)) }
                }
            }
            runCatching { CapsuleCollapseAnimator.restoreAllImmediate() }
            // 卡片与容器可能重叠，先恢复卡片，再还原更早记录的布局规则。
            (previous.flatMap { it.nodes } + previousScaffolds).forEach { saved -> saved.view.get()?.let { view ->
                view.animate().cancel()
                view.alpha = 1f; view.translationX = 0f
                saved.params?.let { view.layoutParams = it }
                view.setPaddingRelative(saved.padding[0], saved.padding[1], saved.padding[2], saved.padding[3])
                view.background = saved.background; view.outlineProvider = saved.outline; view.clipToOutline = saved.clip
                view.minimumHeight = saved.minHeight; view.elevation = saved.elevation
                view.id = saved.id
                if (view is LinearLayout) {
                    saved.gravity?.let { view.gravity = it }
                    saved.showDividers?.let { view.showDividers = it }
                    saved.baselineAligned?.let { view.isBaselineAligned = it }
                }
                if (view is TextView) {
                    view.visibility = saved.visibility
                    saved.textSize?.let { view.setTextSize(TypedValue.COMPLEX_UNIT_PX, it) }
                    saved.colors?.let(view::setTextColor); view.typeface = saved.font
                    saved.fontPadding?.let { view.includeFontPadding = it }; saved.maxWidth?.let { view.maxWidth = it }
                    saved.singleLine?.let(view::setSingleLine)
                    saved.maxLines?.takeIf { it >= 0 }?.let { view.maxLines = it }
                    view.ellipsize = saved.ellipsize
                    view.transformationMethod = saved.transformation
                }
            } }
            previousSessions.forEach { session -> session.owner.get()?.let { owner -> runCatching {
                session.insets?.let(session.bridge::restoreTouches)
                session.bridge.smallCards(owner).forEach(session.bridge::cancelAnimation)
                session.bridge.params(owner).copyFrom(session.originalWindow)
                session.bridge.update(owner)
            } } }
        }
    }
}
