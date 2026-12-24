package io.github.kotoriinsky.tsuzuri.core

import kotlin.math.sqrt

/**
 * 用气压计识别列车停站 / 开动（三份真实录制标定）。
 *
 * 为什么不用加速度做主判据：三份录制的加速度被手上动作盖住，旧 [StopDetector]
 * 一次 STOP 都没判出来；气压很干净——隧道行驶起伏 2–4 hPa，停站时基本是平的，
 * 停站期间常有一个约 0.3 hPa 的小台阶。这里以气压变平为主，加速度只用来判断走路。
 *
 * 实现：气压按 1 秒桶取均值（抹平 5 Hz 突发），再取最近 [Config.medianWindow] 个均值的中位数
 * （抹掉单点毛刺），在 [Config.flatWindowMs] 窗口里看极差是否小于 [Config.flatRangeHpa]。
 * 全程只用固定大小的环形缓冲，不保存整趟数据。
 *
 * 平 / 乱比真实的停 / 开晚几十秒（站内低速和站外第一段隧道气压都是平的），所以能认出
 * 开门 / 关门台阶（[DoorStepDetector]）时以台阶为准，认不出再用这里的判据。
 */
class PressureStopDetector(private val cfg: Config = Config()) {

    data class Config(
        /** 气压聚合桶：1 秒均值，实测气压采样 1–5 Hz 不均。 */
        val bucketMs: Long = 1_000L,
        /** 中位数平滑取最近几个 1 秒均值；3 ≈ 3 秒，去掉单点尖峰（实录里有 1 hPa 的毛刺）。 */
        val medianWindow: Int = 3,
        /**
         * 判「平」的观察窗 10 秒。实测停站 10 秒内极差多 < 0.35 hPa；
         * 隧道行驶 10 秒极差 0.6–3 hPa。门槛 0.5 hPa 能吞下停站期间约 0.3 hPa 的台阶。
         */
        val flatWindowMs: Long = 10_000L,
        val flatRangeHpa: Double = 0.5,
        /** 窗口内至少要有这么多 1 秒桶，且时间跨度够，才认为气压数据可信（空缺不误判）。 */
        val minWindowSamples: Int = 6,
        val minWindowSpanMs: Long = 7_000L,
        /** 气压采样断档超过 3 秒就重开窗口（实测最大采样间隔 1.52 秒）。 */
        val maxGapMs: Long = 3_000L,
        /**
         * 一次停站至少连续平 25 秒：一份录制里 11 个站气压平坦段 63–129 秒，
         * 同趟隧道里最长的平坦段 22 秒，25 秒能把它挡掉。
         * 取 25 而不是 45：下车步行常在停稳后 10–20 秒开始，定太长会让停站判定落在
         * 已经持续走路之后，分不清「到站」还是「已经在站台」。
         */
        val minDwellMs: Long = 25_000L,
        /**
         * 普通状态判断「开动」需要气压持续波动 8 秒（实测站间行驶活动持续 47–111 秒）。
         * 站台候车时更严格：实录等车期间站台受邻车影响的气压波动最长约 18 秒，
         * 而真正发车后的行驶摆动持续 > 60 秒，取 25 秒区分。
         */
        val departConfirmMs: Long = 8_000L,
        val platformDepartConfirmMs: Long = 25_000L,
        /**
         * 站台模式发车的新判据（与 [platformDepartConfirmMs] 二选一）：气压相对停稳基准的净偏离
         * ≥ [platformDepartShiftHpa]，同时这一偏离期间见过 ≥ [platformDepartRangeHpa] 的大幅波动，
         * 并保持净偏离满 [platformDepartDurationMs]。实录同站台换车后发车，
         * 10 秒窗极差峰值 0.99 hPa、之后净偏离 0.66–1.0 hPa 持续 40 秒；等待期间
         * 极差 ≤0.28；邻车正弦式进出站（老单测）偏离过零，净偏离持续不到 2 秒；
         * 下车步行后在站厅的缓慢漂移 10 秒窗极差 ≤0.64 hPa。
         */
        val platformDepartShiftHpa: Double = 0.6,
        val platformDepartRangeHpa: Double = 0.8,
        val platformDepartDurationMs: Long = 8_000L,
        /** 净偏离回到此值以内视为回到站台基准，重新累计波动幅度与时长。 */
        val platformNearBaselineHpa: Double = 0.3,
        /** 站台模式下又平满这么久就把当前气压当新基准：上下楼换站台后旧基准差好几百帕斯卡，邻车一过就会误判发车。 */
        val platformRebaseMs: Long = 10_000L,
        /**
         * 下车后 40 秒内气压变这么多才算走到另一层、离开站台：实录两次出站是 0.65 / 1.1 hPa；
         * 同站台换车时气压会慢慢漂 0.4 hPa，但任意 40 秒内只有约 0.3，所以看变化快慢、不看总差。
         */
        val leavePlatformShiftHpa: Double = 0.45,
        val leavePlatformWindowMs: Long = 40_000L,
        /** 走路判定：加速度模长 [walkWindowMs] 窗口内标准差 ≥ [walkStd]（与旧 StopDetector 同口径）。 */
        val walkWindowMs: Long = 2_000L,
        val walkStd: Double = 0.9,
        /** 停站后持续走路 ≥ 30 秒判为在站台 / 换乘，之后 DEPART 用更严格的口径。 */
        val platformWalkMs: Long = 30_000L,
        /** 走路过程中 2 秒内的短暂停顿仍按连续走路算（实测站台走路有 1–2 秒停顿）。 */
        val walkGraceMs: Long = 2_000L,
        /** 加速度采样断档超过 3 秒就重置走路判定（加速度采样 21–102 ms）。 */
        val maxAccelGapMs: Long = 3_000L,
        /**
         * 平坦段起点距上一次被接受的发车（DEPART 的事件时间）不足这么久的，要平满 [earlyFlatDwellMs] 才算停站。
         * 依据：三次隧道误判里有两次距发车仅 16 秒；真停站 ≥36 秒。
         */
        val minStopAfterDepartMs: Long = 30_000L,
        /**
         * 刚发车就变平时要平满多久。站间隧道可能全程是平的，气压分不清「在开」和「到站」：
         * 实录有一站发车后 9 秒就变平，一直平到出站共 127 秒；隧道误判最长只平 45 秒。
         * 取 90 秒是为了晚报而不早报（那次 48 秒时列车还在隧道里）。
         */
        val earlyFlatDwellMs: Long = 90_000L,
        /**
         * 平坦段所在行驶段的比值 ratio =（平坦段起始 20 秒中位数 − 行驶最低值）/ 行驶极差；
         * 低于此值视为停在气压低谷，不按 25 秒判停，要平满 [lowRunDwellMs]。
         * 实录三次隧道误判比值 0.09 / −0.01 / 0.06，真停站多数 ≥0.53。
         */
        val lowRunRatio: Double = 0.3,
        /** 停在气压低谷的平坦段要平满这么久才判停：误判只平 45 / 36 / 27 秒，真停站 ≥61 秒（有一站比值 0.03、平 100 秒）。 */
        val lowRunDwellMs: Long = 60_000L,
        /**
         * 行驶段极差小于此值时分母太小、比值无意义，按「不在低谷」兜底（不除零、不误拒）。
         * 两趟真停站里最接近的是某次隧道 0.39 hPa，仍大于此值。
         */
        val minRunRangeHpa: Double = 0.25,
        /** 开走后至少这么久才认下一站的开门：实录最短一段 96 秒。 */
        val minDoorRunMs: Long = 50_000L,
        /** 发车时刻不准时（刚上车、从站台态判出来的）只要求这么久。 */
        val minDoorRunLooseMs: Long = 20_000L,
        /** 开门后至少这么久才认关门：实录停站 16–36 秒。 */
        val minDoorOpenMs: Long = 10_000L,
        /** 关门后这么久内气压又回到开门时的值：车门重开，不是到了下一站。 */
        val reopenMs: Long = 15_000L,
        val reopenLevelHpa: Double = 0.08,
        /** 连续走这么久才当作在走路而不认关门：坐着也会晃手机。 */
        val doorWalkMs: Long = 10_000L,
        /** 停稳后气压比开门时低了这么多：人在上楼，已经不在车厢里。 */
        val leaveCarHpa: Double = 0.15,
        /** 按「气压变乱」判开动时，真正关门大约还要早这么久（实录 29–77 秒，中位 38）。 */
        val activeDepartLagMs: Long = 35_000L,
        /** 进站的样子：最近 8 秒平下来，而且已经从隧道低压回到这段行驶的上半部分。开门前 15–30 秒出现。 */
        val plateauWindowMs: Long = 8_000L,
        val plateauRangeHpa: Double = 0.35,
        val plateauRatio: Double = 0.5,
        val plateauMinRunHpa: Double = 1.0,
        val doorCfg: DoorStepDetector.Config = DoorStepDetector.Config(),
        val slowdownCfg: SlowdownDetector.Config = SlowdownDetector.Config(),
    )

