package io.github.kotoriinsky.tsuzuri.core

/**
 * 出行上岛（`transit_island`）的纯 Kotlin 契约与解析引擎。
 *
 * 覆盖两条零新增作用域的出行链路：
 *  1. 地图/公交导航常驻通知上岛（SystemUI 侧）：接管高德、百度、腾讯、Google Maps 等
 *     未自带 `miui.focus.param` 的常驻导航/公交通知，提炼胶囊短文案与大岛标题/副标题；
 *  2. 进地铁站自动弹乘车码岛（负一屏 `aireco` → SystemUI）：解析 `ServiceDeliveryReceiver`
 *     的 `metro_qr_code.*` 进站事件（含 `locationName` 站名、`lineData` 线路与颜色、
 *     `intentContent` / `pkgName` 小爱建议原生入口）与离站 `completeService` 信号。
 */
object TransitIsland {

    const val KEY = "transit_island"
    const val PREF_NAV_NOTIFY = "nav_notify"
    const val PREF_METRO_GEOFENCE = "metro_geofence"
    const val PREF_METRO_PROVIDER = "metro_qr_provider"

    const val DEFAULT_NAV_NOTIFY = true
    const val DEFAULT_METRO_GEOFENCE = true

    const val PROVIDER_AUTO = "auto"
    const val PROVIDER_ALIPAY = "alipay"
    const val PROVIDER_WECHAT = "wechat"
    const val PROVIDER_WALLET = "wallet"
    const val PROVIDER_UNIONPAY = "unionpay"
    const val DEFAULT_PROVIDER = PROVIDER_AUTO

    val PROVIDERS: List<String> = listOf(
        PROVIDER_AUTO,
        PROVIDER_ALIPAY,
        PROVIDER_WECHAT,
        PROVIDER_WALLET,
        PROVIDER_UNIONPAY,
    )

    /** 负一屏或海外围栏转发给 SystemUI 的地铁进出站内部广播。 */
    const val ACTION_METRO_EVENT = "io.github.kotoriinsky.tsuzuri.METRO_GEOFENCE_EVENT"
    /** SystemUI 请求负一屏通过原生能力（如小爱微信乘车码小程序）亮码的内部广播。 */
    const val ACTION_METRO_LAUNCH = "io.github.kotoriinsky.tsuzuri.METRO_QR_LAUNCH"
    /** 海外地铁围栏模拟坐标测试广播（仅用于开发/真机验证）。 */
    const val ACTION_OVERSEAS_TEST_LOC = "io.github.kotoriinsky.tsuzuri.OVERSEAS_METRO_TEST_LOC"
    /** 模块内更新海外地铁离线包后，通知 system_server 热重载索引的广播。 */
    const val ACTION_OVERSEAS_RELOAD = "io.github.kotoriinsky.tsuzuri.OVERSEAS_METRO_RELOAD"
    /** 模块向 system_server 只读提供已更新海外地铁 JSON 的 ContentProvider Authority。 */
    const val OVERSEAS_PROVIDER_AUTHORITY = "io.github.kotoriinsky.tsuzuri.overseasmetro"

    /** 海外地铁离线数据手动更新多镜像源（按国内可达性从优到次自动回退）。 */
    val OVERSEAS_MIRROR_URLS: List<String> = listOf(
        "https://cdn.jsdelivr.net/gh/KotoriInSky/Tsuzuri@main/app/src/main/assets/transit/overseas_metro.json",
        "https://fastly.jsdelivr.net/gh/KotoriInSky/Tsuzuri@main/app/src/main/assets/transit/overseas_metro.json",
        "https://ghfast.top/https://raw.githubusercontent.com/KotoriInSky/Tsuzuri/main/app/src/main/assets/transit/overseas_metro.json",
        "https://raw.githubusercontent.com/KotoriInSky/Tsuzuri/main/app/src/main/assets/transit/overseas_metro.json",
    )

    /** 海外地铁纯提醒模式 topic（大岛隐藏国内乘车码亮码按钮，仅保留到站与线路色提醒）。 */
    const val TOPIC_METRO_OVERSEAS = "metro_overseas"

