package io.github.kotoriinsky.tsuzuri.core

/**
 * 锁屏增强（非仿 iOS 实用小修改）配置与纯规则契约。
 */
object LockscreenTweaks {

    const val KEY = "lockscreen_tweaks"

    // ── 视觉净化 ──────────────────────────────────────────────────────────
    const val PREF_HIDE_MEDIA_CARD = "hide_media_card"
    const val PREF_HIDE_BOTTOM_TEXT = "hide_bottom_text"
    /** 锁屏验证时隐藏指纹图标（历史键名；v7 前同时覆盖应用内验证）。 */
    const val PREF_HIDE_FOD_ICON = "hide_fod_icon"
    /** 非锁屏（应用内支付 / 应用锁等）验证时隐藏指纹图标。v7 新增。 */
    const val PREF_HIDE_FOD_ICON_APP = "hide_fod_icon_app"
    const val PREF_HIDE_FACE_ICON = "hide_face_icon"
    /** 「指纹图标」子页入口（本身不存值；图片存在 `icon_overrides` 的 [FOD_ICON_TARGET] 项）。 */
    const val PREF_FOD_ICON = "fod_icon"
    /** 自定义指纹图标在 `lockscreen_tweaks.icon_overrides` 里的 target。 */
    const val FOD_ICON_TARGET = "fod_icon"
    const val PREF_HIDE_STATUS_BAR = "hide_status_bar"

    // ── 交互与通知 ────────────────────────────────────────────────────────
    const val PREF_HIDE_BLE_TOAST = "hide_ble_toast"
    const val PREF_DOUBLE_TAP_SLEEP = "double_tap_sleep"
    const val PREF_BLOCK_CONTROL_CENTER = "block_control_center"
    const val PREF_KEEP_NOTIFICATIONS = "keep_notifications"
    const val PREF_NOTIF_SINK_DP = "notif_sink_dp"

    const val GROUP_CLEAN = "lockscreen_clean"
    const val GROUP_INTERACT = "lockscreen_interact"

    const val DEFAULT_HIDE_MEDIA_CARD = false
    const val DEFAULT_HIDE_BOTTOM_TEXT = false
    const val DEFAULT_HIDE_FOD_ICON = false
    const val DEFAULT_HIDE_FOD_ICON_APP = false
    const val DEFAULT_HIDE_FACE_ICON = false
    const val DEFAULT_HIDE_STATUS_BAR = false
    const val DEFAULT_HIDE_BLE_TOAST = false
    const val DEFAULT_DOUBLE_TAP_SLEEP = false
    const val DEFAULT_BLOCK_CONTROL_CENTER = false
    const val DEFAULT_KEEP_NOTIFICATIONS = false

    const val DEFAULT_NOTIF_SINK_DP = 0f
    const val MIN_NOTIF_SINK_DP = 0f
    const val MAX_NOTIF_SINK_DP = 180f

    /**
     * `KeyguardIndicationRotateTextViewController` 中必须保留的错误/安全提示类型：
     *  - `5`: 瞬态错误提示（`INDICATION_TYPE_TRANSIENT`）
     *  - `11`: 生物识别报错（`INDICATION_TYPE_BIOMETRIC_MESSAGE`）
     *  - `12`: 生物识别跟进提示（`INDICATION_TYPE_BIOMETRIC_MESSAGE_FOLLOW_UP`）
     */
    val PRESERVED_INDICATION_TYPES: Set<Int> = setOf(5, 11, 12)

    data class Config(
        val enabled: Boolean,
        val hideMediaCard: Boolean,
        val hideBottomText: Boolean,
        val hideFodIcon: Boolean,
        val hideFodIconApp: Boolean = DEFAULT_HIDE_FOD_ICON_APP,
        val hideFaceIcon: Boolean,
        val hideStatusBar: Boolean,
        val hideBleToast: Boolean,
        val doubleTapSleep: Boolean,
        val blockControlCenter: Boolean,
        val keepNotifications: Boolean,
        val notifSinkDp: Float,
    ) {
        /** 任一项真正启用时才需要对应行为生效。 */
        fun effectiveHideMediaCard(): Boolean = enabled && hideMediaCard
        fun effectiveHideBottomText(): Boolean = enabled && hideBottomText
        fun effectiveHideFodIcon(): Boolean = enabled && hideFodIcon
        fun effectiveHideFodIconApp(): Boolean = enabled && hideFodIconApp

        /** 按验证场景决定是否隐藏：`keyguardAuthen` 取自 `GxzwNoRotateFrameLayout.mKeyguardAuthen`。 */
        fun effectiveHideFod(keyguardAuthen: Boolean): Boolean =
            if (keyguardAuthen) effectiveHideFodIcon() else effectiveHideFodIconApp()
        fun effectiveHideFaceIcon(): Boolean = enabled && hideFaceIcon
        fun effectiveHideStatusBar(): Boolean = enabled && hideStatusBar
        fun effectiveHideBleToast(): Boolean = enabled && hideBleToast
        fun effectiveDoubleTapSleep(): Boolean = enabled && doubleTapSleep
        fun effectiveBlockControlCenter(): Boolean = enabled && blockControlCenter
        fun effectiveKeepNotifications(): Boolean = enabled && keepNotifications
        fun effectiveNotifSinkDp(): Float = if (enabled) notifSinkDp else 0f
    }