    private enum class State { IDLE, MOVING, STOPPED }

    private companion object {
        const val SMOOTH_CAPACITY = 64
        const val ACCEL_CAPACITY = 256
        const val FLAT_LEVEL_MAX = 20
        const val FLAT_LEVEL_WINDOW_MS = 20_000L
    }

    // 1 秒桶中位数平滑后的环形缓冲
    private val smoothTs = LongArray(SMOOTH_CAPACITY)
    private val smoothVals = DoubleArray(SMOOTH_CAPACITY)
    private var smoothHead = 0
    private var smoothSize = 0

    // 最近 3 个 1 秒桶均值（求中位数）
    private val rawBuckets = DoubleArray(3)
    private var rawCount = 0

    private var bucketIndex = Long.MIN_VALUE
    private var bucketSum = 0.0
    private var bucketCount = 0
    private var lastPressureT = -1L

    private var state = State.IDLE
    private var flatSince = -1L
    private var activeSince = -1L
    private var platform = false
    /** 站台模式是从「行驶中」静默进入的：车停了、人已经下来走路，但没报过停站。 */
    private var platformAfterRun = false
    private var stopQuietSince = -1L

    // 上一次被接受的 DEPART 时间（事件时间，即气压开始不乱的时候）与之后行驶段的气压极值
    private var lastDepartAt = -1L
    private var runMin = 0.0
    private var runMax = 0.0
    private var runActive = false
    // 当前平坦段起始 20 秒的气压中位数取样（固定 20 个，不缓存整段）
    private val flatLevels = DoubleArray(FLAT_LEVEL_MAX)
    private val flatScratch = DoubleArray(FLAT_LEVEL_MAX)
    private var flatLevelCount = 0
    private var flatRunMin = 0.0
    private var flatRunMax = 0.0
    private var stopLevel = 0.0
    private var platformShiftSince = -1L
    private var platformEpisodeSince = -1L
    private var platformPeakRange = 0.0

