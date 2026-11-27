package io.github.kotoriinsky.tsuzuri.core

/**
 * 锁屏长按指纹快捷环（`agg_payment`）的纯契约逻辑 —— 可脱离 Android 单测。
 *
 * - 支持 **5 个固定弧形位置自由放置**（0..4 从左到右）：任意位置可放空或填入快捷项；
 * - 全部 5 个位置都为空时，表示「系统默认」（透传 MIUI 原生 5 格，不接管）；
 * - 空位在 [OrderedItems] 持久化中以带槽位编号的哨兵 `slot:empty:<0..4>` 表达，
 *   保证经过 `OrderedItems.encode/decode` 的 `.distinct()` 后仍完整保留 5 个槽位坐标，
 *   且向后兼容旧版紧凑列表（自动按序填充到 0..n-1，尾部补空）。
 */
object FingerprintQuickOpen {

    const val MAX_SLOTS = 5

    /** 有序槽位清单键后缀（`agg_payment.items`）。 */
    const val PREF_ITEMS = "items"

    /** 启动方式键后缀（`agg_payment.launch_mode`）。 */
    const val PREF_LAUNCH_MODE = "launch_mode"

    const val LAUNCH_FULLSCREEN = "fullscreen"
    const val LAUNCH_FREEFORM = "freeform"

    /** 空位持久化哨兵前缀（拼接槽位下标 0..4，避免被 OrderedItems.distinct() 折叠）。 */
    const val EMPTY_SLOT_PREFIX = "slot:empty:"

    /** 内置动作项前缀（锁屏指纹快捷专属，不属于某个可启动 Activity）。 */
    const val ACTION_PREFIX = "action:"

    /** 超级小爱（沿用原生 `XiaoaiItem` 的 `ASSIST` 服务拉起）。 */
    const val ACTION_XIAOAI = "${ACTION_PREFIX}xiaoai"

    /** 手电筒开关（SystemUI 侧通过 `CameraManager.setTorchMode` 切换）。 */
    const val ACTION_TORCH = "${ACTION_PREFIX}torch"

    /** 模块自身包名，用于复用静态快捷方式。 */
    const val MODULE_PACKAGE = "io.github.kotoriinsky.tsuzuri"

    /** 既有静态快捷方式：聚合支付小窗（`ui/src/main/res/xml/shortcuts.xml`）。 */
    const val SHORTCUT_AGG_PAYMENT = "$MODULE_PACKAGE/agg_payment"

    /** 既有静态快捷方式：全局识别（`ui/src/main/res/xml/shortcuts.xml`）。 */
    const val SHORTCUT_GLOBAL_RECOGNITION = "$MODULE_PACKAGE/global_recognition"

    /**
     * CN 版 `MiuiGxzwQuickOpenUtil.DEFAULT_ITEM_ID_LIST` 原生槽位顺序（从左到右 5 格）。
     */
    val DEFAULT_SLOT_IDS: List<Int> = listOf(1001, 1002, 1003, 1005, 1004)

    fun emptySlotToken(index: Int): String = "$EMPTY_SLOT_PREFIX$index"

    fun isEmptySlot(key: String): Boolean = key.startsWith(EMPTY_SLOT_PREFIX)

    fun isAction(key: String): Boolean = key.startsWith(ACTION_PREFIX)

    fun actionId(key: String): String? =
        if (isAction(key)) key.removePrefix(ACTION_PREFIX).ifEmpty { null } else null

    fun isAggPaymentShortcut(key: String): Boolean = key == SHORTCUT_AGG_PAYMENT

    fun isGlobalRecognitionShortcut(key: String): Boolean = key == SHORTCUT_GLOBAL_RECOGNITION

    /**
     * 将存储列表解码为固定 5 格（`null` 表示该位置留空）。
     * 向后兼容不含 `slot:empty:*` 的旧版紧凑列表：旧项依次落在 0..n-1，其余为 `null`。
     */
    fun decodeSlots(raw: List<String>): List<String?> {
        val out = MutableList<String?>(MAX_SLOTS) { null }
        val seen = HashSet<String>(MAX_SLOTS)
        var idx = 0
        for (entry in raw) {
            if (idx >= MAX_SLOTS) break
            val trimmed = entry.trim()
            if (trimmed.isEmpty()) continue
            if (isEmptySlot(trimmed)) {
                out[idx] = null
                idx++
            } else if (seen.add(trimmed)) {
                out[idx] = trimmed
                idx++
            }
        }
        return out
    }

