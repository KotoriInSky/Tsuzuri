package io.github.kotoriinsky.tsuzuri.core

/**
 * 乘车引擎：停站检测 + 站序匹配（docs/109 §5）。
 *
 * 输入两路：加速度采样、报站（小爱 / 我们自己的围栏）。
 * 输出一串 [Output]：每次判断（接受 / 拒绝报站、检测到停站 / 开动）都带上此刻的显示内容。
 * 真机上它跑在乘车录制里做影子运行，结果写进录制文件；离线用 [RideReplay] 回放同一份录制。
 */
class RideEngine(
    routes: MetroRoutes,
    detectorCfg: StopDetector.Config = StopDetector.Config(),
    trackerCfg: RideTracker.Config = RideTracker.Config(),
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

    val detector = StopDetector(detectorCfg)
    val tracker = RideTracker(routes, trackerCfg)

    fun reset() {
        detector.reset()
        tracker.reset()
    }

    fun onAccel(t: Long, x: Float, y: Float, z: Float): Output? {
        val e = detector.feed(t, x, y, z) ?: return null
        return when (e.kind) {
            StopDetector.Kind.STOP -> {
                val predicted = tracker.onStop(e.t)
                Output(e.detectedAt, "stop", "at=${e.t} predicted=${predicted.orEmpty()}", tracker.display())
            }
            StopDetector.Kind.DEPART -> {
                tracker.onDepart(e.t)
                Output(e.detectedAt, "depart", "at=${e.t}", tracker.display())
            }
        }
    }

    fun onStation(t: Long, station: String, city: String = "", source: String = ""): Output {
        val v = tracker.onStation(station, t, city)
        return Output(t, "station", "${v.name} $station${if (source.isEmpty()) "" else " src=$source"}", tracker.display())
    }
}