    // 加速度环形缓冲
    private val accelTs = LongArray(ACCEL_CAPACITY)
    private val accelMag = DoubleArray(ACCEL_CAPACITY)
    private var accelHead = 0
    private var accelSize = 0
    private var lastAccelT = -1L
    private var walking = false
    private var walkRunStart = -1L
    private var lastWalkingAt = -1L

    private val door = DoorStepDetector(cfg.doorCfg)
    private val slowdown = SlowdownDetector(cfg.slowdownCfg)
    private var departByDoor = false
    /** 发车时刻是估的，不能拿来和站间时间比。 */
    var departLoose: Boolean = false
        private set
    private var doorLevel = Double.NaN

    /**
     * 按站间距离，离上次开走至少这么久才可能到下一站（0 = 不知道距离，不设门槛）。
     * 由 [RideEngine] 随站序更新。
     */
    var legGateMs: Long = 0L

    /** 最近一次开走（关门）的时刻；按波动判出的已扣掉滞后。没开走过为 -1。 */
    var departedAt: Long = -1L
        private set

    /** 停着，而且人还在车厢里：没在走路，也没上楼。 */
    val seated: Boolean get() = state == State.STOPPED && !platform && !walkedFor(lastPressureT, cfg.doorWalkMs) &&
        (rawCount == 0 || stopLevel - medianOfRaw() < cfg.leaveCarHpa)

