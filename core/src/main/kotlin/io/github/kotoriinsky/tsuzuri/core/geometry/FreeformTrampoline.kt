package io.github.kotoriinsky.tsuzuri.core.geometry

/**
 * 「小窗跳板」判定里的纯计算（零 Android 依赖），供 system_server 侧
 * `FreeformTrampolinePlacement` 使用。
 *
 * 规则：来源小窗**刚开**（[YOUNG_MS] 内）时，从它里面起的同包新 Task 沿用来源小窗的位置，
 * 不让 MIUI 为了避开跳板窗把新窗错开。
 *
 * ## 「开窗时刻」为什么取任务最底下的 Activity（含已 finish 的）
 *
 * 2026-12-07 真机：微信在后台时，拼多多调起微信支付 →
 * `WXPayEntryActivity` 在我们摆好的小窗里出现，**先 finish 自己**（52.767）、
 * 再起 `OrderHandlerUI`（52.793）进微信已有的后台 Task。
 * 原来用 `Task.getRootActivity()` 取开窗时刻，它只看**未 finish** 的 Activity，
 * 这时返回 null → 规则静默放弃 → 付款页落在 MIUI 错开后的 (347, 289)。
 *
 * `getBottomMostActivity()` 包含正在 finish 的 Activity，正好是开窗的那一个。
 */
object FreeformTrampoline {

    /** 来源小窗「刚开」的上限。真机跳板链在 0.1~0.2 秒内完成，3 秒留足余量。 */
    const val YOUNG_MS = 3_000L

    /**
     * 来源小窗的开窗时刻（`ActivityRecord.createTime`，毫秒）。
     * 优先 [bottomMostCreatedMs]（任务最底下的 Activity，含已 finish 的），拿不到再用 [rootCreatedMs]。
     * 非正值视为「没读到」。
     */
    fun openedAtMs(bottomMostCreatedMs: Long?, rootCreatedMs: Long?): Long? =
        bottomMostCreatedMs?.takeIf { it > 0 } ?: rootCreatedMs?.takeIf { it > 0 }

    /** 开窗时刻距今在 `[0, youngMs]` 内。未知或在未来（时钟回拨）都不算。 */
    fun isYoung(openedAtMs: Long?, nowMs: Long, youngMs: Long = YOUNG_MS): Boolean {
        if (openedAtMs == null) return false
        return nowMs - openedAtMs in 0..youngMs
    }
}
