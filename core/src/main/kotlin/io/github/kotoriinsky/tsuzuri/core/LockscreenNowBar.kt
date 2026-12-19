package io.github.kotoriinsky.tsuzuri.core

import java.util.Locale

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
    const val CATEGORY_CALL = "call"
    const val CATEGORY_NAVIGATION = "navigation"
    const val CATEGORY_WORKOUT = "workout"
    const val CATEGORY_STOPWATCH = "stopwatch"

    /** 桌面时钟包名：响铃中 / 稍后提醒通知按闹钟接入实时窗。 */
    const val PKG_DESK_CLOCK = "com.android.deskclock"

    /** 录屏常驻通知包名（设备实测存在，不带岛参数时也要能进实时窗）。 */
    const val PKG_SCREEN_RECORDER = "com.miui.screenrecorder"

    /** 系统后台常驻 / 调试 / 互联噪声包：不因通知类别被放行成持续活动。 */
    val SYSTEM_NOISE_PACKAGES: Set<String> = setOf(
        "android",
        "com.android.shell",
        "com.android.systemui",
        "com.miui.securitycenter",
        "com.miui.powerkeeper",
        "com.miui.daemon",
        "com.miui.notification",
        "com.xiaomi.mirror",
        "com.milink.service",
        "com.xiaomi.mi_connect_service",
        "com.xiaomi.aicr",
        "com.android.providers.downloads",
    )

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

    /**
     * 判断一条通知是否应作为持续活动（计时 / 实况岛）接入，而不是普通锁屏通知。
     *
     * 规则：
     * - `GROUP_SUMMARY` 一概不收；
     * - 原有计时 / 秒表 / 录音 / 录屏 / 闹钟规则不变；
     * - 原有超级岛 / 实况 / Tsuzuri 通知规则不变；
     * - 其余通知按类别再收四类，且必须常驻（ONGOING 或 FOREGROUND_SERVICE）：
     *   `call` / `navigation` / `workout` → [CardKind.LIVE_ISLAND]，`stopwatch` → [CardKind.TIMER_RECORDER]；
     * - [SYSTEM_NOISE_PACKAGES] 里的包不会因为类别被放行；
     * - 没有这些类别、也没有岛参数的常驻 / 前台服务通知仍返回 null（保活、互联、同步、下载等全部挡掉）。
     */
    fun classifyPersistentActivity(
        packageName: String,
        ongoing: Boolean,
        foregroundService: Boolean,
        groupSummary: Boolean,
        showChronometer: Boolean,
        category: String?,
        isFocusIsland: Boolean,
        isPromoted: Boolean,
        isTsuzuriIsland: Boolean,
        inSystemNoisePackages: Boolean = packageName in SYSTEM_NOISE_PACKAGES,
    ): CardKind? {
        if (groupSummary) return null
        if (isTimerOrRecorderNotification(packageName, ongoing, showChronometer, category)) {
            return CardKind.TIMER_RECORDER
        }
        if (isFocusIsland || isPromoted || isTsuzuriIsland) return CardKind.LIVE_ISLAND
        if (inSystemNoisePackages) return null
        if (!(ongoing || foregroundService)) return null
        return when (category) {
            CATEGORY_CALL, CATEGORY_NAVIGATION, CATEGORY_WORKOUT -> CardKind.LIVE_ISLAND
            CATEGORY_STOPWATCH -> CardKind.TIMER_RECORDER
            else -> null
        }
    }

    /** 卡片急缓级别（ordinal 越小越急）：响铃闹钟 → 通话 → 导航 → 计时类 → 其他超级岛 → 媒体 → 普通通知。 */
    enum class ActivityLevel(val urgency: Int) {
        ALARM(0),
        CALL(1),
        NAVIGATION(2),
        TIMER(3),
        OTHER_ISLAND(4),
        MEDIA(5),
        NOTIFICATION(6),
        ;

        val isActivity: Boolean
            get() = this != NOTIFICATION

        val isUrgent: Boolean
            get() = this == ALARM || this == CALL
    }

    /** 按卡片类型 / 来源包名 / 通知类别推导活动级别。 */
    fun activityLevel(kind: CardKind, packageName: String, category: String?): ActivityLevel = when (kind) {
        CardKind.NOTIFICATION -> ActivityLevel.NOTIFICATION
        CardKind.MEDIA -> ActivityLevel.MEDIA
        CardKind.TIMER_RECORDER -> {
            if (packageName == PKG_DESK_CLOCK && category == CATEGORY_ALARM) {
                ActivityLevel.ALARM
            } else {
                ActivityLevel.TIMER
            }
        }
        CardKind.LIVE_ISLAND -> when (category) {
            CATEGORY_CALL -> ActivityLevel.CALL
            CATEGORY_NAVIGATION -> ActivityLevel.NAVIGATION
            CATEGORY_WORKOUT, CATEGORY_STOPWATCH -> ActivityLevel.TIMER
            else -> ActivityLevel.OTHER_ISLAND
        }
    }

    /**
     * 卡片排序比较器（越急越靠前）：
     * - 先按 [ActivityLevel.urgency]；
     * - 同级活动按首次出现时间倒序（内容刷新不改变首次出现时间，顺序稳定）；
     * - 普通通知仍按更新时间倒序；
     * - 最后用 id 兜底，保证完全确定。
     */
    fun compareCardOrder(
        aLevel: ActivityLevel,
        aFirstSeenMs: Long,
        aUpdatedAtMs: Long,
        aId: String,
        bLevel: ActivityLevel,
        bFirstSeenMs: Long,
        bUpdatedAtMs: Long,
        bId: String,
    ): Int {
        val byLevel = aLevel.urgency.compareTo(bLevel.urgency)
        if (byLevel != 0) return byLevel
        val byTime = if (aLevel == ActivityLevel.NOTIFICATION) {
            bUpdatedAtMs.compareTo(aUpdatedAtMs)
        } else {
            bFirstSeenMs.compareTo(aFirstSeenMs)
        }
        if (byTime != 0) return byTime
        return aId.compareTo(bId)
    }

    // ── 主岛快捷按钮：按钮选取（纯函数） ──────────────────────────────────

    enum class QuickActionIcon {
        PAUSE,
        RESUME,
        STOP,
        HANG_UP,
        SNOOZE,
    }

    data class QuickActionSelection(
        val buttonIndex: Int,
        val icon: QuickActionIcon,
        val longPress: Boolean,
        val label: String,
    )

    private val QUICK_PAUSE_KEYWORDS = listOf("暂停", "pause")
    private val QUICK_RESUME_KEYWORDS = listOf("继续", "恢复", "开始", "resume", "start", "continue")
    private val QUICK_STOP_KEYWORDS = listOf("停止", "结束", "完成", "stop", "finish", "end")
    private val QUICK_HANGUP_KEYWORDS = listOf("挂断", "结束通话", "hang up", "end call")
    private val QUICK_SNOOZE_KEYWORDS = listOf("稍后提醒", "再响", "小睡", "延后", "snooze")
    private val QUICK_ANSWER_KEYWORDS = listOf("接听", "answer", "accept")

    private fun normalizeButtonLabel(raw: String): String = raw.trim().lowercase(Locale.ROOT)

    /**
     * 在按钮文字列表里找关键词：整串相等优先，其次以关键词开头；不做任意位置包含匹配。
     * 返回命中按钮下标；多个命中时精确优先，其次按钮顺序靠前。
     */
    private fun matchButtonLabel(labels: List<String>, keywords: List<String>): Int? {
        var bestIndex: Int? = null
        var bestScore = 0
        for ((idx, raw) in labels.withIndex()) {
            val text = normalizeButtonLabel(raw)
            if (text.isEmpty()) continue
            var score = 0
            for (keyword in keywords) {
                val kw = keyword.lowercase(Locale.ROOT)
                score = maxOf(
                    score,
                    when {
                        text == kw -> 2
                        text.startsWith(kw) -> 1
                        else -> 0
                    },
                )
            }
            if (score > bestScore || (score == bestScore && score > 0 && (bestIndex == null || idx < bestIndex))) {
                bestScore = score
                bestIndex = idx
            }
        }
        return bestIndex
    }

    /**
     * 选择主岛右侧快捷按钮。
     *
     * - 计时 / 秒表 / 录音：暂停、继续（含恢复 / 开始，仅当同时没有暂停）→ 单击；
     * - 录屏（[PKG_SCREEN_RECORDER]）：停止 / 结束 / 完成 → 长按；
     * - 响铃闹钟：稍后提醒 / 再响 / 小睡 / 延后 / snooze → 单击；只有「关闭」时返回 null；
     * - 通话：挂断 / 结束通话 / hang up / end call → 长按；来电（有接听按钮或 [incomingCall]）返回 null；
     * - 导航、运动、其他超级岛、媒体、普通通知：返回 null（媒体保留现有播放控制）。
     */
    fun selectQuickAction(
        kind: CardKind,
        packageName: String,
        category: String?,
        buttonLabels: List<String>,
        incomingCall: Boolean = false,
    ): QuickActionSelection? {
        if (buttonLabels.isEmpty()) return null
        val isAlarm = packageName == PKG_DESK_CLOCK && category == CATEGORY_ALARM
        val isCall = category == CATEGORY_CALL
        val isScreenRecorder = packageName == PKG_SCREEN_RECORDER
        val isWorkout = category == CATEGORY_WORKOUT
        if (isWorkout) return null

        fun pick(icon: QuickActionIcon, keywords: List<String>, longPress: Boolean): QuickActionSelection? {
            val idx = matchButtonLabel(buttonLabels, keywords) ?: return null
            return QuickActionSelection(
                buttonIndex = idx,
                icon = icon,
                longPress = longPress,
                label = buttonLabels[idx],
            )
        }

        return when {
            isAlarm -> pick(QuickActionIcon.SNOOZE, QUICK_SNOOZE_KEYWORDS, longPress = false)
            isCall -> {
                if (incomingCall || matchButtonLabel(buttonLabels, QUICK_ANSWER_KEYWORDS) != null) {
                    null
                } else {
                    pick(QuickActionIcon.HANG_UP, QUICK_HANGUP_KEYWORDS, longPress = true)
                }
            }
            isScreenRecorder -> pick(QuickActionIcon.STOP, QUICK_STOP_KEYWORDS, longPress = true)
            kind == CardKind.TIMER_RECORDER -> {
                pick(QuickActionIcon.PAUSE, QUICK_PAUSE_KEYWORDS, longPress = false)
                    ?: pick(QuickActionIcon.RESUME, QUICK_RESUME_KEYWORDS, longPress = false)
            }
            else -> null
        }
    }

    // ── 主岛占用规则：纯状态机 ────────────────────────────────────────────

    data class OccupancyCard(
        val id: String,
        val level: ActivityLevel,
    )

    /**
     * 主岛当前显示哪张卡 / 是否处于普通通知临时露出 / 是否由用户手动选卡的纯状态机。
     *
     * 规则：
     * 1. 有活动时来了普通通知：露出它 [peekDurationMs]（默认 5 秒）后自动回到原来的卡；
     *    期间又来新的普通通知：显示最新的、重新计时，回去的目标不变；
     * 2. 当前（回去目标）是响铃闹钟或通话时，普通通知不露出；
     * 3. 没有任何活动且没有手动选卡时：行为与旧实现一致，新普通通知直接占主岛、不自动返回；
     * 4. 新活动到来：响铃闹钟 / 通话立即占主岛并让手动选择失效；其他活动只有级别不低于当前活动、
     *    且用户没有手动选过时才占，否则只进两侧图标；同一 id 的活动内容刷新不算新活动；
     * 5. 用户手动切卡后停在用户选的那张；普通通知仍可露出并在 5 秒后回到用户选的；
     *    用户选的卡消失，或急的活动到来时，手动选择失效；
     * 6. 露出期间用户碰主岛时调用 [onUserInteract] 取消自动返回；
     * 7. 当前卡消失时落到剩下里级别最高的那张（不是沿用旧下标）。
     *
     * 计时由 hook 主线程 Handler 负责，这里只做纯状态转移。
     */
    class IslandOccupancy(
        val peekDurationMs: Long = DEFAULT_PEEK_MS,
    ) {
        companion object {
            const val DEFAULT_PEEK_MS = 5000L
        }

        var cards: List<OccupancyCard> = emptyList()
            private set
        var activeId: String? = null
            private set
        /** 临时露出普通通知时，露出结束要回去的目标卡 id；非露出态为 null。 */
        var returnToId: String? = null
            private set
        /** 用户手动选择的卡 id；失效时清空。 */
        var manualId: String? = null
            private set
        /** 自动返回截止时刻（`elapsedRealtime` 坐标系）；非露出态为 null。 */
        var returnDeadlineMs: Long? = null
            private set

        private var knownIds: Set<String> = emptySet()

        val isPeeking: Boolean
            get() = returnToId != null

        fun reset() {
            cards = emptyList()
            activeId = null
            returnToId = null
            manualId = null
            returnDeadlineMs = null
            knownIds = emptySet()
        }

        private fun pickHighest(): OccupancyCard? =
            cards.minWithOrNull(
                compareBy<OccupancyCard> { it.level.urgency }
                    .thenBy { cards.indexOf(it) },
            )

        private fun cardById(id: String?): OccupancyCard? =
            if (id == null) null else cards.firstOrNull { it.id == id }

        /**
         * 同步最新卡片列表与一个新事件卡片 id（新通知 / 新岛事件；内容刷新传 null 或同一 id 均可）。
         * 返回当前卡片是否发生切换。
         */
        fun update(
            newCards: List<OccupancyCard>,
            newEventId: String? = null,
            nowMs: Long,
        ): Boolean {
            val beforeActive = activeId
            val knownBefore = knownIds
            cards = newCards
            if (newCards.isEmpty()) {
                reset()
                return beforeActive != null
            }

            // 1) 当前卡消失：落到剩下里级别最高的那张（不是沿用旧下标）。
            if (activeId == null || cardById(activeId) == null) {
                activeId = pickHighest()?.id
                returnToId = null
                returnDeadlineMs = null
            }
            if (returnToId != null && cardById(returnToId) == null) {
                returnToId = null
                returnDeadlineMs = null
            }
            if (manualId != null && cardById(manualId) == null) {
                manualId = null
            }

            // 2) 新活动按「上次没见过的 id」认，不依赖事件 id：媒体开始播放没有事件，
            //    两条通知挨得近时事件 id 也只剩后一条，靠事件会漏掉先到的闹钟。
            //    同时来多个时只处理最急的那张。
            if (knownBefore.isNotEmpty()) {
                newCards.filter { it.level.isActivity && it.id !in knownBefore }
                    .minByOrNull { it.level.urgency }
                    ?.let { handleActivityEvent(it) }
            }
            val event = cardById(newEventId)
            if (event != null && !event.level.isActivity) handleNormalEvent(event, nowMs)

            // 3) 兜底：没有当前卡时选级别最高。
            if (activeId == null || cardById(activeId) == null) {
                activeId = pickHighest()?.id
            }
            knownIds = newCards.mapTo(HashSet()) { it.id }
            return beforeActive != activeId
        }

        private fun handleNormalEvent(event: OccupancyCard, nowMs: Long) {
            val baseId = returnToId ?: activeId
            val baseLevel = cardById(baseId)?.level
            if (baseLevel?.isUrgent == true) {
                // 当前是响铃闹钟 / 通话：普通通知不露出。
                return
            }
            val anyActivity = cards.any { it.level.isActivity }
            if (anyActivity || manualId != null) {
                if (returnToId == null) {
                    returnToId = baseId
                }
                activeId = event.id
                returnDeadlineMs = nowMs + peekDurationMs
            } else {
                // 没有任何活动且没手动选过：与旧实现一致，新普通通知直接展示。
                activeId = event.id
                returnToId = null
                returnDeadlineMs = null
            }
        }

        private fun handleActivityEvent(event: OccupancyCard) {
            if (event.level.isUrgent) {
                activeId = event.id
                manualId = null
                returnToId = null
                returnDeadlineMs = null
                return
            }
            if (manualId != null) return
            val baseId = returnToId ?: activeId
            val baseLevel = cardById(baseId)?.level
            val canOccupy = baseLevel == null || !baseLevel.isActivity || event.level.urgency <= baseLevel.urgency
            if (canOccupy) {
                activeId = event.id
                returnToId = null
                returnDeadlineMs = null
            }
        }

        /** 用户手动切到某张卡（侧边图标 / 轻划 / 叠边 / 底部选区 / 左右点按）。 */
        fun onManualSelect(cardId: String) {
            if (cardById(cardId) == null) return
            activeId = cardId
            manualId = cardId
            returnToId = null
            returnDeadlineMs = null
        }

        /** 露出期间用户碰了主岛（按下 / 拖动 / 展开 / 手动切卡）：取消自动返回，停在当前卡。 */
        fun onUserInteract() {
            if (returnToId == null) return
            returnToId = null
            returnDeadlineMs = null
        }

        /** 到达 5 秒截止时调用：回到露出前的目标卡；返回当前卡是否切换。 */
        fun onPeekTimeout(nowMs: Long): Boolean {
            val deadline = returnDeadlineMs ?: return false
            if (nowMs < deadline) return false
            val before = activeId
            val target = returnToId?.takeIf { cardById(it) != null } ?: pickHighest()?.id
            returnToId = null
            returnDeadlineMs = null
            if (target != null) activeId = target
            return before != activeId
        }
    }

    // ── 窄主岛排版：宽度判定（纯函数） ────────────────────────────────────

    data class PillContentDecision(
        val showTitle: Boolean,
        val showStackCount: Boolean,
        val showQuickAction: Boolean,
        val compactMediaControls: Boolean,
        val evenlyDistribute: Boolean,
        /** 紧凑排版下时间文字的缩放；1 = 原字号。 */
        val timeScale: Float = 1f,
    )

    /**
     * 主岛窄排版判定：优先级 图标 → 时间 → 快捷按钮 → 标题。
     *
     * - 标题列可用宽度小于 [titleMinWidthDp] × density 时整列隐藏，只留图标 / 时间 / 按钮并均匀分布；
     * - 媒体卡先尝试放完整上一首 + 播放/暂停 + 下一首，放不下就退化成只留播放/暂停（标题再按剩余宽度决定）；
     * - 时间与图标始终保留；时间和按钮一起放不下（如录音超过 1 小时）时先略缩字号，
     *   缩到 [TIME_MIN_SCALE_WITH_BUTTON] 仍放不下就不显示按钮；
     * - 计数胶囊优先级低于标题，放不下就隐藏。
     */
    fun solvePillContent(
        pillWidthPx: Float,
        density: Float,
        hasIcon: Boolean,
        iconWidthPx: Float,
        iconEndMarginPx: Float,
        padLeftPx: Float,
        padRightPx: Float,
        hasTime: Boolean,
        timeWidthPx: Float,
        hasQuickAction: Boolean,
        quickActionWidthPx: Float,
        hasStackCount: Boolean,
        stackCountWidthPx: Float,
        stackCountMarginPx: Float,
        isMedia: Boolean,
        mediaFullWidthPx: Float,
        mediaCompactWidthPx: Float,
        rightSlotMarginStartPx: Float,
        hasTitle: Boolean = true,
        titleMinWidthDp: Float = TITLE_MIN_WIDTH_DP,
    ): PillContentDecision {
        val d = maxOf(0.5f, density)
        val titleMinPx = titleMinWidthDp * d
        val available = pillWidthPx - padLeftPx - padRightPx
        val iconBlock = if (hasIcon) iconWidthPx + iconEndMarginPx else 0f
        val timeBlock = if (hasTime) timeWidthPx else 0f
        val quickBlock = if (hasQuickAction && !isMedia) quickActionWidthPx else 0f

        val mediaWidth: Float
        val compactMedia: Boolean
        if (isMedia) {
            val withFull = iconBlock + timeBlock + mediaFullWidthPx +
                (if (hasTime) rightSlotMarginStartPx else 0f)
            val fullFits = mediaFullWidthPx > 0f && withFull <= available
            compactMedia = !fullFits
            mediaWidth = if (fullFits) mediaFullWidthPx else mediaCompactWidthPx
        } else {
            compactMedia = false
            mediaWidth = 0f
        }

        val hasAnyRight = timeBlock > 0f || quickBlock > 0f || mediaWidth > 0f
        val rightMargin = if (hasAnyRight) rightSlotMarginStartPx else 0f
        val required = iconBlock + timeBlock + quickBlock + mediaWidth + rightMargin

        val countBlock = if (hasStackCount) stackCountWidthPx + stackCountMarginPx else 0f
        val showCount = hasStackCount &&
            required + countBlock + (if (hasTitle) titleMinPx else 0f) <= available
        val remaining = available - required - (if (showCount) countBlock else 0f)
        val showTitle = hasTitle && remaining >= titleMinPx - 0.01f
        val evenly = !showTitle && hasIcon && (hasTime || hasQuickAction || mediaWidth > 0f)

        var showQuick = hasQuickAction && !isMedia
        var timeScale = 1f
        if (evenly && hasTime && timeWidthPx > 0f) {
            val room = pillWidthPx - 2f * COMPACT_PAD_DP * d - mediaWidth -
                (if (hasIcon) iconWidthPx + COMPACT_ICON_MARGIN_DP * d else 0f)
            if (showQuick && timeWidthPx * TIME_MIN_SCALE_WITH_BUTTON > room - quickActionWidthPx) showQuick = false
            val timeRoom = room - (if (showQuick) quickActionWidthPx else 0f)
            timeScale = (timeRoom / timeWidthPx).coerceIn(TIME_MIN_SCALE, 1f)
        }

        return PillContentDecision(
            showTitle = showTitle,
            showStackCount = showCount,
            showQuickAction = showQuick,
            compactMediaControls = compactMedia,
            evenlyDistribute = evenly,
            timeScale = timeScale,
        )
    }

    /** 标题隐藏后的紧凑排版：左右内边距与图标右侧间距。 */
    const val COMPACT_PAD_DP = 8f
    const val COMPACT_ICON_MARGIN_DP = 4f
    const val TIME_MIN_SCALE_WITH_BUTTON = 0.85f
    const val TIME_MIN_SCALE = 0.7f

    const val TITLE_MIN_WIDTH_DP = 48f
}