    /** 行驶中，气压已经像是进了站。 */
    var arriving: Boolean = false
        private set

    /** 行驶中，气压从低点持续回升：列车在减速进站。误判会自己变回 false。 */
    val slowing: Boolean get() = state == State.MOVING && slowdown.slowing

    /** 这段行驶的气压起伏；高架线几乎没有，看不出减速。 */
    val runRangeHpa: Double get() = slowdown.rangeHpa

    /** 列车在站间行驶。 */
    val moving: Boolean get() = state == State.MOVING

    val stopped: Boolean get() = state == State.STOPPED

    /** 最近 10 秒气压在大幅波动，而且人没在走：列车在跑。 */
    val running: Boolean get() = lastRange >= cfg.flatRangeHpa && lastPressureT >= 0 && !isWalkingAt(lastPressureT)

    /** 最近一个窗口的气压极差（调试 / 录制用）。 */
    var lastRange: Double = 0.0
        private set

    /** 当前是否处于站台 / 换乘模式（调试 / 测试用）。 */
    val platformMode: Boolean get() = platform

    /** 站台模式且上一次停站没报出来（下车就走，走满 30 秒静默进入）。 */
    val leftTrain: Boolean get() = platform && platformAfterRun

    /** 下车后已经走到另一层（站厅 / 换乘通道），直到下一次开动。 */
    var leftPlatform: Boolean = false
        private set

    /**
     * 刚开始检测时人多半还在进站：下楼、扶梯的气压变化也是「连续波动」，按站台口径判发车，
     * 免得还没上车就当成开了、在站台一等又当成到了下一站。已经有状态时不改。
     */
    fun assumeOnPlatform() {
        if (state != State.IDLE) return
        state = State.STOPPED
        platform = true
        platformAfterRun = false
        stopLevel = Double.NaN
    }

    fun reset() {
        smoothHead = 0; smoothSize = 0
        rawCount = 0
        bucketIndex = Long.MIN_VALUE; bucketSum = 0.0; bucketCount = 0
        lastPressureT = -1L
        state = State.IDLE
        flatSince = -1L; activeSince = -1L
        platform = false; platformAfterRun = false; stopQuietSince = -1L
        lastDepartAt = -1L; runMin = 0.0; runMax = 0.0; runActive = false
        flatLevelCount = 0; flatRunMin = 0.0; flatRunMax = 0.0
        stopLevel = 0.0; platformShiftSince = -1L; platformEpisodeSince = -1L; platformPeakRange = 0.0
        lastRange = 0.0
        leftPlatform = false
        slowdown.reset()
        door.reset(); departByDoor = false; departLoose = false; doorLevel = Double.NaN
        legGateMs = 0L; departedAt = -1L; arriving = false
        accelHead = 0; accelSize = 0
        lastAccelT = -1L
        walking = false; walkRunStart = -1L; lastWalkingAt = -1L
    }

    /** 喂一个气压采样（hPa）。返回停站 / 开动事件，事件时间回填到判定起点。 */
    fun feedPressure(t: Long, hpa: Float): StopDetector.Event? {
        if (lastPressureT >= 0) {
            val dt = t - lastPressureT
            if (dt < 0) return null
            if (dt > cfg.maxGapMs) {
                // 采样断档：清空窗口与累计，别让空缺被当成「一直很平 / 一直在动」
                clearPressureWindow()
                bucketIndex = Math.floorDiv(t, cfg.bucketMs)
                bucketSum = hpa.toDouble()
                bucketCount = 1
                lastPressureT = t
                return null
            }
        }
        lastPressureT = t
        val b = Math.floorDiv(t, cfg.bucketMs)
        if (bucketIndex == Long.MIN_VALUE) {
            bucketIndex = b
            bucketSum = hpa.toDouble()
            bucketCount = 1
            return null
        }
        if (b == bucketIndex) {
            bucketSum += hpa
            bucketCount++
            return null
        }
        // 上一秒桶收尾
        val prevBucket = bucketIndex
        val prevMean = if (bucketCount > 0) bucketSum / bucketCount else hpa.toDouble()
        bucketIndex = b
        bucketSum = hpa.toDouble()
        bucketCount = 1
        return onBucket(prevBucket * cfg.bucketMs, prevMean)
    }

