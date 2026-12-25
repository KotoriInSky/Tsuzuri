package io.github.kotoriinsky.tsuzuri.core

/**
 * 乘车引擎：停站检测 + 站序匹配（docs/109 §5）。
 *
 * 输入两路：气压 / 加速度采样、报站（小爱 / 我们自己的围栏）。
 * 有气压数据时停站检测用 [PressureStopDetector]；整份录制没有气压（设备没有气压计 /
 * 旧录制）时退回原来的加速度 [StopDetector]，行为与之前一致。
 * 输出一串 [Output]：每次判断（接受 / 拒绝报站、检测到停站 / 开动）都带上此刻的显示内容。
 */
class RideEngine(
    routes: MetroRoutes,
    detectorCfg: StopDetector.Config = StopDetector.Config(),
    trackerCfg: RideTracker.Config = RideTracker.Config(),
    pressureCfg: PressureStopDetector.Config = PressureStopDetector.Config(),
) {
    data class Output(
        val t: Long,
        val kind: String,
        val detail: String,
        val display: RideTracker.Display,
        /** 报站的取舍结果；停站 / 开动为 null。 */
        val verdict: RideTracker.Verdict? = null,
        /** 此刻岛上该显示的文字；说不出确切的站为 null。 */
        val capsule: RideCapsule.Text? = null,
    ) {
        fun fields(): Map<String, String> = linkedMapOf(
            "detail" to detail,
            "show" to display.text(),
            "cur" to display.current,
            "next" to display.next.orEmpty(),
            "heading" to display.heading.orEmpty(),
            "at" to display.atStation.toString(),
            "pred" to display.predicted.toString(),
            "cands" to display.candidates.toString(),
            "cap" to capsule?.title.orEmpty(),
        )
    }

    /** 没有气压计时的旧检测器（只在整份输入完全没见到气压时使用）。 */
    val detector = StopDetector(detectorCfg)
    val pressureDetector = PressureStopDetector(pressureCfg)
    val tracker = RideTracker(routes, trackerCfg)

    private var pressureSeen = false
    /** 上过车：进站下楼也会换层，不能当成出站。 */
    private var rode = false
    /** 这一段已经说过「即将到站」：到站前不再改回「下一站」，除非是减速误判（[nearBySlowing]）。 */
    private var near = false
    private var nearBySlowing = false
    /** 这一段减速误判过几次。 */
    private var slowMisses = 0
    /** 最近一次停站 / 开动 / 接受报站的时刻。 */
    private var lastMoveAt = 0L
    private var stoppedAt = -1L
    /** 「到站」最晚显示到什么时候；0 = 不限。 */
    private var dwellUntil = 0L
    /** 停够久，已经改说下一站：除非人真的下车了，不再改回来。 */
    private var dwellOver = false
    private var lastCapsule: RideCapsule.Text? = null

    /** 坐过车、已经下车走离站台（出站或换乘），直到下一次开动。 */
    val alighted: Boolean get() = rode && pressureDetector.leftPlatform

    /**
     * 人还在车上：坐过车、没下车走动，而且近期有过停站 / 开动 / 报站。
     * 隧道里的定位常停在几站之外，这时说「离站」的围栏都不可信。
     */
    fun onTrain(t: Long): Boolean = rode && pressureSeen && !pressureDetector.platformMode &&
        t - lastMoveAt < if (pressureDetector.moving) ON_TRAIN_RUN_MS else ON_TRAIN_STOP_MS

    /** 有气压数据，能分辨是不是坐车走的。 */
    val sensing: Boolean get() = pressureSeen

    /** 坐过车。没坐过车又走远了，就是路过。 */
    val boarded: Boolean get() = rode

    /** 列车像是正在开，还没判准。 */
    val running: Boolean get() = pressureSeen && pressureDetector.running

    /** 可以提示出站亮码：换乘站分不清出站还是换乘，还没认出是哪一站也不提示。 */
    val exiting: Boolean get() = alighted && tracker.display().atStation && !tracker.atInterchange()

    fun reset() {
        detector.reset()
        pressureDetector.reset()
        tracker.reset()
        pressureSeen = false
        rode = false
        clearNear()
        lastMoveAt = 0L
        stoppedAt = -1L
        dwellUntil = 0L
        dwellOver = false
        lastCapsule = null
    }

    /** 此刻岛上该显示的文字。 */
    private fun capsule(): RideCapsule.Text? = RideCapsule.of(
        tracker.display(),
        tracker.detecting,
        exiting,
        near = if (pressureSeen && tracker.legDistanceM() != null) near else null,
        dwellOver = dwellOver,
    )

    /**
     * 快到了没有：列车在减速 / 气压像进了站，且按距离也差不多了；或者按距离算早该到了还没动静。
     * 报站只说明在往那站去（小爱实录提前 11–71 秒，也有迟到的），不拿它当「快到」。
     */
    private fun updateClock(t: Long) {
        // 人已经下车就不催着换下一站
        if (dwellUntil in 1..t && pressureDetector.seated) dwellOver = true
        if (pressureDetector.platformMode) dwellOver = false
        val runMs = tracker.legDistanceM()?.let { RideTiming.runMs(it) }
        pressureDetector.legGateMs = if (runMs == null) 0L else (runMs * RideTiming.GATE).toLong()
        if (runMs == null || pressureDetector.departedAt < 0) return
        if (near && !nearBySlowing) return
        val elapsed = t - pressureDetector.departedAt
        val loose = pressureDetector.departLoose
        val sure = when {
            loose -> pressureDetector.arriving
            pressureDetector.arriving && elapsed >= runMs * RideTiming.GATE -> true
            // 有隧道气压可看时宁可等它，估算在弯道段会少算近一分钟
            else -> elapsed >= runMs * if (pressureDetector.runRangeHpa >= RideTiming.TUNNEL_RANGE_HPA) RideTiming.OVERDUE else 1.0
        }
        val slowing = !sure && pressureDetector.slowing && slowMisses < SLOW_MISS_MAX &&
            elapsed >= runMs * if (loose) RideTiming.SLOWING_GATE_LOOSE else RideTiming.SLOWING_GATE
        if (nearBySlowing && !sure && !slowing) slowMisses++
        nearBySlowing = slowing
        near = sure || nearBySlowing
    }

    private fun clearNear() {
        near = false
        nearBySlowing = false
        slowMisses = 0
    }

    private fun output(
        t: Long,
        kind: String,
        detail: String,
        verdict: RideTracker.Verdict? = null,
    ): Output {
        lastCapsule = capsule()
        return Output(t, kind, detail, tracker.display(), verdict, lastCapsule)
    }

    fun onAccel(t: Long, x: Float, y: Float, z: Float): Output? {
        if (pressureSeen) {
            // 气压检测里加速度只用来判断走路
            pressureDetector.feedAccel(t, x, y, z)
            return null
        }
        val e = detector.feed(t, x, y, z) ?: return null
        return handle(e)
    }

    /** 喂一个气压采样；有气压后停站 / 开动由 [PressureStopDetector] 判定。 */
    fun onPressure(t: Long, hpa: Float): Output? {
        if (!pressureSeen) {
            pressureSeen = true
            detector.reset()
        }
        val wasOff = pressureDetector.leftTrain
        val wasAlighted = alighted
        updateClock(t)
        val e = pressureDetector.feedPressure(t, hpa)
        if (e != null) return handle(e)
        // 报了「即将到站 Y」之后人下车就走：检测器不报停站，但人就在 Y
        if (!wasOff && pressureDetector.leftTrain && tracker.awaitingStop) return arrivedOnFoot(t)
        if (!wasAlighted && alighted) {
            // 停站没判出来、也没报站：人已经走到另一层，一定是到了下一站
            tracker.onStop(t)
            return output(t, "alight", "interchange=${tracker.atInterchange()}")
        }
        // 停够久 / 快到了：没有事件，文字也要换
        if (tracker.detecting) {
            val c = capsule()
            if (c != lastCapsule) return output(t, "phase", c?.title.orEmpty())
        }
        return null
    }

    private fun arrivedOnFoot(t: Long): Output {
        val at = tracker.onStop(t)
        clearNear()
        return output(t, "stop", "at=$t walked=${at.orEmpty()}")
    }

    private fun handle(e: StopDetector.Event): Output? {
        lastMoveAt = e.detectedAt
        return moved(e)
    }

    private fun moved(e: StopDetector.Event): Output = when (e.kind) {
        StopDetector.Kind.STOP -> {
            stoppedAt = e.t
            clearNear()
            dwellOver = false
            // 按「平」判的停站从减速就开始算，离开门还差约 20 秒；至少留 15 秒让人看见
            dwellUntil = maxOf(e.t + DWELL_SHOW_MS + if (e.door) 0L else FLAT_LEAD_MS, e.detectedAt + DWELL_MIN_MS)
            val predicted = if (e.reopened) {
                tracker.onReopen()
                "reopen"
            } else {
                tracker.onStop(e.t).orEmpty()
            }
            output(e.detectedAt, "stop", "at=${e.t} predicted=$predicted${if (e.door) " door" else ""}")
        }
        StopDetector.Kind.DEPART -> {
            rode = true
            clearNear()
            dwellUntil = 0L
            dwellOver = false
            tracker.onDepart(e.t, exact = e.door)
            output(e.detectedAt, "depart", "at=${e.t}${if (e.door) " door" else ""}")
        }
    }

    /** @param gated 见 [RideTracker.onStation]。 */
    fun onStation(t: Long, station: String, city: String = "", source: String = "", gated: Boolean = false): Output {
        val v = tracker.onStation(station, t, city, gated)
        if (v !in IGNORED) lastMoveAt = t
        if (v == RideTracker.Verdict.START) pressureDetector.assumeOnPlatform()
        if (pressureDetector.platformMode && tracker.lastStationAhead) {
            if (pressureDetector.leftTrain && tracker.awaitingStop) {
                // 已经下车走了一阵才报到这站：报站晚了，人就在这站，不是又上了车
                tracker.onStop(t)
            } else if (pressureDetector.running) {
                // 车已经在跑，只是还没判出来：这一站是正要去的，不是刚离开的
                missedDepart(t)
            } else {
                // 站台等车时报到前方站：人已经在车上，退出站台发车的严格口径
                pressureDetector.exitPlatform()
            }
        } else if (tracker.lastStationAhead && pressureDetector.stopped && !pressureDetector.platformMode &&
            stoppedAt >= 0 && t - stoppedAt >= MISSED_DEPART_MS
        ) {
            // 停了这么久又报到前方站：上一站的开动漏判了，不认的话下一次波动会被当成又开过一站
            missedDepart(t)
        }
        return output(t, "station", "${v.name} $station${if (source.isEmpty()) "" else " src=$source"}", v)
    }

    /** 车其实已经开了，正往刚报到的那一站去。 */
    private fun missedDepart(t: Long) {
        pressureDetector.assumeRunning(t)
        rode = true
        clearNear()
        dwellUntil = 0L
        dwellOver = false
        tracker.onDepart(t)
    }

    private companion object {
        /** 同一段里误判到这么多次，说明这条线的气压起伏看不出减速，只按走平和时间提示，免得来回跳。 */
        const val SLOW_MISS_MAX = 2
        /** 停站实录不超过 45 秒。 */
        const val MISSED_DEPART_MS = 60_000L
        /** 「到站」从开门起最多显示这么久，实录停站 16–36 秒；关门更早就更早换。 */
        const val DWELL_SHOW_MS = 40_000L
        const val DWELL_MIN_MS = 15_000L
        const val FLAT_LEAD_MS = 20_000L
        /** 站间行驶 / 停站最长可信多久：机场线一站可达十几分钟；停站不过几十秒，久了就是人已经下车。 */
        const val ON_TRAIN_RUN_MS = 15L * 60L * 1000L
        const val ON_TRAIN_STOP_MS = 4L * 60L * 1000L
        val IGNORED = setOf(
            RideTracker.Verdict.SAME,
            RideTracker.Verdict.REJECT_ORDER,
            RideTracker.Verdict.REJECT_SPEED,
            RideTracker.Verdict.DEFER,
        )
    }
}
