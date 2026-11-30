package io.github.kotoriinsky.tsuzuri.core

/**
 * 取码岛「回到哪里」的纯判定（docs/103 §11）：原 Task 拉不起来时，怎么回到来源。
 *
 * 顺序：原 Task（hook 层）→ 现场凭证（识别那一刻留下的截图）→ 凭证页上的「打开」按钮：
 *  - 支付宝小程序：`alipays://platformapi/startapp?appId=…` 直接回到小程序（调用方不用注册）；
 *  - 微信小程序：开放平台拉起要备案，不做；明文 Scheme 要品牌方自己开，没法统一 —— 只打开微信；
 *  - 原生 App：打开 App。
 *
 * appId 从页面结构里来（支付宝小程序 WebView 的域名是 `<appId>.hybrid.alipay-eco.com`），零 Android 依赖。
 */
object PickupReturn {

    const val ALIPAY_PACKAGE = "com.eg.android.AlipayGphone"

    private val ALIPAY_DOMAIN = Regex("""^(\d{16})\.hybrid\.alipay-eco\.com$""", RegexOption.IGNORE_CASE)
    private val ALIPAY_ID = Regex("""^\d{16}$""")
    private val WECHAT_ID = Regex("""(?<![0-9A-Za-z])wx[0-9a-f]{16}(?![0-9A-Za-z])""")

    /** 支付宝小程序 appId：给的是 WebView 域名或 appId 本身（16 位数字）都认；别的返回 null。 */
    fun alipayAppId(value: String?): String? {
        val v = value?.trim().orEmpty()
        if (ALIPAY_ID.matches(v)) return v
        return ALIPAY_DOMAIN.find(v)?.groupValues?.get(1)
    }

    /** 文本里的微信小程序 appId（`wx` + 16 位小写十六进制）。只用于诊断，不用来拉起。 */
    fun wechatAppId(text: String?): String? = text?.let { WECHAT_ID.find(it)?.value }

    /** 支付宝小程序拉起链接。只带 appId：落到小程序首页，页面路径拿不到。 */
    fun alipayUri(appId: String): String = "alipays://platformapi/startapp?appId=$appId"

    /** 凭证页角标：截图是什么时候的（状态可能已经变了）。[offsetMs] 是本地时区偏移。 */
    fun proofTime(epochMs: Long, offsetMs: Int): String {
        val minuteOfDay = Math.floorMod((epochMs + offsetMs) / 60_000L, 1_440L).toInt()
        return "截于 %02d:%02d".format(minuteOfDay / 60, minuteOfDay % 60)
    }
}
