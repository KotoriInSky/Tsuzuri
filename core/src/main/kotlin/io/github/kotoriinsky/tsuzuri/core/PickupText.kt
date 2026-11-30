package io.github.kotoriinsky.tsuzuri.core

import io.github.kotoriinsky.tsuzuri.core.PickupIsland.Glyph
import io.github.kotoriinsky.tsuzuri.core.PickupIsland.Kind

/**
 * 取码入口 B：从短信 / 通知的**纯文本**里抽取件码（docs/107 §7）。没有版面，所以不走
 * [PickupIsland.extract] 的「锚点 + 坐标」打分，改用「来源 → 引导词 → 码形」：
 *
 * 1. 认来源：短信【签名】整串等于某个来源的 `signs`，或通知包名在它的 `packages` 里。
 *    **认不出来源一律不认**（docs/107 §12 第 4 条：没有通用兜底上岛）；
 * 2. 码：引导词（「取件码」「凭」…）后面紧跟的 `[A-Z0-9-]` 串，整串符合某个码形才算；
 *    码后面跟着「, 」「、」再来一个码的，一起收（「请凭 A, B 到…取件」）；
 * 3. 地点：「已到 / 至 / 到…」之后、「，」或「取件 / 领取…」之前的那段；
 * 4. 终态：出现「已被取出」等词时 [Hit.final] = true，调用方不新上岛。
 *
 * 零 Android 依赖；词表和码形全在 `pickup_rules.json`。
 */
object PickupText {

    /** 子开关键名（`Keys.pref(Catalog.PICKUP_ISLAND, PREF)`），默认关。 */
    const val PREF = "sms"

    data class Hit(
        val sourceId: String,
        /** 岛上显示的来源名（「菜鸟驿站」）。 */
        val name: String,
        /** 按原文顺序、去重；岛上显示第一个，其余算「+N」。 */
        val codes: List<String>,
        val kind: Kind,
        val glyph: Glyph,
        val place: String?,
        val final: Boolean,
    )

    private val SIGN_HEAD = Regex("""^\s*【([^】]{1,20})】""")
    private val SIGN_TAIL = Regex("""【([^】]{1,20})】\s*$""")

    /** 码前面可以隔着的字：冒号、「为 / 是」、引号、空白。 */
    private const val CODE_GAP = " :为是“”\"'「」『』"

    /** 两个码之间可以隔着的字。 */
    private const val CODE_SEP = " ,、和及"

    /** 地点到这些字就结束。 */
    private const val PLACE_STOP = ",。;!?\n"

    /** 地点里出现这些就不是地点（多半是把码或引导词截进来了）。 */
    private const val PLACE_BAD = "凭“”\":"

    private const val PLACE_MAX = 30

    /** 短信签名：开头或结尾的【…】，都没有时 null。 */
    fun signOf(text: String): String? =
        (SIGN_HEAD.find(text) ?: SIGN_TAIL.find(text))?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

    fun extract(text: String, pkg: String? = null, rules: PickupRules.Rules = PickupRules.builtin): Hit? {
        val t = halfWidth(text)
        val sign = signOf(t)
        val source = rules.sources.firstOrNull { sign != null && sign in it.signs }
            ?: rules.sources.firstOrNull { pkg != null && pkg in it.packages }
            ?: return null
        if (rules.textReject.any { it in t }) return null
        val lead = (source.lead + rules.textLead).distinct().sortedByDescending { it.length }
        val codes = codesOf(t, lead, rules.textShapes)
        if (codes.isEmpty()) return null
        return Hit(
            sourceId = source.id,
            name = source.name,
            codes = codes,
            kind = source.kind,
            glyph = source.glyph,
            place = placeOf(t, codes, rules),
            final = rules.textDone.any { it in t },
        )
    }

    private fun codesOf(t: String, lead: List<String>, shapes: List<Regex>): List<String> {
        val out = LinkedHashSet<String>()
        var i = 0
        while (i < t.length) {
            val w = lead.firstOrNull { t.startsWith(it, i) }
            if (w == null) {
                i++
                continue
            }
            var j = skip(t, i + w.length, CODE_GAP)
            var tok = tokenAt(t, j)
            if (!valid(tok.first, shapes)) {
                i += w.length
                continue
            }
            while (valid(tok.first, shapes)) {
                out += tok.first
                j = tok.second
                val next = tokenAt(t, skip(t, j, CODE_SEP))
                // 「请凭 A, B 到」：分隔符后面还是一个码才继续收
                if (next.second == skip(t, j, CODE_SEP) || !valid(next.first, shapes)) break
                tok = next
            }
            i = j
        }
        return out.toList()
    }

    /** 从 [from] 起读一个 `[A-Za-z0-9-]` 串，返回（大写后去掉首尾 `-` 的串，结束下标）。 */
    private fun tokenAt(t: String, from: Int): Pair<String, Int> {
        var k = from
        while (k < t.length && (t[k].isLetterOrDigit() && t[k].code < 0x80 || t[k] == '-')) k++
        return t.substring(from, k).trim('-').uppercase() to k
    }

    private fun valid(code: String, shapes: List<Regex>) = code.isNotEmpty() && shapes.any { it.matches(code) }

    private fun skip(t: String, from: Int, chars: String): Int {
        var k = from
        while (k < t.length && t[k] in chars) k++
        return k
    }

    /** 第一个合格的「起始词 … 结束」片段；起始词同一位置取最长的（「已到达」优先于「到」）。 */
    private fun placeOf(t: String, codes: List<String>, rules: PickupRules.Rules): String? {
        val after = rules.textPlaceAfter.sortedByDescending { it.length }
        var i = 0
        while (i < t.length) {
            val w = after.firstOrNull { t.startsWith(it, i) }
            if (w == null) {
                i++
                continue
            }
            val from = i + w.length
            var end = t.length
            for (k in from until t.length) {
                if (t[k] in PLACE_STOP) {
                    end = k
                    break
                }
            }
            rules.textPlaceUntil.mapNotNull { u -> t.indexOf(u, from).takeIf { it in from until end } }.minOrNull()?.let { end = it }
            val cand = t.substring(from, end).trim()
            if (cand.length in 2..PLACE_MAX && cand.none { it in PLACE_BAD } && codes.none { it in cand.uppercase() }) return cand
            i = from
        }
        return null
    }

    /** 全角转半角（「，」→「,」「：」→「:」「１」→「1」）；【】与中文不动。 */
    private fun halfWidth(text: String): String = buildString(text.length) {
        for (c in text) {
            append(
                when (c) {
                    '　' -> ' '
                    in '！'..'～' -> (c.code - 0xFEE0).toChar()
                    else -> c
                },
            )
        }
    }
}
