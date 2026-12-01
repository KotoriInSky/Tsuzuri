package io.github.kotoriinsky.tsuzuri.core

/**
 * 出行上岛（`transit_island`）的纯 Kotlin 契约与解析引擎。
 *
 * 覆盖两条零新增作用域的出行链路：
 *  1. 地图/公交导航常驻通知上岛（SystemUI 侧）：接管高德、百度、腾讯、Google Maps 等
 *     未自带 `miui.focus.param` 的常驻导航/公交通知，提炼胶囊短文案与大岛标题/副标题；
 *  2. 进地铁站自动弹乘车码岛（负一屏 `aireco` → SystemUI）：解析 `ServiceDeliveryReceiver`
 *     的 `metro_qr_code.*` 进站事件（排除引导卡片）与离站 `completeService` 信号。
 */
object TransitIsland {

    const val KEY = "transit_island"
    const val PREF_NAV_NOTIFY = "nav_notify"
    const val PREF_METRO_GEOFENCE = "metro_geofence"
    const val PREF_METRO_PROVIDER = "metro_qr_provider"

    const val DEFAULT_NAV_NOTIFY = true
    const val DEFAULT_METRO_GEOFENCE = true

    const val PROVIDER_ALIPAY = "alipay"
    const val PROVIDER_WALLET = "wallet"
    const val PROVIDER_UNIONPAY = "unionpay"
    const val PROVIDER_WECHAT = "wechat"
    const val DEFAULT_PROVIDER = PROVIDER_ALIPAY

    val PROVIDERS: List<String> = listOf(
        PROVIDER_ALIPAY,
        PROVIDER_WALLET,
        PROVIDER_UNIONPAY,
        PROVIDER_WECHAT,
    )

    /** 负一屏转发给 SystemUI 的地铁进出站内部广播。 */
    const val ACTION_METRO_EVENT = "io.github.kotoriinsky.tsuzuri.METRO_GEOFENCE_EVENT"
    const val EXTRA_METRO_ACTIVE = "active"
    const val EXTRA_METRO_STATION = "station"
    const val EXTRA_METRO_DETAIL = "detail"
    const val EXTRA_METRO_TOPIC = "topic"

    /** 支持的地图与出行导航包名集合。 */
    val MAP_PACKAGES: Set<String> = setOf(
        "com.autonavi.minimap", // 高德地图
        "com.baidu.BaiduMap", // 百度地图
        "com.tencent.map", // 腾讯地图
        "com.google.android.apps.maps", // Google Maps
        "com.sdu.didi.psnger", // 滴滴出行
        "com.waze", // Waze
        "com.thetransitapp.droid", // Transit
    )

    /** 公交/地铁/导航胶囊高优先级短词提取：剩N站 / 距离 / 预计时间 / 即将到站。 */
    private val STOPS_LEFT_REGEX = Regex("(?:还剩|剩余|剩|还有)\\s*(\\d{1,2})\\s*站")
    private val ARRIVING_REGEX = Regex("即将到站|即将下车|准备下车|请下车|到达目的地|已到站")
    private val DISTANCE_REGEX = Regex("(\\d+(?:\\.\\d+)?)\\s*(?:公里|千米|km|米|m)(?![A-Za-z])", RegexOption.IGNORE_CASE)
    private val ETA_REGEX = Regex("(?:约|预计)?\\s*(\\d{1,3})\\s*(?:分钟|min)", RegexOption.IGNORE_CASE)
    private val NAV_HINT_REGEX = Regex(
        "导航|路线|直行|左转|右转|掉头|进入|前往|步行|骑行|驾车|公交|地铁|号线|路|站|下车|换乘|距离|预计|到达|km|min|turn|head|continue|exit|arrive|stops?",
        RegexOption.IGNORE_CASE,
    )

    data class NavIslandSpec(
        val packageName: String,
        val title: String,
        val subtitle: String,
        val capsuleText: String,
        val isTransit: Boolean,
    )

    data class MetroEvent(
        val active: Boolean,
        val station: String,
        val detail: String,
        val topic: String,
    )

