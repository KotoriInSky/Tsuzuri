package io.github.kotoriinsky.tsuzuri.core

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 锁屏实时窗（三星 Now Bar 风格）配置与展示契约（纯 JVM，无 Android 依赖）。
 *
 * `hook` 侧实时渲染与 `ui` 侧下半屏预览台共用同一份默认值、边界与卡片优先级规则。
 */
object LockscreenNowBar {

    const val KEY = "lockscreen_nowbar"

    // ── 内容源开关 ────────────────────────────────────────────────────────
    const val PREF_MEDIA = "media"
    const val PREF_CHARGING = "charging"
    const val PREF_TIMER_RECORDER = "timer_recorder"
    const val PREF_LIVE_ISLANDS = "live_islands"
    const val PREF_NORMAL_NOTIFICATIONS = "normal_notifications"
    const val PREF_HIDE_TOP_ISLAND = "hide_top_island"
    const val PREF_PRIVACY_REDACT = "privacy_redact"

    // ── 外观与布局 ────────────────────────────────────────────────────────
    const val PREF_MATERIAL = "material"
    const val PREF_ALIGN_SHORTCUTS = "align_shortcuts"
    const val PREF_WIDTH_PERCENT = "width_percent"
    const val PREF_HEIGHT_DP = "height_dp"
    const val PREF_BOTTOM_OFFSET_DP = "bottom_offset_dp"
    const val PREF_CORNER_RADIUS_DP = "corner_radius_dp"
    const val PREF_AVOID_NOTIFICATIONS = "avoid_notifications"

    const val GROUP_SOURCES = "nowbar_sources"
    const val GROUP_LAYOUT = "nowbar_layout"

    const val MATERIAL_BLUR = "blur"
    const val MATERIAL_GLASS = "glass"
    const val MATERIAL_SOLID = "solid"
    val MATERIALS = listOf(MATERIAL_BLUR, MATERIAL_GLASS, MATERIAL_SOLID)

    const val DEFAULT_MEDIA = true
    const val DEFAULT_CHARGING = true
    const val DEFAULT_TIMER_RECORDER = true
    const val DEFAULT_LIVE_ISLANDS = true
    const val DEFAULT_NORMAL_NOTIFICATIONS = true
    const val DEFAULT_HIDE_TOP_ISLAND = false
    const val DEFAULT_PRIVACY_REDACT = true

    const val DEFAULT_MATERIAL = MATERIAL_BLUR
    const val DEFAULT_ALIGN_SHORTCUTS = true
    const val DEFAULT_WIDTH_PERCENT = 56f
    const val MIN_WIDTH_PERCENT = 44f
    const val MAX_WIDTH_PERCENT = 88f

    const val DEFAULT_HEIGHT_DP = 50f
    const val MIN_HEIGHT_DP = 40f
    const val MAX_HEIGHT_DP = 64f

    const val DEFAULT_BOTTOM_OFFSET_DP = 34f
    const val MIN_BOTTOM_OFFSET_DP = 16f
    const val MAX_BOTTOM_OFFSET_DP = 220f

    const val DEFAULT_CORNER_RADIUS_DP = 25f
    const val MIN_CORNER_RADIUS_DP = 16f
    const val MAX_CORNER_RADIUS_DP = 32f

    const val DEFAULT_AVOID_NOTIFICATIONS = true

    enum class CardKind(val priority: Int) {
        /** 刚插入电源时的瞬态充电药丸，数秒后退回常规充电卡或让位。 */
        CHARGING_PULSE(100),
        /** 正在进行中的倒计时 / 秒表 / 录音。 */
        TIMER_RECORDER(80),
        /** 系统或 Tsuzuri 投影的实况卡片（出行导航 / Live Updates / 验证码）。 */
        LIVE_ISLAND(70),
        /** 正在播放或暂停中的媒体会话。 */
        MEDIA(60),
        /** 普通锁屏通知（即时消息、提醒等）。 */
        NOTIFICATION(50),
        /** 持续充电中的常驻电量与功率卡片。 */
        CHARGING(40),
    }

    data class Config(
        val enabled: Boolean,
        val media: Boolean,
        val charging: Boolean,
        val timerRecorder: Boolean,
        val liveIslands: Boolean,
        val normalNotifications: Boolean,
        val hideTopIsland: Boolean,
        val privacyRedact: Boolean,
        val material: String,
        val alignShortcuts: Boolean,
        val widthPercent: Float,
        val heightDp: Float,
        val bottomOffsetDp: Float,
        val cornerRadiusDp: Float,
        val avoidNotifications: Boolean,
    )

