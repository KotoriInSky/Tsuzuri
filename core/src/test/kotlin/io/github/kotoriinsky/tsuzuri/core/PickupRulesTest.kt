package io.github.kotoriinsky.tsuzuri.core

import io.github.kotoriinsky.tsuzuri.core.PickupIsland.Kind
import io.github.kotoriinsky.tsuzuri.core.PickupIsland.Status
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 取码规则 JSON（docs/107）：随包加载、坏一条跳过一条。 */
class PickupRulesTest {

    private fun doc(body: String) = """{ "schema": 1, "revision": 3, $body }"""

    @Test
    fun `内置规则随包加载且没有被跳过的条目`() {
        assertTrue(PickupRules.loaded, "pickup_rules.json 没打进 core 的资源或解析失败")
        val r = PickupRules.builtin
        assertEquals(emptyList(), r.skipped)
        assertTrue(r.anchors.isNotEmpty() && r.brands.isNotEmpty() && r.shapes.isNotEmpty())
        assertTrue(PickupRules.summary.startsWith("r${r.revision} "), PickupRules.summary)
    }

    @Test
    fun `锚点按数组顺序展开，订单号垫底`() {
        val r = PickupRules.builtin
        assertEquals("取餐码" to Kind.MEAL, r.anchors.first())
        assertEquals("订单号" to Kind.ORDER, r.anchors.last())
    }

    @Test
    fun `不认识的结构版本或坏 JSON 整份不用`() {
        assertNull(PickupRules.parse("""{ "schema": 99 }"""))
        assertNull(PickupRules.parse("""{ "schema": 1, """))
        assertNull(PickupRules.parse("[]"))
    }

    @Test
    fun `坏正则和未知品类只跳过那一条`() {
        val r = assertNotNull(
            PickupRules.parse(
                doc(
                    """
                    "shapes": { "ok": "^\\d{3}$", "bad": "([" },
                    "vocab": { "anchors": [
                        { "kind": "meal", "words": ["取餐码"] },
                        { "kind": "spaceship", "words": ["登舰码"] }
                    ] }
                    """,
                ),
            ),
        )
        assertEquals(3, r.revision)
        assertEquals(listOf("^\\d{3}$"), r.shapes.map { it.pattern })
        assertEquals(listOf("取餐码" to Kind.MEAL), r.anchors)
        assertEquals(listOf("vocab.anchors[1]", "shapes.bad"), r.skipped)
    }

    @Test
    fun `状态词按四个标准态读`() {
        val r = assertNotNull(
            PickupRules.parse(doc(""" "vocab": { "status": { "ready": ["请取餐"], "done": ["已完成"], "eaten": ["吃光了"] } } """)),
        )
        assertEquals(listOf("请取餐"), r.status[Status.READY])
        assertEquals(listOf("已完成"), r.status[Status.DONE])
        assertEquals(emptyList(), r.status[Status.PREPARING].orEmpty())
        assertEquals(listOf("vocab.status.eaten"), r.skipped)
    }

    @Test
    fun `页面与短信各用各的码形`() {
        val r = assertNotNull(
            PickupRules.parse(
                doc(
                    """
                    "shapes": { "a": "^A$", "b": "^B$", "c": "^C$" },
                    "vocab": { "page": { "shapes": ["a", "b"] }, "text": { "shapes": ["c", "a", "nope"] } }
                    """,
                ),
            ),
        )
        assertEquals(listOf("^A$", "^B$"), r.shapes.map { it.pattern })
        assertEquals(listOf("^C$", "^A$"), r.textShapes.map { it.pattern })
        assertEquals(listOf("vocab.text.shapes.nope"), r.skipped)
    }

    @Test
    fun `没写页面码形时用全部码形`() {
        val r = assertNotNull(PickupRules.parse(doc(""" "shapes": { "a": "^A$", "b": "^B$" } """)))
        assertEquals(listOf("^A$", "^B$"), r.shapes.map { it.pattern })
    }

    @Test
    fun `来源按签名或包名，缺签名和包名的跳过`() {
        val r = assertNotNull(
            PickupRules.parse(
                doc(
                    """
                    "sources": [
                        { "id": "cn", "name": "菜鸟驿站", "signs": ["菜鸟驿站", "菜鸟"], "kind": "parcel" },
                        { "id": "mt", "name": "美团", "packages": ["com.sankuai.meituan"], "kind": "parcel", "glyph": "food", "lead": ["使用"] },
                        { "id": "x", "name": "无处可认", "kind": "parcel" },
                        { "id": "y", "name": "坏品类", "signs": ["Y"], "kind": "spaceship" }
                    ]
                    """,
                ),
            ),
        )
        assertEquals(listOf("cn", "mt"), r.sources.map { it.id })
        assertEquals(listOf("菜鸟驿站", "菜鸟"), r.sources[0].signs)
        assertEquals(PickupIsland.Glyph.PARCEL, r.sources[0].glyph)
        assertEquals(PickupIsland.Glyph.FOOD, r.sources[1].glyph)
        assertEquals(listOf("使用"), r.sources[1].lead)
        assertEquals(listOf("sources[2]", "sources[3]"), r.skipped)
    }

    @Test
    fun `品牌缺名字的跳过，别名可省`() {
        val r = assertNotNull(
            PickupRules.parse(doc(""" "brands": [ { "id": "a", "name": "甲", "aliases": ["A"] }, { "id": "b" }, { "id": "c", "name": "丙" } ] """)),
        )
        assertEquals(listOf("甲" to listOf("A"), "丙" to emptyList()), r.brands.map { it.name to it.aliases })
        assertEquals(listOf("brands[1]"), r.skipped)
    }
}