    /**
     * 喂一个加速度采样。只用于判断走路（模长窗口标准差），不产生停站 / 开动事件，
     * 返回值恒为 null 以便与 [StopDetector] 的调用形状一致。
     */
    fun feedAccel(t: Long, x: Float, y: Float, z: Float): StopDetector.Event? {
        if (lastAccelT >= 0) {
            val dt = t - lastAccelT
            if (dt < 0) return null
            if (dt > cfg.maxAccelGapMs) {
                accelHead = 0; accelSize = 0
                walking = false
                walkRunStart = -1L
                lastWalkingAt = -1L
            }
        }
        lastAccelT = t
        val mag = sqrt((x * x + y * y + z * z).toDouble())
        pushAccel(t, mag)
        val std = accelStd(t)
        val nowWalking = std >= cfg.walkStd && accelWindowCount(t) >= 3
        if (nowWalking) {
            walking = true
            if (walkRunStart < 0) walkRunStart = t
            lastWalkingAt = t
        } else {
            walking = false
            if (walkRunStart >= 0 && lastWalkingAt >= 0 && t - lastWalkingAt > cfg.walkGraceMs) {
                walkRunStart = -1L
            }
        }
        updatePlatform(t)
        return null
    }

    private fun onBucket(ts: Long, rawMean: Double): StopDetector.Event? {
        val step = door.feed(ts, rawMean)
        pushRaw(rawMean)
        val med = medianOfRaw()
        pushSmooth(ts, med)
        val cov = windowCoverage(ts)
        if (!cov.ok) {
            // 样本不够（空缺 / 刚开始）：既不当作平，也不当作动，先中断累计
            flatSince = -1L
            activeSince = -1L
            flatLevelCount = 0
            lastRange = 0.0
            return null
        }
        val range = windowRange(ts)
        lastRange = range
        val flat = range < cfg.flatRangeHpa
        if (flat) {
            activeSince = -1L
            if (flatSince < 0) {
                // 记录本段行驶的极值快照（不含之后平坦段内部），用于算「停在低谷」
                flatSince = ts
                flatLevelCount = 0
                flatRunMin = runMin
                flatRunMax = runMax
            }
            if (ts - flatSince <= FLAT_LEVEL_WINDOW_MS && flatLevelCount < flatLevels.size) {
                flatLevels[flatLevelCount++] = med
            }
        } else {
            flatSince = -1L
            flatLevelCount = 0
            if (state == State.STOPPED && platform && isWalkingAt(ts)) {
                // 站台模式下期间在走路：不算发车
                activeSince = -1L
            } else if (activeSince < 0) {
                activeSince = ts
            }
        }
        // 行驶段最低 / 最高值：被拒的平坦段不重置，继续累计（「行驶算连续的」）
        if (runActive) {
            if (med < runMin) runMin = med
            if (med > runMax) runMax = med
        }

        arriving = state == State.MOVING && runMax - runMin >= cfg.plateauMinRunHpa &&
            windowRange(ts, cfg.plateauWindowMs) <= cfg.plateauRangeHpa &&
            (med - runMin) / (runMax - runMin) >= cfg.plateauRatio
        if (state == State.MOVING) slowdown.feed(ts, med)
        if (step != null) onDoor(step, med, ts)?.let { return it }

        when (state) {
            State.IDLE -> {
                if (!flat && activeSince >= 0 && ts - activeSince >= cfg.departConfirmMs) {
                    return departActive(activeSince, med, ts)
                }
            }
            State.MOVING -> {
                // 气压已经平了但人在持续走路：先不报停站。若走满 30 秒说明人已经下车在站台 /
                // 换乘，静默进入站台态（不再把这一站往前推）；走路很快停下则下一拍照常报停站。
                if (flat && flatSince >= 0 && walkRunStart >= 0 && isWalkingAt(ts)) {
                    val start = maxOf(walkRunStart, flatSince)
                    if (ts - start >= cfg.platformWalkMs) {
                        state = State.STOPPED
                        platform = true
                        platformAfterRun = true
                        stopQuietSince = flatSince
                        runActive = false
                        stopLevel = med
                        platformShiftSince = -1L
                        platformEpisodeSince = -1L
                        platformPeakRange = 0.0
                    }
                } else if (flat && flatSince >= 0 && (departLoose || ts - departedAt >= legGateMs)) {
                    val sinceDepart = if (lastDepartAt >= 0) flatSince - lastDepartAt else Long.MAX_VALUE
                    val span = flatRunMax - flatRunMin
                    val level = medianOfFlatLevels()
                    val ratio = if (span < cfg.minRunRangeHpa) 1.0 else (level - flatRunMin) / span
                    val need = when {
                        sinceDepart < cfg.minStopAfterDepartMs -> cfg.earlyFlatDwellMs
                        ratio < cfg.lowRunRatio -> cfg.lowRunDwellMs
                        else -> cfg.minDwellMs
                    }
                    if (ts - flatSince >= need) {
                        enterStopped(flatSince, level)
                        return StopDetector.Event(StopDetector.Kind.STOP, flatSince, ts)
                    }
                }
            }
            State.STOPPED -> {
                if (platform) {
                    updatePlatformDeparture(med, range, ts)
                    if (flat && isWalkingAt(ts) && shiftSinceStop(ts, med) >= cfg.leavePlatformShiftHpa) {
                        leftPlatform = true
                    }
                    val ampOk = platformShiftSince >= 0 &&
                        ts - platformShiftSince >= cfg.platformDepartDurationMs &&
                        platformPeakRange >= cfg.platformDepartRangeHpa
                    val durOk = !flat && activeSince >= 0 && ts - activeSince >= cfg.platformDepartConfirmMs
                    if ((ampOk || durOk) && !isWalkingAt(ts)) {
                        val start = if (ampOk && platformEpisodeSince >= 0) platformEpisodeSince else activeSince
                        return departActive(start, med, ts)
                    }
                } else if (!flat && activeSince >= 0 && ts - activeSince >= cfg.departConfirmMs) {
                    return departActive(activeSince, med, ts)
                }
            }
        }
        return null
    }