    const val EXTRA_METRO_ACTIVE = "active"
    const val EXTRA_METRO_STATION = "station"
    const val EXTRA_METRO_LINES = "lines"
    const val EXTRA_METRO_LINE_COLOR = "line_color"
    /** 编码后的多条线路及颜色列表：`2号线|#8CC220;7号线|#FF6900`。 */
    const val EXTRA_METRO_LINE_ITEMS = "line_items"
    const val EXTRA_METRO_DETAIL = "detail"
    const val EXTRA_METRO_TOPIC = "topic"
    const val EXTRA_METRO_CITY = "city"
    const val EXTRA_METRO_CITY_NAME = "city_name"
    const val EXTRA_METRO_INTENT_URI = "intent_uri"
    const val EXTRA_METRO_NATIVE_PKG = "native_pkg"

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

    private val STOPS_LEFT_REGEX = Regex("(?:还剩|剩余|剩|还有)\\s*(\\d{1,2})\\s*站")
    private val ARRIVING_REGEX = Regex("即将到站|即将下车|准备下车|请下车|到达目的地|已到站")
    private val DISTANCE_REGEX = Regex("(\\d+(?:\\.\\d+)?)\\s*(?:公里|千米|km|米|m)(?![A-Za-z])", RegexOption.IGNORE_CASE)
    private val ETA_REGEX = Regex("(?:约|预计)?\\s*(\\d{1,3})\\s*(?:分钟|min)", RegexOption.IGNORE_CASE)
    private val NAV_HINT_REGEX = Regex(
        "导航|路线|直行|左转|右转|掉头|进入|前往|步行|骑行|驾车|公交|地铁|号线|路|站|下车|换乘|距离|预计|到达|km|min|turn|head|continue|exit|arrive|stops?",
        RegexOption.IGNORE_CASE,
    )
    private val LINE_ENTRY_REGEX = Regex("\"line\"\\s*:\\s*\"([^\"]{1,24})\"")
    private val COLOR_ENTRY_REGEX = Regex("\"color\"\\s*:\\s*\"(#[0-9A-Fa-f]{6})\"")
    /** 小米负一屏真实 lineData 为 KV JsonObject：{"2号线":"#0052A5","4号线":"#008C95"}。 */
    private val LINE_DATA_OBJECT_REGEX = Regex("\"lineData\"\\s*:\\s*\"?(\\{[^}]{1,512}\\})\"?")
    private val KV_LINE_COLOR_REGEX = Regex("\"([^\"]{1,24})\"\\s*:\\s*\"(#[0-9A-Fa-f]{6})\"")
    private val HEX_COLOR_REGEX = Regex("^#[0-9A-Fa-f]{6}$")

    data class NavIslandSpec(
        val packageName: String,
        val title: String,
        val subtitle: String,
        val capsuleText: String,
        val isTransit: Boolean,
    )

    data class LineBadge(
        val name: String,
        val color: String,
    )

