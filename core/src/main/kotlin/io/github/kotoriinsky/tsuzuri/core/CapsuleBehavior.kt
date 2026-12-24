package io.github.kotoriinsky.tsuzuri.core

import kotlin.math.roundToLong

/**
 * 建议与传送门胶囊的统一退出策略与停留时长契约。
 *
 * - 关闭总开关 [Catalog.SUGGESTION_CAPSULE] 时：两侧完全保持原生行为（点击屏幕外部立即关闭，
 *   停留时长沿用各自原有配置），满足「关态等同未安装」。
 * - 开启总开关时：按 [PREF_AI_CAPSULE] / [PREF_PORTAL_CAPSULE] 分项控制是否拦截外部点击关闭，
 *   并统一采用 [PREF_TIMEOUT_SECONDS] 作为自动消失时长。
 */
object CapsuleBehavior {
    const val PREF_AI_CAPSULE = "ai_capsule"
    const val PREF_PORTAL_CAPSULE = "portal_capsule"
    const val PREF_OUTSIDE_ACTION = "outside_action"
    const val PREF_TIMEOUT_SECONDS = "timeout_seconds"

    /** 点击胶囊外空白区域时，胶囊平滑退让收缩为贴边图标；点图标重新展开。 */
    const val OUTSIDE_COLLAPSE_ICON = "collapse_icon"

    /** 点击胶囊外空白区域时，保持完整胶囊形态不关闭，仅按超时退出。 */
    const val OUTSIDE_KEEP = "keep"

    const val DEFAULT_OUTSIDE_ACTION = OUTSIDE_COLLAPSE_ICON

    const val MIN_TIMEOUT_SECONDS = 3f
    const val MAX_TIMEOUT_SECONDS = 60f
    const val DEFAULT_TIMEOUT_SECONDS = 10f
    const val DEFAULT_TIMEOUT_MS = 10_000L

    /** 传送门胶囊显隐（归属 [Catalog.RECOGNITION_LOOK] 的 `portal_capsules` 分组）。 */
    val PORTAL_HIDE_PREFS: List<String> = listOf(
        "hide_ner_url",
        "hide_ner_tel",
        "hide_ner_loc",
        "hide_ner_mail",
        "hide_devices",
        "hide_cloud",
        "hide_commerce",
        "hide_expanded_recommend",
    )

