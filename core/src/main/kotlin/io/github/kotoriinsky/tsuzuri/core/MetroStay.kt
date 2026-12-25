package io.github.kotoriinsky.tsuzuri.core

/**
 * 地铁岛什么时候自己收起、收起后多久不再为同一站弹出。
 *
 * 纯函数式的小状态机，时间都用 `SystemClock.elapsedRealtime()`。依据是实录：
 * 站外逛 40 分钟时岛一直挂着；真坐车时从弹岛到开动等过 0.5–8 分钟。
 */
class MetroStay {

    /** 还没上车时最晚收岛的时刻；0 = 已经上车（或没有岛），不按候车算。 */
    var waitDeadline: Long = 0L
        private set

    /**
     * 岛挂出 / 换文字后调用。
     * @param waiting 还没有任何上车的迹象
     * @param newStation 换了一站，重新计时；同一站重挂不延长
     * @return 多久后调用 [onExpire]
     */
    fun onShown(now: Long, waiting: Boolean, newStation: Boolean): Long {
        if (!waiting) {
            waitDeadline = 0L
            return RIDE_MS
        }
        if (newStation || waitDeadline == 0L) waitDeadline = now + WAIT_MS
        return (waitDeadline - now).coerceAtLeast(0L)
    }

    /** 点过亮码，多半正要进站：重新计时。返回新的等待时长；已经上车则返回 null。 */
    fun onCode(now: Long): Long? {
        if (waitDeadline == 0L) return null
        waitDeadline = now + WAIT_MS
        return WAIT_MS
    }

    /**
     * 到点了。返回 0 = 收岛；大于 0 = 列车像是正在开动、还没判准，过这么久再看。
     */
    fun onExpire(now: Long, running: Boolean): Long =
        if (waitDeadline > 0L && running && now - waitDeadline < RUNNING_EXTRA_MS) RECHECK_MS else 0L

    fun reset() {
        waitDeadline = 0L
    }

    companion object {
        /** 弹出后这么久没上车就收岛。 */
        const val WAIT_MS = 8L * 60L * 1000L
        /** 乘车中这么久没有报站也没有停站 / 开动就收岛。 */
        const val RIDE_MS = 20L * 60L * 1000L
        /** 判准开动约需 25 秒，到点时气压已经在动就再等等，最多等这么久。 */
        const val RUNNING_EXTRA_MS = 2L * 60L * 1000L
        const val RECHECK_MS = 30_000L
    }
}

/**
 * 到过站边、又走远了。只看距离，是不是坐车走的由调用方用传感器判断。
 *
 * 弹岛时人可能还在几百米外往车站走（实录 586 米），所以没到过站边的不算走远。
 */
class MetroLeaveWatch(private val lat: Double, private val lon: Double) {

    /** 到过站边。 */
    var near: Boolean = false
        private set
    private var awaySince = -1L
    private var fired = false

    /** @return true = 刚走出去，调用方 [GRACE_MS] 后再问 [due]。 */
    fun onFix(fixLat: Double, fixLon: Double, accuracyM: Float, now: Long): Boolean {
        if (accuracyM > OverseasMetroIndex.MAX_ACCURACY_M) return false
        if (OverseasMetroIndex.haversineMeters(lat, lon, fixLat, fixLon) < OverseasMetroIndex.EXIT_RADIUS_M) {
            near = true
            awaySince = -1L
            fired = false
            return false
        }
        if (!near || awaySince >= 0L) return false
        awaySince = now
        return true
    }

    /** 走出去满 [GRACE_MS]，期间没有回来；每走出去一次只报一次。 */
    fun due(now: Long): Boolean {
        if (fired || awaySince < 0L || now - awaySince < GRACE_MS) return false
        fired = true
        return true
    }

    companion object {
        /** 坐车离站时，开动最多比定位晚这么久判出来（实录晚 4 秒，确认要 25 秒）。 */
        const val GRACE_MS = 60_000L
    }
}

/**
 * 收过岛的站，暂时不再为它弹岛；乘车中途经不受影响。
 * - 没上车就收的：走开 [AWAY_M] 以上或过了 [HUSH_MS] 才解除；
 * - 坐车到站后收的：只挡 [AFTER_RIDE_MS] 内小爱的重复报站，不看距离，免得挡住回程。
 */
class MetroQuiet {

    private class Entry(
        val station: String,
        val until: Long,
        val lat: Double,
        val lon: Double,
        var farSince: Long = -1L,
    )

    private val entries = HashMap<String, Entry>()

    /**
     * @param afterRide 坐过车才收的
     * @param lat 站的坐标；不知道就只按时间解除
     */
    @Synchronized
    fun hush(
        station: String,
        now: Long,
        afterRide: Boolean = false,
        lat: Double = Double.NaN,
        lon: Double = Double.NaN,
    ) {
        val key = MetroRoutes.norm(station)
        if (key.isEmpty()) return
        entries.values.removeAll { now >= it.until }
        entries[key] = if (afterRide) {
            Entry(station, now + AFTER_RIDE_MS, Double.NaN, Double.NaN)
        } else {
            Entry(station, now + HUSH_MS, lat, lon)
        }
    }

    @Synchronized
    fun blocks(station: String, now: Long): Boolean {
        val key = MetroRoutes.norm(station)
        val e = entries[key] ?: return false
        if (now < e.until) return true
        entries.remove(key)
        return false
    }

    @Synchronized
    fun release(station: String) {
        entries.remove(MetroRoutes.norm(station))
    }

    /**
     * 喂一个定位，返回这次解除的站。
     * 网络定位偶尔跳出几百米又回来，要隔 [FAR_CONFIRM_MS] 以上连续两次都在外面才算。
     */
    @Synchronized
    fun onFix(lat: Double, lon: Double, accuracyM: Float, now: Long): List<String> {
        if (entries.isEmpty() || accuracyM > OverseasMetroIndex.MAX_ACCURACY_M) return emptyList()
        val out = ArrayList<String>()
        val it = entries.values.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (now >= e.until) {
                it.remove()
                continue
            }
            if (e.lat.isNaN() || e.lon.isNaN()) continue
            if (OverseasMetroIndex.haversineMeters(e.lat, e.lon, lat, lon) < AWAY_M) {
                e.farSince = -1L
            } else if (e.farSince < 0L) {
                e.farSince = now
            } else if (now - e.farSince >= FAR_CONFIRM_MS) {
                out += e.station
                it.remove()
            }
        }
        return out
    }

    @Synchronized
    fun clear() = entries.clear()

    companion object {
        const val HUSH_MS = 60L * 60L * 1000L
        /** 出站后小爱还会重复报这一站，实录最晚 12 分钟。 */
        const val AFTER_RIDE_MS = 15L * 60L * 1000L
        const val AWAY_M = 500.0
        const val FAR_CONFIRM_MS = 30_000L
    }
}
