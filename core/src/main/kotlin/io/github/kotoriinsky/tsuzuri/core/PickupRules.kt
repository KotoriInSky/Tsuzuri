package io.github.kotoriinsky.tsuzuri.core

import io.github.kotoriinsky.tsuzuri.core.PickupIsland.Glyph
import io.github.kotoriinsky.tsuzuri.core.PickupIsland.Kind
import io.github.kotoriinsky.tsuzuri.core.PickupIsland.Status

/**
 * 取码规则（docs/107）：词表、码形、品牌放在 `pickup_rules.json`，算法留在 [PickupIsland] / [PickupAuto]。
 *
 * 加载策略照 [BuiltinRules]：读不到或整份解析失败时 [loaded] 为 false、规则为空 ——
 * 取码认不出任何东西，但不会让 SystemUI / 传送门在类初始化时崩掉。安装日志带 [summary]。
 * 单条坏了（正则编译不过、品类不认识、缺名字）只跳过那一条，记进 [Rules.skipped]。
 *
 * 词表里几个反直觉的词（JSON 不能写注释，记在这里）：
 *  - `done` 里的「已完成」：以前算可取，11-28 的瑞幸旧单（页首大字「已完成」）在 11-30 被当成「请取餐」上了岛；
 *    支付结果页的「支付已完成」由 [PickupIsland.statusOf] 排除。
 *  - `done` 里的「准备完毕」：麦当劳 App 与支付宝小程序的完成态是「订单已准备完毕，喜欢您再来」（2026-11-30 真机）。
 *  - `anchors` 顺序即优先级，`order`（订单号）垫底：同屏有更具体的锚点时它只当兜底。
 *  - `place.anywhere`：驿站 / 柜机名常以门牌号结尾（「菜鸟驿站东区3号」），出现在任何位置都算。
 */
object PickupRules {

    private const val RESOURCE = "/io/github/kotoriinsky/tsuzuri/core/pickup_rules.json"
    private const val SCHEMA = 1

    data class Brand(val id: String, val name: String, val aliases: List<String>) {
        /** 名字在前，别名在后：按这个顺序做包含匹配。 */
        val words: List<String> get() = listOf(name) + aliases
    }

    /**
     * 短信 / 通知来源（docs/107 §7）。按短信【签名】（整串相等）或通知包名认。
     * [lead] 是这个来源**额外**的引导词，和 `vocab.text.lead` 一起用（美团的「使用 1234 取件」）。
     */
    data class Source(
        val id: String,
        val name: String,
        val signs: List<String>,
        val packages: List<String>,
        val kind: Kind,
        val glyph: Glyph,
        val lead: List<String>,
    )

    class Rules(
        val revision: Int = 0,
        /** 锚点词 → 码类型，按 JSON 顺序展开；顺序即优先级。 */
        val anchors: List<Pair<String, Kind>> = emptyList(),
        /** 只有 READY / PREPARING / DONE / CANCELLED 四个键。 */
        val status: Map<Status, List<String>> = emptyMap(),
        /** 页面 OCR 的码形（`vocab.page.shapes`，没写时为全部码形），任意一条整行匹配即算码。 */
        val shapes: List<Regex> = emptyList(),
        val placeSuffix: List<String> = emptyList(),
        val placeAnywhere: List<String> = emptyList(),
        val placeExclude: List<String> = emptyList(),
        val foodWords: List<String> = emptyList(),
        val drinkWords: List<String> = emptyList(),
        val brands: List<Brand> = emptyList(),
        /** 短信 / 通知的码形（`vocab.text.shapes`）。 */
        val textShapes: List<Regex> = emptyList(),
        /** 码紧跟其后的引导词。 */
        val textLead: List<String> = emptyList(),
        /** 地点的起始词（「已到」「至」）与结束词（「取件」「领取」）。 */
        val textPlaceAfter: List<String> = emptyList(),
        val textPlaceUntil: List<String> = emptyList(),
        /** 终态词：这类短信不新上岛。 */
        val textDone: List<String> = emptyList(),
        /** 出现即整条不认（验证码短信）。 */
        val textReject: List<String> = emptyList(),
        val sources: List<Source> = emptyList(),
        /** 被跳过的条目路径（`shapes.bad`、`brands[3]`），进安装日志。 */
        val skipped: List<String> = emptyList(),
    ) {
        fun statusWords(s: Status): List<String> = status[s].orEmpty()
    }

    // 必须在 [loadedRules] 之前初始化：object 的属性按书写顺序初始化，load() 会用到它
    private val STATUS_KEYS = mapOf(
        "ready" to Status.READY,
        "preparing" to Status.PREPARING,
        "done" to Status.DONE,
        "cancelled" to Status.CANCELLED,
    )

    val EMPTY = Rules()

    private val loadedRules: Rules? = load()

    val builtin: Rules = loadedRules ?: EMPTY

    val loaded: Boolean get() = loadedRules != null

    /** 安装日志用：`r1 anchors=19 shapes=2 brands=33 skipped=0`，读不到时 `missing`。 */
    val summary: String
        get() = loadedRules?.let {
            "r${it.revision} anchors=${it.anchors.size} shapes=${it.shapes.size} brands=${it.brands.size} " +
                "sources=${it.sources.size} skipped=${it.skipped.size}"
        } ?: "missing"

