package io.github.kotoriinsky.tsuzuri.capture

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.View
import io.github.kotoriinsky.tsuzuri.capture.engine.DrawableBitmapFinder
import io.github.kotoriinsky.tsuzuri.capture.engine.FrameThumb
import io.github.kotoriinsky.tsuzuri.capture.engine.FrameTimeline
import io.github.kotoriinsky.tsuzuri.capture.engine.GifEncoder
import io.github.kotoriinsky.tsuzuri.capture.engine.PortalBitmapCapture
import java.io.ByteArrayOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * 把正在播放的动图录下一圈存成 GIF：应用没留原文件、或原文件是私有格式时用它兜底。
 *
 * 主线程每次屏幕刷新取一次画面；后台线程认出是不是见过的，没见过的当场压好，只留压缩数据，
 * 来源应用里同时最多放着 [POOL] 张没处理的画面。只读，不改应用的播放进度。
 */
internal class FrameRecorder(private val view: View, private val alive: () -> Boolean) : Choreographer.FrameCallback {
    /** 一种读画面的办法。[loop]：读到的可能混有别的内容，只有录到首尾相接的一圈才可信。 */
    private abstract class Reader(val how: String, val loop: Boolean) {
        /** 当前画面的原始宽高；读不到返回 null。随后的 [paint] 画的就是这一帧。 */
        abstract fun look(): Pair<Int, Int>?
        abstract fun paint(canvas: Canvas, width: Int, height: Int)
    }

    private class Shot(val bitmap: Bitmap, val canvas: Canvas)

    private val origin = position()
    private val readers = readers()
    private var reader = 0
    private var readerSince = 0L
    private var switches = 0
    private var failures = 0
    private var startedAt = 0L
    private var nextAt = 0L
    private var shots: ArrayBlockingQueue<Shot>? = null
    private var source: Pair<Int, Int>? = null

    @Volatile private var done = false

    /** 每次刷新画面都在变时隔开一点再取：GIF 存不下那么密，也省得占来源应用的主线程。 */
    @Volatile private var gap = 0L

    /** 当前读法已看到几段不同画面。 */
    @Volatile private var changes = 0

