package io.github.kotoriinsky.tsuzuri.core

/**
 * 取码岛「回到哪里」的纯判定（docs/103 §11）：原 Task 拉不起来时，怎么回到来源。
 *
 * 顺序（2026-11-30 用户定：主线是「记下位置、能回去」，凭证页只是兜底；回到小程序首页就够了）：
 *  1. 原 Task 还在：小窗拉起（SystemUI）；
 *  2. 原 Task 没了：system_server 重放上岛时记下的顶层页 Intent（[Route]，docs/103 §11.1 实测）——
 *     微信小程序回到小程序首页（不走开放平台、不用备案），原生 App 回到那一页（单 Activity 的就是首页）；
 *     支付宝小程序容器重放会自己 finish，改用 Intent 参数里的 appId 走 `alipays://platformapi/startapp?appId=…`；
 *  3. 都没有：现场凭证页（识别那一刻留下的截图），底部按钮打开来源。
 *
 * 零 Android 依赖：这里只放广播契约和选路判定，记录 / 重放在 hook 层。
 */
object PickupReturn {

    const val ALIPAY_PACKAGE = "com.eg.android.AlipayGphone"

    /** SystemUI → system_server：岛挂上 / 原地更新时记下原 Task 的顶层页（[EXTRA_TASK]）。 */
    const val ACTION_RECORD = "io.github.kotoriinsky.tsuzuri.PICKUP_RETURN_RECORD"

    /** SystemUI → system_server（有序广播）：原 Task 没了，按记录回去；结果码见 [RESULT_NONE] 等。 */
    const val ACTION_REPLAY = "io.github.kotoriinsky.tsuzuri.PICKUP_RETURN_REPLAY"

    /** SystemUI → system_server：岛撤了，丢掉记录。 */
    const val ACTION_FORGET = "io.github.kotoriinsky.tsuzuri.PICKUP_RETURN_FORGET"

    const val EXTRA_TASK = "task"

    /** 重放时用的 `ActivityOptions` Bundle（和回原 Task 一样开小窗），可选。 */
    const val EXTRA_OPTIONS = "options"

    /**
     * 发送方必须持有的权限：签名级，SystemUI 有、普通 App 和 shell 都没有（root 例外，方便调试）。
     * system_server 的接收器用它做 broadcastPermission，免得别的 App 借它以系统身份拉起任意页面。
     */
    const val SENDER_PERMISSION = "android.permission.STATUS_BAR_SERVICE"

    /**
     * 凭证卡的返回手势代理（2026-11-30）：系统边缘返回手势由启动器原生进程判定，只交给有 Task 的窗口
     * （`currentTask=null` 时 `BackGesture BLOCKED … invoke_back_enable=false`）。所以凭证卡显示期间
     * 在模块里垫一个透明、不可触摸的 Activity 接返回，转成 [ACTION_PROOF_BACK] 发回 SystemUI；
     * 卡收起时 SystemUI 发 [ACTION_PROOF_FINISH] 让它结束。两边都只认对方（签名权限 / 发送方 uid）。
     */
    const val PROOF_BACK_ACTIVITY = "io.github.kotoriinsky.tsuzuri.ui.tile.PickupProofBackActivity"
    const val ACTION_PROOF_BACK = "io.github.kotoriinsky.tsuzuri.PICKUP_PROOF_BACK"
    const val ACTION_PROOF_FINISH = "io.github.kotoriinsky.tsuzuri.PICKUP_PROOF_FINISH"

    const val RESULT_NONE = 0
    const val RESULT_REPLAYED = 1
    const val RESULT_ALIPAY = 2

    /** system_server 最多记几个 Task（同时挂着的岛不会多，超了丢最早的）。 */
    const val MAX_RECORDS = 8

    /** SystemUI 等 system_server 回话的上限，超时就当没回去，展示凭证页。 */
    const val REPLAY_TIMEOUT_MS = 1_500L

    private const val ALIPAY_CONTAINER = "XRiverActivity"

    enum class Route { NONE, REPLAY, ALIPAY_SCHEME }

    /**
     * 记下的顶层页该怎么回去。[pkg] / [className] 是那一页的组件，[alipayAppIdExtra] 是 Intent 参数里的 `appId`。
     * 支付宝小程序容器只能走 Scheme（拿不到 appId 就不回）；其余一律重放。
     */
    fun route(pkg: String?, className: String?, alipayAppIdExtra: String?): Route {
        if (pkg.isNullOrEmpty()) return Route.NONE
        if (pkg == ALIPAY_PACKAGE && className?.contains(ALIPAY_CONTAINER) == true) {
            return if (alipayAppId(alipayAppIdExtra) != null) Route.ALIPAY_SCHEME else Route.NONE
        }
        return Route.REPLAY
    }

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

    /**
     * 凭证页预览的裁剪框（`[left, top, right, bottom]`，图片像素）：以二维码为中心，左右各扩 1/4、
     * 向上扩 0.9 倍（取餐码号通常印在二维码上方）、向下扩 0.2 倍，再截到图内。
     * 二维码边长不到图宽 5%（多半是页面角落的小码）或框不合法时返回 null，调用方就整页显示。
     */
    fun proofCrop(qrLeft: Int, qrTop: Int, qrRight: Int, qrBottom: Int, width: Int, height: Int): IntArray? {
        val w = qrRight - qrLeft
        val h = qrBottom - qrTop
        if (width <= 0 || height <= 0 || w <= 0 || h <= 0 || w < width / 20) return null
        return intArrayOf(
            (qrLeft - w / 4).coerceIn(0, width),
            (qrTop - h * 9 / 10).coerceIn(0, height),
            (qrRight + w / 4).coerceIn(0, width),
            (qrBottom + h / 5).coerceIn(0, height),
        )
    }

    /** 凭证页角标：截图是什么时候的（状态可能已经变了）。[offsetMs] 是本地时区偏移。 */
    fun proofTime(epochMs: Long, offsetMs: Int): String {
        val minuteOfDay = Math.floorMod((epochMs + offsetMs) / 60_000L, 1_440L).toInt()
        return "截于 %02d:%02d".format(minuteOfDay / 60, minuteOfDay % 60)
    }
}
