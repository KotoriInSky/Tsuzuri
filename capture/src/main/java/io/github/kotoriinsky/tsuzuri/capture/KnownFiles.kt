package io.github.kotoriinsky.tsuzuri.capture

import android.content.Context
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.util.SparseArray
import android.view.View
import android.widget.ImageView
import io.github.kotoriinsky.tsuzuri.capture.engine.AnimatedImageHead
import io.github.kotoriinsky.tsuzuri.capture.engine.FrameThumb
import io.github.kotoriinsky.tsuzuri.capture.engine.ImageUrls
import io.github.kotoriinsky.tsuzuri.capture.engine.LocalPaths
import io.github.kotoriinsky.tsuzuri.capture.engine.ObjectWalk
import java.io.File
import java.io.FileDescriptor
import java.net.URL

/**
 * 不翻缓存就能指到动图原文件的线索，快的先查：
 *  1. 图片对象往里几层记着的本地路径（图片库的请求、应用自己的播放器）；
 *  2. 进程正开着的文件（系统动图与 android-gif-drawable 播放时一直开着原文件）；
 *  3. 列表项绑定的数据里记着的本地路径；
 *  4. 映射进内存的文件（图片库映射完就关掉，上面看不到）。
 *
 * 不认应用也不认图片库，所以线索里会有别的图：一律要与屏幕上的画面对得上才算。
 * 后台线程调用，只读；日志只记数量，不记文件名。
 */
