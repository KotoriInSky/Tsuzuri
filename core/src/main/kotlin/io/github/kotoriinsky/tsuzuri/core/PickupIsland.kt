package io.github.kotoriinsky.tsuzuri.core

import kotlin.math.abs
import kotlin.math.max

/**
 * 「取码上岛」：手动触发时识别当前屏幕上的取餐码 / 取件码 / 排队号，上超级岛。
 *
 * 链路（与全局识别同构，见 docs/102 §2.7）：
 * 磁贴 / 快捷方式 → SystemUI（[ACTION_TRIGGER]，只受理本模块 uid）记下前台 Task →
 * 传送门（[ACTION_CAPTURE]）截整屏 + 端侧 OCR → 按行交给 [extract] →
 * 结果经 [ACTION_RESULT] 回到 SystemUI，按展开态模版 11 上岛。
 *
 * 这里只放纯算法与契约，零 Android 依赖。规则来自 2026-11-29 三张真机页面
 * （瑞幸小程序 / 瑞幸 App「取餐码」在码**下方**，麦当劳 App「订单号」在码**上方**），
 * 只按「锚点词邻近 + 字号最大 + 码形」打分，不依赖任何品牌规则。
 */
object PickupIsland {

    const val ACTION_TRIGGER = "io.github.kotoriinsky.tsuzuri.action.PICKUP_ISLAND"
    const val ACTION_CAPTURE = "io.github.kotoriinsky.tsuzuri.PICKUP_ISLAND_CAPTURE"
    const val ACTION_RESULT = "io.github.kotoriinsky.tsuzuri.PICKUP_ISLAND_RESULT"

    /** [ACTION_TRIGGER]：由快捷方式触发时为 true，不收控制中心、只等跳板退场。 */
    const val EXTRA_INSTANT = "instant"

    /** 请求序号：SystemUI 发出、传送门原样带回，用来把结果对回发起时记下的 Task。 */
    const val EXTRA_REQUEST = "request"
    const val EXTRA_CODE = "code"
    const val EXTRA_KIND = "kind"
    const val EXTRA_STATUS = "status"
    const val EXTRA_GLYPH = "glyph"
    const val EXTRA_PLACE = "place"

    /** [ACTION_CAPTURE]：自动识别时带上 taskId，传送门改用这个 Task 的系统快照，不截整屏。 */
    const val EXTRA_TASK = "task"

    /** [ACTION_CAPTURE]：只叫醒传送门进程，不识别（进入白名单品牌时预热，离开时省掉冷启动）。 */
    const val EXTRA_WARM = "warm"

    const val COLLAPSE_WAIT_MS = 450L
    const val INSTANT_WAIT_MS = 120L

    /** 传送门迟迟不回（进程没拉起来、OCR 卡住）时 SystemUI 放弃等待的时限。 */
    const val RESULT_TIMEOUT_MS = 8_000L

    enum class Kind(val id: String, val label: String) {
        MEAL("meal", "取餐码"),
        PARCEL("parcel", "取件码"),
        QUEUE("queue", "排队号"),
        ORDER("order", "订单号"),
        VOUCHER("voucher", "券码"),
        ;

        companion object {
            fun of(id: String?): Kind = entries.firstOrNull { it.id == id } ?: MEAL
        }
    }

    enum class Status(val id: String) {
        PREPARING("preparing"),
        READY("ready"),

        /** 终态：已取 / 已完成。自动识别不上岛（旧订单详情页也是这个样子）。 */
        DONE("done"),

        /** 终态：已取消 / 已退款。 */
        CANCELLED("cancelled"),
        UNKNOWN("unknown"),
        ;

        val isFinal: Boolean get() = this == DONE || this == CANCELLED

        companion object {
            fun of(id: String?): Status = entries.firstOrNull { it.id == id } ?: UNKNOWN
        }
    }

    /** 码号左侧的品类图标（模版 11 强调图文的功能图标）。 */
    enum class Glyph(val id: String) {
        DRINK("drink"),
        FOOD("food"),
        PARCEL("parcel"),
        TICKET("ticket"),
        ;

        companion object {
            fun of(id: String?): Glyph = entries.firstOrNull { it.id == id } ?: FOOD
        }
    }