    private fun load(): Rules? = try {
        PickupRules::class.java.getResourceAsStream(RESOURCE)
            ?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?.let(::parse)
    } catch (_: Throwable) {
        null
    }

    /** 解析一份规则；不是 JSON 对象或 `schema` 不认识时返回 null。 */
    fun parse(text: String): Rules? {
        val root = MiniJson.parse(text) as? Map<*, *> ?: return null
        if ((root["schema"] as? Double)?.toInt() != SCHEMA) return null
        val skipped = ArrayList<String>()
        val vocab = root["vocab"] as? Map<*, *>

        val anchors = ArrayList<Pair<String, Kind>>()
        (vocab?.get("anchors") as? List<*>).orEmpty().forEachIndexed { i, e ->
            val m = e as? Map<*, *>
            val kind = (m?.get("kind") as? String)?.let { id -> Kind.entries.firstOrNull { it.id == id } }
            val words = strings(m?.get("words"))
            if (kind == null || words.isEmpty()) skipped += "vocab.anchors[$i]" else words.forEach { anchors += it to kind }
        }

        val status = HashMap<Status, List<String>>()
        (vocab?.get("status") as? Map<*, *>).orEmpty().forEach { (k, v) ->
            val s = STATUS_KEYS[k]
            if (s == null) skipped += "vocab.status.$k" else status[s] = strings(v)
        }

        val named = LinkedHashMap<String, Regex>()
        (root["shapes"] as? Map<*, *>).orEmpty().forEach { (k, v) ->
            val r = (v as? String)?.let { runCatching { Regex(it) }.getOrNull() }
            if (r == null) skipped += "shapes.$k" else named[k.toString()] = r
        }
        fun pick(path: String, names: Any?): List<Regex>? = (names as? List<*>)?.mapNotNull { n ->
            named[n as? String] ?: null.also { skipped += "$path.$n" }
        }
        val page = vocab?.get("page") as? Map<*, *>
        val shapes = pick("vocab.page.shapes", page?.get("shapes")) ?: named.values.toList()
        val text = vocab?.get("text") as? Map<*, *>
        val textShapes = pick("vocab.text.shapes", text?.get("shapes")).orEmpty()

        val brands = ArrayList<Brand>()
        (root["brands"] as? List<*>).orEmpty().forEachIndexed { i, e ->
            val m = e as? Map<*, *>
            val name = (m?.get("name") as? String)?.takeIf { it.isNotBlank() }
            if (name == null) {
                skipped += "brands[$i]"
            } else {
                brands += Brand((m["id"] as? String) ?: name, name, strings(m["aliases"]))
            }
        }

        val sources = ArrayList<Source>()
        (root["sources"] as? List<*>).orEmpty().forEachIndexed { i, e ->
            val m = e as? Map<*, *>
            val name = (m?.get("name") as? String)?.takeIf { it.isNotBlank() }
            val kind = (m?.get("kind") as? String)?.let { id -> Kind.entries.firstOrNull { it.id == id } }
            val signs = strings(m?.get("signs"))
            val packages = strings(m?.get("packages"))
            if (m == null || name == null || kind == null || (signs.isEmpty() && packages.isEmpty())) {
                skipped += "sources[$i]"
            } else {
                val glyph = (m["glyph"] as? String)?.let { id -> Glyph.entries.firstOrNull { it.id == id } } ?: glyphOf(kind)
                sources += Source((m["id"] as? String) ?: name, name, signs, packages, kind, glyph, strings(m["lead"]))
            }
        }

        val place = vocab?.get("place") as? Map<*, *>
        val glyph = vocab?.get("glyphWords") as? Map<*, *>
        return Rules(
            revision = (root["revision"] as? Double)?.toInt() ?: 0,
            anchors = anchors,
            status = status,
            shapes = shapes,
            placeSuffix = strings(place?.get("suffix")),
            placeAnywhere = strings(place?.get("anywhere")),
            placeExclude = strings(place?.get("exclude")),
            foodWords = strings(glyph?.get("food")),
            drinkWords = strings(glyph?.get("drink")),
            brands = brands,
            textShapes = textShapes,
            textLead = strings(text?.get("lead")),
            textPlaceAfter = strings(text?.get("placeAfter")),
            textPlaceUntil = strings(text?.get("placeUntil")),
            textDone = strings(text?.get("done")),
            textReject = strings(text?.get("reject")),
            sources = sources,
            skipped = skipped,
        )
    }

    /** 来源没写品类图标时按码类型给：取件 → 包裹，排队 / 券 → 票券，其余 → 餐食。 */
    private fun glyphOf(kind: Kind): Glyph = when (kind) {
        Kind.PARCEL -> Glyph.PARCEL
        Kind.QUEUE, Kind.VOUCHER -> Glyph.TICKET
        Kind.MEAL, Kind.ORDER -> Glyph.FOOD
    }

    private fun strings(v: Any?): List<String> = (v as? List<*>).orEmpty().filterIsInstance<String>().filter { it.isNotEmpty() }
}
