package io.github.kotoriinsky.tsuzuri.capture

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PointF
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.webkit.WebView
import io.github.kotoriinsky.tsuzuri.capture.engine.BitmapContentCheck
import io.github.kotoriinsky.tsuzuri.capture.engine.ImageUrlUpgrader
import java.util.concurrent.CompletableFuture

/**
 * 长按网页里的图片。
 *
 * 原厂认不出网页里按的是哪张图时，只给整页截图，范围也是整页：卡片里是截图，动图也无从找起。
 * 这里问页面触点上是哪张图，把截图和范围换成它，并先把原文件下起来。
 *
 * 原厂拿到截图后等 500 毫秒才交出去，改动都要赶在这之前；赶不上或没认出来就维持原厂结果。
 */
internal object WebPress {
    private const val TAG = StockFetcher.TAG

    /** 原厂 500 毫秒后在别的线程读这份结果，留出余量，到点就不再改。 */
    private const val CHANGE_MS = 420L

    private const val KEEP_MS = 5000L
    private const val DOWNLOAD_MS = 6000L

    /** 解出来最多这么多像素；长图照样保留足够的宽度。 */
    private const val MAX_PIXELS = 8_000_000L

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val io by lazy { Handler(HandlerThread("FP-WebPress-io").apply { start() }.looper) }

    /** 按住的那张图。[animated] 收到文件开头就有结果，[file] 要等下完；不是动图时可能是 null。 */
    class Image(val rect: Rect, val at: Long) {
        val animated = CompletableFuture<Boolean>()
        val file = CompletableFuture<MediaSourceFinder.Found.Raw?>()
    }

    private var last: Image? = null

