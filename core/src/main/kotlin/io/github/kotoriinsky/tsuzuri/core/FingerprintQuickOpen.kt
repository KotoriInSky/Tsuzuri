package io.github.kotoriinsky.tsuzuri.core

/**
 * 锁屏长按指纹快捷环（`agg_payment`）的纯逻辑契约。
 *
 * 复用既有特性键 `agg_payment`，升级为 1–5 格全自定义指纹快捷环：
 *  - 清单为空时保持小米原生 5 格不变；
 *  - 清单非空时按顺序展示前 [MAX_SLOTS] 项，支持应用、快捷方式（含本模块自带的聚合支付与全局识别）、
 *    活动、链接以及内置无图标系统动作（超级小爱 / 手电筒）。
 */
object FingerprintQuickOpen {

    /** 原生 `MiuiGxzwQuickOpenView` 半圆弧支持的最大槽位数。 */
    const val MAX_SLOTS = 5

    /** 有序清单键后缀。 */
    const val PREF_ITEMS = "items"

    /** 启动方式键后缀：`fullscreen` / `freeform`。 */
    const val PREF_LAUNCH_MODE = "launch_mode"

    const val LAUNCH_FULLSCREEN = "fullscreen"
    const val LAUNCH_FREEFORM = "freeform"

    /** 内置无桌面入口的系统动作前缀。 */
    const val ACTION_PREFIX = "action:"

    /** 内置动作：唤起超级小爱（同原生 1003 格）。 */
    const val ACTION_XIAOAI = "${ACTION_PREFIX}xiaoai"

    /** 内置动作：开关手电筒。 */
    const val ACTION_TORCH = "${ACTION_PREFIX}torch"

    /** 本模块静态快捷方式（直接复用 `shortcuts.xml` 定义）。 */
    const val MODULE_PACKAGE = "io.github.kotoriinsky.tsuzuri"
    const val SHORTCUT_AGG_PAYMENT = "$MODULE_PACKAGE/${AggPayment.SHORTCUT_ID}"
    const val SHORTCUT_GLOBAL_RECOGNITION = "$MODULE_PACKAGE/global_recognition"

    /**
     * 国行 `MiuiGxzwQuickOpenUtil.DEFAULT_ITEM_ID_LIST` 的顺序：
     * `[1001, 1002, 1003, 1005, 1004]`。
     *
     * 为避免 1–4 格时撞到 `1003`（系统会对 1003 额外检查 `com.miui.voiceassist` 安装态），
     * 1–4 格跳过 1003，只在满 5 格时纳入 1003；顺序严格与原生数组一致，保证弧上从左到右与清单顺序一致。
     */
    val NATIVE_SLOT_IDS: List<Int> = listOf(1001, 1002, 1003, 1005, 1004)

    fun activeSlotIds(count: Int): List<Int> = when (count.coerceIn(0, MAX_SLOTS)) {
        0 -> emptyList()
        1 -> listOf(1001)
        2 -> listOf(1001, 1002)
        3 -> listOf(1001, 1002, 1005)
        4 -> listOf(1001, 1002, 1005, 1004)
        else -> NATIVE_SLOT_IDS
    }

    /** 截断到有效槽位数（最多 5 格，过滤空白）。 */
    fun effectiveItems(items: List<String>): List<String> =
        items.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_SLOTS).toList()

    /** 是否为内置动作项（`action:...`）。 */
    fun isAction(raw: String): Boolean =
        raw.length > ACTION_PREFIX.length &&
            raw.regionMatches(0, ACTION_PREFIX, 0, ACTION_PREFIX.length, ignoreCase = true)

    /** 取出规范化后的动作 id（小写）；非动作项返回 null。 */
    fun actionId(raw: String): String? =
        if (isAction(raw)) raw.substring(ACTION_PREFIX.length).trim().lowercase().ifEmpty { null } else null

    /** 判断是否是本模块聚合支付快捷方式。 */
    fun isAggPaymentShortcut(raw: String): Boolean = raw.trim() == SHORTCUT_AGG_PAYMENT

    /** 判断是否是本模块全局识别快捷方式。 */
    fun isGlobalRecognitionShortcut(raw: String): Boolean = raw.trim() == SHORTCUT_GLOBAL_RECOGNITION

    /** 在清单内将第 [index] 项移动 [delta] 格（-1 左移，+1 右移）；越界时原样返回。 */
    fun moveSlot(items: List<String>, index: Int, delta: Int): List<String> {
        val target = index + delta
        if (index !in items.indices || target !in items.indices || index == target) return items
        val copy = items.toMutableList()
        val item = copy.removeAt(index)
        copy.add(target, item)
        return copy
    }
}