    data class MetroEvent(
        val active: Boolean,
        val station: String,
        val lines: String = "",
        val lineColor: String = "",
        val lineItems: List<LineBadge> = emptyList(),
        val detail: String = "",
        val topic: String = "",
        val intentUri: String = "",
        val nativePkg: String = "",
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
     * 兼容 `MetroCodeReminderWidgetData` 真实字段（`locationName`、`lineData`、`intentContent`、`pkgName`），
     * 排除教学引导卡片（`metro_education`）。
     */
    fun parseMetroDelivery(action: String?, deliveryEntityJson: String?): MetroEvent? {
        if (action.isNullOrBlank()) return null
        val json = deliveryEntityJson?.trim().orEmpty()

        if (action == "com.miui.servicedelivery.completeService") {
            if (json.isNotEmpty() && !json.contains("metro_qr_code", ignoreCase = true)) {
                return null
            }
            return MetroEvent(active = false, station = "", topic = "completeService")
        }

        if (action != "com.miui.servicedelivery.updateDataSet") return null
        if (!json.contains("metro_qr_code", ignoreCase = true)) return null
        if (json.contains("metro_education", ignoreCase = true)) return null

        val topic = extractJsonString(json, "topicName") ?: "metro_qr_code"
        val station = extractJsonString(json, "locationName")
            ?: extractJsonString(json, "stationName")
            ?: extractJsonString(json, "title")
            ?: extractJsonString(json, "cityName")
            ?: "地铁乘车码"

        val unescaped = json.replace("\\\"", "\"")
        val kvEntries = LINE_DATA_OBJECT_REGEX.find(unescaped)?.groupValues?.getOrNull(1)?.let { objStr ->
            KV_LINE_COLOR_REGEX.findAll(objStr)
                .map { it.groupValues[1].trim() to it.groupValues[2].trim() }
                .filter { it.first.isNotEmpty() }
                .take(6)
                .toList()
        }.orEmpty()

        val parsedItems = if (kvEntries.isNotEmpty()) {
            kvEntries.distinctBy { it.first }.take(6).map { LineBadge(it.first, it.second) }
        } else {
            val names = LINE_ENTRY_REGEX.findAll(unescaped)
                .map { it.groupValues[1].trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .take(6)
                .toList()
            val colors = COLOR_ENTRY_REGEX.findAll(unescaped)
                .map { it.groupValues[1].trim() }
                .toList()
            names.mapIndexed { idx, name ->
                LineBadge(name, colors.getOrNull(idx) ?: "#1677FF")
            }
        }
        val linesSummary = parsedItems.take(4).joinToString(" · ") { it.name }
        val lineColor = parsedItems.firstOrNull()?.color.orEmpty()

        val intentUri = extractJsonString(unescaped, "intentContent").orEmpty()
        val nativePkg = extractJsonString(unescaped, "pkgName").orEmpty()
        val detail = linesSummary.ifEmpty {
            extractJsonString(json, "subTitle")
                ?: extractJsonString(json, "content")
                ?: "点击快速亮码进出站"
        }

        return MetroEvent(
            active = true,
            station = station.take(16),
            lines = linesSummary.take(30),
            lineColor = if (HEX_COLOR_REGEX.matches(lineColor)) lineColor else "",
            lineItems = parsedItems,
            detail = detail.take(36),
            topic = topic,
            intentUri = intentUri,
            nativePkg = nativePkg,
        )
    }

    /** 序列化多条线路徽章用于跨进程 Intent 传递。 */
    fun encodeLineItems(items: List<LineBadge>): String =
        items.take(6).joinToString(";") { "${it.name.replace("|", "").replace(";", "")}|${resolveAccentColor(it.color)}" }

    /** 反序列化线路徽章列表；若缺失则从 `lines` + `lineColor` 兜底构造。 */
    fun decodeLineItems(encoded: String?, fallbackLines: String = "", fallbackColor: String = ""): List<LineBadge> {
        val raw = encoded?.trim().orEmpty()
        if (raw.isNotEmpty()) {
            val parsed = raw.split(";").mapNotNull { seg ->
                val parts = seg.split("|")
                val name = parts.getOrNull(0)?.trim().orEmpty()
                if (name.isEmpty()) return@mapNotNull null
                val color = resolveAccentColor(parts.getOrNull(1)?.trim())
                LineBadge(name, color)
            }.take(6)
            if (parsed.isNotEmpty()) return parsed
        }
        val names = fallbackLines.split("·", "/", ",", "、").map { it.trim() }.filter { it.isNotEmpty() }.take(6)
        val color = resolveAccentColor(fallbackColor)
        return names.map { LineBadge(it, color) }
    }

    /** 按感知亮度判断背景色是否偏亮（偏亮用深字 #111111，偏暗用白字 #FFFFFF）。 */
    fun isLightHexColor(hex: String): Boolean {
        if (!HEX_COLOR_REGEX.matches(hex)) return false
        val r = hex.substring(1, 3).toInt(16)
        val g = hex.substring(3, 5).toInt(16)
        val b = hex.substring(5, 7).toInt(16)
        val luma = 0.299 * r + 0.587 * g + 0.114 * b
        return luma >= 168.0
    }

    /** 胶囊右侧紧凑线路文本（例如 `2号线 · 4号线` -> `2/4号线`；混有命名线时拼接完整供跑马灯滚动），无线路时退回 `乘车码`。 */
    fun compactCapsuleLines(lines: String): String {
        val parts = lines.split("·", "/", ",", "、").map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return "乘车码"
        if (parts.size == 1) return parts.first().take(16)
        val allNumbered = parts.all { it.endsWith("号线") && it.length <= 5 }
        return if (allNumbered) {
            parts.joinToString("/") { it.removeSuffix("号线") } + "号线"
        } else {
            parts.joinToString("·") { it.removeSuffix("号线") }
        }.take(24)
    }

    /** 校验十六进制颜色，不合法时返回默认品牌蓝。 */
    fun resolveAccentColor(lineColor: String?): String =
        if (lineColor != null && HEX_COLOR_REGEX.matches(lineColor)) lineColor else "#1677FF"

    /** 对应乘车码提供方的拉起 URI（微信乘车码走负一屏小爱小程序能力，此处返回 null）。 */
    fun metroProviderUri(provider: String): String? = when (provider) {
        PROVIDER_ALIPAY -> "alipays://platformapi/startapp?appId=200011235"
        PROVIDER_WALLET -> "intent://tsmclient.mi.com/swiping?event_source=double_click_power&card_group_id=1&from=com.xiaomi.aireco#Intent;scheme=https;package=com.miui.tsmclient;end"
        PROVIDER_UNIONPAY -> "upwallet://rn/rnhtmlridingcode"
        else -> null
    }

    /** 乘车码提供方的兜底启动包名。 */
    fun metroProviderPackage(provider: String, nativePkg: String = ""): String = when (provider) {
        PROVIDER_AUTO -> nativePkg.ifBlank { "com.eg.android.AlipayGphone" }
        PROVIDER_ALIPAY -> "com.eg.android.AlipayGphone"
        PROVIDER_WECHAT -> "com.tencent.mm"
        PROVIDER_WALLET -> "com.miui.tsmclient"
        PROVIDER_UNIONPAY -> "com.unionpay"
        else -> "com.eg.android.AlipayGphone"
    }

    /** 乘车码提供方的图标包名（真机实证 HyperOS 4 小米交通卡包名即 com.miui.tsmclient）。 */
    fun metroProviderIconPackage(provider: String, nativePkg: String = ""): String =
        metroProviderPackage(provider, nativePkg)

    /**
     * 国内地铁广播未显式传 cityId 时，按站名、特色线路名与跳转 URI 轻量推断内地城市键，
     * 用于渲染对应城市地铁几何徽章（未命中时返回空字符串，自动回退通用地铁列车徽章）。
     */
    fun inferDomesticCityId(
        explicitCity: String,
        station: String,
        lines: String,
        intentUri: String = "",
    ): String {
        if (explicitCity.isNotBlank()) return explicitCity.trim().lowercase()
        val hay = "$station $lines $intentUri"
        return when {
            hay.contains("南京") || hay.contains("S1号线") || hay.contains("S3号线") || hay.contains("S8号线") -> "nanjing"
            hay.contains("广州") || hay.contains("APM") || hay.contains("广佛") || hay.contains("珠江新城") || hay.contains("体育西") -> "guangzhou"
            hay.contains("北京") || hay.contains("西二旗") || hay.contains("昌平线") || hay.contains("亦庄线") || hay.contains("房山线") || hay.contains("大兴") -> "beijing"
            hay.contains("上海") || hay.contains("人民广场") || hay.contains("徐家汇") || hay.contains("陆家嘴") || hay.contains("浦江线") || hay.contains("磁浮") -> "shanghai"
            hay.contains("深圳") || hay.contains("车公庙") || hay.contains("福田") || hay.contains("前海湾") || hay.contains("宝安中心") -> "shenzhen"
            hay.contains("重庆") || hay.contains("李子坝") || hay.contains("较场口") || hay.contains("观音桥") -> "chongqing"
            hay.contains("成都") || hay.contains("春熙路") || hay.contains("天府广场") || hay.contains("犀浦") -> "chengdu"
            hay.contains("杭州") || hay.contains("凤起路") || hay.contains("武林广场") || hay.contains("钱江世纪城") -> "hangzhou"
            hay.contains("武汉") || hay.contains("光谷") || hay.contains("江汉路") || hay.contains("阳逻线") -> "wuhan"
            hay.contains("西安") || hay.contains("钟楼") || hay.contains("小寨") -> "xian"
            hay.contains("苏州") || hay.contains("东方之门") -> "suzhou"
            hay.contains("天津") || hay.contains("津滨") -> "tianjin"
            hay.contains("长沙") || hay.contains("五一广场") -> "changsha"
            hay.contains("郑州") || hay.contains("二七广场") -> "zhengzhou"
            hay.contains("青岛") || hay.contains("五四广场") -> "qingdao"
            hay.contains("厦门") -> "xiamen"
            hay.contains("合肥") -> "hefei"
            hay.contains("宁波") -> "ningbo"
            else -> ""
        }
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
        val m = Regex("\"$key\"\\s*:\\s*\"([^\"]{1,256})\"").find(json) ?: return null
        val v = m.groupValues[1].trim()
        return v.ifEmpty { null }
    }
}