    fun from(prefs: Prefs): Config {
        val mat = prefs.rawString(Keys.pref(KEY, PREF_MATERIAL), DEFAULT_MATERIAL)
            ?.takeIf { it in MATERIALS }
            ?: DEFAULT_MATERIAL
        return Config(
            enabled = prefs.isEnabled(KEY),
            media = prefs.rawBoolean(Keys.pref(KEY, PREF_MEDIA), DEFAULT_MEDIA),
            charging = prefs.rawBoolean(Keys.pref(KEY, PREF_CHARGING), DEFAULT_CHARGING),
            timerRecorder = prefs.rawBoolean(Keys.pref(KEY, PREF_TIMER_RECORDER), DEFAULT_TIMER_RECORDER),
            liveIslands = prefs.rawBoolean(Keys.pref(KEY, PREF_LIVE_ISLANDS), DEFAULT_LIVE_ISLANDS),
            normalNotifications = prefs.rawBoolean(
                Keys.pref(KEY, PREF_NORMAL_NOTIFICATIONS),
                DEFAULT_NORMAL_NOTIFICATIONS,
            ),
            hideTopIsland = prefs.rawBoolean(Keys.pref(KEY, PREF_HIDE_TOP_ISLAND), DEFAULT_HIDE_TOP_ISLAND),
            privacyRedact = prefs.rawBoolean(Keys.pref(KEY, PREF_PRIVACY_REDACT), DEFAULT_PRIVACY_REDACT),
            material = mat,
            alignShortcuts = prefs.rawBoolean(Keys.pref(KEY, PREF_ALIGN_SHORTCUTS), DEFAULT_ALIGN_SHORTCUTS),
            widthPercent = (prefs.rawFloatOrNull(Keys.pref(KEY, PREF_WIDTH_PERCENT)) ?: DEFAULT_WIDTH_PERCENT)
                .coerceIn(MIN_WIDTH_PERCENT, MAX_WIDTH_PERCENT),
            heightDp = (prefs.rawFloatOrNull(Keys.pref(KEY, PREF_HEIGHT_DP)) ?: DEFAULT_HEIGHT_DP)
                .coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP),
            bottomOffsetDp = (prefs.rawFloatOrNull(Keys.pref(KEY, PREF_BOTTOM_OFFSET_DP)) ?: DEFAULT_BOTTOM_OFFSET_DP)
                .coerceIn(MIN_BOTTOM_OFFSET_DP, MAX_BOTTOM_OFFSET_DP),
            cornerRadiusDp = (prefs.rawFloatOrNull(Keys.pref(KEY, PREF_CORNER_RADIUS_DP)) ?: DEFAULT_CORNER_RADIUS_DP)
                .coerceIn(MIN_CORNER_RADIUS_DP, MAX_CORNER_RADIUS_DP),
            avoidNotifications = prefs.rawBoolean(
                Keys.pref(KEY, PREF_AVOID_NOTIFICATIONS),
                DEFAULT_AVOID_NOTIFICATIONS,
            ),
        )
    }

    /**
     * 计算实时充电功率（瓦特）。
     *
     * @param voltageMv 电池电压（mV），来自 `EXTRA_VOLTAGE`
     * @param currentUa 瞬时电流（uA），来自 `BATTERY_PROPERTY_CURRENT_NOW`（不同内核充电时可正可负，取绝对值）
     * @param maxWattageFallback MIUI `ACTION_QUICK_CHARGE_TYPE` 报告的协议标称功率（W），无法测实时电流时兜底
     */
    fun estimateChargingWatts(
        voltageMv: Int,
        currentUa: Long,
        maxWattageFallback: Int = -1,
    ): Float? {
        if (voltageMv in 2500..20000 && currentUa != Long.MIN_VALUE) {
            val ua = abs(currentUa)
            // 部分平台返回 mA 而非 uA（例如 2500 表示 2.5A）；> 20_000 视为 uA
            val amps = if (ua > 20_000L) ua / 1_000_000.0 else ua / 1_000.0
            val watts = (voltageMv / 1000.0) * amps
            if (watts in 0.5..240.0) {
                return (watts * 10.0).roundToInt() / 10f
            }
        }
        return if (maxWattageFallback in 1..240) maxWattageFallback.toFloat() else null
    }

    /** 格式化预计充满时长（毫秒 → 简短中文）。<= 0 返回 null。 */
    fun formatChargeRemaining(remainingMs: Long): String? {
        if (remainingMs <= 0L || remainingMs > 24L * 3600_000L) return null
        val totalMinutes = ((remainingMs + 30_000L) / 60_000L).coerceAtLeast(1L)
        val hours = totalMinutes / 60L
        val mins = totalMinutes % 60L
        return when {
            hours <= 0L -> "约 ${mins} 分钟充满"
            mins == 0L -> "约 ${hours} 小时充满"
            else -> "约 ${hours} 小时 ${mins} 分钟充满"
        }
    }

    /** 构造充电副文案（功率 + 剩余时间）。 */
    fun formatChargingSubtitle(
        watts: Float?,
        remainingMs: Long,
        isFastCharge: Boolean,
        isWireless: Boolean,
    ): String {
        val parts = ArrayList<String>(2)
        if (watts != null && watts >= 1f) {
            val wText = if (watts >= 10f) "${watts.roundToInt()}W" else "${watts}W"
            val tag = when {
                isWireless -> "无线 $wText"
                isFastCharge -> "快充 $wText"
                else -> wText
            }
            parts += tag
        } else {
            parts += when {
                isWireless -> "无线充电"
                isFastCharge -> "快速充电"
                else -> "正在充电"
            }
        }
        formatChargeRemaining(remainingMs)?.let { parts += it }
        return parts.joinToString(" · ")
    }

    /**
     * 锁屏未解锁态敏感内容脱敏。
     *
     * 仅对标为敏感的卡片（如验证码、私密通知）生效；普通媒体/计时/充电不脱敏。
     */
    fun redactIfNeeded(
        rawText: String,
        sensitive: Boolean,
        privacyRedactEnabled: Boolean,
        deviceLocked: Boolean,
        fallbackLabel: String = "解锁后查看内容",
    ): String {
        if (!sensitive || !privacyRedactEnabled || !deviceLocked) return rawText
        return fallbackLabel
    }

    /**
     * 判断通知文本是否属于时钟计时器 / 秒表 / 录音机活跃任务，便于 SystemUI 侧筛选映射。
     */
    fun isTimerOrRecorderPackage(pkg: String): Boolean =
        pkg == "com.android.deskclock" ||
            pkg == "com.google.android.deskclock" ||
            pkg == "com.android.soundrecorder" ||
            pkg == "com.miui.soundrecorder"
}
