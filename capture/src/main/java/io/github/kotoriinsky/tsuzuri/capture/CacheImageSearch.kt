package io.github.kotoriinsky.tsuzuri.capture

import android.content.Context
import android.os.Environment
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import io.github.kotoriinsky.tsuzuri.capture.engine.AnimatedImageHead
import io.github.kotoriinsky.tsuzuri.capture.engine.FrameThumb
import java.io.File
import java.io.FileInputStream
import java.util.PriorityQueue
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 在来源应用自己的存储里，找出屏幕上这一帧属于哪个 GIF / 动态 WebP 文件。
 *
 * 不认应用、不认图片库、也不认文件名，只认画面：文件里有一帧与屏幕上的画面一致才算找到。
 * 聊天应用的缓存动辄几万个文件，翻不完，所以有先后：名字像图片目录的先翻，最近改动的先翻，到点就停。
 *
 * 只读；日志只记数量与耗时，不记文件名。
 */
internal class CacheImageSearch(
    private val roots: List<File>,
    private val frames: List<AnimatedSource.Frame>,
    wanted: List<FrameThumb>,
    private val deadline: Long,
    private val cancelled: () -> Boolean,
) {
    private class Entry(val file: File, val changed: Long)

    /** 待翻的目录，或同一目录里的一批文件。[rank] 小的先翻，同级里新的先翻。 */
    private class Task(val rank: Int, val changed: Long, val dir: File?, val depth: Int, val hinted: Boolean, val files: List<Entry>) : Comparable<Task> {
        override fun compareTo(other: Task) = if (rank != other.rank) rank.compareTo(other.rank) else other.changed.compareTo(changed)
    }

    private class Candidate(val file: File, val kind: AnimatedImageHead.Kind, val sameSize: Boolean, val order: Int) : Comparable<Candidate> {
        override fun compareTo(other: Candidate) = if (sameSize != other.sameSize) (if (sameSize) -1 else 1) else order.compareTo(other.order)
    }

    private class Match(val bytes: ByteArray, val error: Float)

    private val matcher = FrameMatcher(wanted, ::stopped)
    private val tasks = PriorityQueue<Task>()
    private val candidates = PriorityBlockingQueue<Candidate>()
    private var dirs = 0
    private var files = 0
    private var queued = 0
    private val compared = AtomicInteger()
    @Volatile private var walked = false
    @Volatile private var best: Match? = null

    fun run(): MediaSourceFinder.Found.Raw? {
        val t0 = SystemClock.uptimeMillis()
        val matchers = List(MATCHERS) { Thread(::matchLoop, "FP-CacheMatch").apply { start() } }
        roots.forEach { tasks += Task(0, Long.MAX_VALUE, it, 0, false, emptyList()) }
        while (!stopped()) step(tasks.poll() ?: break)
        val complete = tasks.isEmpty()
        walked = true
        matchers.forEach { it.join((deadline - SystemClock.uptimeMillis()).coerceAtLeast(1)) }
        val match = best
        Log.i(TAG, "缓存找图：目录 $dirs 文件 $files 动图 $queued（配色相符 $compared），" +
            (match?.let { "对上了，误差 ${"%.3f".format(it.error)}" } ?: "没对上") +
            "，${SystemClock.uptimeMillis() - t0}ms${if (complete) "" else "，没翻完"}")
        return match?.let { MediaSourceFinder.bytesToRaw(it.bytes, "本地缓存") }
    }

    private fun stopped() = SystemClock.uptimeMillis() >= deadline || (best?.error ?: 1f) <= FrameMatcher.SURE || cancelled()

    private fun step(task: Task) {
        val dir = task.dir
        if (dir == null) { task.files.forEach { if (stopped()) return; inspect(it.file) }; return }
        dirs++
        val here = ArrayList<Entry>()
        for ((i, name) in dir.list().orEmpty().withIndex()) {
            if (i and 63 == 0 && stopped()) return
            val file = File(dir, name)
            val st = runCatching { Os.lstat(file.path) }.getOrNull() ?: continue
            if (OsConstants.S_ISDIR(st.st_mode)) {
                if (SKIP.matches(name)) continue
                val depth = task.depth + 1
                val hinted = task.hinted || IMAGE_DIR.containsMatchIn(name)
                // 靠近根的目录自己很少改动，按时间排会一直轮不到，先展开
                val rank = if (depth <= 2 || hinted && depth <= 4) 0 else if (hinted) 1 else 2
                tasks += Task(rank, st.st_mtime, file, depth, hinted, emptyList())
            } else if (OsConstants.S_ISREG(st.st_mode) && st.st_size in MIN_FILE..MAX_FILE) {
                here += Entry(file, st.st_mtime)
            }
        }
        here.sortByDescending { it.changed }
        here.chunked(BATCH).forEach { tasks += Task(if (task.hinted) 1 else 2, it[0].changed, null, 0, task.hinted, it) }
    }

    private val head = ByteArray(AnimatedImageHead.BYTES)

    private fun inspect(file: File) {
        files++
        val length = runCatching { FileInputStream(file).use { it.read(head) } }.getOrDefault(-1)
        val h = AnimatedImageHead.parse(head, length) ?: return
        val shape = frames.filter { h.sameShape(it.width, it.height) }
        if (shape.isEmpty()) return
        candidates += Candidate(file, h.kind, shape.any { it.width == h.width && it.height == h.height }, queued++)
    }

    private fun matchLoop() {
        while (!stopped()) {
            val c = candidates.poll(20, TimeUnit.MILLISECONDS) ?: if (walked) return else continue
            try {
                val bytes = c.file.readBytes()
                if (c.kind == AnimatedImageHead.Kind.GIF && c.sameSize) if (matcher.paletteFits(bytes)) compared.incrementAndGet() else continue
                val error = matcher.error(bytes, c.kind)
                if (error <= FrameMatcher.CLOSE) synchronized(this) { if (error < (best?.error ?: 1f)) best = Match(bytes, error) }
            } catch (_: Exception) {
                // 文件被应用删掉或写到一半：换下一个
            } catch (_: OutOfMemoryError) {
                return
            }
        }
    }

    companion object {
        /** 应用的内部目录与外部专属目录；用现成路径拼，不调 getExternalFilesDir（它会顺手建目录）。 */
        fun roots(context: Context): List<File> = listOf(
            context.dataDir,
            File(Environment.getExternalStorageDirectory(), "Android/data/${context.packageName}"),
        ).filter { it.isDirectory }

        private const val TAG = StockFetcher.TAG
        private const val MATCHERS = 3
        private const val BATCH = 256
        private const val MIN_FILE = 1024L
        private const val MAX_FILE = 16L shl 20

        private val IMAGE_DIR = Regex("image|img|pic|gif|webp|emoji|emotion|sticker|fresco|glide|coil|photo|thumb|face", RegexOption.IGNORE_CASE)

        /** 不可能放图片的目录；缓存里它们的文件数往往最多。 */
        private val SKIP = Regex("lib|oat|code_cache|databases|shared_prefs|no_backup|mmkv.*|.*(webview|tbs|video|font|apk|crash|sqlite|dex).*|.*_?logs?", RegexOption.IGNORE_CASE)
    }
}