    /** OCR 的一行：文字 + 屏幕坐标（像素）。 */
    data class Line(val text: String, val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val height: Float get() = bottom - top
        val centerX: Float get() = (left + right) / 2f
        val centerY: Float get() = (top + bottom) / 2f
    }

    data class Result(
        val code: String,
        val kind: Kind,
        val status: Status,
        val glyph: Glyph = glyphOf(kind, emptyList()),
        /** 门店 / 驿站 / 柜机，页面上认得出才有。 */
        val place: String? = null,
    )

    /**
     * 锚点词 → 码类型。顺序即优先级：同一屏既有「取餐码」又有「订单号」时，订单号只当兜底锚点。
     */
    private val ANCHORS: List<Pair<String, Kind>> = listOf(
        "取餐码" to Kind.MEAL, "取餐号" to Kind.MEAL, "取单码" to Kind.MEAL, "取单号" to Kind.MEAL,
        "取茶号" to Kind.MEAL, "取杯号" to Kind.MEAL, "取餐编号" to Kind.MEAL,
        "取件码" to Kind.PARCEL, "取货码" to Kind.PARCEL, "提货码" to Kind.PARCEL, "取件号" to Kind.PARCEL,
        "排队号" to Kind.QUEUE, "排号" to Kind.QUEUE, "叫号" to Kind.QUEUE, "等位号" to Kind.QUEUE, "排队码" to Kind.QUEUE,
        "核销码" to Kind.VOUCHER, "券码" to Kind.VOUCHER,
        "订单号" to Kind.ORDER,
    )

    private val READY_WORDS = listOf(
        "请取餐", "待取餐", "可取餐", "已出餐", "制作完成", "待取件", "已到站", "待自提", "请就餐", "请入座",
    )

    /**
     * 终态词。「已完成」以前算在可取里，结果 11-28 的瑞幸旧单（页首大字「已完成」）
     * 在 11-30 被当成「请取餐」自动上了岛。支付结果页的「支付已完成」不算。
     */
    // 「准备完毕」：麦当劳 App 与支付宝小程序的完成态是一句话「订单已准备完毕，喜欢您再来」（2026-11-30 真机）
    private val DONE_WORDS = listOf("已完成", "已取餐", "取餐成功", "已核销", "已签收", "已取件", "订单完成", "准备完毕")
    private val CANCELLED_WORDS = listOf("已取消", "已退款", "退款中", "退款成功", "已关闭", "已退单")
    private val PREPARING_WORDS = listOf(
        "制作中", "配餐中", "备餐中", "准备中", "出餐中", "排队中", "等待制作", "已接单", "确认中",
    )

    private val PARCEL_CODE = Regex("""^\d{1,3}-\d{1,3}-\d{2,6}$""")
    private val PLAIN_CODE = Regex("""^[A-Z]{0,2}\d{2,8}$""")

    /** 码比锚点高出的倍数上限（以两者较高的那个字高为单位）。真机：瑞幸 1.1、麦当劳 1.4。 */
    private const val MAX_GAP_RATIO = 3.5f

    /**
     * 从整屏 OCR 行里取码。[topInset] 以上（状态栏 / 超级岛区域）的行一律不看：
     * 截屏会把已经挂着的岛也截进去（2026-11-29 实测把小爱岛的「326」读进来过）。
     * 没有任何锚点词时返回 null —— 手动触发也不猜一个「最大的数字」，宁可提示没找到。
     */
    fun extract(lines: List<Line>, topInset: Float = 0f): Result? {
        val body = lines.filter { it.top >= topInset && it.text.isNotBlank() }
        val anchors = body.mapNotNull { line -> anchorOf(line.text)?.let { line to it } }
        if (anchors.isEmpty()) return null
        // 订单号只在没有更具体的锚点时才用
        val specific = anchors.filter { it.second != Kind.ORDER }.ifEmpty { anchors }

        var best: Triple<String, Kind, Float>? = null
        for ((anchor, kind) in specific) {
            // 同一行里「取餐码：A108」这种写法
            inlineCode(anchor.text)?.let { code ->
                val score = anchor.height * 2f + 20f
                if (best == null || score > best!!.third) best = Triple(code, kind, score)
            }
            for (cand in body) {
                if (cand === anchor) continue
                val code = codeOf(cand.text) ?: continue
                val unit = max(anchor.height, cand.height)
                val dy = abs(cand.centerY - anchor.centerY)
                if (dy > unit * MAX_GAP_RATIO) continue
                val dx = abs(cand.centerX - anchor.centerX)
                val score = cand.height * 2f - dy - dx * 0.3f
                if (best == null || score > best!!.third) best = Triple(code, kind, score)
            }
        }
        val (code, kind) = best?.let { it.first to it.second } ?: return null
        return Result(code, kind, statusOf(body, kind), glyphOf(kind, body), placeOf(body))
    }

