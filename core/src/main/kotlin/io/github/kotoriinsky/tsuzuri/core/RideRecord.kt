package io.github.kotoriinsky.tsuzuri.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 乘车录制（docs/109 §5 停站检测的取证工具）：乘车中把加速度计、陀螺仪、气压计、基站、定位
 * 与报站事件按时间戳写成一份纯文本，供离线分析停站形态与阈值。
 *
 * 每行一条记录，首字段是类型，第二字段是 `SystemClock.elapsedRealtime()` 毫秒：
 * ```
 * # tsuzuri-ride v1 wall=<epochMs> elapsed=<ms> tz=<id>
 * A,<t>,x,y,z                         加速度（m/s²）
 * G,<t>,x,y,z                         角速度（rad/s）
 * P,<t>,hPa                           气压
 * L,<t>,lat,lon,acc,speed,provider    定位
 * C,<t>,TYPE:reg:id:pci:area:dbm|...  基站（reg=1 为当前驻留）
 * E,<t>,kind,k=v;k=v                  事件（报站、拒绝、岛挂出/撤下等）
 * ```
 * 纯函数，不碰 Android API；落盘与传感器注册在 hook 层。
 */
object RideRecord {

    const val VERSION = 1

    /**
     * 只给开发者标定用，不进界面、不收集用户数据：
     * `adb shell setprop log.tag.FP-RideRec DEBUG` 打开，`adb shell setprop log.tag.FP-RideRec INFO` 关闭。
     * 重启后属性自动失效（即默认关闭）。
     */
    const val DEBUG_TAG = "FP-RideRec"

    /** SystemUI → system_server 的报站标记广播（只在录制开关打开时发）。 */
    const val ACTION_MARK = "io.github.kotoriinsky.tsuzuri.RIDE_RECORD_MARK"
    const val EXTRA_KIND = "kind"
    const val EXTRA_FIELDS = "fields"

    /** system_server 可写、SystemUI / App 都碰不到的目录；用 su 拉取。 */
    const val DIR = "/data/system/tsuzuri_ride"

    /** 岛撤下后再多录一会，覆盖出站过程。 */
    const val TAIL_MS = 3L * 60L * 1000L
    /** 单份录制上限，防止忘关时一直录。 */
    const val MAX_MS = 2L * 60L * 60L * 1000L
    /** 只保留最近几份。 */
    const val KEEP_FILES = 20

    /**
     * 加速度计与陀螺仪同频 50 Hz：要从加速度里扣掉手转动手机的部分才看得出刹车，
     * 采样再低，手的快速转动积分不准。
     */
    const val MOTION_PERIOD_US = 20_000
    const val PRESSURE_PERIOD_US = 1_000_000 // 1 Hz
    /** 批量上报延迟上限；录制期间持唤醒锁，FIFO 先满就先上报，不丢数据。 */
    const val BATCH_LATENCY_US = 120_000_000
    const val CELL_POLL_MS = 10_000L

    data class Cell(
        val type: String,
        val registered: Boolean,
        val id: Long,
        val pci: Int,
        val area: Int,
        val dbm: Int,
    )

    fun fileName(wallMs: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val fmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply { timeZone = zone }
        return "ride-${fmt.format(Date(wallMs))}.csv"
    }

    fun header(wallMs: Long, elapsedMs: Long, zoneId: String): String =
        "# tsuzuri-ride v$VERSION wall=$wallMs elapsed=$elapsedMs tz=${clean(zoneId)}"

    fun accel(t: Long, x: Float, y: Float, z: Float): String =
        "A,$t,${f3(x)},${f3(y)},${f3(z)}"

    fun gyro(t: Long, x: Float, y: Float, z: Float): String =
        "G,$t,${f4(x)},${f4(y)},${f4(z)}"

    fun pressure(t: Long, hpa: Float): String = "P,$t,${f3(hpa)}"

    fun location(t: Long, lat: Double, lon: Double, acc: Float, speed: Float, provider: String): String =
        "L,$t,${"%.6f".format(Locale.US, lat)},${"%.6f".format(Locale.US, lon)},${f1(acc)},${f1(speed)},${clean(provider)}"

    fun cells(t: Long, cells: List<Cell>): String =
        "C,$t," + cells.joinToString("|") { c ->
            "${clean(c.type)}:${if (c.registered) 1 else 0}:${c.id}:${c.pci}:${c.area}:${c.dbm}"
        }

    fun event(t: Long, kind: String, fields: Map<String, String> = emptyMap()): String =
        "E,$t,${clean(kind)}," + fields.entries.joinToString(";") { (k, v) -> "${clean(k)}=${clean(v)}" }

    /** 拆回 [event] 的字段串（SystemUI 用它把字段塞进一个 extra）。 */
    fun encodeFields(fields: Map<String, String>): String =
        fields.entries.joinToString(";") { (k, v) -> "${clean(k)}=${clean(v)}" }

    fun decodeFields(encoded: String?): Map<String, String> {
        if (encoded.isNullOrEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (part in encoded.split(';')) {
            val i = part.indexOf('=')
            if (i <= 0) continue
            out[part.substring(0, i)] = part.substring(i + 1)
        }
        return out
    }

    /** 分隔符一律换成空格，保证一行一条、字段数固定。 */
    fun clean(s: String): String = buildString(s.length) {
        for (ch in s) append(if (ch == ',' || ch == ';' || ch == '=' || ch == '|' || ch == ':' || ch == '\n' || ch == '\r') ' ' else ch)
    }.trim()

    /** 按文件名（含时间戳，字典序即时间序）挑出超过保留份数、该删的旧文件。 */
    fun filesToPrune(names: List<String>, keep: Int = KEEP_FILES): List<String> {
        val rides = names.filter { it.startsWith("ride-") && it.endsWith(".csv") }.sorted()
        return if (rides.size <= keep) emptyList() else rides.take(rides.size - keep)
    }

    private fun f4(v: Float) = "%.4f".format(Locale.US, v)
    private fun f3(v: Float) = "%.3f".format(Locale.US, v)
    private fun f1(v: Float) = "%.1f".format(Locale.US, v)

    /**
     * 录制窗口：有站（岛挂出 / 报站）就开始；岛撤下后再录 [tailMs]；最长 [maxMs]。
     * 时间都用 elapsedRealtime。
     */
    class Window(
        private val tailMs: Long = TAIL_MS,
        private val maxMs: Long = MAX_MS,
    ) {
        var startedAt: Long = -1L
            private set
        private var stopAt: Long = -1L

        val recording: Boolean get() = startedAt >= 0L

        /** 返回 true 表示应新开一份录制。 */
        fun onActive(now: Long): Boolean {
            if (recording) {
                stopAt = -1L
                return false
            }
            startedAt = now
            stopAt = -1L
            return true
        }

        fun onInactive(now: Long) {
            if (recording && stopAt < 0L) stopAt = now + tailMs
        }

        fun shouldStop(now: Long): Boolean =
            recording && (now - startedAt >= maxMs || (stopAt >= 0L && now >= stopAt))

        fun reset() {
            startedAt = -1L
            stopAt = -1L
        }
    }
}
