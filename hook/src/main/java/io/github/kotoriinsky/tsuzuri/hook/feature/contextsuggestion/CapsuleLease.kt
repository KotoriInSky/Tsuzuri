package io.github.kotoriinsky.tsuzuri.hook.feature.contextsuggestion

import android.os.Handler
import android.os.SystemClock
import io.github.kotoriinsky.tsuzuri.hook.compat.ContextCapsuleCompat

private const val RECHECK_MS = 2_000L
private const val MAX_LEASE_MS = 10 * 60_000L

/**
 * 胶囊真正消失后再执行 [onGone]。
 *
 * 点图标重新展开会重置原生停留计时，按首次出现的时间固定清理，会让还在屏上的胶囊点了没反应。
 * 读不到胶囊仓库时退回固定时间；[MAX_LEASE_MS] 只防仓库残留导致一直轮询。
 */
internal fun Handler.whenCapsuleGone(
    compat: ContextCapsuleCompat,
    id: String,
    timeoutMs: Long,
    onGone: () -> Unit,
) {
    val handler = this
    val deadline = SystemClock.uptimeMillis() + MAX_LEASE_MS
    handler.postDelayed(object : Runnable {
        override fun run() {
            val alive = runCatching { compat.isAlive(id) }.getOrDefault(false)
            if (alive && SystemClock.uptimeMillis() < deadline) handler.postDelayed(this, RECHECK_MS) else onGone()
        }
    }, maxOf(timeoutMs + 2_000L, 12_000L))
}