    /** 状态取页面上**字最大**的那个状态词：进度条上三个词都在时，真状态是页首的大字。 */
    fun statusOf(lines: List<Line>, kind: Kind): Status {
        var best: Pair<Status, Float>? = null
        for (line in lines) {
            val t = normalize(line.text)
            val s = when {
                CANCELLED_WORDS.any { it in t } -> Status.CANCELLED
                "支付" !in t && DONE_WORDS.any { it in t } -> Status.DONE
                PREPARING_WORDS.any { it in t } -> Status.PREPARING
                READY_WORDS.any { it in t } -> Status.READY
                else -> continue
            }
            if (best == null || line.height > best.second) best = s to line.height
        }
        return best?.first ?: if (kind == Kind.PARCEL) Status.READY else Status.UNKNOWN
    }

    private val FOOD_WORDS = listOf("堡", "鸡", "薯条", "饭", "面", "套餐", "派", "披萨", "粉", "饺", "粥", "便当")
    private val DRINK_WORDS = listOf("咖啡", "拿铁", "美式", "奶茶", "茶饮", "果茶", "柠檬茶", "饮品", "奶昔", "冰沙")

    /** 品类：取件 → 包裹，排队 / 券 → 票券；取餐看页面上的商品，有吃的就算餐食，只有喝的才算饮品。 */
    fun glyphOf(kind: Kind, lines: List<Line>): Glyph = when (kind) {
        Kind.PARCEL -> Glyph.PARCEL
        Kind.QUEUE, Kind.VOUCHER -> Glyph.TICKET
        Kind.MEAL, Kind.ORDER -> {
            val all = lines.joinToString("") { normalize(it.text) }
            when {
                FOOD_WORDS.any { it in all } -> Glyph.FOOD
                DRINK_WORDS.any { it in all } -> Glyph.DRINK
                else -> Glyph.FOOD
            }
        }
    }

    private val PLACE_SUFFIX = listOf("餐厅", "门店", "驿站", "快递柜", "自提柜", "自提点", "服务站", "代收点", "取件点", "店")
    /** 驿站 / 柜机名常以门牌号结尾（「菜鸟驿站东区3号」），出现在任何位置都算。 */
    private val PLACE_ANYWHERE = listOf("驿站", "快递柜", "自提柜", "丰巢")
    private val PLACE_EXCLUDE =listOf("订单", "时间", "优惠", "券", "电话", "下单", "领取", "评价", "发票", "商店")

    /**
     * 地点：以「餐厅 / 店 / 驿站 / 快递柜…」结尾的一行（去掉行尾的 `>` 箭头），取最靠上的那个。
     * 真机：麦当劳 `麦当劳南京东南大学九龙湖校区餐厅>`。认不出返回 null —— 宁缺不错。
     */
    fun placeOf(lines: List<Line>): String? = lines.sortedBy { it.top }.firstNotNullOfOrNull { line ->
        val t = normalize(line.text).trimEnd('>', '›', '〉', '）').trimEnd()
        t.takeIf { s ->
            s.length in 4..30 &&
                (PLACE_SUFFIX.any { s.endsWith(it) } || PLACE_ANYWHERE.any { it in s }) &&
                PLACE_EXCLUDE.none { it in s }
        }
    }

    /** 展示用地点：去掉开头重复的品牌名（`麦当劳南京…餐厅` → `南京…餐厅`），超长交给系统省略号。 */
    fun placeLabel(place: String, brand: String): String {
        val b = brand.trim()
        val stripped = if (b.isNotEmpty() && place.startsWith(b) && place.length > b.length + 1) place.substring(b.length) else place
        return stripped.trimStart('·', '-', '|', ' ')
    }

    /** 大岛 B 区放得下的码：官方建议 ≤4 字；取件码取最后一段，超长取尾 4 位。 */
    fun islandCode(code: String): String = when {
        '-' in code -> code.substringAfterLast('-')
        code.length > 6 -> code.takeLast(4)
        else -> code
    }

