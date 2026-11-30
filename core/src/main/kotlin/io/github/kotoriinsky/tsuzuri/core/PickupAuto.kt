package io.github.kotoriinsky.tsuzuri.core

/**
 * 取码上岛的自动识别：离开白名单品牌的订单页时，用系统刚存下的 Task 快照识别一次（docs/104）。
 *
 * 这里只放「要不要看、认出来算不算、要不要上岛」的判定，零 Android 依赖；
 * 触发（`onTaskSnapshotChanged`）和取图（`getTaskSnapshot`）在 hook 层。
 *
 * 防误报学 ColorOS：**范围卡死**（品牌白名单 + 订单页确认），命中后直接上岛、不弹确认；
 * 点过「已取」的码当天不再弹。
 */
object PickupAuto {

    /** 子开关键名（`Keys.pref(Catalog.PICKUP_ISLAND, PREF)`），默认关。 */
    const val PREF = "auto"

    /** 同一个 Task 两次识别的最小间隔：来回切几次不重复跑 OCR。 */
    const val RESCAN_GAP_MS = 10_000L

    private const val DAY_MS = 86_400_000L

    /**
     * 品牌白名单在 `pickup_rules.json` 的 `brands`（docs/107）：只收餐饮 / 茶饮 / 咖啡 ——
     * 快递 App 首页常同时列出好几个取件码，自动挑一个反而误导；取件码走短信 / 通知解析。
     * 名字是公开事实，不来自任何厂商规则文件。
     *
     * Task 标题或应用名命中名字或别名时返回品牌名（别名也归到品牌名：`STARBUCKS` → `星巴克`），否则 null。
     */
    fun brandOf(taskLabel: String?, appLabel: String?): String? {
        for (raw in listOfNotNull(taskLabel, appLabel)) {
            val t = PickupIsland.normalize(raw)
            if (t.isEmpty()) continue
            PickupRules.builtin.brands.firstOrNull { b -> b.words.any { PickupIsland.normalize(it) in t } }?.let { return it.name }
        }
        return null
    }

    /**
     * 「已取」记录用的品牌键：同一品牌的 App 与小程序标题不同（`瑞幸咖啡` / `luckincoffee瑞幸咖啡`），
     * 白名单里认得的归到同一个品牌词，认不得的用标题本身。
     */
    fun brandKey(label: String): String = brandOf(label, null) ?: PickupIsland.brandName(label)

    /**
     * 自动识别比手动更严（手动是用户自己说「这页有码」）：
     *  - 券码不收：优惠券页不是取餐；
     *  - 只认出「订单号」时，必须同时认出状态词（制作中 / 请取餐…），否则多半是订单列表或支付结果页；
     *  - 页首状态是已完成 / 已取消的不收：那是翻出来的旧单。
     */
    fun accept(result: PickupIsland.Result): Boolean = when {
        // 已完成 / 已取消的旧单详情页：页面上也有码，但没什么可取的
        result.status.isFinal -> false
        else -> acceptKind(result)
    }

    private fun acceptKind(result: PickupIsland.Result): Boolean = when (result.kind) {
        PickupIsland.Kind.VOUCHER -> false
        PickupIsland.Kind.ORDER -> result.status != PickupIsland.Status.UNKNOWN
        else -> true
    }

    /** 本地日序号（[offsetMs] 是时区偏移），用来判断「当天」。 */
    fun dayOf(nowMs: Long, offsetMs: Int): Long = Math.floorDiv(nowMs + offsetMs, DAY_MS)

    enum class Decision {
        /** 上岛（新岛或状态 / 码变了，原地更新）。 */
        POST,

        /** 和岛上现在显示的一样，不动。 */
        SAME,

        /** 这个码今天点过「已取」。 */
        TAKEN,

        /** 不像订单页（[accept] 不通过）。 */
        REJECTED,
    }

    /**
     * 识别节流与「当天已取」记录。只在 SystemUI 主线程用；放内存里，SystemUI 重启即清空 ——
     * 最坏情况是重启后同一个码再弹一次，用不着为此新增持久化存储。
     */
    class Ledger {
        private val scannedAt = HashMap<Int, Long>()
        private val taken = HashMap<String, Long>()

        /** 这个 Task 现在该不该识别；返回 true 时同时记下本次时间。 */
        fun shouldScan(taskId: Int, nowMs: Long): Boolean {
            val last = scannedAt[taskId]
            if (last != null && nowMs - last in 0 until RESCAN_GAP_MS) return false
            scannedAt[taskId] = nowMs
            return true
        }

        /**
         * @param label 来源 Task 的标题（与上岛时的品牌来源一致）。
         * @param current 这个 Task 当前挂着的岛（码, 状态），没有则 null。
         */
        fun decide(
            label: String,
            result: PickupIsland.Result,
            day: Long,
            current: Pair<String, PickupIsland.Status>?,
        ): Decision = when {
            !accept(result) -> Decision.REJECTED
            taken[key(label, result.code)] == day -> Decision.TAKEN
            current != null && current.first == result.code && current.second == result.status -> Decision.SAME
            else -> Decision.POST
        }

        fun markTaken(label: String, code: String, day: Long) {
            taken[key(label, code)] = day
            // 只留当天的，免得一直涨
            taken.entries.removeIf { it.value != day }
        }

        fun forget(taskId: Int) {
            scannedAt.remove(taskId)
        }

        fun clear() {
            scannedAt.clear()
            taken.clear()
        }

        private fun key(label: String, code: String) =
            PickupIsland.normalize(brandKey(label)) + "|" + PickupIsland.normalize(code)
    }
}
