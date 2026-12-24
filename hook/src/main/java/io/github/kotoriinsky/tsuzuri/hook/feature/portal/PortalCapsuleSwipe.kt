package io.github.kotoriinsky.tsuzuri.hook.feature.portal

import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import io.github.kotoriinsky.tsuzuri.core.CapsuleSwipeMotion
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * 传送门单张胶囊的横滑关闭，手感对齐小爱建议胶囊。
 *
 * [PortalCapsuleStyle] 与 [PortalCapsuleTimeout] 都接管了同一个触摸入口，先后不固定，且后者会吞掉
 * 图标态的按下事件；两边都把事件送进来，按「时刻 + 动作」去重，谁先收到都一样。只在主线程使用。
 */
internal object PortalCapsuleSwipe {
    /** 全部按 owner 传参，不持有浮窗，避免单例拖住已关闭的窗口。 */
    interface Host {
        fun cards(owner: Any): List<ViewGroup>
        fun edge(owner: Any): Int
        fun onDragStart(owner: Any, card: ViewGroup)
        fun onDismissed(owner: Any, card: ViewGroup)
    }

    private class State {
        var card: WeakReference<ViewGroup>? = null
        var downX = 0f
        var dragging = false
        var lastTime = -1L
        var lastAction = -1
        var lastResult = false
    }

    private val states = WeakHashMap<Any, State>()
    private var host: Host? = null

    fun attach(host: Host) {
        this.host = host
    }

    fun detach() {
        host = null
        states.clear()
    }

    /** @return true 表示正在滑动，这个事件不该再交给卡片。 */
    fun onTouch(owner: Any, event: MotionEvent): Boolean {
        val host = host ?: return false
        val state = states.getOrPut(owner) { State() }
        val action = event.actionMasked
        if (state.lastTime == event.eventTime && state.lastAction == action) return state.lastResult
        val result = runCatching { handle(host, owner, state, action, event) }.getOrDefault(false)
        state.lastTime = event.eventTime
        state.lastAction = action
        state.lastResult = result
        return result
    }

    private fun handle(host: Host, owner: Any, state: State, action: Int, event: MotionEvent): Boolean {
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                state.dragging = false
                state.downX = event.rawX
                state.card = host.cards(owner).lastOrNull { hit(it, event) }?.let(::WeakReference)
            }
            MotionEvent.ACTION_MOVE -> {
                val card = state.card?.get() ?: return false
                val dx = event.rawX - state.downX
                if (!state.dragging) {
                    if (!CapsuleSwipeMotion.isDrag(dx)) return false
                    state.dragging = true
                    host.onDragStart(owner, card)
                    // 让卡片放弃这次点击，否则松手会同时触发原操作。
                    MotionEvent.obtain(event).let { cancel ->
                        cancel.action = MotionEvent.ACTION_CANCEL
                        card.dispatchTouchEvent(cancel)
                        cancel.recycle()
                    }
                    card.animate().cancel()
                    card.animate().scaleX(1f).scaleY(1f).setDuration(CapsuleSwipeMotion.EXIT_MS).start()
                }
                card.translationX = CapsuleSwipeMotion.offset(dx, card.width)
                card.alpha = CapsuleSwipeMotion.alpha(dx, card.width)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val card = state.card?.get()
                val dragging = state.dragging
                state.card = null
                state.dragging = false
                if (!dragging || card == null) return dragging
                val dx = event.rawX - state.downX
                if (action == MotionEvent.ACTION_UP && CapsuleSwipeMotion.shouldDismiss(dx, card.width)) {
                    val ownerRef = WeakReference(owner)
                    card.animate().translationX(CapsuleSwipeMotion.exitOffset(dx, card.width, host.edge(owner))).alpha(0f)
                        .setDuration(CapsuleSwipeMotion.EXIT_MS)
                        .withEndAction { ownerRef.get()?.let { host.onDismissed(it, card) } }.start()
                } else {
                    card.animate().translationX(0f).alpha(1f).scaleX(1f).scaleY(1f)
                        .setDuration(CapsuleSwipeMotion.REBOUND_MS).start()
                }
                return true
            }
        }
        return false
    }

    private fun hit(card: ViewGroup, event: MotionEvent): Boolean {
        if (card.visibility != View.VISIBLE) return false
        val location = IntArray(2)
        card.getLocationOnScreen(location)
        return event.rawX >= location[0] && event.rawX <= location[0] + card.width &&
            event.rawY >= location[1] && event.rawY <= location[1] + card.height
    }
}
