package io.github.kotoriinsky.tsuzuri.core

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 乘车中的站序匹配（docs/109 §5.3 / §5.4）：把报站和停站事件对到 OSM 停站序列上，
 * 决定接不接受一个报站、当前在哪站、下一站是哪站、往哪个方向。
 *
 * 状态是一组候选「(序列, 已确认位置, 推算位置)」：
 * - 报站 → 在候选的序列里往前找这一站；找到就收窄候选，找不到就当误报（可自我纠正）
 * - 停站（加速度检测）→ 每个候选推算到自己序列的下一站；快车与普通车在这里自然分开
 * - 显示只在所有候选一致时给出下一站；不一致退回「开往 X」或环线方向
 * - 换乘 / 折返：新站是当前站在**别的序列**上的紧邻下一站，就换到那些序列
 * - 换乘站漏报：被拒的站之后紧接着又来一站、两站在某条序列上前后相接，就改认这两站
 * - 序列里查不到的线路：退回 [RideStationTrail]，只拦回跳两站以前的误报
 *
 * 纯函数状态机，时间都由调用方给（毫秒，单调递增即可）。
 */
class RideTracker(
    private val routes: MetroRoutes,
    private val cfg: Config = Config(),
) {

    data class Config(
        /** 报站允许比推算位置多跳几站（漏报 / 停站漏检）。 */
        val maxSkip: Int = 2,
        /**
         * 两次确认站之间的直线速度上限。机场快线站间 50 km 以上、平均可达 30+ m/s
         * （成都 18 号线快车、上海 16 号线直达车），所以只拦明显离谱的跳站；
         * 回跳这类误报靠站序拦。
         */
        val maxSpeedMps: Double = 40.0,
        /** 距离太短时不做速度判断，站点坐标本身有几十米误差。 */
        val minSpeedCheckDistM: Double = 1500.0,
        /** 被拒的站再报几次就改为接受。 */
        val pendingRepeat: Int = 2,
        /** 被拒的站隔这么久还在报，就改为接受。 */
        val pendingMs: Long = 90_000L,
        /**
         * 报回上一站至少要隔这么久才直接认作折返。真折返要下车、换站台、等车再坐一站，
         * 几分钟起步；小爱的回跳误报多在上一报站后 1 分 45 秒左右（12-07 / 12-11 实录）。
         * 不到这个间隔的先当待定，下一站能接在它后面再改认。
         */
        val minTurnBackMs: Long = 240_000L,
        /**
         * 小爱建议（Geek 围栏）两次报站的最小间隔。ColorOS 对同一个 Geek SDK 用 140 s
         * （metis `metroJikeMinEnterIntervalMs`）；我们抓到的误报都在上一报站后 1:44–1:47。
         * 只对 `gated = true` 的报站生效，不到间隔返回 [Verdict.DEFER]，由调用方到点再送一次。
         */
        val minGatedIntervalMs: Long = 140_000L,
    )

    enum class Verdict {
        /** 第一站，建立候选。 */
        START,
        /** 报站与停站推算一致。 */
        CONFIRM,
        /** 报站在序列前方（漏报 / 漏检），接受。 */
        ACCEPT,
        /** 与当前站相同，忽略。 */
        SAME,
        /** 不在任何候选的前方：回跳、跨线误报。 */
        REJECT_ORDER,
        /** 两站距离 / 间隔时间不合理。 */
        REJECT_SPEED,
        /** 被拒的站反复出现，或下一站能接在被拒的站后面：改为以它重新起算。 */
        RESET,
        /** 当前站在别的序列上的紧邻下一站：换乘，或往回坐了一站。 */
        TRANSFER,
        /** 序列里没有这一站：只显示站名，不做推算。 */
        UNKNOWN,
        /** 离上次确认太近（[Config.minGatedIntervalMs]）：先压着，到 [deferUntil] 再送一次。 */
        DEFER,
    }

    data class Display(
        val current: String,
        /** 当前站来自停站推算，还没有报站确认。 */
        val predicted: Boolean,
        /** 列车在站内（停站中 / 刚报到还没开）。 */
        val atStation: Boolean,
        val next: String?,
        val heading: String?,
        val candidates: Int,
        /** 行驶中刚收到报站、还没停稳：显示「即将到站 Y」而不是「已过 Y」。 */
        val approaching: Boolean = false,
    ) {
        fun text(): String {
            val parts = ArrayList<String>()
            parts += when {
                atStation -> "到站 $current"
                approaching -> "即将到站 $current"
                else -> "已过 $current"
            }
            if (next != null) parts += "下一站 $next" else if (heading != null) parts += heading
            return parts.joinToString(" · ")
        }
    }

    private data class Cand(val seq: Int, val confirmed: Int, val pos: Int)

    private var cands: List<Cand> = emptyList()
    private var current = ""
    private var confirmedStop: MetroRoutes.Stop? = null
    private var confirmedAt = 0L
    private var confirmedCount = 0
    private var atStation = true
    /** 收到过停站检测事件：此后「在站 / 行驶」只由检测决定，报站不再改它（报站约晚 1 分钟）。 */
    private var detectorSeen = false
    /** 行驶中收到了到站 Y 的报站：下一次停站就是 Y，不能再往后推一站。 */
    private var awaitingStopReport = false
    /** 最近一次「前方站」报站的时刻；到站 / 报了别的站后清掉。 */
    private var aheadAt = -1L
    private var pendingKey = ""
    private var pendingFirst = 0L
    private var pendingCount = 0
    /** 被拒的站作为起点时的候选：下一站若能接在它后面，就说明是我们错了（漏报了换乘站）。 */
    private var pendingCands: List<Cand> = emptyList()
    /** 线路不在序列里时的兜底。 */
    private val trail = RideStationTrail()

    val active: Boolean get() = current.isNotEmpty()

    /** 收到过停站 / 开动事件：显示可以区分「即将到站 / 到站 / 下一站」。 */
    val detecting: Boolean get() = detectorSeen

    /** 行驶中报到了前方站、还没停稳。 */
    val awaitingStop: Boolean get() = awaitingStopReport && !atStation

    /** 候选序列所属的线路名（方向未定时可能不止一条）。 */
    fun currentLines(): Set<String> = cands.mapTo(LinkedHashSet()) { routes.sequences[it.seq].line }

    /** 当前站有别的线路：下车后可能是换乘，不能当成出站。 */
    fun atInterchange(): Boolean {
        val city = cands.firstOrNull()?.let { routes.sequences[it.seq].city } ?: return false
        return routes.find(display().current, city).mapTo(HashSet()) { (seq, _) -> routes.sequences[seq].line }.size > 1
    }

    /** 最近一次被接受的报站是否落在推算位置前方（「前方站」报站，说明人已在车上）。 */
    var lastStationAhead: Boolean = false
        private set

    /** 被 [Verdict.DEFER] 压着的报站最早什么时候可以再送（与 onStation 的 t 同一时基）。 */
    val deferUntil: Long get() = confirmedAt + cfg.minGatedIntervalMs

    fun reset() {
        cands = emptyList()
        current = ""
        confirmedStop = null
        confirmedAt = 0L
        confirmedCount = 0
        atStation = true
        detectorSeen = false
        awaitingStopReport = false
        aheadAt = -1L
        lastStationAhead = false
        trail.reset()
        clearPending()
    }

    /**
     * @param gated 来源是小爱建议（Geek 围栏）：离上次确认不到 [Config.minGatedIntervalMs] 先压着。
     *   到点后调用方以 `gated = false` 再送一次，这时仍要过站序判断。
     */
    fun onStation(name: String, t: Long, city: String = "", gated: Boolean = false): Verdict {
        lastStationAhead = false
        val key = MetroRoutes.norm(name)
        if (key.isEmpty()) return Verdict.SAME
        if (!active) return start(name, t, city)
        if (gated && t - confirmedAt < cfg.minGatedIntervalMs &&
            key != confirmedStop?.key && key != MetroRoutes.norm(current)
        ) {
            return Verdict.DEFER
        }
        if (cands.isEmpty()) return onUnknownLine(name, t, city)
        // 已确认的站再报一次（小爱重复推送 / 迟到的同站）：忽略
        if (key == confirmedStop?.key || key == MetroRoutes.norm(current) && cands.all { it.pos == it.confirmed }) {
            return Verdict.SAME
        }

        // 在「已确认之后 … 推算位置 + maxSkip」里找这一站。
        // 报站落在推算位置之前（小爱迟到约 1 分钟）：只前移已确认位置，不回退推算
        data class Hit(val cand: Cand, val skip: Int, val exact: Boolean, val ahead: Boolean)
        val hits = cands.mapNotNull { c ->
            (c.confirmed + 1..c.pos + cfg.maxSkip).firstOrNull { i -> seqAt(c.seq, i)?.key == key }?.let { i ->
                Hit(
                    Cand(c.seq, i, maxOf(i, c.pos)),
                    skip = maxOf(0, i - c.pos),
                    exact = i <= c.pos && c.pos != c.confirmed,
                    ahead = i > c.pos,
                )
            }
        }
        if (hits.isEmpty()) {
            return transfer(key, name, t) ?: followPending(key, name, t) ?: reject(name, t, city, Verdict.REJECT_ORDER)
        }
        // 有停站检测时，优先保留不需要「漏一站」就能解释的候选：快车与普通车在这里分开。
        // 没有检测时漏报和快车无法区分，全部保留（下一站显示会因此退回「开往」）
        val minSkip = hits.minOf { it.skip }
        val kept = if (detectorSeen) hits.filter { it.skip == minSkip } else hits

        val stop = seqAt(kept.first().cand.seq, kept.first().cand.confirmed)
        if (stop != null && tooFast(stop, t)) return reject(name, t, city, Verdict.REJECT_SPEED)

        cands = kept.map { it.cand }.distinct()
        confirm(name, stop, t, aheadOfStop = kept.any { it.ahead })
        return if (kept.any { it.exact }) Verdict.CONFIRM else Verdict.ACCEPT
    }

    /** 停站检测：每个候选推算到自己序列的下一站。返回推算出的站（候选一致时）。 */
    fun onStop(t: Long): String? {
        if (!active) return null
        detectorSeen = true
        if (atStation) return null
        atStation = true
        aheadAt = -1L
        if (cands.isEmpty()) {
            awaitingStopReport = false
            return null
        }
        if (awaitingStopReport) {
            // 先报站、后停站：行驶中已经报到 Y，这次停站就停在 Y，不推进到下一站
            awaitingStopReport = false
            return cands.mapNotNull { seqAt(it.seq, it.pos)?.name }.distinct().singleOrNull()
        }
        cands = cands.map { c -> if (seqAt(c.seq, c.pos + 1) != null) c.copy(pos = c.pos + 1) else c }.distinct()
        return cands.map { seqAt(it.seq, it.pos)!!.name }.distinct().singleOrNull()
    }

    /**
     * 列车开动。
     * @param t 开动时刻；[exact] = 由关门判出，准到秒。否则是气压开始变乱的时刻，有几秒误差。
     */
    fun onDepart(t: Long, exact: Boolean = false) {
        if (!active) return
        // 开动早于「前方站 Y」的报站，只是判出来得晚：开走的是上一站，车正往 Y 去，下一次停就是 Y
        if (atStation && aheadAt >= 0 && t <= aheadAt + if (exact) 0L else DEPART_SLACK_MS) awaitingStopReport = true
        aheadAt = -1L
        detectorSeen = true
        atStation = false
    }

    /** 刚关门又打开，车没动过：还在同一站。 */
    fun onReopen() {
        if (!active || atStation) return
        atStation = true
        awaitingStopReport = false
    }

    /** 正在跑的这一段的直线距离（米）；方向没定时取各候选里最短的。停着 / 不知道下一站返回 null。 */
    fun legDistanceM(): Double? {
        if (atStation) return null
        val back = if (awaitingStopReport) 1 else 0
        return cands.mapNotNull { c ->
            val a = seqAt(c.seq, c.pos - back) ?: return@mapNotNull null
            val b = seqAt(c.seq, c.pos - back + 1) ?: return@mapNotNull null
            distanceM(a.lat, a.lon, b.lat, b.lon)
        }.minOrNull()
    }

    fun display(): Display {
        val approaching = awaitingStopReport && detectorSeen && !atStation
        if (cands.isEmpty()) {
            return Display(current, false, atStation, null, null, 0, approaching = approaching)
        }
        val here = cands.map { seqAt(it.seq, it.pos)!!.name }.distinct()
        val predicted = cands.any { it.pos != it.confirmed }
        val shown = if (here.size == 1) here.single() else current
        // 到站状态看「下一站」要从当前位置再往后一站；行驶中的下一站就是推算位置的下一站
        val nexts = cands.map { seqAt(it.seq, it.pos + 1)?.name }
        val next = nexts.distinct().singleOrNull()?.takeIf { here.size == 1 }
        val headings = cands.map { routes.sequences[it.seq].heading }.distinct().sorted()
        val heading = when {
            headings.size == 1 && (confirmedCount >= 2 || isOneWay()) -> headings.single()
            headings.size == 2 && confirmedCount >= 2 && cands.none { routes.sequences[it.seq].loop } ->
                headings[0] + " / " + headings[1].removePrefix("开往 ")
            else -> null
        }
        // 停在某站但候选对不上是哪一站：不能说「到站 旧站名」，按「已过」显示
        return Display(
            shown,
            predicted && here.size == 1,
            atStation && here.size == 1,
            next,
            heading,
            cands.size,
            approaching = approaching && here.size == 1,
        )
    }

    /** 只有一个方向可走（例如在终点站上车）。 */
    private fun isOneWay(): Boolean = cands.all { seqAt(it.seq, it.pos + 1) != null } &&
        cands.map { routes.sequences[it.seq].heading }.distinct().size == 1

    private fun start(name: String, t: Long, city: String): Verdict {
        cands = startCands(name, city)
        val stop = cands.firstOrNull()?.let { seqAt(it.seq, it.pos) }
        confirmedCount = 0
        trail.reset(name)
        // 重新起算一律落到「到站」态，不受上一次行驶中报站的待停标记影响
        atStation = true
        awaitingStopReport = false
        confirm(name, stop, t)
        atStation = true
        return if (cands.isEmpty()) Verdict.UNKNOWN else Verdict.START
    }

    private fun startCands(name: String, city: String): List<Cand> {
        val hits = routes.find(name, city)
        return hits.mapNotNull { (si, pi) ->
            val seq = routes.sequences[si]
            // 终点站不能作为「乘车中」的起点方向（除非环线）
            if (!seq.loop && pi == seq.stops.lastIndex) null else Cand(si, pi, pi)
        }.ifEmpty { hits.map { (si, pi) -> Cand(si, pi, pi) } }
    }

    /**
     * 新站是当前确认站在别的序列上的**紧邻**下一站：换乘（南京南 1 号线 → 3 号线宏运大道），
     * 或真的往回坐了一站（要隔够 [Config.minTurnBackMs]）。只认紧邻：回跳两站以前
     * 正是小爱最常见的误报，不能借这条路放过去。
     */
    private fun transfer(key: String, name: String, t: Long): Verdict? {
        val from = confirmedStop ?: return null
        val turnBack = cands.any { seqAt(it.seq, it.confirmed - 1)?.key == key }
        if (turnBack && t - confirmedAt < cfg.minTurnBackMs) return null
        val city = routes.sequences[cands.first().seq].city
        val next = routes.find(from.name, city).mapNotNull { (si, pi) ->
            if (seqAt(si, pi + 1)?.key == key) Cand(si, pi + 1, pi + 1) else null
        }.distinct()
        if (next.isEmpty()) return null
        val stop = seqAt(next.first().seq, next.first().pos)!!
        if (tooFast(stop, t)) return null
        cands = next
        confirm(name, stop, t, aheadOfStop = true)
        return Verdict.TRANSFER
    }

    /** 上一个被拒的站之后，这一站正好接在它后面：多半是漏报了换乘站，以这两站重新起算。 */
    private fun followPending(key: String, name: String, t: Long): Verdict? {
        if (pendingCands.isEmpty() || key == pendingKey) return null
        val follow = pendingCands.mapNotNull { c ->
            (c.pos + 1..c.pos + cfg.maxSkip).firstOrNull { i -> seqAt(c.seq, i)?.key == key }?.let { Cand(c.seq, it, it) }
        }.distinct()
        if (follow.isEmpty()) return null
        cands = follow
        confirmedCount = 1
        confirm(name, seqAt(follow.first().seq, follow.first().pos), t)
        return Verdict.RESET
    }

    /** 线路不在序列里：查得到就从这站起算，查不到只按站名轨迹拦回跳。 */
    private fun onUnknownLine(name: String, t: Long, city: String): Verdict {
        if (MetroRoutes.norm(name) == MetroRoutes.norm(current)) return Verdict.SAME
        if (routes.find(name, city).isNotEmpty()) {
            start(name, t, city)
            return Verdict.RESET
        }
        if (!trail.accept(name)) return Verdict.REJECT_ORDER
        current = name
        confirmedStop = null
        confirmedAt = t
        confirmedCount++
        if (!detectorSeen) atStation = true
        if (detectorSeen && !atStation) awaitingStopReport = true
        clearPending()
        return Verdict.UNKNOWN
    }

    private fun confirm(name: String, stop: MetroRoutes.Stop?, t: Long, aheadOfStop: Boolean = false) {
        lastStationAhead = aheadOfStop
        aheadAt = if (aheadOfStop) t else -1L
        val ahead = cands.map { seqAt(it.seq, it.pos)?.name }.distinct().singleOrNull()
        val behindPrediction = cands.isNotEmpty() && cands.all { it.pos > it.confirmed }
        current = (if (behindPrediction) ahead else null) ?: stop?.name ?: name
        confirmedStop = stop
        confirmedAt = t
        confirmedCount++
        // 有停站检测时「在站 / 行驶」只听检测的；没有检测时报站即视为到站
        if (!detectorSeen) {
            atStation = true
        } else if (!atStation) {
            // 行驶中报到**还没到**的站才是「先报站、后停站」；迟到的旧站报站不算
            awaitingStopReport = aheadOfStop
        }
        clearPending()
    }

    private fun reject(name: String, t: Long, city: String, why: Verdict): Verdict {
        val key = MetroRoutes.norm(name)
        if (key == pendingKey) {
            pendingCount++
        } else {
            pendingKey = key
            pendingFirst = t
            pendingCount = 1
            pendingCands = startCands(name, city)
        }
        if (pendingCount >= cfg.pendingRepeat || (pendingCount > 1 && t - pendingFirst >= cfg.pendingMs)) {
            // 已有停站检测、方向已确认、同一站又远在身后（超过 maxSkip 站）：小爱误报（12-19 122542
            // 两次报 5 站外的大明路），不能把整趟站序清掉重算。真换向 / 换线走 transfer 或 followPending。
            if (detectorSeen && directionConfirmed()) {
                // 只拦「远在身后」；别的线路上的站、远在前方的站（换线 / 漏了一大段）仍要能重新起算
                val behind = behindDistance(key)
                if (behind != null && behind > cfg.maxSkip) return why
            }
            start(name, t, city)
            return Verdict.RESET
        }
        return why
    }

    /** 方向已确认：所有候选同一方向，且已确认过两站或只剩单向可走（与 display.heading 同口径）。 */
    private fun directionConfirmed(): Boolean {
        if (cands.isEmpty()) return false
        val headings = cands.map { routes.sequences[it.seq].heading }.distinct()
        return headings.size == 1 && (confirmedCount >= 2 || isOneWay())
    }

    /** 该站在当前确认位置之前第几站；不在身后（或不是候选序列上的站）返回 null。 */
    private fun behindDistance(key: String): Int? {
        if (key.isEmpty()) return null
        var best: Int? = null
        for (c in cands) {
            val seq = routes.sequences[c.seq]
            // 环线往回数总能绕到任何一站，只算离得更近的那半圈
            val limit = if (seq.loop) seq.stops.size / 2 else c.confirmed
            var d = 1
            while (d <= limit) {
                if (seq.at(c.confirmed - d)?.key == key) {
                    best = minOf(best ?: d, d)
                    break
                }
                d++
            }
        }
        return best
    }

    private fun clearPending() {
        pendingKey = ""
        pendingFirst = 0L
        pendingCount = 0
        pendingCands = emptyList()
    }

    private fun tooFast(stop: MetroRoutes.Stop, t: Long): Boolean {
        val from = confirmedStop ?: return false
        val d = distanceM(from.lat, from.lon, stop.lat, stop.lon)
        if (d < cfg.minSpeedCheckDistM) return false
        val dt = (t - confirmedAt).coerceAtLeast(1L) / 1000.0
        return d / dt > cfg.maxSpeedMps
    }

    private fun seqAt(seq: Int, i: Int): MetroRoutes.Stop? = routes.sequences[seq].at(i)

    companion object {
        private const val DEPART_SLACK_MS = 10_000L

        fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r = 6_371_000.0
            val p1 = Math.toRadians(lat1)
            val p2 = Math.toRadians(lat2)
            val dp = p2 - p1
            val dl = Math.toRadians(lon2 - lon1)
            val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
            return 2 * r * asin(sqrt(a))
        }
    }
}
