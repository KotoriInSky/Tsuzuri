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
    fun `支付宝小程序容器走 Scheme`() {
        val r = PickupReturn.route(
            PickupReturn.ALIPAY_PACKAGE,
            "com.alipay.mobile.nebulax.xriver.activity.XRiverActivity\$App01",
            "2021001108668186",
        )
        assertEquals(PickupReturn.Route.ALIPAY_SCHEME, r)
    }

    @Test
    fun `支付宝小程序容器拿不到 appId 就不回`() {
        // 2026-11-30 实测：重放容器 Intent 会自己 finish，只把支付宝首页拉到前台
        val cls = "com.alipay.mobile.nebulax.xriver.activity.XRiverActivity\$XRiverLite1"
        assertEquals(PickupReturn.Route.NONE, PickupReturn.route(PickupReturn.ALIPAY_PACKAGE, cls, null))
        assertEquals(PickupReturn.Route.NONE, PickupReturn.route(PickupReturn.ALIPAY_PACKAGE, cls, "abc"))
    }

    @Test
    fun `微信小程序和原生 App 重放原 Intent`() {
        assertEquals(PickupReturn.Route.REPLAY, PickupReturn.route("com.tencent.mm", "com.tencent.mm.plugin.appbrand.ui.AppBrandUI00", null))
        assertEquals(PickupReturn.Route.REPLAY, PickupReturn.route("com.lucky.luckyclient", "com.luckin.lkb.engine.EngineActivity", null))
        assertEquals(PickupReturn.Route.REPLAY, PickupReturn.route(PickupReturn.ALIPAY_PACKAGE, "com.eg.android.AlipayGphone.AlipayLogin", null))
    }

    @Test
    fun `没记到页面就不回`() {
        assertEquals(PickupReturn.Route.NONE, PickupReturn.route(null, null, null))
        assertEquals(PickupReturn.Route.NONE, PickupReturn.route("", "x", null))
    }

    @Test
    fun `凭证预览以二维码为中心向上带出码号`() {
        // 二维码 400×400，左右各扩 1/4，向上扩 0.9 倍（码号通常在二维码上方），向下扩 0.2 倍
        assertEquals(listOf(300, 440, 900, 1280), PickupReturn.proofCrop(400, 800, 800, 1200, 1220, 2656)?.toList())
    }

    @Test
    fun `凭证预览裁剪不出图`() {
        assertEquals(listOf(0, 0, 245, 292), PickupReturn.proofCrop(20, 100, 200, 260, 1220, 2656)?.toList())
        assertEquals(listOf(1050, 0, 1220, 2656), PickupReturn.proofCrop(1100, 200, 1300, 2700, 1220, 2656)?.toList())
    }

    @Test
    fun `二维码太小或框不合法就不裁`() {
        assertNull(PickupReturn.proofCrop(100, 100, 130, 130, 1220, 2656))
        assertNull(PickupReturn.proofCrop(500, 500, 400, 900, 1220, 2656))
        assertNull(PickupReturn.proofCrop(0, 0, 100, 100, 0, 0))
    }

    @Test
    fun `截取时间按本地时区显示到分`() {
        // 2026-11-30 06:32:10 UTC = 14:32 北京时间
        val utc = 1_796_020_330_000L
        assertEquals("截于 14:32", PickupReturn.proofTime(utc, 8 * 3_600_000))
        assertEquals("截于 06:32", PickupReturn.proofTime(utc, 0))
    }
}