    /** 停留时长（毫秒）：越界或非有限值回退默认 [DEFAULT_TIMEOUT_MS]。 */
    fun timeoutMs(rawSeconds: Float?): Long {
        val sec = rawSeconds?.takeIf { it.isFinite() } ?: return DEFAULT_TIMEOUT_MS
        return (sec.coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS) * 1000f).roundToLong()
    }

    /** 小爱建议胶囊（含原生建议、复制直达、场景建议）是否启用「点外部不退出 + 统一超时」。 */
    fun isAiTimeoutExitEnabled(prefs: Prefs): Boolean =
        prefs.isEnabled(Catalog.SUGGESTION_CAPSULE) &&
            prefs.rawBoolean(Keys.pref(Catalog.SUGGESTION_CAPSULE, PREF_AI_CAPSULE), true)

    /** 传送门胶囊（含单行样式与原生小卡）是否启用「点外部不退出 + 统一超时」。 */
    fun isPortalTimeoutExitEnabled(prefs: Prefs): Boolean =
        prefs.isEnabled(Catalog.SUGGESTION_CAPSULE) &&
            prefs.rawBoolean(Keys.pref(Catalog.SUGGESTION_CAPSULE, PREF_PORTAL_CAPSULE), true)

    /** 点击胶囊周围空白区域时的行为（[OUTSIDE_COLLAPSE_ICON] / [OUTSIDE_KEEP]）。 */
    fun outsideAction(prefs: Prefs): String =
        prefs.rawString(Keys.pref(Catalog.SUGGESTION_CAPSULE, PREF_OUTSIDE_ACTION), DEFAULT_OUTSIDE_ACTION)
            .takeIf { it == OUTSIDE_COLLAPSE_ICON || it == OUTSIDE_KEEP }
            ?: DEFAULT_OUTSIDE_ACTION

    /** 点击胶囊周围区域时是否退让收缩为贴边图标。 */
    fun shouldCollapseOnOutsideTap(prefs: Prefs): Boolean =
        outsideAction(prefs) == OUTSIDE_COLLAPSE_ICON

    /** 「临时常亮」胶囊出现或重新展开后，这段时间内的外部触摸不缩回它。 */
    const val SCREEN_ON_COLLAPSE_GRACE_MS = 3_000L

    /**
     * 外部触摸此刻能否把这枚胶囊缩成图标。
     *
     * 「临时常亮」是用户触摸变暗的屏幕时才出现的，紧接着的滑动本来就落在胶囊外，
     * 不留保护时间会一出现就缩回，标题都来不及看。其余胶囊维持原行为。
     */
    fun canCollapseOnOutsideTap(cueId: String?, sinceShownMs: Long): Boolean =
        cueId?.startsWith("${ContextSuggestion.CUE_PREFIX}${ContextSuggestion.SCREEN_ON}.") != true ||
            sinceShownMs >= SCREEN_ON_COLLAPSE_GRACE_MS

    /**
     * 传送门收到新一轮文字/图片识别触发时，是否应先洗掉上一个仍占用的预备槽。
     *
     * 仅在开启传送门胶囊托管、旧任务尚未结束且大卡片未展开（仍停留在胶囊/圆标预备槽）、
     * 键盘未弹出、非控制事件（返回/滑动）、且确实携带文字或图片识别载荷时触发。
     */
    fun shouldPreemptPortalPick(
        portalTimeoutEnabled: Boolean,
        isTaskFinished: Boolean,
        isMainFloatShowing: Boolean,
        isKeyboardShowing: Boolean,
        isControlEvent: Boolean,
        hasPickPayload: Boolean,
    ): Boolean =
        portalTimeoutEnabled &&
            !isTaskFinished &&
            !isMainFloatShowing &&
            !isKeyboardShowing &&
            !isControlEvent &&
            hasPickPayload

    /**
     * 传送门收到新一轮剪贴板胶囊触发时，是否应先洗掉上一个仍占用的预备槽。
     *
     * 仅在开启传送门胶囊托管、大卡片未展开且旧预备槽（识别胶囊或旧剪贴板胶囊）仍在占用时触发。
     */
    fun shouldPreemptPortalClipboard(
        portalTimeoutEnabled: Boolean,
        isTaskFinished: Boolean,
        isClipboardShowing: Boolean,
        isMainFloatShowing: Boolean,
    ): Boolean =
        portalTimeoutEnabled &&
            !isMainFloatShowing &&
            (!isTaskFinished || isClipboardShowing)

    /** 小爱建议胶囊实际生效停留时长；未启用统一管理时回退 [fallbackMs]。 */
    fun effectiveAiTimeoutMs(prefs: Prefs, fallbackMs: Long = DEFAULT_TIMEOUT_MS): Long {
        if (!isAiTimeoutExitEnabled(prefs)) return fallbackMs
        return timeoutMs(prefs.rawFloatOrNull(Keys.pref(Catalog.SUGGESTION_CAPSULE, PREF_TIMEOUT_SECONDS)))
    }

    /** 传送门胶囊实际生效停留时长；未启用统一管理时回退 [fallbackMs]。 */
    fun effectivePortalTimeoutMs(prefs: Prefs, fallbackMs: Long = DEFAULT_TIMEOUT_MS): Long {
        if (!isPortalTimeoutExitEnabled(prefs)) return fallbackMs
        return timeoutMs(prefs.rawFloatOrNull(Keys.pref(Catalog.SUGGESTION_CAPSULE, PREF_TIMEOUT_SECONDS)))
    }

    /** 当前已生效的传送门胶囊隐藏项数量。 */
    fun portalHideCount(prefs: Prefs): Int {
        if (!prefs.isEnabled(Catalog.RECOGNITION_LOOK)) return 0
        return PORTAL_HIDE_PREFS.count { name ->
            prefs.rawBoolean(Keys.pref(Catalog.RECOGNITION_LOOK, name), false)
        }
    }

    /**
     * 在统一胶囊管理页中直接开启 [Catalog.RECOGNITION_LOOK] 下的某项传送门胶囊能力（`capsule` 或 `hide_*`）时，
     * 计算应写入的最小键集合：
     * - 若总开关尚未开启，先把未明确写过的其它 [ContentCapabilities] 子项写成 `false`，
     *   避免连带打开「截图铺满 / 结果横排」等用户未点选的识屏样式；
     * - 同时将 [targetPrefName] 与总开关置为 `true`。
     */
    fun enablePortalCapabilityWrites(prefs: Prefs, targetPrefName: String): Map<String, Boolean> {
        val feature = Catalog.RECOGNITION_LOOK
        val targetKey = Keys.pref(feature, targetPrefName)
        return buildMap {
            if (!prefs.isEnabled(feature)) {
                for (child in ContentCapabilities.names[feature].orEmpty()) {
                    val childKey = Keys.pref(feature, child)
                    if (childKey != targetKey && prefs.rawBooleanOrNull(childKey) == null) {
                        put(childKey, false)
                    }
                }
                put(Keys.enabled(feature), true)
            }
            put(targetKey, true)
        }
    }
}