    /**
     * 将固定 5 格编码为持久化列表：
     *  - 全部为空 → 返回空列表（写入侧删键，表示「系统默认」）；
     *  - 至少有 1 项 → 输出长度 5 的列表，空位写入 `slot:empty:<index>`。
     */
    fun encodeSlots(slots: List<String?>): List<String> {
        val norm = MutableList<String?>(MAX_SLOTS) { i ->
            slots.getOrNull(i)?.trim()?.takeIf { it.isNotEmpty() && !isEmptySlot(it) }
        }
        if (norm.all { it == null }) return emptyList()
        return List(MAX_SLOTS) { i -> norm[i] ?: emptySlotToken(i) }
    }

    fun hasAnySlot(slots: List<String?>): Boolean = slots.any { it != null }

    /** 提取当前已填入的真实项（过滤空位哨兵，最多 5 项）。 */
    fun filledKeys(raw: List<String>): List<String> = decodeSlots(raw).filterNotNull()

    /** 兼容旧调用：等价于 [filledKeys]。 */
    fun effectiveItems(raw: List<String>): List<String> = filledKeys(raw)

    /** 交换任意两个槽位（已填↔已填互换，已填↔空位自由移动）。 */
    fun swapSlots(slots: List<String?>, from: Int, to: Int): List<String?> {
        val norm = MutableList<String?>(MAX_SLOTS) { slots.getOrNull(it) }
        if (from !in 0 until MAX_SLOTS || to !in 0 until MAX_SLOTS || from == to) return norm
        val tmp = norm[from]
        norm[from] = norm[to]
        norm[to] = tmp
        return norm
    }

    /**
     * 将 [key] 放入指定空位 [preferredSlot]；若该位置无效或已占用则顺延到首个空位。
     * 若 [key] 已存在或 5 格已满，保持原样。
     */
    fun placeInSlot(slots: List<String?>, key: String, preferredSlot: Int? = null): List<String?> {
        val clean = key.trim()
        val norm = MutableList<String?>(MAX_SLOTS) { slots.getOrNull(it) }
        if (clean.isEmpty() || isEmptySlot(clean) || clean in norm) return norm
        val target = when {
            preferredSlot != null && preferredSlot in 0 until MAX_SLOTS && norm[preferredSlot] == null -> preferredSlot
            else -> norm.indexOfFirst { it == null }
        }
        if (target >= 0) norm[target] = clean
        return norm
    }

    /** 清空指定下标槽位，其余槽位位置保持不变。 */
    fun clearSlot(slots: List<String?>, index: Int): List<String?> {
        val norm = MutableList<String?>(MAX_SLOTS) { slots.getOrNull(it) }
        if (index in 0 until MAX_SLOTS) norm[index] = null
        return norm
    }

    /** 按键值移除对应槽位，其余槽位位置保持不变。 */
    fun removeKey(slots: List<String?>, key: String): List<String?> {
        val norm = MutableList<String?>(MAX_SLOTS) { slots.getOrNull(it) }
        val idx = norm.indexOf(key)
        if (idx >= 0) norm[idx] = null
        return norm
    }

    /** 给定真实项数量（1..5）返回前 N 个 MIUI 槽位 ID（紧凑模式辅助）。 */
    fun activeSlotIds(count: Int): List<Int> =
        DEFAULT_SLOT_IDS.take(count.coerceIn(0, MAX_SLOTS))

    fun moveSlot(items: List<String>, index: Int, delta: Int): List<String> {
        val target = index + delta
        if (index !in items.indices || target !in items.indices || delta == 0) return items
        val out = items.toMutableList()
        val moved = out.removeAt(index)
        out.add(target, moved)
        return out
    }
}
