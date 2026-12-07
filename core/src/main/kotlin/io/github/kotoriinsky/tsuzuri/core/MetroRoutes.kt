package io.github.kotoriinsky.tsuzuri.core

/**
 * OSM 停站序列（docs/109 §5.1）：每条 = 一种车、一个方向，按停站顺序排好。
 * 数据由 `tools/build_metro_sequences.py` 生成到 `assets/transit/metro_sequences.json`。
 */
class MetroRoutes(val sequences: List<Seq>) {

    data class Stop(val name: String, val lat: Double, val lon: Double) {
        val key: String = norm(name)
    }

    data class Seq(
        val city: String,
        val line: String,
        val name: String,
        /** 首尾同站的环线；[stops] 末尾那个重复站已去掉。 */
        val loop: Boolean,
        val stops: List<Stop>,
    ) {
        /** 第 [i] 站（环线取模；越界返回 null）。 */
        fun at(i: Int): Stop? = when {
            loop -> stops[((i % stops.size) + stops.size) % stops.size]
            i in stops.indices -> stops[i]
            else -> null
        }

        /** 方向文案：环线取「顺时针 / 内圈」之类，普通线取终点站。 */
        val heading: String
            get() = if (loop) loopLabel(name) else "开往 ${stops.last().name}"
    }

    private val byKey: Map<String, List<Pair<Int, Int>>> = buildMap<String, MutableList<Pair<Int, Int>>> {
        sequences.forEachIndexed { si, s ->
            s.stops.forEachIndexed { pi, st -> getOrPut(st.key) { mutableListOf() }.add(si to pi) }
        }
    }

    /** 所有含该站的 (序列下标, 位置)。 */
    fun find(station: String, city: String = ""): List<Pair<Int, Int>> {
        val hits = byKey[norm(station)].orEmpty()
        if (city.isEmpty()) return hits
        val inCity = hits.filter { sequences[it.first].city == city }
        return inCity.ifEmpty { hits }
    }

    companion object {
        /** 站名比对键：去空白、去「站」后缀、去括注。 */
        fun norm(name: String): String {
            var s = name.trim()
            val p = s.indexOfAny(charArrayOf('(', '（'))
            if (p > 0) s = s.substring(0, p)
            s = s.filterNot { it.isWhitespace() }
            if (s.endsWith("地铁站")) s = s.removeSuffix("地铁站")
            return s.removeSuffix("站")
        }

        fun loopLabel(name: String): String {
            for (label in listOf("顺时针", "逆时针", "内圈", "外圈", "内环", "外环")) {
                if (name.contains(label)) return label
            }
            return name.substringAfterLast('：').substringAfterLast(':').trim().ifEmpty { "环线" }
        }

        fun parseJson(raw: String): MetroRoutes {
            val root = MiniJson.parse(raw, maxLen = 8 shl 20) as? Map<*, *> ?: return MetroRoutes(emptyList())
            val out = ArrayList<Seq>()
            for (cObj in root["cities"] as? List<*> ?: emptyList<Any>()) {
                val c = cObj as? Map<*, *> ?: continue
                val city = c["id"] as? String ?: continue
                for (sObj in c["seqs"] as? List<*> ?: emptyList<Any>()) {
                    val s = sObj as? Map<*, *> ?: continue
                    val stops = (s["s"] as? List<*> ?: continue).mapNotNull { o ->
                        val a = o as? List<*> ?: return@mapNotNull null
                        Stop(
                            a.getOrNull(0) as? String ?: return@mapNotNull null,
                            (a.getOrNull(1) as? Number)?.toDouble() ?: return@mapNotNull null,
                            (a.getOrNull(2) as? Number)?.toDouble() ?: return@mapNotNull null,
                        )
                    }
                    val loop = s["loop"] == true
                    val body = if (loop && stops.size >= 3 && stops.first().key == stops.last().key) stops.dropLast(1) else stops
                    if (body.size < 2) continue
                    out.add(Seq(city, s["l"] as? String ?: "", s["n"] as? String ?: "", loop, body))
                }
            }
            return MetroRoutes(out)
        }
    }
}
