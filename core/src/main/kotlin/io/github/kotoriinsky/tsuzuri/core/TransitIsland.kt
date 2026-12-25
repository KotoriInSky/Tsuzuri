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
    /** SystemUI 告诉负一屏岛上现在是哪一站，小爱建议的乘车码卡片跟着显示同一站；active=false 为不再干预。 */
    const val ACTION_METRO_SHOWN = "io.github.kotoriinsky.tsuzuri.METRO_SHOWN"
    /** 海外地铁围栏模拟坐标测试广播（仅用于开发/真机验证）。 */
    const val ACTION_OVERSEAS_TEST_LOC = "io.github.kotoriinsky.tsuzuri.OVERSEAS_METRO_TEST_LOC"
    /** 模块内更新海外地铁离线包后，通知 system_server 热重载索引的广播。 */
    const val ACTION_OVERSEAS_RELOAD = "io.github.kotoriinsky.tsuzuri.OVERSEAS_METRO_RELOAD"
    /** system_server 被动定位命中内地地铁城市时，仅在城市切换时向 SystemUI 同步的轻量城市提示广播。 */
    const val ACTION_DOMESTIC_CITY_HINT = "io.github.kotoriinsky.tsuzuri.DOMESTIC_CITY_HINT"
    /** SystemUI 挂出/撤掉国内地铁岛时，通知 system_server 建立或清理单站离站锚点围栏的广播。 */
    const val ACTION_DOMESTIC_ANCHOR = "io.github.kotoriinsky.tsuzuri.DOMESTIC_METRO_ANCHOR"
    /** system_server 告诉 SystemUI：人已经离开收过岛的站，可以再为它弹岛。 */
    const val ACTION_METRO_AWAY = "io.github.kotoriinsky.tsuzuri.METRO_AWAY"
    /** 国内地铁单站离站围栏半径（米）：列车驶离本站或步行离开站区超过此距离自动收起岛。 */
    const val DOMESTIC_EXIT_RADIUS_M = 300.0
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
    /** 是否处于乘车中态（true 时胶囊左侧固定「乘坐中」、右侧显示当前站点，且静默更新不弹大卡）。 */
    const val EXTRA_METRO_RIDING = "riding"
    /** 离站事件：只是到过站边又走远了，是不是坐车走的由 SystemUI 用传感器判断。 */
    const val EXTRA_METRO_LEFT = "left"
    /** 离站事件：人到过这一站，收岛后别再为它反复弹。 */
    const val EXTRA_METRO_HUSH = "hush"
    /** 撤锚点时带上刚收起的站，以及是不是坐过车才收的。 */
    const val EXTRA_METRO_QUIET_STATION = "quiet_station"
    const val EXTRA_METRO_QUIET_AFTER_RIDE = "quiet_after_ride"
    /** 报站来源：负一屏转发的小爱建议记为 [METRO_SOURCE_AICR]（Geek 围栏，SystemUI 端按最小间隔压着）。 */
    const val EXTRA_METRO_SOURCE = "source"
    const val METRO_SOURCE_AICR = "aicr"
    /** SystemUI 内部：被压着的报站到点重送时带上，不再压。 */
    const val EXTRA_METRO_RELEASED = "released"

    /** 卡片改成岛上的站以后，小爱原来报的站名与线路留在这两个字段：站序判断只认它们，否则等于自己给自己报站。 */
    const val SLOT_SRC_STATION = "tsuzuri_src_station"
    const val SLOT_SRC_LINES = "tsuzuri_src_lines"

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
    private val ARRIVING_REGEX = Regex("即将到站|即将下车|准备下车|请下车")
    private val ARRIVED_REGEX = Regex("已到达目的地|到达目的地|已到达|已到站|导航结束|本次导航结束|行程结束|arrived|you have arrived", RegexOption.IGNORE_CASE)
    private val DEST_STATION_REGEX = Regex("(?:下车站|目的站|终点站|下一站|前往|开往|即将到达|到达)\\s*[：: ]?\\s*([\\u4e00-\\u9fffA-Za-z0-9·]{2,14}?站)")
    private val GET_OFF_STATION_REGEX = Regex("在\\s*([\\u4e00-\\u9fffA-Za-z0-9·]{2,14}?站?)\\s*(?:下车|换乘)")
    private val ANY_STATION_REGEX = Regex("([\\u4e00-\\u9fffA-Za-z0-9]{2,12}站)")
    private val DEST_PLACE_REGEX = Regex("(?:到达目的地|已到达|前往|目的地)\\s*[：: ]?\\s*([\\u4e00-\\u9fffA-Za-z0-9·()（）]{2,16})")
    private val DISTANCE_REGEX = Regex("(\\d+(?:\\.\\d+)?)\\s*(?:公里|千米|km|米|m)(?![A-Za-z])", RegexOption.IGNORE_CASE)
    private val ETA_REGEX = Regex("(?:约|预计)?\\s*(\\d{1,3})\\s*(?:分钟|min)", RegexOption.IGNORE_CASE)
    private val NAV_HINT_REGEX = Regex(
        "导航|路线|直行|左转|右转|掉头|调头|靠左|靠右|匝道|环岛|步行|骑行|驾车|公交|地铁|号线|下车|换乘|下一站|(?:还剩|剩余|剩|还有)\\s*\\d+\\s*站|距离|预计|到达|\\b(?:km|min|turn|head|continue|exit|arrive|stops?)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val GENERIC_MAP_SHELL_LINES: Set<String> = setOf(
        "高德地图", "百度地图", "腾讯地图", "Google Maps", "谷歌地图", "滴滴出行", "Waze",
        "正在导航", "正在为您导航", "导航中", "后台导航中", "语音导航中",
        "高德地图持续为您导航", "百度地图持续为您导航", "腾讯地图持续为您导航", "持续为您导航",
        "步行导航中", "骑行导航中", "驾车导航中", "公交导航中", "地铁导航中", "正在为您规划路线",
    )
    private val TURN_ACTION_REGEX = Regex(
        "掉头|调头|环岛|左前方|靠左|右前方|靠右|匝道|左转|右转|直行|turn left|turn right|u-turn|roundabout|keep left|keep right|ramp|continue|straight",
        RegexOption.IGNORE_CASE,
    )
    private val KV_LINE_COLOR_REGEX = Regex("\"([^\"]{1,24})\"\\s*:\\s*\"(#[0-9A-Fa-f]{6})\"")
    private val HEX_COLOR_REGEX = Regex("^#[0-9A-Fa-f]{6}$")

    enum class NavMode {
        TRANSIT,
        WALK,
        RIDE,
        DRIVE,
    }

    enum class NavManeuver {
        STRAIGHT,
        LEFT,
        RIGHT,
        SLIGHT_LEFT,
        SLIGHT_RIGHT,
        UTURN,
        ROUNDABOUT,
        RAMP,
        TRANSIT,
        ARRIVED,
    }

    data class NavIslandSpec(
        val packageName: String,
        val title: String,
        val subtitle: String,
        val capsuleText: String,
        val isTransit: Boolean,
        val mode: NavMode = if (isTransit) NavMode.TRANSIT else NavMode.DRIVE,
        val leftCapsule: String = "",
        val rightCapsule: String = capsuleText,
        val arrived: Boolean = false,
        val maneuver: NavManeuver = when {
            arrived -> NavManeuver.ARRIVED
            isTransit -> NavManeuver.TRANSIT
            else -> NavManeuver.STRAIGHT
        },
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
        val city: String = "",
    )

    data class DomesticCity(
        val id: String,
        val zhName: String,
        val lat: Double,
        val lon: Double,
        val radiusKm: Double = 65.0,
        val keywords: List<String> = emptyList(),
    )

    /**
     * 中国内地全部 45 座已开通城市轨道交通城市表（中心坐标 + 覆盖半径 + 高区分度站/线关键词）。
     * 邻近都市圈（广佛、深莞、沪苏、锡常、杭绍等）在 [findDomesticCityByLocation] 中按最近中心距离裁决。
     */
    val DOMESTIC_CITIES: List<DomesticCity> = listOf(
        DomesticCity("beijing", "北京", 39.9042, 116.4074, 85.0, listOf("西二旗", "昌平线", "亦庄线", "房山线", "大兴")),
        DomesticCity("shanghai", "上海", 31.2304, 121.4737, 70.0, listOf("人民广场", "徐家汇", "陆家嘴", "浦江线", "磁浮")),
        DomesticCity("guangzhou", "广州", 23.1291, 113.2644, 65.0, listOf("APM", "珠江新城", "体育西", "广州塔")),
        DomesticCity("shenzhen", "深圳", 22.5431, 114.0579, 55.0, listOf("车公庙", "福田", "前海湾", "宝安中心")),
        DomesticCity("nanjing", "南京", 32.0603, 118.7969, 65.0, listOf("S1号线", "S3号线", "S8号线", "新街口")),
        DomesticCity("chongqing", "重庆", 29.5630, 106.5516, 75.0, listOf("李子坝", "较场口", "观音桥")),
        DomesticCity("chengdu", "成都", 30.5728, 104.0668, 70.0, listOf("春熙路", "天府广场", "犀浦")),
        DomesticCity("hangzhou", "杭州", 30.2741, 120.1551, 60.0, listOf("凤起路", "武林广场", "钱江世纪城")),
        DomesticCity("wuhan", "武汉", 30.5928, 114.3055, 70.0, listOf("光谷", "江汉路", "阳逻线")),
        DomesticCity("xian", "西安", 34.3416, 108.9398, 65.0, listOf("钟楼", "小寨", "大雁塔")),
        DomesticCity("suzhou", "苏州", 31.2989, 120.5853, 55.0, listOf("东方之门", "广济南路")),
        DomesticCity("tianjin", "天津", 39.0842, 117.2009, 70.0, listOf("津滨", "营口道")),
        DomesticCity("changsha", "长沙", 28.2282, 112.9388, 60.0, listOf("五一广场", "橘子洲")),
        DomesticCity("zhengzhou", "郑州", 34.7466, 113.6254, 65.0, listOf("二七广场", "紫荆山")),
        DomesticCity("qingdao", "青岛", 36.0671, 120.3826, 70.0, listOf("五四广场", "蓝谷快线")),
        DomesticCity("xiamen", "厦门", 24.4798, 118.0894, 50.0, listOf("镇海路", "吕厝")),
        DomesticCity("hefei", "合肥", 31.8206, 117.2272, 60.0, listOf("大东门", "三孝口")),
        DomesticCity("ningbo", "宁波", 29.8683, 121.5440, 60.0, listOf("鼓楼", "东门口")),
        DomesticCity("shenyang", "沈阳", 41.8057, 123.4315, 65.0, listOf("青年大街", "中街")),
        DomesticCity("dalian", "大连", 38.9140, 121.6147, 70.0, listOf("西安路", "青泥洼桥")),
        DomesticCity("harbin", "哈尔滨", 45.8038, 126.5350, 65.0, listOf("博物馆", "中央大街")),
        DomesticCity("changchun", "长春", 43.8171, 125.3235, 65.0, listOf("解放大路", "卫星广场")),
        DomesticCity("jinan", "济南", 36.6512, 117.1201, 65.0, listOf("八涧堡", "王府庄")),
        DomesticCity("wuxi", "无锡", 31.4912, 120.3119, 45.0, listOf("三阳广场", "市民中心")),
        DomesticCity("changzhou", "常州", 31.8112, 119.9741, 45.0, listOf("文化宫", "南大街")),
        DomesticCity("xuzhou", "徐州", 34.2044, 117.2841, 55.0, listOf("彭城广场")),
        DomesticCity("nantong", "南通", 31.9802, 120.8943, 50.0, listOf("和平桥")),
        DomesticCity("fuzhou", "福州", 26.0745, 119.2965, 60.0, listOf("南门兜", "东街口")),
        DomesticCity("nanchang", "南昌", 28.6820, 115.8579, 60.0, listOf("八一广场", "秋水广场")),
        DomesticCity("kunming", "昆明", 24.8801, 102.8329, 65.0, listOf("东风广场", "环城南路")),
        DomesticCity("guiyang", "贵阳", 26.6470, 106.6302, 60.0, listOf("喷水池", "林城西路")),
        DomesticCity("nanning", "南宁", 22.8170, 108.3665, 60.0, listOf("朝阳广场", "金湖广场")),
        DomesticCity("shijiazhuang", "石家庄", 38.0428, 114.5149, 60.0, listOf("北国商城", "新百广场")),
        DomesticCity("taiyuan", "太原", 37.8706, 112.5489, 55.0, listOf("大南门", "府西街")),
        DomesticCity("hohhot", "呼和浩特", 40.8426, 111.7492, 55.0, listOf("新华广场")),
        DomesticCity("lanzhou", "兰州", 36.0611, 103.8343, 55.0, listOf("东方红广场", "西关")),
        DomesticCity("urumqi", "乌鲁木齐", 43.8256, 87.6168, 60.0, listOf("南门", "八楼")),
        DomesticCity("foshan", "佛山", 23.0215, 113.1214, 45.0, listOf("祖庙", "千灯湖", "广佛线")),
        DomesticCity("dongguan", "东莞", 23.0207, 113.7518, 45.0, listOf("鸿福路", "虎门火车站")),
        DomesticCity("luoyang", "洛阳", 34.6197, 112.4540, 50.0, listOf("解放路", "王城公园")),
        DomesticCity("wuhu", "芜湖", 31.3529, 118.4331, 45.0, listOf("鸠兹广场")),
        DomesticCity("shaoxing", "绍兴", 30.0298, 120.5803, 45.0, listOf("城市广场", "鲁迅故里")),
        DomesticCity("wenzhou", "温州", 27.9938, 120.6994, 55.0, listOf("S1线", "S2线", "惠民路")),
        DomesticCity("jinhua", "金华", 29.0791, 119.6474, 55.0, listOf("金义东", "八一南街")),
        DomesticCity("taizhou", "台州", 28.6564, 121.4208, 55.0, listOf("台州火车站")),
    )

    private val DOMESTIC_CITY_IDS: Set<String> = DOMESTIC_CITIES.map { it.id }.toSet()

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

        val rawLines = buildList {
            title?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            text?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            subText?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            for (line in extraLines) {
                val t = line.trim()
                if (t.isNotEmpty() && t !in this) add(t)
            }
        }
        if (rawLines.isEmpty()) return null

        val combined = rawLines.joinToString(" ")
        if (!NAV_HINT_REGEX.containsMatchIn(combined)) return null

        // 高德/百度常把 title 设为「高德地图」/「高德地图持续为您导航」，优先剔除纯保活壳子行
        val meaningful = rawLines.filterNot { it in GENERIC_MAP_SHELL_LINES }
        val arrived = ARRIVED_REGEX.containsMatchIn(combined)
        val hasActionableInfo = arrived ||
            TURN_ACTION_REGEX.containsMatchIn(combined) ||
            DISTANCE_REGEX.containsMatchIn(combined) ||
            ETA_REGEX.containsMatchIn(combined) ||
            STOPS_LEFT_REGEX.containsMatchIn(combined) ||
            ARRIVING_REGEX.containsMatchIn(combined) ||
            extractTransitStation(combined) != null
        // 纯保活空壳通知（既无转向也无距离/耗时/站数/到达信息）一律跳过，不挂无意义空岛
        if (meaningful.isEmpty() && !hasActionableInfo) return null
        if (!hasActionableInfo) return null
        val lines = meaningful.ifEmpty { rawLines }

        val mainTitle = lines.first().take(28)
        val subtitle = lines.drop(1).joinToString(" · ").ifBlank { mainTitle }.take(42)
        val mode = detectNavMode(combined)
        val isTransit = mode == NavMode.TRANSIT
        val (maneuver, leftCapsule, rightCapsule) = buildNavCapsules(combined, mainTitle, mode, arrived)

        return NavIslandSpec(
            packageName = packageName,
            title = mainTitle,
            subtitle = subtitle,
            capsuleText = rightCapsule,
            isTransit = isTransit,
            mode = mode,
            leftCapsule = leftCapsule,
            rightCapsule = rightCapsule,
            arrived = arrived,
            maneuver = maneuver,
        )
    }

    /**
     * 解析负一屏 `ServiceDeliveryReceiver` 的地铁乘车码事件。
     *
     * 小米负一屏真实 `deliveryEntity` 为 `ServiceDeliveryEntity`（含多张不同业务卡片的
     * `intentServiceInfoList`），且地铁槽位位于 `slots` 下的蛇形命名字段（`location_name`、
     * `city_name`、`line_info`、`intent_content`、`package_name`、`default_flag`）。
     *
     * 必须先按条目精确隔离地铁卡片，再读取明确站点字段：
     *  - 严禁跨卡片用通用 `"title"` 字段兜底站名（防止把商店/活动等其它卡片标题误当站名）；
     *  - 排除教学卡（`metro_education`）与低优默认兜底卡（`open_metro_code_low` / `default_flag="1"`）；
     *  - 缺失有效站名时一律忽略返回 `null`。
     */
    fun parseMetroDelivery(
        action: String?,
        deliveryEntityJson: String?,
        instanceIds: Array<String>? = null,
    ): MetroEvent? {
        if (action.isNullOrBlank()) return null
        val json = deliveryEntityJson?.trim().orEmpty()

        if (action == "com.miui.servicedelivery.completeService") {
            val ids = instanceIds?.filter { it.isNotBlank() }.orEmpty()
            if (ids.isNotEmpty()) {
                val hasMetroId = ids.any {
                    it.contains("metro_code", ignoreCase = true) ||
                        it.contains("metro_qr_code", ignoreCase = true)
                }
                return if (hasMetroId) {
                    MetroEvent(active = false, station = "", topic = "completeService")
                } else {
                    null
                }
            }
            if (json.isEmpty() ||
                (!json.contains("metro_qr_code", ignoreCase = true) &&
                    !json.contains("metro_code", ignoreCase = true))
            ) {
                return null
            }
            return MetroEvent(active = false, station = "", topic = "completeService")
        }

        if (action != "com.miui.servicedelivery.updateDataSet") return null
        if (!json.contains("metro_qr_code", ignoreCase = true) &&
            !json.contains("metro_code.subway.enter", ignoreCase = true)
        ) {
            return null
        }

        val root = MiniJson.parse(json) as? Map<*, *> ?: return null
        val metroItem = findMetroDeliveryItem(root) ?: return null
        val slots = metroItem["slots"] as? Map<*, *>
        val extraInfo = metroItem["extraInfo"] as? Map<*, *>

        val topic = firstNonBlank(
            stringField(extraInfo, "topicName"),
            stringField(metroItem, "topicName"),
        ).ifEmpty { "metro_qr_code" }

        // 排除教学引导卡与离站后的低优默认兜底卡（无站点、仅 default_flag=1）
        if (topic.contains("metro_education", ignoreCase = true)) return null
        if (topic.contains("open_metro_code_low", ignoreCase = true)) return null
        val defaultFlag = firstNonBlank(
            stringField(slots, "default_flag"),
            stringField(metroItem, "default_flag"),
        )
        if (defaultFlag == "1") return null

        // 站名只认明确站点字段，绝不再用通用 title 兜底（防止串台抓取其他业务卡片标题）
        val srcStation = stringField(slots, SLOT_SRC_STATION)
        val station = firstNonBlank(
            srcStation,
            stringField(slots, "location_name"),
            stringField(slots, "locationName"),
            stringField(slots, "stationName"),
            stringField(metroItem, "location_name"),
            stringField(metroItem, "locationName"),
            stringField(metroItem, "stationName"),
        )
        if (station.isEmpty()) return null

        val rawLineData = if (srcStation.isNotEmpty()) slots?.get(SLOT_SRC_LINES) else slots?.get("line_info")
            ?: slots?.get("lineData")
            ?: metroItem["line_info"]
            ?: metroItem["lineData"]
        val parsedItems = parseLineBadges(rawLineData)
        val linesSummary = parsedItems.joinToString(" · ") { it.name }
        val lineColor = parsedItems.firstOrNull()?.color.orEmpty()

        val intentUri = firstNonBlank(
            stringField(slots, "intent_content"),
            stringField(slots, "intentContent"),
            stringField(metroItem, "intent_content"),
            stringField(metroItem, "intentContent"),
        )
        val nativePkg = firstNonBlank(
            stringField(slots, "package_name"),
            stringField(slots, "pkgName"),
            stringField(metroItem, "package_name"),
            stringField(metroItem, "pkgName"),
        )
        val rawCity = firstNonBlank(
            stringField(slots, "city_name"),
            stringField(slots, "cityName"),
            stringField(metroItem, "city_name"),
            stringField(metroItem, "cityName"),
            stringField(metroItem, "city"),
        )
        val city = matchDomesticCityName(rawCity)
        val detail = linesSummary.ifEmpty {
            firstNonBlank(
                stringField(metroItem, "subTitle"),
                stringField(metroItem, "content"),
            ).ifEmpty { "点击快速亮码进出站" }
        }

        return MetroEvent(
            active = true,
            station = station.take(16),
            lines = linesSummary,
            lineColor = if (HEX_COLOR_REGEX.matches(lineColor)) lineColor else "",
            lineItems = parsedItems,
            detail = detail.take(36),
            topic = topic,
            intentUri = intentUri,
            nativePkg = nativePkg,
            city = city,
        )
    }

    private fun findMetroDeliveryItem(root: Map<*, *>): Map<*, *>? {
        val list = root["intentServiceInfoList"] as? List<*>
        if (list != null) {
            for (elem in list) {
                val item = elem as? Map<*, *> ?: continue
                if (isMetroDeliveryItem(item)) return item
            }
            return null
        }
        return if (isMetroDeliveryItem(root)) root else null
    }

    private fun isMetroDeliveryItem(item: Map<*, *>): Boolean {
        val instanceId = stringField(item, "instanceId")
        if (instanceId.contains("metro_code", ignoreCase = true) ||
            instanceId.contains("metro_qr_code", ignoreCase = true)
        ) {
            return true
        }
        val extraInfo = item["extraInfo"] as? Map<*, *>
        val topic = firstNonBlank(stringField(extraInfo, "topicName"), stringField(item, "topicName"))
        if (topic.contains("metro_qr_code", ignoreCase = true)) return true

        val prop = item["intentionProperty"] as? Map<*, *>
        val subCat = stringField(prop, "subCategory")
        if (subCat.equals("metro_qr_code", ignoreCase = true)) return true

        return false
    }

    /**
     * 把小爱建议的乘车码卡片改成岛上的站，要写哪些字段；不是带站名的乘车码卡、或已经一致时返回空。
     * @param slot 读卡片现有字段
     */
    fun metroCardPatch(topic: String, slot: (String) -> String?, station: String, items: List<LineBadge>): Map<String, String> {
        val current = slot("location_name").orEmpty()
        if (station.isEmpty() || current.isEmpty() || slot("default_flag") == "1") return emptyMap()
        if (!topic.contains("metro_qr_code", ignoreCase = true) || topic.contains("metro_education", ignoreCase = true)) return emptyMap()
        if (MetroRoutes.norm(current) == MetroRoutes.norm(station)) return emptyMap()
        val patch = LinkedHashMap<String, String>()
        if (slot(SLOT_SRC_STATION).isNullOrEmpty()) {
            patch[SLOT_SRC_STATION] = current
            patch[SLOT_SRC_LINES] = slot("line_info").orEmpty()
        }
        patch["location_name"] = station
        if (items.isNotEmpty()) {
            patch["line_info"] = items.joinToString(",", "{", "}") {
                "\"${it.name.replace("\\", "").replace("\"", "")}\":\"${resolveAccentColor(it.color)}\""
            }
        }
        return patch
    }

    private fun parseLineBadges(raw: Any?): List<LineBadge> {
        if (raw == null) return emptyList()
        val parsed = when (raw) {
            is String -> {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return emptyList()
                MiniJson.parse(trimmed) ?: run {
                    // 兼容非标准转义片段兜底
                    val unescaped = trimmed.replace("\\\"", "\"")
                    val kv = KV_LINE_COLOR_REGEX.findAll(unescaped)
                        .map { it.groupValues[1].trim() to it.groupValues[2].trim() }
                        .filter { it.first.isNotEmpty() }
                        .map { normalizeLineName(it.first) to it.second }
                        .filter { it.first.isNotEmpty() }
                        .distinctBy { it.first }
                        .take(MAX_LINE_ITEMS)
                        .map { LineBadge(it.first, resolveAccentColor(it.second)) }
                        .toList()
                    return kv
                }
            }
            else -> raw
        }
        return when (parsed) {
            is Map<*, *> -> parsed.entries.mapNotNull { (k, v) ->
                val name = normalizeLineName((k as? String).orEmpty())
                if (name.isEmpty()) return@mapNotNull null
                val color = resolveAccentColor((v as? String)?.trim())
                LineBadge(name, color)
            }.distinctBy { it.name }.take(MAX_LINE_ITEMS)
            is List<*> -> parsed.mapNotNull { elem ->
                val m = elem as? Map<*, *> ?: return@mapNotNull null
                val name = normalizeLineName(stringField(m, "line"))
                if (name.isEmpty()) return@mapNotNull null
                val color = resolveAccentColor(stringField(m, "color"))
                LineBadge(name, color)
            }.distinctBy { it.name }.take(MAX_LINE_ITEMS)
            else -> emptyList()
        }
    }

    private fun stringField(map: Map<*, *>?, key: String): String =
        (map?.get(key) as? String)?.trim().orEmpty()

    private fun firstNonBlank(vararg values: String): String =
        values.firstOrNull { it.isNotEmpty() }.orEmpty()

    /** 序列化多条线路徽章用于跨进程 Intent 传递。 */
    fun encodeLineItems(items: List<LineBadge>): String =
        items.take(MAX_LINE_ITEMS).joinToString(";") { "${it.name.replace("|", "").replace(";", "")}|${resolveAccentColor(it.color)}" }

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
            }.take(MAX_LINE_ITEMS)
            if (parsed.isNotEmpty()) return parsed
        }
        val names = fallbackLines.split("·", "/", ",", "、").map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_LINE_ITEMS)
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

    /**
     * 胶囊右侧紧凑线路文本，无线路时退回 `乘车码`：
     *  - 全是数字线：`2号线 · 4号线 · 13号线` → `2/4/13号线`；
     *  - 混有命名线 / 字母线：各自保留全名，`·` 连接（`1号线·亦庄线`，不再出现孤零零的 `1`）；
     *  - 最多显示 [CAPSULE_MAX_LINES] 条，其余折成 ` +N`（展开态线路条不限条数）。
     */
    fun compactCapsuleLines(lines: String): String {
        val parts = lines.split("·", "/", ",", "、")
            .map { normalizeLineName(it) }
            .filter { it.isNotEmpty() }
            .distinct()
        if (parts.isEmpty()) return "乘车码"
        val shown = parts.take(CAPSULE_MAX_LINES)
        val extra = parts.size - shown.size
        val body = when {
            shown.size == 1 -> shown.first()
            shown.all { NUMBERED_LINE_REGEX.matches(it) } ->
                shown.joinToString("/") { it.removeSuffix("号线") } + "号线"
            else -> shown.joinToString("·")
        }
        return if (extra > 0) "$body +$extra" else body
    }

    /** 胶囊里最多显示几条线路，其余折成 `+N`。 */
    const val CAPSULE_MAX_LINES = 3

    /** 单站线路条数的安全上限（数据里最多 6 条；只防异常数据撑爆广播与位图）。 */
    const val MAX_LINE_ITEMS = 12

    private val NUMBERED_LINE_REGEX = Regex("^\\d+号线$")
    private val CN_NUMBERED_LINE_REGEX = Regex("^([一二三四五六七八九十]{1,3})号线$")
    private val LINE_TRAD_TO_SIMP: Map<Char, Char> = mapOf(
        '輕' to '轻', '綫' to '线', '線' to '线', '號' to '号', '鐵' to '铁', '東' to '东',
        '機' to '机', '場' to '场', '環' to '环', '島' to '岛', '灣' to '湾', '馬' to '马',
        '門' to '门', '區' to '区', '際' to '际', '專' to '专', '觀' to '观', '龍' to '龙',
    )
    /** 只是运营主体 / 制式前缀，去掉后与同线其它写法合并（`港铁东铁线` = `东铁线`）。 */
    private val LINE_NAME_PREFIXES = listOf("重庆市郊铁路", "港铁")

    /**
     * 线路名归一化：繁转简、中文数字号线转阿拉伯数字（`二号线` → `2号线`）、去空白、
     * 去运营主体前缀、合并同线别名（`杭海城际铁路大站车` / `杭海城际铁路` → `杭海城际`，
     * `清远长隆磁浮旅游专线` → `清远长隆磁浮`）。英文 / 字母写法（`HEXI`、`S1号线`、`APM线`）原样保留。
     */
    fun normalizeLineName(raw: String): String {
        var s = raw.trim().filterNot { it.isWhitespace() }
        if (s.isEmpty()) return s
        s = String(CharArray(s.length) { LINE_TRAD_TO_SIMP[s[it]] ?: s[it] })
        CN_NUMBERED_LINE_REGEX.matchEntire(s)?.let { m ->
            chineseNumber(m.groupValues[1])?.let { return "${it}号线" }
        }
        for (p in LINE_NAME_PREFIXES) {
            if (s.startsWith(p) && s.length > p.length + 1) s = s.removePrefix(p)
        }
        s = s.removeSuffix("大站车")
        if (s.endsWith("城际铁路")) s = s.removeSuffix("铁路")
        if (s.endsWith("旅游专线") && s.length > 6) s = s.removeSuffix("旅游专线")
        return s
    }

    private fun chineseNumber(cn: String): Int? {
        val digit = mapOf('一' to 1, '二' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
        return when {
            cn == "十" -> 10
            cn.length == 1 -> digit[cn[0]]
            cn.length == 2 && cn[0] == '十' -> digit[cn[1]]?.let { 10 + it }
            cn.length == 2 && cn[1] == '十' -> digit[cn[0]]?.let { it * 10 }
            cn.length == 3 && cn[1] == '十' -> {
                val a = digit[cn[0]] ?: return null
                val b = digit[cn[2]] ?: return null
                a * 10 + b
            }
            else -> null
        }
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

    /** 将中英文城市名（如「北京市」「南京」「shenzhen」）归一化为 45 城标准 cityId；未命中返回空串。 */
    fun matchDomesticCityName(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        val lower = t.lowercase()
        if (lower in DOMESTIC_CITY_IDS) return lower
        for (c in DOMESTIC_CITIES) {
            if (t.contains(c.zhName) || lower == c.id) return c.id
        }
        return ""
    }

    /**
     * 按经纬度查询所处的中国内地地铁城市（45 城中心坐标 + 覆盖半径，重叠都市圈取最近中心）。
     * 用于 `system_server` 被动定位城市兜底，零网络零额外耗电。
     */
    fun findDomesticCityByLocation(lat: Double, lon: Double): String {
        if (lat.isNaN() || lon.isNaN()) return ""
        var bestId = ""
        var bestDist = Double.MAX_VALUE
        for (c in DOMESTIC_CITIES) {
            val d = haversineKm(lat, lon, c.lat, c.lon)
            if (d <= c.radiusKm && d < bestDist) {
                bestDist = d
                bestId = c.id
            }
        }
        return bestId
    }

    /**
     * 国内地铁广播解析城市 ID，优先级：
     *  1. 显式 cityId / 负一屏下发的 `cityName`
     *  2. 站名、特色线路名、跳转 URI 匹配 45 城关键词
     *  3. `system_server` 被动定位缓存的城市 ID 兜底
     */
    fun inferDomesticCityId(
        explicitCity: String,
        station: String,
        lines: String,
        intentUri: String = "",
        cachedGeoCity: String = "",
    ): String {
        val explicit = explicitCity.trim()
        if (explicit.isNotEmpty()) {
            return matchDomesticCityName(explicit).ifEmpty { explicit.lowercase() }
        }
        val hay = "$station $lines $intentUri"
        for (c in DOMESTIC_CITIES) {
            if (hay.contains(c.zhName)) return c.id
            for (kw in c.keywords) {
                if (hay.contains(kw)) return c.id
            }
        }
        return matchDomesticCityName(cachedGeoCity)
    }

    private fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = kotlin.math.sin(dLat / 2) * kotlin.math.sin(dLat / 2) +
            kotlin.math.cos(Math.toRadians(lat1)) * kotlin.math.cos(Math.toRadians(lat2)) *
            kotlin.math.sin(dLon / 2) * kotlin.math.sin(dLon / 2)
        return 2 * r * kotlin.math.asin(kotlin.math.sqrt(a.coerceIn(0.0, 1.0)))
    }

    private fun detectNavMode(combined: String): NavMode = when {
        combined.contains("地铁") || combined.contains("公交") || combined.contains("号线") ||
            combined.contains("换乘") || combined.contains("下车") || STOPS_LEFT_REGEX.containsMatchIn(combined) -> NavMode.TRANSIT
        combined.contains("步行") || combined.contains("走路") || combined.contains("walk", ignoreCase = true) -> NavMode.WALK
        combined.contains("骑行") || combined.contains("自行车") || combined.contains("电动车") ||
            combined.contains("bike", ignoreCase = true) || combined.contains("cycling", ignoreCase = true) -> NavMode.RIDE
        else -> NavMode.DRIVE
    }

    private fun buildNavCapsules(
        combined: String,
        fallbackTitle: String,
        mode: NavMode,
        arrived: Boolean,
    ): Triple<NavManeuver, String, String> {
        if (arrived) {
            val dest = extractDestination(combined) ?: fallbackTitle.take(10)
            return Triple(NavManeuver.ARRIVED, "已到达", dest)
        }

        if (mode == NavMode.TRANSIT) {
            val left = when {
                ARRIVING_REGEX.containsMatchIn(combined) -> ARRIVING_REGEX.find(combined)!!.value.take(6)
                STOPS_LEFT_REGEX.containsMatchIn(combined) -> "还剩${STOPS_LEFT_REGEX.find(combined)!!.groupValues[1]}站"
                combined.contains("地铁") -> "地铁"
                else -> "公交"
            }
            val right = extractTransitStation(combined)
                ?: extractDistanceOrEta(combined)
                ?: fallbackTitle.take(10)
            return Triple(NavManeuver.TRANSIT, left, right)
        }

        val (maneuver, left) = extractManeuverAndAction(combined, mode)
        val right = extractDistanceOrEta(combined) ?: fallbackTitle.take(10)
        return Triple(maneuver, left, right)
    }

    private fun extractManeuverAndAction(combined: String, mode: NavMode): Pair<NavManeuver, String> = when {
        combined.contains("掉头") || combined.contains("调头") || combined.contains("u-turn", ignoreCase = true) ->
            NavManeuver.UTURN to "掉头"
        combined.contains("环岛") || combined.contains("roundabout", ignoreCase = true) ->
            NavManeuver.ROUNDABOUT to "环岛"
        combined.contains("左前方") || combined.contains("靠左") || combined.contains("keep left", ignoreCase = true) ->
            NavManeuver.SLIGHT_LEFT to "靠左"
        combined.contains("右前方") || combined.contains("靠右") || combined.contains("keep right", ignoreCase = true) ->
            NavManeuver.SLIGHT_RIGHT to "靠右"
        combined.contains("匝道") || combined.contains("ramp", ignoreCase = true) ->
            NavManeuver.RAMP to "进匝道"
        combined.contains("左转") || combined.contains("turn left", ignoreCase = true) ->
            NavManeuver.LEFT to "左转"
        combined.contains("右转") || combined.contains("turn right", ignoreCase = true) ->
            NavManeuver.RIGHT to "右转"
        combined.contains("直行") || combined.contains("continue", ignoreCase = true) || combined.contains("straight", ignoreCase = true) ->
            NavManeuver.STRAIGHT to "直行"
        mode == NavMode.WALK -> NavManeuver.STRAIGHT to "步行"
        mode == NavMode.RIDE -> NavManeuver.STRAIGHT to "骑行"
        else -> NavManeuver.STRAIGHT to "驾车"
    }

    private fun extractTransitStation(combined: String): String? {
        DEST_STATION_REGEX.find(combined)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it.take(14) }
        GET_OFF_STATION_REGEX.find(combined)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            val name = if (raw.endsWith("站")) raw else "${raw}站"
            return name.take(14)
        }
        ANY_STATION_REGEX.find(combined)?.groupValues?.getOrNull(1)?.trim()?.takeIf {
            it.isNotEmpty() && !it.startsWith("下一") && !it.startsWith("还剩") && !it.startsWith("剩余")
        }?.let { return it.take(14) }
        return null
    }

    private fun extractDestination(combined: String): String? {
        extractTransitStation(combined)?.let { return it }
        DEST_PLACE_REGEX.find(combined)?.groupValues?.getOrNull(1)?.trim()?.takeIf {
            it.isNotEmpty() && it != "目的地"
        }?.let { return it.take(14) }
        return null
    }

    private fun extractDistanceOrEta(combined: String): String? {
        DISTANCE_REGEX.find(combined)?.let { m ->
            return m.value.replace(" ", "").take(8)
        }
        ETA_REGEX.find(combined)?.let { m ->
            return "${m.groupValues[1]}分钟"
        }
        return null
    }
}
