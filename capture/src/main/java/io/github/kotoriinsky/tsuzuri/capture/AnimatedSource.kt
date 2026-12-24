package io.github.kotoriinsky.tsuzuri.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.inspector.WindowInspector
import io.github.kotoriinsky.tsuzuri.capture.engine.DrawableBitmapFinder
import io.github.kotoriinsky.tsuzuri.capture.engine.FrameThumb
import io.github.kotoriinsky.tsuzuri.capture.engine.PortalBitmapCapture
import io.github.kotoriinsky.tsuzuri.capture.engine.SourceImageContract
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger

/**
 * 长按图片时，在来源应用里找这张图的动图原文件（[SourceImageContract.MODE_ANIMATED]）。
 *
 * 顺序：控件与图片库手里的原字节 → 原图地址下载 → 按画面在应用自己的缓存里找。
 * 后两步要花时间，只有确认画面在动才做；静态图看满 [SourceImageContract.ANIMATED_WATCH_MS] 就回「不是动图」。
 */
internal object AnimatedSource {
    private const val TAG = StockFetcher.TAG

    /** 长按那一刻的画面最多留这么久；再晚来的请求多半已经是另一张图。 */
    private const val REMEMBER_MS = 5000L

    /** 下载原图最多占用的时间，剩下的留给翻缓存。 */
    private const val DOWNLOAD_MS = 2000L

    /** 两次取到的画面差异超过这个比例算在动：同一张位图取两次结果完全相同，差异恰好是 0。 */
    private const val MOVED = 0.0005f

    /** 看画面有没有变的间隔。 */
    private const val WATCH_STEP_MS = 80L

    private val main by lazy { Handler(Looper.getMainLooper()) }

    /** 新请求来了就让旧的停手，别在对方进程里叠着翻缓存。 */
    private val generation = AtomicInteger()

    private class Seen(val view: WeakReference<View>, val frame: Frame, val at: Long)
    private var seen: Seen? = null

    /** 控件此刻画着的那一帧。硬件位图读像素慢，先只留引用，到后台再读。 */
    class Frame(val width: Int, val height: Int, private val source: Int, private val thumb: FrameThumb?, private val hardware: Bitmap?) {
        fun movedTo(other: Frame): Boolean =
            if (thumb != null && other.thumb != null) thumb.errorTo(other.thumb) > MOVED else source != other.source

        /** 后台线程调用。 */
        fun read(): FrameThumb? = thumb ?: runCatching {
            val soft = hardware?.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            thumbOf(soft).also { soft.recycle() }
        }.getOrNull()
    }

    /** 抓取器处理长按时调用：记下是哪个控件、当时是哪一帧。弹出菜单后按坐标可能已经找不到它了。 */
    fun remember(view: View) {
        val work = Runnable {
            val now = runCatching { frameOf(view) }.getOrNull()?.let { Seen(WeakReference(view), it, SystemClock.uptimeMillis()) }
            seen = now
            // 到点就放手，别一直占着来源应用的位图
            if (now != null) main.postDelayed({ if (seen === now) seen = null }, REMEMBER_MS)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) work.run() else main.post(work)
    }

    /** 主线程调用。 */
    fun handle(context: Context, target: Rect, cb: IBinder, io: Handler) {
        val t0 = SystemClock.uptimeMillis()
        val turn = generation.incrementAndGet()
        if (WindowInspector.getGlobalWindowViews().none { it.isAttachedToWindow && it.isShown }) return
        val before = seen?.takeIf { t0 - it.at <= REMEMBER_MS }
        val held = before?.view?.get()?.takeIf { it.isAttachedToWindow && SourceImageServer.iou(rectOf(it), target) >= 0.5f }
        val view = held ?: SourceImageServer.findView(target)
        if (view == null) { SourceImageServer.fail(cb, "没有与 $target 对得上的控件"); return }
        if (VideoFrames.isVideo(view) || WebImages.isSupportedWebView(view)) { SourceImageServer.fail(cb, "不是图片控件"); return }
        val what = view.javaClass.name

        val found = MediaSourceFinder.find(view)
        if (found is MediaSourceFinder.Found.Raw && found.animated) { SourceImageServer.sendMedia(cb, found, what, t0); return }
        val playing = DrawableBitmapFinder.animatedNodes(view)
        MediaSourceFinder.findAnimatedBytes(playing)?.let { SourceImageServer.sendMedia(cb, it, what, t0); return }

        val request = Request(context.applicationContext ?: context, view, cb, io, found as? MediaSourceFinder.Found.RemoteUrl, turn, t0)
        if (playing.isNotEmpty()) request.search(listOfNotNull(request.frame()), "正在播放 ${playing.joinToString { it.javaClass.simpleName }}")
        else request.watch(before?.frame?.takeIf { held != null } ?: request.frame(), 1)
    }

