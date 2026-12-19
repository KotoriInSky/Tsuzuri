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
        )
    }

    /** 没有气压计时的旧检测器（只在整份输入完全没见到气压时使用）。 */
    val detector = StopDetector(detectorCfg)
    val pressureDetector = PressureStopDetector(pressureCfg)
    val tracker = RideTracker(routes, trackerCfg)

    private var pressureSeen = false

    fun reset() {
        detector.reset()
        pressureDetector.reset()
        tracker.reset()
        pressureSeen = false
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
        val e = pressureDetector.feedPressure(t, hpa) ?: return null
        return handle(e)
    }

    private fun handle(e: StopDetector.Event): Output? = when (e.kind) {
        StopDetector.Kind.STOP -> {
            val predicted = tracker.onStop(e.t)
            Output(e.detectedAt, "stop", "at=${e.t} predicted=${predicted.orEmpty()}", tracker.display())
        }
        StopDetector.Kind.DEPART -> {
            tracker.onDepart(e.t)
            Output(e.detectedAt, "depart", "at=${e.t}", tracker.display())
        }
    }

    fun onStation(t: Long, station: String, city: String = "", source: String = ""): Output {
        val v = tracker.onStation(station, t, city)
        // 站台模式中收到前方站报站：人已经在车上，退出站台发车的严格口径
        if (pressureDetector.platformMode && tracker.lastStationAhead) pressureDetector.exitPlatform()
        return Output(t, "station", "${v.name} $station${if (source.isEmpty()) "" else " src=$source"}", tracker.display())
    }
}
