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

    /** `ProgressStyle` / 进度条与计时器相关 extra 键。 */
    const val EXTRA_PROGRESS = "android.progress"
    const val EXTRA_PROGRESS_MAX = "android.progressMax"
    const val EXTRA_PROGRESS_INDETERMINATE = "android.progressIndeterminate"
    const val EXTRA_PROGRESS_SEGMENTS = "android.progressSegments"
    const val EXTRA_PROGRESS_POINTS = "android.progressPoints"
    const val EXTRA_PROGRESS_TRACKER_ICON = "android.progressTrackerIcon"
    const val EXTRA_USES_CHRONOMETER = "android.showChronometer"
    const val EXTRA_CHRONOMETER_COUNT_DOWN = "android.chronometerCountDown"

    /** 小米超级岛 `timerInfo.timerType`：-1 倒计时，1 正计时（本机 IslandSameWidthDigitViewHolder 实证）。 */
    const val TIMER_COUNT_DOWN = -1
    const val TIMER_COUNT_UP = 1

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
        val progressPointCount: Int = 0,
        val usesChronometer: Boolean = false,
        val chronometerCountDown: Boolean = false,
        val whenTimeMs: Long = 0L,
        val color: Int = 0,
    )

    data class IslandSpec(
        val sourceKey: String,
        val sourcePackage: String,
        /** 大岛右侧短文本（如 `5 min`、`2 stops`、`65%`）。 */
        val capsuleText: String,
        /** 是否显式提供了 Google 标准 `shortCriticalText`。 */
        val hasExplicitCriticalText: Boolean,
        /** 展开态主标题。 */
        val title: String,
        /** 展开态副标题。 */
        val content: String,
        /** 规范化后的 0..100 进度百分比；无确定进度时为 null。 */
        val progressPercent: Int?,
        /** 里程碑节点数（0..4），>0 时优先走小米 `multiProgressInfo` 多节点进度模板。 */
        val progressPoints: Int,
        /** 计时类型（[TIMER_COUNT_DOWN] / [TIMER_COUNT_UP]），非计时器通知为 null。 */
        val timerType: Int?,
        /** 计时基准时间戳（毫秒 epoch）。 */
        val timerWhenMs: Long,
        /** 强调色（ARGB，0 表示走默认主题色）。 */
        val accentColor: Int,
    ) {
        /**
         * 小米 `TemplateFactoryV3` 的底栏 D 区 `textButton` 优先级高于 `progressInfo` / `multiProgressInfo`。
         * 因此存在进度条时，操作按钮必须放到 C 区 `actions` 而非 D 区 `textButton`，避免吞掉进度条。
         */
        val useRightActions: Boolean get() = progressPercent != null
    }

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

        val explicitCritical = src.shortCriticalText?.trim()?.takeIf { it.isNotEmpty() }
        val rawCapsule = explicitCritical
            ?: percent?.let { "$it%" }
            ?: cleanTitle
        val capsuleText = truncate(rawCapsule, MAX_CAPSULE_CHARS)

        val timerType = if (src.usesChronometer && src.whenTimeMs > 0L) {
            if (src.chronometerCountDown) TIMER_COUNT_DOWN else TIMER_COUNT_UP
        } else {
            null
        }
        val points = if (percent != null) src.progressPointCount.coerceIn(0, 4) else 0

        return IslandSpec(
            sourceKey = src.key,
            sourcePackage = src.packageName,
            capsuleText = capsuleText,
            hasExplicitCriticalText = explicitCritical != null,
            title = truncate(cleanTitle, MAX_TITLE_CHARS),
            content = truncate(cleanContent, MAX_CONTENT_CHARS),
            progressPercent = percent,
            progressPoints = points,
            timerType = timerType,
            timerWhenMs = if (timerType != null) src.whenTimeMs else 0L,
            accentColor = src.color,
        )
    }

    private fun truncate(s: String, maxChars: Int): String {
        if (s.length <= maxChars) return s
        return s.substring(0, (maxChars - 1).coerceAtLeast(1)) + "…"
    }
}
