package io.github.kotoriinsky.tsuzuri.core

/**
 * Android 16/17 官方 Live Updates（`PromotedOngoing` + `Notification.ProgressStyle` +
 * `shortCriticalText`）到 HyperOS 4 超级岛（`param_v2`）的纯映射契约。
 *
 * 设计原则：
 *  1. 绝不抢占已自带 `miui.focus.param` 的国内原生超级岛通知；
 *  2. 忽略 SystemUI / 本模块自身发出的通知，避免循环自激；
 *  3. 有确定进度（`progressMax > 0`）时产出 `0..100` 百分比用于官方进度模板，
 *     无确定进度时退回图文模板；
 *  4. 胶囊短文本优先采用 Google 标准 `shortCriticalText`，严格控长防止撑爆大岛。
 */
object LiveUpdatesBridge {

    const val KEY = "live_updates_island"

    /** Android 16/17 `Notification.FLAG_PROMOTED_ONGOING`（本机 NotificationManagerService:8193 实证 = 262144 = 0x40000）。 */
    const val FLAG_PROMOTED_ONGOING = 0x40000

    /** `Notification.FLAG_GROUP_SUMMARY`（0x200）：分组汇总通知不是实况活动。 */
    const val FLAG_GROUP_SUMMARY = 0x200

    /** Android 16+ `Notification.EXTRA_REQUEST_PROMOTED_ONGOING`。 */
    const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"

    /** Android 16+ `Notification.EXTRA_SHORT_CRITICAL_TEXT`（实况胶囊短文本）。 */
    const val EXTRA_SHORT_CRITICAL_TEXT = "android.shortCriticalText"

    /** 标准通知模板键与 `ProgressStyle` 类名。 */
    const val EXTRA_TEMPLATE = "android.template"
    const val TEMPLATE_PROGRESS_STYLE = "android.app.Notification\$ProgressStyle"

    /** `ProgressStyle` / 进度条相关 extra 键。 */
    const val EXTRA_PROGRESS = "android.progress"
    const val EXTRA_PROGRESS_MAX = "android.progressMax"
    const val EXTRA_PROGRESS_INDETERMINATE = "android.progressIndeterminate"
    const val EXTRA_PROGRESS_SEGMENTS = "android.progressSegments"
    const val EXTRA_PROGRESS_TRACKER_ICON = "android.progressTrackerIcon"

    /** 小米原生焦点通知键：已携带则直接放行，不重复上岛。 */
    const val EXTRA_MIUI_FOCUS_PARAM = "miui.focus.param"

    private const val MAX_CAPSULE_CHARS = 10
    private const val MAX_TITLE_CHARS = 36
    private const val MAX_CONTENT_CHARS = 64

    private val IGNORED_PACKAGES = setOf(
        "com.android.systemui",
        "io.github.kotoriinsky.tsuzuri",
    )

    data class SourceNotification(
        val key: String,
        val packageName: String,
        val appLabel: String,
        val flags: Int,
        val isOngoing: Boolean,
        val hasMiuiFocus: Boolean,
        val requestPromotedOngoing: Boolean,
        val template: String?,
        val shortCriticalText: String?,
        val title: String?,
        val text: String?,
        val subText: String?,
        val progress: Int = -1,
        val progressMax: Int = 0,
        val progressIndeterminate: Boolean = false,
        val color: Int = 0,
    )

    data class IslandSpec(
        val sourceKey: String,
        val sourcePackage: String,
        /** 大岛右侧短文本（如 `5 min`、`2 stops`、`65%`）。 */
        val capsuleText: String,
        /** 展开态主标题。 */
        val title: String,
        /** 展开态副标题。 */
        val content: String,
        /** 规范化后的 0..100 进度百分比；无确定进度时为 null。 */
        val progressPercent: Int?,
        /** 强调色（ARGB，0 表示走默认主题色）。 */
        val accentColor: Int,
    )

    fun isPromotedOrProgress(src: SourceNotification): Boolean {
        // Android 16/17 官方 Live Updates 规范要求必须是 ongoing 常驻通知，且不能是分组汇总通知
        if (!src.isOngoing) return false
        if ((src.flags and FLAG_GROUP_SUMMARY) != 0) return false
        if ((src.flags and FLAG_PROMOTED_ONGOING) != 0) return true
        if (src.requestPromotedOngoing) return true
        if (src.template == TEMPLATE_PROGRESS_STYLE) return true
        if (!src.shortCriticalText.isNullOrBlank()) return true
        return false
    }

    fun shouldBridge(src: SourceNotification): Boolean {
        if (src.key.isBlank() || src.packageName.isBlank()) return false
        if (src.packageName in IGNORED_PACKAGES) return false
        if (src.hasMiuiFocus) return false
        return isPromotedOrProgress(src)
    }

    fun mapToIsland(src: SourceNotification): IslandSpec? {
        if (!shouldBridge(src)) return null
        val percent = if (!src.progressIndeterminate && src.progressMax > 0 && src.progress >= 0) {
            ((src.progress.toLong() * 100L) / src.progressMax.toLong()).toInt().coerceIn(0, 100)
        } else {
            null
        }
        val cleanTitle = src.title?.trim()?.takeIf { it.isNotEmpty() }
            ?: src.appLabel.trim().takeIf { it.isNotEmpty() }
            ?: src.packageName
        val cleanContent = src.text?.trim()?.takeIf { it.isNotEmpty() }
            ?: src.subText?.trim()?.takeIf { it.isNotEmpty() }
            ?: src.shortCriticalText?.trim()?.takeIf { it.isNotEmpty() }
            ?: ""

        val rawCapsule = src.shortCriticalText?.trim()?.takeIf { it.isNotEmpty() }
            ?: percent?.let { "$it%" }
            ?: cleanTitle
        val capsuleText = truncate(rawCapsule, MAX_CAPSULE_CHARS)

        return IslandSpec(
            sourceKey = src.key,
            sourcePackage = src.packageName,
            capsuleText = capsuleText,
            title = truncate(cleanTitle, MAX_TITLE_CHARS),
            content = truncate(cleanContent, MAX_CONTENT_CHARS),
            progressPercent = percent,
            accentColor = src.color,
        )
    }

    private fun truncate(s: String, maxChars: Int): String {
        if (s.length <= maxChars) return s
        return s.substring(0, (maxChars - 1).coerceAtLeast(1)) + "…"
    }
}
