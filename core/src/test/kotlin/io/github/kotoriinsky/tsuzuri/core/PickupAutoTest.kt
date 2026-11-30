package io.github.kotoriinsky.tsuzuri.core

import io.github.kotoriinsky.tsuzuri.core.PickupAuto.Decision
import io.github.kotoriinsky.tsuzuri.core.PickupIsland.Kind
import io.github.kotoriinsky.tsuzuri.core.PickupIsland.Result
import io.github.kotoriinsky.tsuzuri.core.PickupIsland.Status
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Task 标题样本来自 2026-11-29 真机 `dumpsys activity recents`（docs/102 §2.7.2）。 */
class PickupAutoTest {

    private val day = 20_000L

    @Test
    fun `小程序标题与应用名都能命中品牌`() {
        assertEquals("瑞幸", PickupAuto.brandOf("luckincoffee瑞幸咖啡", null))
        assertEquals("肯德基", PickupAuto.brandOf("肯德基自助点餐", null))
        assertEquals("麦当劳", PickupAuto.brandOf(null, "麦当劳"))
        assertEquals("COCO", PickupAuto.brandOf("CoCo都可", null))
        // 别名归到品牌名：「已取」账本按品牌名记，App 与小程序标题一中一英也能互认
        assertEquals("星巴克", PickupAuto.brandOf("STARBUCKS", null))
        assertEquals("肯德基", PickupAuto.brandOf(null, "KFC"))
    }

    @Test
    fun `微信主界面和非白名单应用不看`() {
        assertNull(PickupAuto.brandOf("微信", "微信"))
        assertNull(PickupAuto.brandOf("菜鸟", "菜鸟"))
        assertNull(PickupAuto.brandOf("", null))
    }

    @Test
    fun `App 与小程序归到同一个品牌键`() {
        assertEquals(PickupAuto.brandKey("瑞幸咖啡"), PickupAuto.brandKey("luckincoffee瑞幸咖啡"))
        assertEquals("某某面馆", PickupAuto.brandKey("某某面馆"))
    }

    @Test
    fun `券码不收，只有订单号时要有状态词`() {
        assertTrue(PickupAuto.accept(Result("326", Kind.MEAL, Status.UNKNOWN)))
        assertFalse(PickupAuto.accept(Result("8801", Kind.VOUCHER, Status.UNKNOWN)))
        assertFalse(PickupAuto.accept(Result("35371", Kind.ORDER, Status.UNKNOWN)))
        assertTrue(PickupAuto.accept(Result("35371", Kind.ORDER, Status.PREPARING)))
    }

    @Test
    fun `已完成和已取消的旧单不上岛`() {
        assertFalse(PickupAuto.accept(Result("326", Kind.MEAL, Status.DONE)))
        assertFalse(PickupAuto.accept(Result("326", Kind.MEAL, Status.CANCELLED)))
        assertFalse(PickupAuto.accept(Result("35371", Kind.ORDER, Status.DONE)))
    }

    @Test
    fun `同一个 Task 十秒内不重复识别`() {
        val ledger = PickupAuto.Ledger()
        assertTrue(ledger.shouldScan(8443, 1_000))
        assertFalse(ledger.shouldScan(8443, 5_000))
        assertTrue(ledger.shouldScan(8442, 5_000))
        assertTrue(ledger.shouldScan(8443, 11_000))
        ledger.forget(8443)
        assertTrue(ledger.shouldScan(8443, 11_500))
    }

    @Test
    fun `状态变了原地更新，没变不动`() {
        val ledger = PickupAuto.Ledger()
        val ready = Result("326", Kind.MEAL, Status.READY)
        assertEquals(Decision.POST, ledger.decide("luckincoffee瑞幸咖啡", ready, day, null))
        assertEquals(Decision.SAME, ledger.decide("luckincoffee瑞幸咖啡", ready, day, "326" to Status.READY))
        assertEquals(Decision.POST, ledger.decide("luckincoffee瑞幸咖啡", ready, day, "326" to Status.PREPARING))
    }

    @Test
    fun `点过已取的码当天不再上岛，跨天恢复，App 和小程序互认`() {
        val ledger = PickupAuto.Ledger()
        val r = Result("326", Kind.MEAL, Status.READY)
        ledger.markTaken("瑞幸咖啡", "326", day)
        assertEquals(Decision.TAKEN, ledger.decide("luckincoffee瑞幸咖啡", r, day, null))
        assertEquals(Decision.POST, ledger.decide("luckincoffee瑞幸咖啡", r, day + 1, null))
        assertEquals(Decision.POST, ledger.decide("肯德基自助点餐", r, day, null))
    }

    @Test
    fun `不像订单页直接拒`() {
        val ledger = PickupAuto.Ledger()
        assertEquals(Decision.REJECTED, ledger.decide("麦当劳", Result("35371", Kind.ORDER, Status.UNKNOWN), day, null))
    }

    @Test
    fun `日序号按本地时区切`() {
        val utc8 = 8 * 3_600_000
        // 2026-11-29 23:30 与 11-30 00:30（东八区）
        val a = 1_795_966_200_000L
        assertEquals(PickupAuto.dayOf(a, utc8) + 1, PickupAuto.dayOf(a + 3_600_000L, utc8))
    }
}
