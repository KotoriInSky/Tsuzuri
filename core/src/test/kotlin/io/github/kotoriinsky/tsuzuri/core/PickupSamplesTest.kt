package io.github.kotoriinsky.tsuzuri.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 取码规则的样本回归（docs/107 §9）：`pickup_samples.json` 里每条真机样本都要得到它写明的结果。
 * 改 `pickup_rules.json` 或抽码算法后，这里红了就是有页面被改坏了。
 */
class PickupSamplesTest {

    @Test
    fun `样本文件能读且至少有一条页面样本`() {
        assertTrue(PickupSamples.page.isNotEmpty())
        assertEquals(PickupSamples.page.size, PickupSamples.page.map { it.id }.toSet().size, "样本 id 重复")
    }

    @Test
    fun `每条页面样本都得到写明的结果`() {
        val failures = PickupSamples.page.flatMap { PickupSamples.check(it) }
        assertEquals(emptyList(), failures, failures.joinToString("\n"))
    }

    @Test
    fun `样本里不带真实称呼`() {
        // 页面上常有「XX先生，请扫码取餐」，入库前要换成「某某」
        val leaks = PickupSamples.page.flatMap { s ->
            s.lines.map { it.text }.filter { Regex("""(先生|女士)""").containsMatchIn(it) && "某某" !in it }.map { "${s.id}: $it" }
        }
        assertEquals(emptyList(), leaks)
    }
}
