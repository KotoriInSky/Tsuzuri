package io.github.kotoriinsky.tsuzuri.hook.feature.portal

import android.os.Handler
import android.os.Looper
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * 传送门 `TaplusSplashFloatView` 共享闲置超时计时器。
 *
 * `PortalCapsuleStyle`（单行样式）与 `PortalCapsuleTimeout`（统一超时退出）都可能在同一进程中同时启用；
 * 通过共享表保证同一个浮窗实例永远只挂载一份倒计时，不重复隐藏、不互相覆盖出错。
 */
internal object PortalCapsuleTimer {
    private val main = Handler(Looper.getMainLooper())
    private val entries = WeakHashMap<Any, Entry>()

    private class Entry(owner: Any) {
        val owner = WeakReference(owner)
        var touching = false
        var hasResults = false
        var runnable: Runnable? = null
    }

    fun markResults(owner: Any) {
        entries.getOrPut(owner) { Entry(owner) }.hasResults = true
    }

    fun hasResults(owner: Any): Boolean = entries[owner]?.hasResults == true

    fun setTouching(owner: Any, touching: Boolean) {
        val entry = entries.getOrPut(owner) { Entry(owner) }
        entry.touching = touching
        if (touching) {
            entry.runnable?.let(main::removeCallbacks)
            entry.runnable = null
        }
    }

    fun arm(
        owner: Any,
        timeoutMs: Long,
        shouldExpire: (Any) -> Boolean,
        onExpire: (Any) -> Unit,
    ) {
        val entry = entries.getOrPut(owner) { Entry(owner) }
        entry.runnable?.let(main::removeCallbacks)
        val task = Runnable {
            val current = entry.owner.get() ?: return@Runnable
            if (entry.touching || !shouldExpire(current)) return@Runnable
            onExpire(current)
        }
        entry.runnable = task
        main.postDelayed(task, timeoutMs)
    }

    fun cancel(owner: Any) {
        entries.remove(owner)?.runnable?.let(main::removeCallbacks)
    }

    fun clearAll() {
        entries.values.forEach { it.runnable?.let(main::removeCallbacks) }
        entries.clear()
    }
}