    private fun onDoor(step: DoorStepDetector.Step, med: Double, ts: Long): StopDetector.Event? = when {
        step.kind == DoorStepDetector.Kind.OPEN && state == State.MOVING -> {
            val since = step.t - departedAt
            val reopened = departByDoor && since <= cfg.reopenMs &&
                kotlin.math.abs(step.level - doorLevel) <= cfg.reopenLevelHpa
            val enough = if (departLoose) step.t - lastDepartAt >= cfg.minDoorRunLooseMs else since >= maxOf(cfg.minDoorRunMs, legGateMs)
            if (reopened || enough) {
                enterStopped(step.t, step.level)
                StopDetector.Event(StopDetector.Kind.STOP, step.t, ts, door = true, reopened = reopened)
            } else {
                null
            }
        }
        step.kind == DoorStepDetector.Kind.CLOSE && state == State.STOPPED && !platform &&
            step.t - stopQuietSince >= cfg.minDoorOpenMs && !walkedFor(ts, cfg.doorWalkMs) -> {
            enterMoving(step.t, med)
            departByDoor = true
            doorLevel = step.level
            // 关门后还要等十几秒才动、第一段隧道也可能是平的：平坦段从关门重新算，别接着停站那段
            flatSince = -1L
            flatLevelCount = 0
            activeSince = -1L
            StopDetector.Event(StopDetector.Kind.DEPART, step.t, ts, door = true)
        }
        else -> null
    }

    private fun departActive(since: Long, med: Double, ts: Long): StopDetector.Event {
        val loose = platform || lastDepartAt < 0
        enterMoving(since, med)
        departLoose = loose
        departedAt = since - cfg.activeDepartLagMs
        return StopDetector.Event(StopDetector.Kind.DEPART, since, ts)
    }

