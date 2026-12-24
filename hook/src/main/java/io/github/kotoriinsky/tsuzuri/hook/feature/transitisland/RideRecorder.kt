package io.github.kotoriinsky.tsuzuri.hook.feature.transitisland

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.telephony.CellIdentityNr
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.TelephonyManager
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.MetroRoutes
import io.github.kotoriinsky.tsuzuri.core.RideEngine
import io.github.kotoriinsky.tsuzuri.core.RideRecord
import io.github.kotoriinsky.tsuzuri.core.ScopeTarget
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.TimeZone

/**
 * 乘车录制（system_server 侧，docs/109 §5 停站检测取证）。
 *
 * 放在 system_server 是因为这里同时拿得到：加速度计 / 陀螺仪 / 气压计（硬件批量上报）、
 * 基站信息（SystemUI 没有定位权限，读不到 CellInfo）、被动定位。
 * SystemUI 收到的原始报站与取舍结果经 [RideRecord.ACTION_MARK] 送过来。
 *
 * 调试专用，不进界面：只有 `adb shell setprop log.tag.FP-RideRec DEBUG` 后才录；
 * 没设时不注册任何传感器，不写任何文件。录制只留在本机，用 su 手动拉取。
 * 所有写盘与传感器回调都在单独的 [HandlerThread] 上串行执行。
 */
internal object RideRecorder {

    private const val TAG = "FP-RideRecorder"
    private const val TICK_MS = 15_000L
    private const val MOD_PKG = "io.github.kotoriinsky.tsuzuri"
    private const val SEQ_ASSET = "transit/metro_sequences.json"

    @Volatile private var hookCtx: HookContext? = null
    @Volatile private var sysContext: Context? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var markReceiver: BroadcastReceiver? = null

    // 以下只在 handler 线程上读写
    private val window = RideRecord.Window()
    private var writer: BufferedWriter? = null
    private var file: File? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lines = 0L
    private var lastCells = ""