    private class Request(
        private val context: Context, private val view: View, private val cb: IBinder, private val io: Handler,
        private val remote: MediaSourceFinder.Found.RemoteUrl?, private val turn: Int, private val t0: Long,
    ) {
        private val what = view.javaClass.name

        fun frame(): Frame? = runCatching { frameOf(view) }.getOrNull()

        /**
         * 每隔一小会儿取一帧，与第一帧不同就是动图。
         * 不能只比长按时与现在这两帧：两者实测只隔几十毫秒，比多数动图的一帧还短。
         */
        fun watch(first: Frame?, count: Int) {
            if (generation.get() != turn) return
            val now = frame()
            when {
                first != null && now != null && first.movedTo(now) -> search(listOf(now, first), "第 $count 次取帧有变化")
                SystemClock.uptimeMillis() - t0 >= SourceImageContract.ANIMATED_WATCH_MS || !view.isAttachedToWindow ->
                    SourceImageServer.fail(cb, "不是动图（$what 取帧 $count 次 ${now?.let { "${it.width}x${it.height}" } ?: "取不到画面"} " +
                        "图层=${DrawableBitmapFinder.outline(view)}）")
                else -> main.postDelayed({ watch(first ?: now, count + 1) }, WATCH_STEP_MS)
            }
        }

        fun search(frames: List<Frame>, why: String) {
            Log.i(TAG, "长按动图：$what $why 帧=${frames.firstOrNull()?.let { "${it.width}x${it.height}" }} 原图地址=${remote != null}，开始找原文件")
            working(cb)
            val started = SystemClock.uptimeMillis()
            Thread({
                try {
                    val raw = remote?.let { MediaSourceFinder.downloadRemote(it, started + DOWNLOAD_MS, io) { r -> r.animated } }
                        ?: CacheImageSearch(CacheImageSearch.roots(context), frames, started + SourceImageContract.ANIMATED_BUDGET_MS) {
                            generation.get() != turn
                        }.run()
                    if (raw != null) SourceImageServer.sendMedia(cb, raw, what, t0)
                    else SourceImageServer.fail(cb, "在动，但没找到原文件（${SystemClock.uptimeMillis() - t0}ms）")
                } catch (t: Throwable) {
                    Log.w(TAG, "找动图原文件失败", t)
                    SourceImageServer.fail(cb, "异常：${t.javaClass.simpleName}")
                }
            }, "FP-AnimatedSource").start()
        }
    }

    private fun rectOf(view: View): Rect {
        val r = Rect()
        if (!view.isShown || !view.getGlobalVisibleRect(r)) return Rect()
        val origin = IntArray(2)
        view.rootView.getLocationOnScreen(origin)
        r.offset(origin[0], origin[1])
        return r
    }

    /** 先看实际画出来的位图，再看 Drawable 树：有的控件还留着占位图，树里最大的那张不一定是正在显示的。 */
    private fun frameOf(view: View): Frame? {
        val shown = PortalBitmapCapture.capture(view, view.width / 2f, view.height / 2f)?.bitmap ?: DrawableBitmapFinder.largest(view)
        if (shown != null) {
            val source = System.identityHashCode(shown)
            return if (shown.config == Bitmap.Config.HARDWARE) Frame(shown.width, shown.height, source, null, shown)
            else Frame(shown.width, shown.height, source, thumbOf(shown), null)
        }
        // 系统动图没有位图可取，把当前帧画出来
        return DrawableBitmapFinder.animatedNodes(view).firstNotNullOfOrNull(::render)
    }

    private fun render(d: Drawable): Frame? {
        val w = d.intrinsicWidth
        val h = d.intrinsicHeight
        val b = d.bounds
        if (w <= 0 || h <= 0 || b.isEmpty) return null
        val scale = minOf(1f, 384f / maxOf(w, h))
        val bmp = Bitmap.createBitmap((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        return try {
            Canvas(bmp).apply {
                scale(bmp.width.toFloat() / b.width(), bmp.height.toFloat() / b.height())
                translate(-b.left.toFloat(), -b.top.toFloat())
                d.draw(this)
            }
            Frame(w, h, 0, thumbOf(bmp), null)
        } catch (_: RuntimeException) {
            null
        } finally {
            bmp.recycle()
        }
    }

    /** 逐行读像素：一次读一个点要走一次 JNI，全图读又太占内存。 */
    fun thumbOf(b: Bitmap): FrameThumb {
        val row = IntArray(b.width)
        var loaded = -1
        return FrameThumb.of(b.width, b.height) { x, y ->
            if (y != loaded) { b.getPixels(row, 0, b.width, 0, y, b.width, 1); loaded = y }
            row[x]
        }
    }

    private fun working(cb: IBinder) {
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(SourceImageContract.DESCRIPTOR)
            cb.transact(SourceImageContract.TX_WORKING, data, null, IBinder.FLAG_ONEWAY)
        } catch (t: Throwable) {
            Log.w(TAG, "动图进度回传失败", t)
        } finally {
            data.recycle()
        }
    }
}