    private fun enterMoving(since: Long, med: Double) {
        state = State.MOVING
        platform = false
        leftPlatform = false
        platformShiftSince = -1L
        platformEpisodeSince = -1L
        platformPeakRange = 0.0
        lastDepartAt = since
        departedAt = since
        departByDoor = false
        departLoose = false
        arriving = false
        runMin = med; runMax = med; runActive = true
        slowdown.reset()
    }

    private fun enterStopped(since: Long, level: Double) {
        state = State.STOPPED
        platform = false
        stopQuietSince = since
        runActive = false
        arriving = false
        stopLevel = level
        platformShiftSince = -1L
        platformEpisodeSince = -1L
        platformPeakRange = 0.0
    }

    /** 收到前方站报站、气压又正在大幅波动：列车已经在跑，不等连续波动满时长。 */
    fun assumeRunning(t: Long) {
        if (state == State.MOVING) return
        enterMoving(t, medianOfRaw())
        departLoose = true
        departedAt = t - cfg.activeDepartLagMs
    }

    /** 站台模式的「净偏离 + 大幅波动 + 时长」判据：幅度与时长一起看，不是只看持续 25 秒。 */
    private fun updatePlatformDeparture(med: Double, range: Double, ts: Long) {
        if (stopLevel.isNaN() || flatSince >= 0 && ts - flatSince >= cfg.platformRebaseMs) stopLevel = med
        val dev = kotlin.math.abs(med - stopLevel)
        if (dev < cfg.platformNearBaselineHpa) {
            platformPeakRange = 0.0
            platformShiftSince = -1L
            platformEpisodeSince = -1L
            return
        }
        if (platformEpisodeSince < 0) platformEpisodeSince = ts
        if (range > platformPeakRange) platformPeakRange = range
        if (dev >= cfg.platformDepartShiftHpa) {
            if (platformShiftSince < 0) platformShiftSince = ts
        } else {
            platformShiftSince = -1L
        }
    }

    /** 停稳之后、最近 [Config.leavePlatformWindowMs] 内气压与现在的最大差。 */
    private fun shiftSinceStop(now: Long, med: Double): Double {
        var d = 0.0
        for (k in 0 until smoothSize) {
            val i = (smoothHead - 1 - k + SMOOTH_CAPACITY) % SMOOTH_CAPACITY
            if (now - smoothTs[i] > cfg.leavePlatformWindowMs || smoothTs[i] < stopQuietSince) break
            d = maxOf(d, kotlin.math.abs(med - smoothVals[i]))
        }
        return d
    }

    /** 平坦段起始 20 秒气压的中位数；最多 20 个数，固定内存。 */
    private fun medianOfFlatLevels(): Double {
        val n = flatLevelCount
        if (n <= 0) return 0.0
        if (n == 1) return flatLevels[0]
        System.arraycopy(flatLevels, 0, flatScratch, 0, n)
        for (i in 1 until n) {
            val v = flatScratch[i]
            var j = i - 1
            while (j >= 0 && flatScratch[j] > v) {
                flatScratch[j + 1] = flatScratch[j]
                j--
            }
            flatScratch[j + 1] = v
        }
        return if (n % 2 == 1) flatScratch[n / 2] else (flatScratch[n / 2 - 1] + flatScratch[n / 2]) / 2.0
    }

    /** 站台模式中收到前方站报站（人已在车上）：退出更严格的站台发车口径。 */
    fun exitPlatform() {
        if (state == State.STOPPED) {
            platform = false
            leftPlatform = false
        }
    }

    private fun updatePlatform(t: Long) {
        if (state != State.STOPPED) {
            if (state == State.MOVING) platform = false
            return
        }
        if (platform) return
        if (walkRunStart < 0 || !isWalkingAt(t)) return
        val start = if (stopQuietSince >= 0) maxOf(walkRunStart, stopQuietSince) else walkRunStart
        if (t - start >= cfg.platformWalkMs) {
            platform = true
            platformAfterRun = false
            platformShiftSince = -1L
            platformEpisodeSince = -1L
            platformPeakRange = 0.0
        }
    }