    /**
     * 解析地图/公交常驻通知。
     * 已有 `miui.focus.param` 或非常驻/分组汇总通知一律跳过，不抢占原生超级岛。
     */
    fun parseMapNotification(
        packageName: String,
        title: String?,
        text: String?,
        subText: String? = null,
        extraLines: List<String> = emptyList(),
        isOngoing: Boolean,
        isGroupSummary: Boolean = false,
        hasExistingFocus: Boolean = false,
    ): NavIslandSpec? {
        if (packageName !in MAP_PACKAGES) return null
        if (!isOngoing || isGroupSummary || hasExistingFocus) return null

        val lines = buildList {
            title?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            text?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            subText?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            for (line in extraLines) {
                val t = line.trim()
                if (t.isNotEmpty() && t !in this) add(t)
            }
        }
        if (lines.isEmpty()) return null

        val combined = lines.joinToString(" ")
        if (!NAV_HINT_REGEX.containsMatchIn(combined)) return null

        val mainTitle = lines.first().take(28)
        val subtitle = lines.drop(1).joinToString(" · ").ifBlank { mainTitle }.take(42)
        val isTransit = combined.contains("地铁") || combined.contains("公交") ||
            combined.contains("号线") || combined.contains("站") || combined.contains("换乘")
        val capsule = buildCapsule(combined, mainTitle)

        return NavIslandSpec(
            packageName = packageName,
            title = mainTitle,
            subtitle = subtitle,
            capsuleText = capsule,
            isTransit = isTransit,
        )
    }

    /**
     * 解析负一屏 `ServiceDeliveryReceiver` 的地铁乘车码事件。
     * 排除教学引导卡片（`metro_education`），仅对真实进站/离站信号生效。
     */
    fun parseMetroDelivery(action: String?, deliveryEntityJson: String?): MetroEvent? {
        if (action.isNullOrBlank()) return null
        val json = deliveryEntityJson?.trim().orEmpty()

        if (action == "com.miui.servicedelivery.completeService") {
            if (json.isNotEmpty() && !json.contains("metro_qr_code", ignoreCase = true)) {
                return null
            }
            return MetroEvent(active = false, station = "", detail = "", topic = "completeService")
        }

        if (action != "com.miui.servicedelivery.updateDataSet") return null
        if (!json.contains("metro_qr_code", ignoreCase = true)) return null
        if (json.contains("metro_education", ignoreCase = true)) return null

        val topic = extractJsonString(json, "topicName") ?: "metro_qr_code"
        val station = extractJsonString(json, "stationName")
            ?: extractJsonString(json, "title")
            ?: extractJsonString(json, "cityName")
            ?: "地铁乘车码"
        val detail = extractJsonString(json, "subTitle")
            ?: extractJsonString(json, "content")
            ?: "点击快速亮码进出站"

        return MetroEvent(
            active = true,
            station = station.take(16),
            detail = detail.take(28),
            topic = topic,
        )
    }

    /** 对应乘车码提供方的拉起 URI（无通用 URI 时返回 null，由宿主退回按包名启动）。 */
    fun metroProviderUri(provider: String): String? = when (provider) {
        PROVIDER_ALIPAY -> "alipays://platformapi/startapp?appId=200011235"
        PROVIDER_UNIONPAY -> "upwallet://rn/rnhtmlridingcode"
        else -> null
    }

    /** 乘车码提供方的兜底包名。 */
    fun metroProviderPackage(provider: String): String = when (provider) {
        PROVIDER_ALIPAY -> "com.eg.android.AlipayGphone"
        PROVIDER_WALLET -> "com.mipay.wallet"
        PROVIDER_UNIONPAY -> "com.unionpay"
        PROVIDER_WECHAT -> "com.tencent.mm"
        else -> "com.eg.android.AlipayGphone"
    }

    private fun buildCapsule(combined: String, fallbackTitle: String): String {
        ARRIVING_REGEX.find(combined)?.let { return it.value.take(6) }
        STOPS_LEFT_REGEX.find(combined)?.let { m ->
            return "剩${m.groupValues[1]}站"
        }
        DISTANCE_REGEX.find(combined)?.let { m ->
            return m.value.replace(" ", "").take(8)
        }
        ETA_REGEX.find(combined)?.let { m ->
            return "${m.groupValues[1]}分钟"
        }
        return fallbackTitle.take(6)
    }

    private fun extractJsonString(json: String, key: String): String? {
        val m = Regex("\"$key\"\\s*:\\s*\"([^\"]{1,64})\"").find(json) ?: return null
        val v = m.groupValues[1].trim()
        return v.ifEmpty { null }
    }
}
