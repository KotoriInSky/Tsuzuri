package io.github.kotoriinsky.tsuzuri.core

/** 乘车中地铁岛的文字：胶囊左右两段 + 展开标题。 */
object RideCapsule {

    /** @param station 文字说的是哪一站；色块条要跟着它走，不能跟着最近一次报站。 */
    data class Text(val left: String, val right: String, val title: String, val station: String)

    /**
     * 「即将到站 / 到站」要有停站检测才能说；没有时报到一站就当已过，只显示下一站（原来的行为）。
     * 说不出确切的站（方向没定、过了终点站）返回 null，由调用方显示「乘坐中」。
     *
     * @param near 是不是真的快到了；null = 判断不了，报到前方站就算快到。
     * @param dwellOver 停得够久了：改说下一站。
     */
    fun of(
        d: RideTracker.Display,
        detecting: Boolean,
        exiting: Boolean = false,
        near: Boolean? = null,
        dwellOver: Boolean = false,
    ): Text? = when {
        exiting -> Text("出站", "点击亮码", if (d.atStation) "出站 ${d.current}" else "出站", d.current)
        detecting && d.approaching -> text(if (near == false) "下一站" else "即将到站", d.current)
        detecting && d.atStation && !(dwellOver && !d.next.isNullOrBlank()) -> text("到站", d.current)
        !d.next.isNullOrBlank() -> text(if (detecting && !d.atStation && near == true) "即将到站" else "下一站", d.next)
        else -> null
    }

    private fun text(left: String, station: String) = Text(left, station, "$left $station", station)

    /** 推算出来的站没有自己的换乘信息，只留当前所乘线路的色块，别把上一站的换乘线路带过去。 */
    fun badgesOnLines(items: List<TransitIsland.LineBadge>, lines: Set<String>): List<TransitIsland.LineBadge> {
        fun key(s: String) = s.substringBefore('(').substringBefore('（').filterNot { it.isWhitespace() }
        val keys = lines.mapTo(HashSet()) { key(it) }
        return items.filter { key(it.name) in keys }
    }
}