    private fun walkedFor(t: Long, ms: Long): Boolean = isWalkingAt(t) && t - walkRunStart >= ms

    private fun isWalkingAt(t: Long): Boolean {
        if (walkRunStart < 0) return false
        return walking || (lastWalkingAt >= 0 && t - lastWalkingAt <= cfg.walkGraceMs)
    }

    private fun clearPressureWindow() {
        smoothHead = 0; smoothSize = 0
        rawCount = 0
        flatSince = -1L
        activeSince = -1L
        lastRange = 0.0
        arriving = false
        door.clearWindow()
    }

    private fun pushRaw(v: Double) {
        val n = minOf(rawCount, rawBuckets.size - 1)
        for (i in n downTo 1) rawBuckets[i] = rawBuckets[i - 1]
        rawBuckets[0] = v
        if (rawCount < rawBuckets.size) rawCount++
    }

    private fun medianOfRaw(): Double {
        val n = minOf(rawCount, cfg.medianWindow.coerceIn(1, rawBuckets.size))
        if (n <= 0) return 0.0
        if (n == 1) return rawBuckets[0]
        if (n == 2) return (rawBuckets[0] + rawBuckets[1]) / 2.0
        val a = rawBuckets[0]; val b = rawBuckets[1]; val c = rawBuckets[2]
        return maxOf(minOf(a, b), minOf(maxOf(a, b), c))
    }

    private fun pushSmooth(t: Long, v: Double) {
        smoothTs[smoothHead] = t
        smoothVals[smoothHead] = v
        smoothHead = (smoothHead + 1) % SMOOTH_CAPACITY
        if (smoothSize < SMOOTH_CAPACITY) smoothSize++
    }

    private data class Coverage(val ok: Boolean)

    private fun windowCoverage(now: Long): Coverage {
        var n = 0
        var oldest = now
        for (k in 0 until smoothSize) {
            val i = (smoothHead - 1 - k + SMOOTH_CAPACITY) % SMOOTH_CAPACITY
            val st = smoothTs[i]
            if (now - st >= cfg.flatWindowMs) break
            oldest = st
            n++
        }
        return Coverage(n >= cfg.minWindowSamples && now - oldest >= cfg.minWindowSpanMs)
    }

    private fun windowRange(now: Long, windowMs: Long = cfg.flatWindowMs): Double {
        var min = Double.MAX_VALUE
        var max = -Double.MAX_VALUE
        for (k in 0 until smoothSize) {
            val i = (smoothHead - 1 - k + SMOOTH_CAPACITY) % SMOOTH_CAPACITY
            val st = smoothTs[i]
            if (now - st >= windowMs) break
            val v = smoothVals[i]
            if (v < min) min = v
            if (v > max) max = v
        }
        return if (max >= min) max - min else 0.0
    }

    private fun pushAccel(t: Long, mag: Double) {
        accelTs[accelHead] = t
        accelMag[accelHead] = mag
        accelHead = (accelHead + 1) % ACCEL_CAPACITY
        if (accelSize < ACCEL_CAPACITY) accelSize++
    }

    private fun accelWindowCount(now: Long): Int {
        var n = 0
        for (k in 0 until accelSize) {
            val i = (accelHead - 1 - k + ACCEL_CAPACITY) % ACCEL_CAPACITY
            if (now - accelTs[i] > cfg.walkWindowMs) break
            n++
        }
        return n
    }

    private fun accelStd(now: Long): Double {
        var n = 0
        var sum = 0.0
        var sq = 0.0
        for (k in 0 until accelSize) {
            val i = (accelHead - 1 - k + ACCEL_CAPACITY) % ACCEL_CAPACITY
            if (now - accelTs[i] > cfg.walkWindowMs) break
            val v = accelMag[i]
            sum += v
            sq += v * v
            n++
        }
        if (n < 3) return 0.0
        val mean = sum / n
        return sqrt((sq / n - mean * mean).coerceAtLeast(0.0))
    }
}
