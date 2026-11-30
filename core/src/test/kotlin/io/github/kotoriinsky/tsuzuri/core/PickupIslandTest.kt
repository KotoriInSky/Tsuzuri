package io.github.kotoriinsky.tsuzuri.core

import io.github.kotoriinsky.tsuzuri.core.PickupIsland.Kind
import io.github.kotoriinsky.tsuzuri.core.PickupIsland.Line
import io.github.kotoriinsky.tsuzuri.core.PickupIsland.Status
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * 样本是 2026-11-29 真机快照的 OCR 结果（1220×2656，PP-OCR 行框；x 只取大致位置）。
 * 见 docs/102 §2.7.2。
 */
class PickupIslandTest {

    private fun l(text: String, top: Int, h: Int, left: Int = 100, w: Int = 300) =
        Line(text, left.toFloat(), top.toFloat(), (left + w).toFloat(), (top + h).toFloat())

    /** 瑞幸 App：订单详情 + 取餐码弹窗，「326」在锚点**上方**，顶部还有一个「取餐码」按钮。 */
    private val luckinApp = listOf(
        l("开启", 315, 44, 1000, 100),
        l("×打开系统通知权限，及时获取取餐信息", 320, 34, 60, 700),
        l("已完成", 439, 61, 60, 150),
        l("取餐码", 464, 45, 960, 140),
        l("感谢您的光临GoodLuck！", 536, 33, 60, 450),
        l("326", 782, 92, 520, 150),
        l("取餐码", 907, 53, 525, 130),
        l(".9", 968, 52, 1080, 40),
        l("某某先生，请扫码取餐", 1778, 42, 360, 480),
        l("自提订单：****", 2288, 41, 60, 300),
        l("**928", 2290, 34, 380, 120),
        l("下单时间：2026-11-2818:49", 2373, 34, 60, 480),
        l("再来一单", 2523, 52, 520, 200),
    )

    /** 麦当劳 App：「订单号」在码**上方**，进度条三个状态词同时出现。 */
    private val mcdApp = listOf(
        l("配餐中..", 332, 83, 110, 300),
        l("?餐厅配餐中，冰淇淋在取餐时现", 445, 41, 110, 620),
        l("订单号", 680, 53, 110, 110),
        l("35371", 780, 83, 110, 260),
        l("待取餐", 818, 53, 950, 110),
        l("确认中", 821, 44, 430, 110),
        l("配餐中", 821, 44, 690, 110),
        l("首次人群得13.9元购辣堡中可券", 1178, 42, 300, 520),
        l("1份", 2135, 72, 340, 60),
        l("￥58", 2149, 53, 990, 80),
        l("我已取餐", 2531, 53, 600, 200),
    )

    /** 瑞幸小程序（前台截屏，含状态栏里小爱岛的「已完成 326」）。 */
    private val luckinMini = listOf(
        l("已完成", 52, 53, 420, 120),
        l("326", 52, 53, 560, 80),
        l("已完成", 320, 75, 60, 200),
        l("取餐码", 381, 45, 960, 140),
        l("326", 592, 83, 520, 150),
        l("取餐码", 702, 53, 525, 130),
        l("￥12.9", 1712, 53, 1000, 120),
        l("实付￥12.9~", 2180, 61, 800, 280),
        l("**928", 2393, 33, 380, 120),
    )

    @Test
    fun 瑞幸App取到326且已完成() {
        val r = PickupIsland.extract(luckinApp)!!
        assertEquals("326", r.code)
        assertEquals(Kind.MEAL, r.kind)
        // 页首大字「已完成」是终态，不是「请取餐」（11-30 旧单误上岛）
        assertEquals(Status.DONE, r.status)
    }

    @Test
    fun 麦当劳App取订单号且状态是页首大字配餐中() {
        val r = PickupIsland.extract(mcdApp)!!
        assertEquals("35371", r.code)
        assertEquals(Kind.ORDER, r.kind)
        assertEquals(Status.PREPARING, r.status)
    }

    @Test
    fun 瑞幸小程序忽略状态栏岛区域() {
        val r = PickupIsland.extract(luckinMini, topInset = 150f)!!
        assertEquals("326", r.code)
        assertEquals(Status.DONE, r.status)
    }

    @Test
    fun 同行写法取餐码冒号A108() {
        val r = PickupIsland.extract(listOf(l("取餐码：A108", 600, 50)))!!
        assertEquals("A108", r.code)
    }

    @Test
    fun 取件码三段式() {
        val r = PickupIsland.extract(listOf(l("取件码", 500, 40), l("12-3-4567", 550, 70)))!!
        assertEquals("12-3-4567", r.code)
        assertEquals(Kind.PARCEL, r.kind)
        assertEquals(Status.READY, r.status)
        assertEquals("4567", PickupIsland.islandCode(r.code))
    }

    @Test
    fun 有具体锚点时订单号只是兜底() {
        val lines = listOf(
            l("订单号", 400, 40), l("88123456", 450, 60),
            l("取餐码", 900, 40), l("A12", 950, 90),
        )
        assertEquals("A12", PickupIsland.extract(lines)!!.code)
    }

    @Test
    fun 没有锚点词不猜() {
        assertNull(PickupIsland.extract(listOf(l("326", 500, 90), l("已完成", 300, 60))))
    }

    @Test
    fun 离锚点太远的数字不算() {
        assertNull(PickupIsland.extract(listOf(l("取餐码", 300, 40), l("326", 1500, 90))))
    }

