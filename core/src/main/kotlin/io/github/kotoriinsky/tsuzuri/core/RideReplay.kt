package io.github.kotoriinsky.tsuzuri.core

import java.io.File

/**
 * 回放一份乘车录制（[RideRecord] 格式），用 [RideEngine] 重新跑一遍，输出时间线。
 *
 * 用法：`./gradlew :core:rideReplay -Pride=<录制文件> [-Pcity=nanjing] [-Pout=<输出文件>]`
 * 改了引擎或阈值后，对同一份录制重跑即可对比；真机影子运行写进录制的 `engine` 行会原样带出，方便对照。
 */
object RideReplay {

    data class Result(val outputs: List<RideEngine.Output>, val text: String)

    fun run(lines: Sequence<String>, routes: MetroRoutes, city: String = "", engine: RideEngine = RideEngine(routes)): Result {
        val out = ArrayList<RideEngine.Output>()
        val sb = StringBuilder()
        var wall0 = 0L
        var el0 = 0L
        // 按录制时的时区换算墙上时间；文件头没写时区（旧录制）才退回本机时区
        var tz: java.util.TimeZone = java.util.TimeZone.getDefault()
        fun clock(t: Long): String {
            if (wall0 == 0L) return "%8.1fs".format(t / 1000.0)
            val ms = wall0 + (t - el0)
            val local = ms + tz.getOffset(ms)
            val s = (local / 1000) % 86_400
            return "%02d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
        }
        fun emit(o: RideEngine.Output) {
            out += o
            sb.append(clock(o.t)).append("  ").append(o.kind.padEnd(8)).append(o.detail.padEnd(40))
                .append("→ ").append(o.display.text()).append('\n')
        }
        for (raw in lines) {
            val line = raw.trimEnd()
            if (line.startsWith("#")) {
                Regex("wall=(\\d+) elapsed=(\\d+)").find(line)?.let {
                    wall0 = it.groupValues[1].toLong()
                    el0 = it.groupValues[2].toLong()
                }
                Regex("tz=(\\S+)").find(line)?.let {
                    val id = it.groupValues[1]
                    // getTimeZone 对未知 id 静默返回 GMT，先确认是真实存在的时区
                    if (id in java.util.TimeZone.getAvailableIDs()) tz = java.util.TimeZone.getTimeZone(id)
                }
                continue
            }
            val f = line.split(',')
            if (f.size < 2) continue
            val t = f[1].toLongOrNull() ?: continue
            when (f[0]) {
                "A" -> if (f.size >= 5) {
                    val o = engine.onAccel(t, f[2].toFloat(), f[3].toFloat(), f[4].toFloat())
                    if (o != null) emit(o)
                }
                "P" -> if (f.size >= 3) {
                    val o = engine.onPressure(t, f[2].toFloat())
                    if (o != null) emit(o)
                }
                "E" -> {
                    val kind = f.getOrNull(2).orEmpty()
                    val fields = RideRecord.decodeFields(f.getOrNull(3))
                    when {
                        kind == "metro_in" -> {
                            val st = fields["station"].orEmpty()
                            if (st.isNotEmpty()) emit(engine.onStation(t, st, fields["city"] ?: city, fields["sender"].orEmpty()))
                        }
                        kind == "geo_send" && fields["active"] == "true" -> {
                            // 我们自己的围栏发给 SystemUI 的，SystemUI 收到后也会作为 metro_in 再记一次；这里只留痕不喂引擎
                            sb.append(clock(t)).append("  (geo)    ").append(fields["station"].orEmpty()).append('\n')
                        }
                        kind == "engine" -> {
                            sb.append(clock(t)).append("  [真机]   ").append(fields["detail"].orEmpty().padEnd(40))
                                .append("→ ").append(fields["show"].orEmpty()).append('\n')
                        }
                        kind == "metro_drop" || kind == "anchor" || kind == "start" || kind == "stop" -> {
                            sb.append(clock(t)).append("  (").append(kind).append(") ")
                                .append(fields.entries.joinToString(" ") { "${it.key}=${it.value}" }).append('\n')
                        }
                    }
                }
            }
        }
        return Result(out, sb.toString())
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val opts = args.mapNotNull { a -> a.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
        val ride = opts["ride"] ?: error("缺少 ride=<录制文件>")
        val seqs = opts["seqs"] ?: "app/src/main/assets/transit/metro_sequences.json"
        val routes = MetroRoutes.parseJson(File(seqs).readText(Charsets.UTF_8))
        val res = File(ride).bufferedReader(Charsets.UTF_8).useLines { run(it, routes, opts["city"].orEmpty()).text }
        val outPath = opts["out"]
        if (outPath.isNullOrEmpty()) {
            System.out.write(res.toByteArray(Charsets.UTF_8))
            System.out.flush()
        } else {
            File(outPath).apply { parentFile?.mkdirs() }.writeText(res, Charsets.UTF_8)
            println("已写入 $outPath")
        }
    }
}