    /** 展开态底栏的状态词（≤3 字）。 */
    fun statusLabel(kind: Kind, status: Status): String = when (kind) {
        Kind.PARCEL -> "待取件"
        Kind.VOUCHER -> "待使用"
        Kind.QUEUE -> if (status == Status.READY) "请就餐" else "排队中"
        else -> when (status) {
            Status.READY -> "请取餐"
            Status.PREPARING -> "制作中"
            Status.DONE -> "已完成"
            Status.CANCELLED -> "已取消"
            Status.UNKNOWN -> "待取餐"
        }
    }

    /**
     * 小程序 Task 标题常是「拼音/英文 + 中文名」（真机：`luckincoffee瑞幸咖啡`），只留中文部分；
     * 纯英文或本就以中文开头的原样返回。
     */
    fun brandName(label: String): String {
        val t = label.trim()
        val firstCjk = t.indexOfFirst { it.code in 0x4E00..0x9FFF }
        if (firstCjk <= 0) return t
        val head = t.substring(0, firstCjk)
        return if (head.all { it.code < 0x80 }) t.substring(firstCjk).trim() else t
    }

    /**
     * 黑底岛上的码号颜色：从品牌图标取到的主色常常很深（真机：瑞幸取到 `#222872`，在黑岛上看不清），
     * 相对亮度低于 [MIN_ISLAND_LUMINANCE] 时按比例向白色混，直到够亮。解析不了返回 null。
     */
    fun islandAccent(hex: String): String? {
        val c = hex.removePrefix("#").takeIf { it.length == 6 }?.toLongOrNull(16)?.toInt() ?: return null
        var r = (c shr 16 and 0xFF).toDouble()
        var g = (c shr 8 and 0xFF).toDouble()
        var b = (c and 0xFF).toDouble()
        var step = 0
        while (luminance(r, g, b) < MIN_ISLAND_LUMINANCE && step < 20) {
            r += (255 - r) * 0.15
            g += (255 - g) * 0.15
            b += (255 - b) * 0.15
            step++
        }
        return "#%02X%02X%02X".format(r.toInt(), g.toInt(), b.toInt())
    }

    /** 黑底上可读的最低相对亮度（WCAG 定义）。 */
    private const val MIN_ISLAND_LUMINANCE = 0.3

    private fun luminance(r: Double, g: Double, b: Double): Double {
        fun ch(v: Double): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * ch(r) + 0.7152 * ch(g) + 0.0722 * ch(b)
    }

    /**
     * 诊断用：页面上出现了哪些**词表里的**锚点词 / 状态词、有几行像码。只回固定词表里的词和计数，
     * 不带页面原文，可以进日志（认不出码时用来判断是缺词还是坐标对不上）。
     */
    fun diagnose(lines: List<Line>): String {
        val texts = lines.map { normalize(it.text) }
        val anchors = ANCHORS.map { it.first }.filter { w -> texts.any { w in it } }
        val status = (CANCELLED_WORDS + DONE_WORDS + PREPARING_WORDS + READY_WORDS).filter { w -> texts.any { w in it } }
        val codes = lines.count { codeOf(it.text) != null }
        return "锚点=$anchors 状态=$status 像码=$codes"
    }

    internal fun anchorOf(text: String): Kind? {
        val t = normalize(text)
        return ANCHORS.firstOrNull { it.first in t }?.second
    }

    /** 整行就是一个码时返回它；带星号遮挡、价格、时间、日期一律不是码。 */
    internal fun codeOf(text: String): String? {
        val t = normalize(text)
        if ('*' in t) return null
        return t.takeIf { PARCEL_CODE.matches(it) || PLAIN_CODE.matches(it) }
    }

    private fun inlineCode(text: String): String? {
        val t = normalize(text)
        val anchor = ANCHORS.firstOrNull { it.first in t }?.first ?: return null
        val tail = t.substringAfter(anchor).trimStart(':', '：', '是', '为')
        return codeOf(tail)
    }

    /** 全角转半角、去空白，大写字母。 */
    internal fun normalize(text: String): String = buildString {
        for (c in text) {
            val h = when (c) {
                '　' -> ' '
                in '！'..'～' -> (c.code - 0xFEE0).toChar()
                else -> c
            }
            if (!h.isWhitespace()) append(h.uppercaseChar())
        }
    }
}