    // 影子运行：录制期间同时跑乘车引擎，判断写进录制（docs/109），不影响岛的显示
    @Volatile private var routes: MetroRoutes? = null
    private var engine: RideEngine? = null
    /** 报站排队：传感器批量上报会晚到最多 120 s，引擎要按时间顺序吃两路输入。 */
    private val pendingStations = ArrayDeque<Triple<Long, String, String>>()
    private var lastAccelT = 0L

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val t = e.timestamp / 1_000_000L
            when (e.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> {
                    write(RideRecord.accel(t, e.values[0], e.values[1], e.values[2]))
                    shadowAccel(t, e.values[0], e.values[1], e.values[2])
                }
                Sensor.TYPE_GYROSCOPE -> write(RideRecord.gyro(t, e.values[0], e.values[1], e.values[2]))
                Sensor.TYPE_PRESSURE -> {
                    write(RideRecord.pressure(t, e.values[0]))
                    shadowPressure(t, e.values[0])
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private val cellPoll = object : Runnable {
        override fun run() {
            if (writer == null) return
            pollCells()
            handler?.postDelayed(this, RideRecord.CELL_POLL_MS)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (writer == null) return
            val now = SystemClock.elapsedRealtime()
            if (!isEnabled()) {
                stopNow("开关已关")
                return
            }
            if (window.shouldStop(now)) {
                stopNow("窗口结束")
                return
            }
            // 没有加速度数据（传感器缺失 / 被系统限流）时，排队的报站不能一直压着
            if (now - lastAccelT > RideRecord.BATCH_LATENCY_US / 1000L + 30_000L) flushStations(now)
            handler?.postDelayed(this, TICK_MS)
        }
    }

    fun install(c: Context, ctx: HookContext) {
        sysContext = c
        hookCtx = ctx
        if (thread == null) {
            val t = HandlerThread("tsuzuri-ride-rec").apply { start() }
            thread = t
            handler = Handler(t.looper)
        }
        if (markReceiver == null) {
            val rcv = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action != RideRecord.ACTION_MARK) return
                    val sender = runCatching { sentFromPackage }.getOrNull()
                    if (sender != null && sender != ScopeTarget.SYSTEM_UI.packageName && sender != "android") return
                    val kind = intent.getStringExtra(RideRecord.EXTRA_KIND).orEmpty().ifEmpty { "mark" }
                    val fields = RideRecord.decodeFields(intent.getStringExtra(RideRecord.EXTRA_FIELDS))
                    // SystemUI 收到「进站 / 报站」就开录：首个报站往往早于岛挂出
                    val starts = kind == "metro_in"
                    onEvent(kind, fields, startIfIdle = starts)
                    // 离站撤岛不一定发锚点广播（离站围栏走的是 notifyAnchor=false），这里同样开始拖尾，
                    // 否则录制窗口不关、唤醒锁一直持到 2 小时上限
                    if (kind == "metro_out") handler?.post { window.onInactive(SystemClock.elapsedRealtime()) }
                }
            }
            runCatching {
                c.registerReceiver(rcv, IntentFilter(RideRecord.ACTION_MARK), null, handler, Context.RECEIVER_EXPORTED)
                markReceiver = rcv
            }.onFailure { ctx.log(Log.WARN, "$TAG: 注册报站标记接收器失败", it) }
        }
    }

    fun uninstall() {
        val c = sysContext
        markReceiver?.let { r -> runCatching { c?.unregisterReceiver(r) } }
        markReceiver = null
        handler?.post { stopNow("模块卸载") }
        thread?.quitSafely()
        thread = null
        handler = null
        hookCtx = null
    }

    /** 岛挂出 / 撤下（SystemUI 发给 system_server 的锚点广播）。 */
    fun onAnchor(active: Boolean, station: String, riding: Boolean) {
        val fields = mapOf("active" to active.toString(), "station" to station, "riding" to riding.toString())
        if (active) {
            onEvent("anchor", fields, startIfIdle = true)
        } else {
            handler?.post {
                if (writer == null) return@post
                val now = SystemClock.elapsedRealtime()
                write(RideRecord.event(now, "anchor", fields))
                window.onInactive(now)
            }
        }
    }

    /** 被动定位与乘车追踪的每个定位点。 */
    fun onLocation(loc: Location) {
        val h = handler ?: return
        h.post {
            if (writer == null) return@post
            write(
                RideRecord.location(
                    SystemClock.elapsedRealtime(),
                    loc.latitude,
                    loc.longitude,
                    loc.accuracy,
                    if (loc.hasSpeed()) loc.speed else -1f,
                    loc.provider.orEmpty(),
                ),
            )
        }
    }

    /** system_server 自己发出的围栏事件（国内锚点 / 海外围栏）。 */
    fun onEvent(kind: String, fields: Map<String, String>, startIfIdle: Boolean = false) {
        val h = handler ?: return
        h.post {
            val now = SystemClock.elapsedRealtime()
            if (startIfIdle && isEnabled()) {
                if (window.onActive(now)) startNow(now)
            }
            if (writer == null) return@post
            write(RideRecord.event(now, kind, fields))
            if (kind == "metro_in") {
                val st = fields["station"].orEmpty()
                if (st.isNotEmpty()) pendingStations.addLast(Triple(now, st, fields["city"].orEmpty()))
            }
        }
    }

    private fun shadowAccel(t: Long, x: Float, y: Float, z: Float) {
        val eng = engine ?: return
        lastAccelT = SystemClock.elapsedRealtime()
        flushStations(t)
        eng.onAccel(t, x, y, z)?.let { writeEngine(it) }
    }

    private fun shadowPressure(t: Long, hpa: Float) {
        val eng = engine ?: return
        flushStations(t)
        eng.onPressure(t, hpa)?.let { writeEngine(it) }
    }

    private fun flushStations(upTo: Long) {
        val eng = engine ?: run { pendingStations.clear(); return }
        while (pendingStations.isNotEmpty() && pendingStations.first().first <= upTo) {
            val (t, st, city) = pendingStations.removeFirst()
            writeEngine(eng.onStation(t, st, city))
        }
    }

    private fun writeEngine(o: RideEngine.Output) {
        write(RideRecord.event(o.t, "engine", mapOf("kind" to o.kind) + o.fields()))
    }

    private fun loadRoutes(c: Context): MetroRoutes? {
        routes?.let { return it }
        return runCatching {
            val mod = c.createPackageContext(MOD_PKG, Context.CONTEXT_IGNORE_SECURITY)
            val text = mod.assets.open(SEQ_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
            MetroRoutes.parseJson(text).also { routes = it }
        }.onFailure { hookCtx?.log(Log.WARN, "$TAG: 加载停站序列失败，只录不算", it) }.getOrNull()
    }

    /** 调试专用：只有开发者用 adb 设了 [RideRecord.DEBUG_TAG] 才录（见 RideRecord 注释）。 */
    private fun isEnabled(): Boolean {
        if (!HookRegistry.prefs().isEnabled(Catalog.TRANSIT_ISLAND)) return false
        return runCatching { Log.isLoggable(RideRecord.DEBUG_TAG, Log.DEBUG) }.getOrDefault(false)
    }

    @SuppressLint("WakelockTimeout")
    private fun startNow(now: Long) {
        val c = sysContext ?: return
        val ctx = hookCtx
        try {
            val dir = File(RideRecord.DIR)
            if (!dir.isDirectory && !dir.mkdirs()) {
                ctx?.log(Log.WARN, "$TAG: 建目录失败 ${dir.path}")
                window.reset()
                return
            }
            pruneOld(dir)
            val wall = System.currentTimeMillis()
            val f = File(dir, RideRecord.fileName(wall))
            val w = BufferedWriter(OutputStreamWriter(FileOutputStream(f, true), Charsets.UTF_8), 64 * 1024)
            writer = w
            file = f
            lines = 0L
            lastCells = ""
            write(RideRecord.header(wall, now, TimeZone.getDefault().id))

            val sm = c.getSystemService(SensorManager::class.java)
            val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            val gyro = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            val baro = sm?.getDefaultSensor(Sensor.TYPE_PRESSURE)
            val okA = accel != null && sm.registerListener(
                sensorListener, accel, RideRecord.MOTION_PERIOD_US, RideRecord.BATCH_LATENCY_US, handler,
            )
            val okG = gyro != null && sm.registerListener(
                sensorListener, gyro, RideRecord.MOTION_PERIOD_US, RideRecord.BATCH_LATENCY_US, handler,
            )
            val okP = baro != null && sm.registerListener(
                sensorListener, baro, RideRecord.PRESSURE_PERIOD_US, RideRecord.BATCH_LATENCY_US, handler,
            )
            // 屏幕关闭时 AP 会休眠，非唤醒传感器的 FIFO 存满就丢数据，录制期间持部分唤醒锁
            val pm = c.getSystemService(PowerManager::class.java)
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tsuzuri:ride_record")?.apply {
                setReferenceCounted(false)
                acquire(RideRecord.MAX_MS + RideRecord.TAIL_MS)
            }
            write(
                RideRecord.event(
                    now,
                    "start",
                    mapOf(
                        "accel" to okA.toString(),
                        "gyro" to okG.toString(),
                        "pressure" to okP.toString(),
                        "wakelock" to (wakeLock != null).toString(),
                    ),
                ),
            )
            pendingStations.clear()
            lastAccelT = SystemClock.elapsedRealtime()
            val r = loadRoutes(c)
            engine = r?.let { RideEngine(it) }
            write(RideRecord.event(now, "shadow", mapOf("engine" to (engine != null).toString(), "seqs" to (r?.sequences?.size ?: 0).toString())))
            handler?.post(cellPoll)
            handler?.postDelayed(tick, TICK_MS)
            ctx?.log(Log.INFO, "$TAG: 开始乘车录制 file=${f.name} accel=$okA gyro=$okG pressure=$okP")
        } catch (t: Throwable) {
            ctx?.log(Log.WARN, "$TAG: 开始录制失败", t)
            closeQuietly()
            window.reset()
        }
    }

    private fun stopNow(reason: String) {
        if (writer == null) {
            window.reset()
            return
        }
        val c = sysContext
        runCatching { c?.getSystemService(SensorManager::class.java)?.unregisterListener(sensorListener) }
        handler?.removeCallbacks(cellPoll)
        handler?.removeCallbacks(tick)
        flushStations(Long.MAX_VALUE)
        engine = null
        write(RideRecord.event(SystemClock.elapsedRealtime(), "stop", mapOf("reason" to reason, "lines" to lines.toString())))
        val name = file?.name
        val count = lines
        closeQuietly()
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        window.reset()
        hookCtx?.log(Log.INFO, "$TAG: 结束乘车录制 file=$name lines=$count reason=$reason")
    }

    private fun closeQuietly() {
        runCatching { writer?.flush() }
        runCatching { writer?.close() }
        writer = null
        file = null
    }

    private fun write(line: String) {
        val w = writer ?: return
        runCatching {
            w.write(line)
            w.write('\n'.code)
            lines++
            // 传感器是成批到的，按行数节流落盘；事件行立即落盘，防止进程被杀丢关键标记
            if (line.startsWith("E,") || line.startsWith("C,") || lines % 500L == 0L) w.flush()
        }.onFailure {
            hookCtx?.log(Log.WARN, "$TAG: 写入失败，停止录制", it)
            closeQuietly()
        }
    }

    private fun pollCells() {
        val tm = sysContext?.getSystemService(TelephonyManager::class.java) ?: return
        val infos: List<CellInfo> = runCatching { tm.allCellInfo }.getOrNull() ?: return
        val cells = infos.mapNotNull { toCell(it) }
        if (cells.isEmpty()) return
        val line = RideRecord.cells(SystemClock.elapsedRealtime(), cells)
        // 只在基站组合变化时记，省得每 10 秒一行重复内容
        val body = line.substringAfter(',').substringAfter(',')
        if (body == lastCells) return
        lastCells = body
        write(line)
    }

    private fun toCell(info: CellInfo): RideRecord.Cell? = when (info) {
        is CellInfoLte -> {
            val id = info.cellIdentity
            RideRecord.Cell("LTE", info.isRegistered, id.ci.toLong(), id.pci, id.tac, info.cellSignalStrength.dbm)
        }
        is CellInfoNr -> {
            val id = info.cellIdentity as? CellIdentityNr
            RideRecord.Cell(
                "NR", info.isRegistered, id?.nci ?: -1L, id?.pci ?: -1, id?.tac ?: -1, info.cellSignalStrength.dbm,
            )
        }
        is CellInfoWcdma -> {
            val id = info.cellIdentity
            RideRecord.Cell("WCDMA", info.isRegistered, id.cid.toLong(), id.psc, id.lac, info.cellSignalStrength.dbm)
        }
        is CellInfoGsm -> {
            val id = info.cellIdentity
            RideRecord.Cell("GSM", info.isRegistered, id.cid.toLong(), id.bsic, id.lac, info.cellSignalStrength.dbm)
        }
        else -> null
    }

    private fun pruneOld(dir: File) {
        val names = dir.list()?.toList() ?: return
        for (n in RideRecord.filesToPrune(names, RideRecord.KEEP_FILES - 1)) {
            runCatching { File(dir, n).delete() }
        }
    }
}
