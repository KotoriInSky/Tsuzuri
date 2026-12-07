package io.github.kotoriinsky.tsuzuri.core

/**
 * 乘车中站名的回跳过滤。
 *
 * 乘车中的站名来自小爱建议的逐站围栏，偶尔会把**两站以前**的站再报一次
 * （2026-12-07 南京 3 号线：诚信大道 → 1 分 47 秒后又报天元西路，中间没过九龙湖）。
 * 列车不会跳站倒退：真往回坐也是先回到上一站、再上上站，所以只放行
 * 「新站」或「刚离开的上一站」，更早的已到站一律当误报丢掉。
 */
class RideStationTrail {
    private val visited = ArrayList<String>()

    /** 进站（未上车）或收岛时重置，下一程从头记。 */
    fun reset(station: String? = null) {
        visited.clear()
        station?.takeIf { it.isNotBlank() }?.let { visited.add(it) }
    }

    /** 乘车中收到新站：放行返回 true 并记入轨迹；回跳到更早的站返回 false。 */
    fun accept(station: String): Boolean {
        if (station.isBlank()) return false
        if (visited.lastOrNull() == station) return true
        val idx = visited.lastIndexOf(station)
        if (idx >= 0 && idx < visited.size - 2) return false
        if (idx >= 0 && idx == visited.size - 2) {
            // 往回坐一站：轨迹回退，之后可以继续一站一站往回
            visited.removeAt(visited.size - 1)
            return true
        }
        visited.add(station)
        return true
    }
}