internal class KnownFiles(
    private val context: Context,
    private val view: View,
    private val playing: List<Drawable>,
    private val frames: List<AnimatedSource.Frame>,
    private val wanted: List<FrameThumb>,
    private val cancelled: () -> Boolean,
) {
    private class Clue(val how: String, val open: () -> ParcelFileDescriptor?)
    private class Match(val bytes: ByteArray, val how: String, val error: Float)

    private val deadline = SystemClock.uptimeMillis() + BUDGET_MS
    private val matcher = FrameMatcher(wanted, ::stopped)
    private val seen = HashSet<Pair<Long, Long>>()
    private var clues = 0
    private var animated = 0
    private var best: Match? = null

    /** 画面是纯色时没法比，只收图片对象自己指着、尺寸又完全相同的。 */
    private val unsure = ArrayList<Match>()

    private val urls = LinkedHashMap<String, LinkedImages.Link>()

    /** [run] 顺路收到的图片网址，图片自己记着的在前；本地都没对上时由 [LinkedImages] 下载。 */
    val links: Collection<LinkedImages.Link> get() = urls.values

    fun run(): MediaSourceFinder.Found.Raw? {
        val t0 = SystemClock.uptimeMillis()
        // 先把对象翻完：后面查文件可能用光时间，网址就收不全了
        val image = fromImage()
        val item = fromListItem()
        for (source in listOf({ image }, ::openFiles, { item }, ::mappedFiles)) {
            if (stopped() || best != null) break
            for (clue in source()) if (stopped()) break else runCatching { check(clue) }
        }
        val match = best ?: unsure.singleOrNull()
        Log.i(TAG, "已知文件：线索 $clues 动图 $animated 网址 ${urls.size}，" +
            (match?.let { "${it.how}对上了" + if (it.error >= 0) "，误差 ${"%.3f".format(it.error)}" else "" } ?: "没对上") +
            "，${SystemClock.uptimeMillis() - t0}ms")
        return match?.let { MediaSourceFinder.bytesToRaw(it.bytes, it.how) }
    }

    private fun stopped() = SystemClock.uptimeMillis() >= deadline || (best?.error ?: 1f) <= FrameMatcher.SURE || cancelled()

    private fun check(clue: Clue) {
        clues++
        clue.open()?.use { file ->
            val st = Os.fstat(file.fileDescriptor)
            if (!OsConstants.S_ISREG(st.st_mode) || st.st_size !in MIN_FILE..MAX_FILE || !seen.add(st.st_dev to st.st_ino)) return
            val head = AnimatedImageHead.parse(read(file.fileDescriptor, minOf(AnimatedImageHead.BYTES, st.st_size.toInt())) ?: return) ?: return
            animated++
            if (frames.none { head.sameShape(it.width, it.height) }) return
            val bytes = read(file.fileDescriptor, st.st_size.toInt()) ?: return
            if (wanted.isEmpty()) {
                if (clue.how == IMAGE && frames.any { it.width == head.width && it.height == head.height }) unsure += Match(bytes, clue.how, -1f)
                return
            }
            if (head.kind == AnimatedImageHead.Kind.GIF && frames.any { it.width == head.width && it.height == head.height } && !matcher.paletteFits(bytes)) return
            val error = matcher.error(bytes, head.kind)
            if (error <= FrameMatcher.CLOSE && error < (best?.error ?: 1f)) best = Match(bytes, clue.how, error)
        }
    }

    /** 指定位置读：这个文件应用可能正在播，不能动它的读取进度。 */
    private fun read(file: FileDescriptor, size: Int): ByteArray? {
        val out = ByteArray(size)
        var at = 0
        while (at < size) {
            val n = Os.pread(file, out, at, size - at, at.toLong())
            if (n <= 0) return null
            at += n
        }
        return out
    }

    private fun fromImage(): List<Clue> {
        val image = listOfNotNull((view as? ImageView)?.drawable, view.background, view.foreground)
        return paths(playing + image + tags(view) + view, IMAGE)
    }

    /** 列表项的数据挂在布局参数（RecyclerView 的 ViewHolder）或某一级父控件的 tag 上。 */
    private fun fromListItem(): List<Clue> {
        val roots = ArrayList<Any>()
        var v: View? = view
        repeat(ITEM_LEVELS) {
            v?.let { roots.addAll(listOfNotNull(it.layoutParams) + tags(it)) }
            v = v?.parent as? View
        }
        return paths(roots, "列表数据")
    }

    private fun paths(roots: List<Any>, how: String): List<Clue> {
        val found = LinkedHashMap<String, Clue>()
        fun link(text: String) { if (urls.size < MAX_URLS) ImageUrls.of(text)?.let { urls.getOrPut(it) { LinkedImages.Link(it, how == IMAGE) } } }
        fun file(path: String) { found.getOrPut(path) { Clue(how) { ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY) } } }
        fun take(value: Any): Boolean {
            when (value) {
                // 往上回到控件、页面就会牵出整棵界面，那里的图不是这一张
                is View, is Context -> return false
                is String -> if (value.startsWith("content://")) take(Uri.parse(value)) else LocalPaths.of(value)?.let(::file) ?: link(value)
                is URL -> link(value.toString())
                is File -> if (LocalPaths.readable(value.path)) file(value.path)
                is Uri -> when (value.scheme) {
                    "file" -> value.path?.let(LocalPaths::of)?.let(::file)
                    "http", "https" -> link(value.toString())
                    "content" -> found.getOrPut(value.toString()) { Clue(how) { context.contentResolver.openFileDescriptor(value, "r") } }
                }
                else -> return true
            }
            return false
        }
        // 根自己也可能就是路径：有的应用直接把它放在 tag 里
        ObjectWalk.walk(roots.filter { it is View || take(it) }, { stopped() || found.size >= MAX_PATHS }, ::take)
        return found.values.toList()
    }

    private fun tags(v: View): List<Any> = listOfNotNull(v.tag) + runCatching {
        val keyed = View::class.java.getDeclaredField("mKeyedTags").apply { isAccessible = true }.get(v) as? SparseArray<*>
        List(keyed?.size() ?: 0) { keyed?.valueAt(it) }.filterNotNull()
    }.getOrDefault(emptyList())

    private fun openFiles(): List<Clue> = File("/proc/self/fd").list().orEmpty().mapNotNull { name ->
        val target = runCatching { Os.readlink("/proc/self/fd/$name") }.getOrNull() ?: return@mapNotNull null
        if (!LocalPaths.isData(target)) return@mapNotNull null
        // 复制一份描述符再读：应用随时可能关掉原来那个，编号还会被别的文件占用
        Clue("打开的文件") { ParcelFileDescriptor.fromFd(name.toInt()) }
    }

    private fun mappedFiles(): List<Clue> = File("/proc/self/maps").useLines(block = LocalPaths::mapped)
        .map { path -> Clue("映射的文件") { ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY) } }

    private companion object {
        const val TAG = StockFetcher.TAG
        const val IMAGE = "图片记着的路径"

        /** 线索通常几十毫秒就查完；再久说明进程开着的大文件太多，让给下载和翻缓存。 */
        const val BUDGET_MS = 1500L
        const val MIN_FILE = 64L
        const val MAX_FILE = 16L shl 20
        const val MAX_PATHS = 100
        const val MAX_URLS = 60
        const val ITEM_LEVELS = 8
    }
}