    // 以下只在 worker 线程上读写
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "FP-FrameRecorder") }
    private var recorded: Reader? = null
    private var width = 0
    private var height = 0
    private var pixels = IntArray(0)
    private var timeline = FrameTimeline()
    private val known = HashMap<Long, Int>()
    private val frames = ArrayList<GifEncoder.Frame>()
    private val thumbs = ArrayList<FrameThumb>()
    private var bytes = 0

    /** 主线程调用。 */
    fun start() {
        if (readers.isEmpty()) done = true else Choreographer.getInstance().postFrameCallback(this)
    }

    /** 任意线程调用；不再需要录下的内容。 */
    fun cancel() {
        done = true
        worker.shutdown()
    }

    /** 后台线程调用：等录满一圈或录到上限，返回 GIF。画面一直没变或读不出来时为 null。 */
    fun finish(): MediaSourceFinder.Found.Raw? {
        // 应用退到后台后屏幕刷新回调可能停掉，自己再看一次表
        val limit = SystemClock.uptimeMillis() + MAX_MS
        while (!done && SystemClock.uptimeMillis() < limit && !worker.submit(Callable { timeline.durationMs >= MIN_MS && loop() != null }).get()) {
            Thread.sleep(POLL_MS)
        }
        done = true
        return worker.submit(Callable(::assemble)).get()
    }

    private fun loop() = timeline.loop() ?: timeline.nearLoop(thumbs)

    override fun doFrame(frameTimeNanos: Long) {
        val now = frameTimeNanos / 1_000_000
        if (startedAt == 0L) { startedAt = now; readerSince = now }
        // 控件挪了位置多半是列表滚动，里面可能已经换成另一张图
        if (done || !alive() || now - startedAt >= MAX_MS || !view.isAttachedToWindow || !view.isShown || moved()) { done = true; return }
        Choreographer.getInstance().postFrameCallback(this)
        if (now < nextAt) return
        // 已经录到变化后又读不出来：多半换了图，留着录好的部分
        if (failures >= MAX_FAILURES && changes > 1) { done = true; return }
        if (failures >= MAX_FAILURES || changes <= 1 && now - readerSince >= STILL_MS) nextReader(now)
        val begin = System.nanoTime()
        if (grab(now)) failures = 0 else failures++
        // 取一次画面太久就降低频率，不拖慢来源应用
        nextAt = now + maxOf((System.nanoTime() - begin) / 1_000_000 * 3, gap)
    }

    private fun nextReader(now: Long) {
        // 每种读法都看过两遍还是没变，就是没在播
        if (++switches >= readers.size * 2) { done = true; return }
        reader = (reader + 1) % readers.size
        readerSince = now
        failures = 0
        if (readers.size == 1) return
        changes = 0
        shots = null
        source = null
    }

    private fun grab(now: Long): Boolean = try {
        val r = readers[reader]
        val size = r.look()
        if (size == null || source != null && source != size) false else {
            val queue = shots ?: prepare(r, size)
            // 后台还没处理完就跳过这一次
            queue.poll()?.let { shot ->
                r.paint(shot.canvas, shot.bitmap.width, shot.bitmap.height)
                worker.execute { process(shot, now); queue.offer(shot) }
            }
            true
        }
    } catch (_: java.util.concurrent.RejectedExecutionException) {
        done = true
        true
    } catch (e: RuntimeException) {
        // 位图被应用回收，或控件不支持软件绘制
        false
    } catch (_: OutOfMemoryError) {
        done = true
        true
    }

    private fun prepare(r: Reader, size: Pair<Int, Int>): ArrayBlockingQueue<Shot> {
        val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(size.first, size.second))
        val w = (size.first * scale).toInt().coerceAtLeast(1)
        val h = (size.second * scale).toInt().coerceAtLeast(1)
        val queue = ArrayBlockingQueue<Shot>(POOL)
        repeat(POOL) { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).let { b -> queue += Shot(b, Canvas(b)) } }
        // 排在上一种读法剩下的画面之后执行
        worker.execute {
            recorded = r
            changes = 0
            width = w; height = h
            pixels = IntArray(w * h)
            timeline = FrameTimeline()
            known.clear(); frames.clear(); thumbs.clear(); bytes = 0; gap = 0
        }
        source = size
        shots = queue
        return queue
    }

    private fun process(shot: Shot, at: Long) {
        shot.bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        var hash = -3750763034362895579L
        for (p in pixels) hash = (hash xor (if (p ushr 24 == 0) 0 else p).toLong()) * 1099511628211L
        val id = known.getOrPut(hash) {
            if (frames.size >= MAX_FRAMES || bytes >= MAX_BYTES) { done = true; return }
            frames += GifEncoder.frame(width, height, pixels).also { bytes += it.size }
            thumbs += FrameThumb.of(width, height) { x, y -> pixels[y * width + x] }
            frames.lastIndex
        }
        timeline.add(id, at)
        changes = timeline.size
        if (changes == DENSE && timeline.durationMs < DENSE * 18) gap = GAP_MS
    }

    private fun assemble(): MediaSourceFinder.Found.Raw? {
        val cut = loop() ?: if (recorded?.loop == false) timeline.all() else null
        val outcome = cut?.let { "${it.ids.size} 帧 ${it.delaysMs.sum()}ms${if (it.closed) "" else " 未满一圈"}" } ?: "没录到会动的内容"
        Log.i(TAG, "录制动图：${recorded?.how} ${width}x$height 录了 ${timeline.durationMs}ms，画面 ${frames.size} 张，$outcome")
        if (cut == null) return null
        val out = ByteArrayOutputStream(bytes + 1024)
        GifEncoder.write(width, height, cut.ids.map(frames::get), cut.delaysMs, out)
        return MediaSourceFinder.bytesToRaw(out.toByteArray(), "录制")
    }

    /** 从最接近原图的读法开始排。 */
    private fun readers(): List<Reader> = buildList {
        add(object : Reader("位图", false) {
            private var bitmap: Bitmap? = null
            private var hardware: Bitmap? = null
            override fun look(): Pair<Int, Int>? {
                val b = shownBitmap(view) ?: return null
                // 硬件位图不能画到软件画布；它的内容不会变，换了对象才需要重新读
                if (b.config != Bitmap.Config.HARDWARE) bitmap = b
                else if (b !== hardware) { hardware = b; bitmap = b.copy(Bitmap.Config.ARGB_8888, false) }
                return bitmap?.let { it.width to it.height }
            }
            override fun paint(canvas: Canvas, width: Int, height: Int) =
                canvas.drawBitmap(bitmap!!, null, Rect(0, 0, width, height), REPLACE)
        })
        for (d in DrawableBitmapFinder.animatedNodes(view)) add(object : Reader("图层 ${d.javaClass.simpleName}", false) {
            override fun look() = if (d.intrinsicWidth > 0 && d.intrinsicHeight > 0 && !d.bounds.isEmpty) d.intrinsicWidth to d.intrinsicHeight else null
            override fun paint(canvas: Canvas, width: Int, height: Int) = paintDrawable(d, canvas, width, height)
        })
        if (coversPage(view)) return@buildList
        add(object : Reader("整个控件", true) {
            override fun look() = view.width to view.height
            override fun paint(canvas: Canvas, width: Int, height: Int) = paintView(view, canvas, width, height)
        })
    }

    private fun position() = IntArray(2).also(view::getLocationOnScreen)
    private fun moved() = position().let { abs(it[0] - origin[0]) > MAX_SHIFT || abs(it[1] - origin[1]) > MAX_SHIFT }

    companion object {
        private const val TAG = StockFetcher.TAG

        /** 最多录这么久；更长的动图只存前面一段。 */
        const val MAX_MS = 8000L

        /** 至少录这么久才下结论，免得把开头的小重复当成一圈。 */
        private const val MIN_MS = 2000L

        /** 画面这么久没变就换一种读法：读到的可能是占位图。 */
        private const val STILL_MS = 1200L
        private const val MAX_FAILURES = 5
        private const val POLL_MS = 200L

        /** 前这么多段平均不到 18 毫秒就算每次刷新都在变；GIF 最快 20 毫秒一帧。 */
        private const val DENSE = 24
        private const val GAP_MS = 28L
        private const val POOL = 6
        private const val MAX_SIDE = 640
        private const val MAX_FRAMES = 400
        private const val MAX_BYTES = 16 shl 20
        private const val MAX_SHIFT = 8

        private val REPLACE = Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC) }

        /** 先看实际画出来的位图，再看 Drawable 树：有的控件还留着占位图，树里最大的那张不一定是正在显示的。 */
        fun shownBitmap(view: View): Bitmap? =
            PortalBitmapCapture.capture(view, view.width / 2f, view.height / 2f)?.bitmap ?: DrawableBitmapFinder.largest(view)

        /** 把 [d] 的当前画面铺满画布。 */
        fun paintDrawable(d: Drawable, canvas: Canvas, width: Int, height: Int) {
            val b = d.bounds
            clean(canvas) {
                scale(width.toFloat() / b.width(), height.toFloat() / b.height())
                translate(-b.left.toFloat(), -b.top.toFloat())
                d.draw(this)
            }
        }

        /** 把整个控件铺满画布，矢量动画和自己画帧的控件只能这样读。 */
        fun paintView(view: View, canvas: Canvas, width: Int, height: Int) = clean(canvas) {
            scale(width.toFloat() / view.width, height.toFloat() / view.height)
            translate(-view.scrollX.toFloat(), -view.scrollY.toFloat())
            view.draw(this)
        }

        /** 占了大半个窗口的多半是整页内容，不是一张图。 */
        fun coversPage(view: View): Boolean {
            val root = view.rootView
            return view.width <= 0 || view.height <= 0 || view.width.toLong() * view.height * 10 > root.width.toLong() * root.height * 6
        }

        private inline fun clean(canvas: Canvas, draw: Canvas.() -> Unit) {
            canvas.drawColor(0, PorterDuff.Mode.CLEAR)
            val saved = canvas.save()
            try { canvas.draw() } finally { canvas.restoreToCount(saved) }
        }
    }
}