    @Test
    fun 码形过滤() {
        assertNull(PickupIsland.codeOf("**928"))
        assertNull(PickupIsland.codeOf("￥58"))
        assertNull(PickupIsland.codeOf("13.9"))
        assertNull(PickupIsland.codeOf("19:20"))
        assertNull(PickupIsland.codeOf("2026-11-28"))
        assertEquals("A108", PickupIsland.codeOf("ａ１０８"))
    }

    @Test
    fun 小程序标题去掉英文前缀() {
        assertEquals("瑞幸咖啡", PickupIsland.brandName("luckincoffee瑞幸咖啡"))
        assertEquals("肯德基自助点餐", PickupIsland.brandName("肯德基自助点餐"))
        assertEquals("McDonald's", PickupIsland.brandName("McDonald's"))
        assertEquals("肯德基", PickupIsland.brandName("KFC 肯德基"))
    }

    @Test
    fun 品类按页面商品判定() {
        assertEquals(PickupIsland.Glyph.DRINK, PickupIsland.extract(luckinMini + l("茉莉花香拿铁", 1723, 42), topInset = 150f)!!.glyph)
        // 麦当劳页上有「可乐中杯」也有「板烧鸡腿堡」：有吃的就算餐食
        assertEquals(PickupIsland.Glyph.FOOD, PickupIsland.extract(mcdApp + l("1x板烧鸡腿堡", 1895, 41) + l("1x可乐中杯", 2058, 41))!!.glyph)
        assertEquals(PickupIsland.Glyph.PARCEL, PickupIsland.glyphOf(Kind.PARCEL, emptyList()))
        assertEquals(PickupIsland.Glyph.TICKET, PickupIsland.glyphOf(Kind.QUEUE, emptyList()))
    }

    @Test
    fun 地点取门店行并去掉品牌前缀() {
        val lines = mcdApp + l("麦当劳南京东南大学九龙湖校区餐厅>", 1690, 41, 180, 700) + l("收藏", 1687, 53, 1000, 80)
        val r = PickupIsland.extract(lines)!!
        assertEquals("麦当劳南京东南大学九龙湖校区餐厅", r.place)
        assertEquals("南京东南大学九龙湖校区餐厅", PickupIsland.placeLabel(r.place!!, "麦当劳"))
        assertEquals("菜鸟驿站东区3号", PickupIsland.placeOf(listOf(l("菜鸟驿站东区3号", 400, 40))))
        assertEquals("东区菜鸟驿站", PickupIsland.placeOf(listOf(l("东区菜鸟驿站", 400, 40))))
        // 瑞幸页面上没有门店行：宁缺不错
        assertNull(PickupIsland.extract(luckinApp)!!.place)
        assertNull(PickupIsland.placeOf(listOf(l("开发票", 400, 40), l("优惠券商店", 500, 40))))
    }

    @Test
    fun 深色强调色在黑岛上提亮() {
        val lifted = PickupIsland.islandAccent("#222872")!!
        // 瑞幸深蓝被往白色方向混过，三个通道都变亮
        val v = lifted.removePrefix("#").toInt(16)
        assert((v shr 16 and 0xFF) > 0x22 && (v and 0xFF) > 0x72) { lifted }
        // 本来就够亮的颜色不动
        assertEquals("#FFC72C", PickupIsland.islandAccent("#FFC72C"))
        assertNull(PickupIsland.islandAccent("blue"))
    }

    @Test
    fun 状态词文案() {
        assertEquals("请取餐", PickupIsland.statusLabel(Kind.MEAL, Status.READY))
        assertEquals("制作中", PickupIsland.statusLabel(Kind.ORDER, Status.PREPARING))
        assertEquals("待取件", PickupIsland.statusLabel(Kind.PARCEL, Status.UNKNOWN))
        assertEquals("排队中", PickupIsland.statusLabel(Kind.QUEUE, Status.UNKNOWN))
        assertEquals("已完成", PickupIsland.statusLabel(Kind.MEAL, Status.DONE))
        assertEquals("已取消", PickupIsland.statusLabel(Kind.MEAL, Status.CANCELLED))
    }

    @Test
    fun 终态词按页首大字判定() {
        fun st(vararg ls: Line) = PickupIsland.statusOf(ls.toList(), Kind.MEAL)
        assertEquals(Status.CANCELLED, st(l("已取消", 400, 70), l("请取餐", 900, 40)))
        assertEquals(Status.DONE, st(l("订单已完成", 400, 70), l("制作中", 900, 40)))
        // 进度条里的小字「已完成」不压过页首大字
        assertEquals(Status.READY, st(l("请取餐", 400, 70), l("已完成", 900, 40)))
        // 支付结果页的「支付已完成」不是终态
        assertEquals(Status.UNKNOWN, st(l("支付已完成", 400, 70)))
    }

    @Test
    fun 麦当劳一句话完成态() {
        // 支付宝麦当劳小程序：大字码旁标「订单号」，状态只有一句话（2026-11-30 真机）
        val r = PickupIsland.extract(
            listOf(
                l("35371", 300, 90, 100, 300),
                l("订单号", 320, 40, 420, 110),
                l("订单已准备完毕，喜欢您再来", 420, 40, 100, 600),
            ),
        )!!
        assertEquals("35371", r.code)
        assertEquals(Kind.ORDER, r.kind)
        assertEquals(Status.DONE, r.status)
    }
}
