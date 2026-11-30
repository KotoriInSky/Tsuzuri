package io.github.kotoriinsky.tsuzuri.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** 短信 / 通知抽码的局部规则；整条短信的回归在 PickupSamplesTest。 */
class PickupTextTest {

    @Test
    fun `签名可以在开头也可以在结尾`() {
        assertEquals("菜鸟驿站", PickupText.signOf("【菜鸟驿站】请凭1-2-3456取件"))
        assertEquals("菜鸟驿站", PickupText.signOf("请凭1-2-3456取件【菜鸟驿站】"))
        assertNull(PickupText.signOf("请凭1-2-3456取件"))
    }

    @Test
    fun `通知按包名认来源`() {
        val rules = assertNotNullRules(
            """ "sources": [ { "id": "app", "name": "某驿站", "packages": ["com.example.station"], "kind": "parcel" } ] """,
        )
        val r = PickupText.extract("您的包裹到了，取件码 1-2-3456", "com.example.station", rules)
        assertEquals(listOf("1-2-3456"), r?.codes)
        assertNull(PickupText.extract("您的包裹到了，取件码 1-2-3456", "com.other", rules))
    }

    @Test
    fun `全角数字和冒号按半角认`() {
        val r = PickupText.extract("【丰巢】取件码：１２３４５６，请至示例柜取件")
        assertEquals(listOf("123456"), r?.codes)
    }

    @Test
    fun `同一个码出现两次只算一个`() {
        val r = PickupText.extract("【菜鸟驿站】取件码1-2-3456，请凭1-2-3456取件")
        assertEquals(listOf("1-2-3456"), r?.codes)
    }

    private fun assertNotNullRules(body: String) =
        kotlin.test.assertNotNull(PickupRules.parse("""{ "schema": 1, "revision": 1, "shapes": { "p": "^\\d{1,3}-\\d{1,3}-\\d{2,6}$" }, "vocab": { "text": { "lead": ["取件码"], "shapes": ["p"] } }, $body }"""))
}
