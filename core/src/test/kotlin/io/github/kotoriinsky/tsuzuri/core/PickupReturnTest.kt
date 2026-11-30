package io.github.kotoriinsky.tsuzuri.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PickupReturnTest {

    @Test
    fun `支付宝小程序域名里取出 appId`() {
        assertEquals("2021001110676437", PickupReturn.alipayAppId("2021001110676437.hybrid.alipay-eco.com"))
        assertEquals("2018122062658442", PickupReturn.alipayAppId("2018122062658442.Hybrid.Alipay-Eco.com"))
    }

    @Test
    fun `别的域名和位数不对的不认`() {
        assertNull(PickupReturn.alipayAppId(null))
        assertNull(PickupReturn.alipayAppId(""))
        assertNull(PickupReturn.alipayAppId("servicewechat.com"))
        assertNull(PickupReturn.alipayAppId("202100111067643.hybrid.alipay-eco.com"))
        assertNull(PickupReturn.alipayAppId("2021001110676437.hybrid.alipay-eco.com.evil.cn"))
        assertNull(PickupReturn.alipayAppId("m.alipay.com"))
    }

    @Test
    fun `支付宝 appId 也可能直接给`() {
        assertEquals("2021001110676437", PickupReturn.alipayAppId("2021001110676437"))
        assertNull(PickupReturn.alipayAppId("20210011106764370"))
    }

    @Test
    fun `微信 appId 从任意文本里找`() {
        assertEquals("wx1234567890abcdef", PickupReturn.wechatAppId("https://servicewechat.com/wx1234567890abcdef/12/page-frame.html"))
        assertEquals("wx1234567890abcdef", PickupReturn.wechatAppId("wx1234567890abcdef"))
        assertNull(PickupReturn.wechatAppId("wx1234567890abcde"))
        assertNull(PickupReturn.wechatAppId("wx1234567890ABCDEF"))
        assertNull(PickupReturn.wechatAppId("awx1234567890abcdef"))
        assertNull(PickupReturn.wechatAppId(null))
    }

    @Test
    fun `支付宝拉起链接只带 appId`() {
        assertEquals("alipays://platformapi/startapp?appId=2021001110676437", PickupReturn.alipayUri("2021001110676437"))
    }

    @Test
    fun `截取时间按本地时区显示到分`() {
        // 2026-11-30 06:32:10 UTC = 14:32 北京时间
        val utc = 1_796_020_330_000L
        assertEquals("截于 14:32", PickupReturn.proofTime(utc, 8 * 3_600_000))
        assertEquals("截于 06:32", PickupReturn.proofTime(utc, 0))
    }
}