    /** 主线程调用：[page] 是原厂给 [web] 的整页结果，稍后就地修改。 */
    @JvmStatic
    fun pressed(web: View, page: Bundle) {
        try {
            last = null
            AnimatedSource.forget()
            if (!WebImages.isSupportedWebView(web)) return
            val t0 = SystemClock.uptimeMillis()
            // 触点要等原厂拿到这份结果之后才放进来
            main.post {
                @Suppress("DEPRECATION")
                val point = page.getParcelableArray("touch_points")?.firstOrNull() as? PointF ?: return@post
                WebImages.press(web, point.x, point.y) { item ->
                    main.post { runCatching { found(web, page, item, t0) }.onFailure { Log.w(TAG, "网页长按失败，保留原厂结果", it) } }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "网页长按失败，保留原厂结果", t)
        }
    }

    /** 主线程调用：刚按住的网页图片正是 [target] 时返回它。 */
    fun at(target: Rect): Image? = last?.takeIf { SystemClock.uptimeMillis() - it.at <= KEEP_MS && SourceImageServer.iou(it.rect, target) >= 0.5f }

    private fun found(web: View, page: Bundle, hit: WebImages.Item?, t0: Long) {
        val cost = SystemClock.uptimeMillis() - t0
        if (hit == null || cost > CHANGE_MS) {
            Log.i(TAG, "网页长按：" + (if (hit == null) "按下的位置没有图" else "问得太慢") + "，保留整页（${cost}ms）")
            return
        }
        val whole = page.getParcelable("viewBitmap", Bitmap::class.java)
        val shown = whole?.let { crop(it, web, hit.rect) } ?: return
        page.putParcelable("viewBitmap", shown)
        page.putParcelable("view_rect", Rect(hit.rect))
        val image = Image(Rect(hit.rect), SystemClock.uptimeMillis()).also { last = it }
        Log.i(TAG, "网页长按：换成按住的那张 ${hit.rect.width()}x${hit.rect.height()}（${cost}ms）")
        fetch(web, hit.src, image, t0) { raw -> sharpen(page, raw, hit.whole, shown, t0) }
    }

    /** 从整页截图里裁出来。画面是空的（网页内容没画进去）就缩小一半：传送门见它太小，会改用屏幕截图。 */
    private fun crop(whole: Bitmap, web: View, rect: Rect): Bitmap? {
        val origin = IntArray(2).also { web.getLocationOnScreen(it) }
        val scale = whole.width.toFloat() / web.width
        val r = Rect(
            ((rect.left - origin[0]) * scale).toInt(), ((rect.top - origin[1]) * scale).toInt(),
            ((rect.right - origin[0]) * scale).toInt(), ((rect.bottom - origin[1]) * scale).toInt(),
        )
        if (!r.intersect(0, 0, whole.width, whole.height)) return null
        val out = Bitmap.createBitmap(whole, r.left, r.top, r.width(), r.height())
        if (!BitmapContentCheck.isBlankOrSolid(out)) return out
        return Bitmap.createScaledBitmap(out, (out.width / 2).coerceAtLeast(1), (out.height / 2).coerceAtLeast(1), true)
    }

    private fun fetch(web: View, src: String, image: Image, t0: Long, still: (MediaSourceFinder.Found.Raw) -> Unit) {
        fun end(raw: MediaSourceFinder.Found.Raw?) {
            image.animated.complete(raw?.animated == true)
            image.file.complete(raw)
            if (raw?.animated == false) still(raw)
        }
        if (src.startsWith("blob:")) {
            WebImages.fetchBlob(web, src) { bytes -> io.post { end(bytes?.let { MediaSourceFinder.bytesToRaw(it, "网页图片") }) } }
            return
        }
        val ua = WebImages.readUserAgent(web)
        val referer = WebImages.readUrl(web)
        // 三方内核有自己的 Cookie，读系统的只会白白启动系统 WebView
        val cookies = web is WebView
        Thread({
            var stop = false
            val urls = if (src.startsWith("data:")) listOf(src) else ImageUrlUpgrader.candidates(src)
            val raw = runCatching {
                urls.firstNotNullOfOrNull { url ->
                    if (stop) return@firstNotNullOfOrNull null
                    val bytes = WebImages.download(url, ua, referer, t0 + DOWNLOAD_MS, io, cookies) { start ->
                        val moving = MediaSourceFinder.sniffImage(start)?.animated == true
                        if (moving) image.animated.complete(true)
                        // 静图只为换清晰的那张，来不及换就不下了
                        (moving || SystemClock.uptimeMillis() - t0 < CHANGE_MS).also { if (!it) stop = true }
                    }
                    bytes?.let { MediaSourceFinder.bytesToRaw(it, "网页图片") }
                }
            }.getOrNull()
            end(raw)
        }, "FP-WebPress").start()
    }

    /** 静图原文件赶在交出去之前到了，且比截图清晰，就换上。与图在页面上的整个范围 [rect] 比例不同的是拼图或被裁过，画面不是用户看到的那样。 */
    private fun sharpen(page: Bundle, raw: MediaSourceFinder.Found.Raw, rect: Rect, shown: Bitmap, t0: Long) {
        val ratio = raw.width.toFloat() * rect.height() / (raw.height.toFloat() * rect.width())
        var sample = 1
        while (raw.width.toLong() * raw.height / (sample * sample) > MAX_PIXELS) sample *= 2
        if (ratio !in 0.95f..1.05f || raw.width / sample <= shown.width) return
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val full = runCatching { BitmapFactory.decodeByteArray(raw.bytes, 0, raw.bytes.size, options) }.getOrNull() ?: return
        main.post {
            val cost = SystemClock.uptimeMillis() - t0
            if (cost >= CHANGE_MS) { Log.i(TAG, "网页长按：原图到得晚，留用截图（${cost}ms）"); return@post }
            page.putParcelable("viewBitmap", full)
            Log.i(TAG, "网页长按：换成原图 ${full.width}x${full.height}（截图 ${shown.width}x${shown.height}，${cost}ms）")
        }
    }
}