    fun from(prefs: Prefs): Config = Config(
        enabled = prefs.isEnabled(KEY),
        hideMediaCard = prefs.rawBoolean(Keys.pref(KEY, PREF_HIDE_MEDIA_CARD), DEFAULT_HIDE_MEDIA_CARD),
        hideBottomText = prefs.rawBoolean(Keys.pref(KEY, PREF_HIDE_BOTTOM_TEXT), DEFAULT_HIDE_BOTTOM_TEXT),
        hideFodIcon = prefs.rawBoolean(Keys.pref(KEY, PREF_HIDE_FOD_ICON), DEFAULT_HIDE_FOD_ICON),
        hideFodIconApp = prefs.rawBoolean(Keys.pref(KEY, PREF_HIDE_FOD_ICON_APP), DEFAULT_HIDE_FOD_ICON_APP),
        hideFaceIcon = prefs.rawBoolean(Keys.pref(KEY, PREF_HIDE_FACE_ICON), DEFAULT_HIDE_FACE_ICON),
        hideStatusBar = prefs.rawBoolean(Keys.pref(KEY, PREF_HIDE_STATUS_BAR), DEFAULT_HIDE_STATUS_BAR),
        hideBleToast = prefs.rawBoolean(Keys.pref(KEY, PREF_HIDE_BLE_TOAST), DEFAULT_HIDE_BLE_TOAST),
        doubleTapSleep = prefs.rawBoolean(Keys.pref(KEY, PREF_DOUBLE_TAP_SLEEP), DEFAULT_DOUBLE_TAP_SLEEP),
        blockControlCenter = prefs.rawBoolean(Keys.pref(KEY, PREF_BLOCK_CONTROL_CENTER), DEFAULT_BLOCK_CONTROL_CENTER),
        keepNotifications = prefs.rawBoolean(Keys.pref(KEY, PREF_KEEP_NOTIFICATIONS), DEFAULT_KEEP_NOTIFICATIONS),
        notifSinkDp = (prefs.rawFloatOrNull(Keys.pref(KEY, PREF_NOTIF_SINK_DP)) ?: DEFAULT_NOTIF_SINK_DP)
            .coerceIn(MIN_NOTIF_SINK_DP, MAX_NOTIF_SINK_DP),
    )

    /**
     * 隐藏锁屏底部静态提示（充电中 / 上滑解锁 / 勿扰等），但绝不吞掉指纹/密码失败提醒。
     */
    fun shouldSuppressIndicationType(indicationType: Int): Boolean =
        indicationType !in PRESERVED_INDICATION_TYPES

    private val ERROR_KEYWORDS = arrayOf(
        "失败", "错误", "再试", "重试", "无法", "锁定", "次数", "密码", "图案",
        "稍后", "过快", "遮挡", "湿手", "不匹配", "未识别", "请重", "异常",
        "error", "failed", "fail", "try again", "locked", "too many", "wrong", "incorrect",
    )

    /**
     * 结合提示类型与文案精细判定是否屏蔽锁屏底部文字：
     * - 非报错类型一律屏蔽；
     * - 即使是 `5/11/12`（瞬态/生物识别提示），也仅放行真正的失败/错误/锁定告警，
     *   过滤掉 HyperOS 常驻的「上滑解锁 / 轻触指纹 / 已通过人脸解锁」等引导文字。
     */
    fun shouldSuppressIndication(indicationType: Int, message: CharSequence?): Boolean {
        if (shouldSuppressIndicationType(indicationType)) return true
        val text = message?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return true
        val lower = text.lowercase()
        return ERROR_KEYWORDS.none { lower.contains(it) }
    }
}
