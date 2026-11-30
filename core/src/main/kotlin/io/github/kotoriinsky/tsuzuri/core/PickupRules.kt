package io.github.kotoriinsky.tsuzuri.core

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

    class Rules(
        val revision: Int,
        /** 锚点词 → 码类型，按 JSON 顺序展开；顺序即优先级。 */
        val anchors: List<Pair<String, Kind>>,
        /** 只有 READY / PREPARING / DONE / CANCELLED 四个键。 */
        val status: Map<Status, List<String>>,
        /** 码形，任意一条整行匹配即算码。 */
        val shapes: List<Regex>,
        val placeSuffix: List<String>,
        val placeAnywhere: List<String>,
        val placeExclude: List<String>,
        val foodWords: List<String>,
        val drinkWords: List<String>,
        val brands: List<Brand>,
        /** 被跳过的条目路径（`shapes.bad`、`brands[3]`），进安装日志。 */
        val skipped: List<String>,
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

    val EMPTY = Rules(0, emptyList(), emptyMap(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList())

    private val loadedRules: Rules? = load()

    val builtin: Rules = loadedRules ?: EMPTY

    val loaded: Boolean get() = loadedRules != null

    /** 安装日志用：`r1 anchors=19 shapes=2 brands=33 skipped=0`，读不到时 `missing`。 */
    val summary: String
        get() = loadedRules?.let {
            "r${it.revision} anchors=${it.anchors.size} shapes=${it.shapes.size} brands=${it.brands.size} skipped=${it.skipped.size}"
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

        val shapes = ArrayList<Regex>()
        (root["shapes"] as? Map<*, *>).orEmpty().forEach { (k, v) ->
            val r = (v as? String)?.let { runCatching { Regex(it) }.getOrNull() }
            if (r == null) skipped += "shapes.$k" else shapes += r
        }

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
            skipped = skipped,
        )
    }

    private fun strings(v: Any?): List<String> = (v as? List<*>).orEmpty().filterIsInstance<String>().filter { it.isNotEmpty() }
}
