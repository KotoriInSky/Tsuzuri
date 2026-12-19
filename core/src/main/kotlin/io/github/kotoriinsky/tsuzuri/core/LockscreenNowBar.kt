package io.github.kotoriinsky.tsuzuri.core

/**
 * 锁屏实时窗（三星 Now Bar 风格）配置与展示契约（纯 JVM，无 Android 依赖）。
 *
 * `hook` 侧实时渲染与 `ui` 侧下半屏预览台共用同一份默认值、边界与卡片优先级规则。
 */
object LockscreenNowBar {

    const val KEY = "lockscreen_nowbar"

    // ── 内容源开关 ────────────────────────────────────────────────────────
    const val PREF_MEDIA = "media"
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
        /** 正在进行中的倒计时 / 秒表 / 录音 / 录屏 / 闹钟。 */
        TIMER_RECORDER(80),
        /** 系统或 Tsuzuri 投影的实况卡片（出行导航 / Live Updates / 验证码）。 */
        LIVE_ISLAND(70),
        /** 正在播放或暂停中的媒体会话。 */
        MEDIA(60),
        /** 普通锁屏通知（即时消息、提醒等）。 */
        NOTIFICATION(50),
    }

    /** 主岛两侧活动缩略图的占位需求。 */
    enum class SideIconDemand {
        /** 两侧都不显示。 */
        NONE,
        /** 只显示右侧。 */
        RIGHT,
        /** 两侧都显示。 */
        BOTH,
    }

    /**
     * 主岛两侧缩略图标所指向的卡片下标（下标指向完整卡片列表）。
     * 左侧只在当前卡是活动且除它以外还有 ≥ 2 个活动时出现，因此不会出现「只有左侧」的组合。
     */
    data class SideIcons(
        val leftIndex: Int? = null,
        val rightIndex: Int? = null,
    ) {
        val demand: SideIconDemand
            get() = when {
                leftIndex != null && rightIndex != null -> SideIconDemand.BOTH
                rightIndex != null -> SideIconDemand.RIGHT
                else -> SideIconDemand.NONE
            }
    }

    data class Config(
        val enabled: Boolean,
        val media: Boolean,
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
     * 锁屏未解锁态敏感内容脱敏。
     *
     * 仅对标为敏感的卡片（如验证码、私密通知）生效；普通媒体/计时不脱敏。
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

    private val HTML_TAG = Regex("<[^<>]*>")
    private val HTML_BREAK = Regex("<\\s*(br|/p|/div)\\s*/?\\s*>", RegexOption.IGNORE_CASE)
    private val HTML_NUMERIC_ENTITY = Regex("&#(x[0-9a-fA-F]+|[0-9]+);")
    private val NAMED_ENTITIES = mapOf(
        "&nbsp;" to " ",
        "&lt;" to "<",
        "&gt;" to ">",
        "&quot;" to "\"",
        "&apos;" to "'",
        "&#39;" to "'",
    )

    /**
     * 超级岛文本是按 HTML 渲染的（系统侧 `HtmlCompat.fromHtml`），应用常塞 `<font color=…>` 做变色。
     * 实时窗只要纯文本：去掉标签、还原实体，没有标记的文本原样返回。
     */
    fun stripIslandMarkup(raw: String): String {
        if (raw.indexOf('<') < 0 && raw.indexOf('&') < 0) return raw
        var s = HTML_BREAK.replace(raw, " ")
        s = HTML_TAG.replace(s, "")
        for ((k, v) in NAMED_ENTITIES) s = s.replace(k, v, ignoreCase = true)
        s = HTML_NUMERIC_ENTITY.replace(s) { m ->
            val body = m.groupValues[1]
            val code = if (body.startsWith("x") || body.startsWith("X")) {
                body.substring(1).toIntOrNull(16)
            } else {
                body.toIntOrNull()
            }
            if (code != null && Character.isValidCodePoint(code)) String(Character.toChars(code)) else m.value
        }
        s = s.replace("&amp;", "&", ignoreCase = true)
        return s.replace(Regex("\\s+"), " ").trim()
    }

    /**
     * 与超级岛相关的「持续活动」类型：只有这三类会作为主岛两侧的缩略图标候选，
     * 普通通知 [CardKind.NOTIFICATION] 仍留在叠卡里。
     */
    fun isSideIconActivity(kind: CardKind): Boolean = when (kind) {
        CardKind.MEDIA, CardKind.TIMER_RECORDER, CardKind.LIVE_ISLAND -> true
        CardKind.NOTIFICATION -> false
    }

    /**
     * 按现有卡片顺序挑选主岛两侧的活动缩略图标。
     *
     * - 只从 [isSideIconActivity] 的卡片里选；
     * - 当前卡是活动时：左侧 = 上一个活动、右侧 = 下一个活动（循环取）；
     *   除它以外没有别的活动 → 都不显示；只有 1 个别的活动 → 只显示右侧；≥ 2 个 → 两侧都显示且左右不同；
     * - 当前卡是普通通知时：有活动就只在右侧显示第一个活动。
     */
    fun selectSideIcons(kinds: List<CardKind>, currentIndex: Int): SideIcons {
        if (currentIndex !in kinds.indices) return SideIcons()
        val activities = kinds.indices.filter { isSideIconActivity(kinds[it]) }
        if (activities.isEmpty()) return SideIcons()
        if (currentIndex !in activities) {
            return SideIcons(leftIndex = null, rightIndex = activities.first())
        }
        val pos = activities.indexOf(currentIndex)
        val total = activities.size
        if (total <= 1) return SideIcons()
        if (total == 2) {
            return SideIcons(leftIndex = null, rightIndex = activities[(pos + 1) % total])
        }
        return SideIcons(
            leftIndex = activities[(pos - 1 + total) % total],
            rightIndex = activities[(pos + 1) % total],
        )
    }

    /** 闹钟分类常量（`android.app.Notification.CATEGORY_ALARM`，core 不依赖 Android）。 */
    const val CATEGORY_ALARM = "alarm"

    /** 桌面时钟包名：响铃中 / 稍后提醒通知按闹钟接入实时窗。 */
    const val PKG_DESK_CLOCK = "com.android.deskclock"

    /** 录屏常驻通知包名（设备实测存在，不带岛参数时也要能进实时窗）。 */
    const val PKG_SCREEN_RECORDER = "com.miui.screenrecorder"

    /**
     * 判断通知来源是否属于计时器 / 秒表 / 录音机 / 录屏机，便于 SystemUI 侧筛选映射。
     */
    fun isTimerOrRecorderPackage(pkg: String): Boolean =
        pkg == PKG_DESK_CLOCK ||
            pkg == "com.google.android.deskclock" ||
            pkg == "com.android.soundrecorder" ||
            pkg == "com.miui.soundrecorder" ||
            pkg == PKG_SCREEN_RECORDER

    /**
     * 判断一条通知是否应归入 [CardKind.TIMER_RECORDER]。
     *
     * 计时器 / 秒表 / 录音 / 录屏：常驻（ongoing）或带计时器（showChronometer）才算活跃任务；
     * 闹钟：`com.android.deskclock` 的响铃中 / 稍后提醒通知（`CATEGORY_ALARM`）即使不是常驻也归入。
     */
    fun isTimerOrRecorderNotification(
        packageName: String,
        ongoing: Boolean,
        showChronometer: Boolean,
        category: String?,
    ): Boolean {
        if (!isTimerOrRecorderPackage(packageName)) return false
        if (ongoing || showChronometer) return true
        return packageName == PKG_DESK_CLOCK && category == CATEGORY_ALARM
    }
}
