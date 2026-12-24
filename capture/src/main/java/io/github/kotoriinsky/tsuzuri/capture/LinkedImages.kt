package io.github.kotoriinsky.tsuzuri.capture

import android.os.Handler
import android.os.SystemClock
import android.security.NetworkSecurityPolicy
import android.util.Log
import io.github.kotoriinsky.tsuzuri.capture.engine.AnimatedImageHead
import io.github.kotoriinsky.tsuzuri.capture.engine.FrameThumb
import io.github.kotoriinsky.tsuzuri.capture.engine.ImageUrlUpgrader
import io.github.kotoriinsky.tsuzuri.capture.engine.ImageUrls
import java.net.URI
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 把控件和图片对象里记着的图片网址下载下来，看是不是屏幕上这张动图。
 *
 * 网址里会有别的图：格式或宽高比不对的收到开头就断开，下完的还要与画面对得上才算。
 * 创建后立刻在后台开始下，[await] 可以分几次等。日志只记数量，不记网址。
 */
internal class LinkedImages(
    links: Collection<Link>,
    private val frames: List<AnimatedSource.Frame>,
    private val wanted: List<FrameThumb>,
    private val watchdog: Handler,
    private val deadline: Long,
    private val cancelled: () -> Boolean,
) : AutoCloseable {

    /** [own]：图片或控件自己记着的，不是从列表数据里翻出来的。 */
    class Link(val url: String, val own: Boolean)
    private class Match(val bytes: ByteArray, val head: AnimatedImageHead, val own: Boolean, val error: Float) {
        val area get() = head.width.toLong() * head.height
    }

    @Volatile private var closed = false
    private val matcher = FrameMatcher(wanted, ::stopped)
    private val matches = ArrayList<Match>()
    private val pool = Executors.newFixedThreadPool(PARALLEL) { Thread(it, "FP-LinkedImages").apply { isDaemon = true } }
    private val running = ExecutorCompletionService<Match?>(pool)
    private val total: Int
    private var done = 0

    init {
        val picked = links.sortedBy { ImageUrls.rank(it.url) }.distinctBy { ImageUrlUpgrader.candidates(it.url).first() }.take(MAX_LINKS)
        picked.forEach { link -> running.submit { runCatching { fetch(link) }.getOrNull() } }
        total = picked.size
        pool.shutdown()
    }

    /** 最多等 [ms]。对上一张后再稍等片刻：同一张图常同时记着缩略图和原图，取大的。 */
    fun await(ms: Long): MediaSourceFinder.Found.Raw? {
        if (done == total) return null
        val t0 = SystemClock.uptimeMillis()
        var until = minOf(t0 + ms, deadline)
        while (done < total && !cancelled()) {
            val finished = running.poll(until - SystemClock.uptimeMillis(), TimeUnit.MILLISECONDS) ?: break
            done++
            val match = finished.get() ?: continue
            matches += match
            if (match.error in 0f..FrameMatcher.SURE) until = minOf(until, SystemClock.uptimeMillis() + GRACE_MS)
        }
        val match = if (wanted.isEmpty()) matches.singleOrNull()
        else matches.filter { it.error <= FrameMatcher.SURE }.maxByOrNull { it.area } ?: matches.minByOrNull { it.error }
        Log.i(TAG, "图片网址：$total 个，下完 $done，" +
            (match?.let { "对上了 ${it.head.width}x${it.head.height}" + if (it.error >= 0) "，误差 ${"%.3f".format(it.error)}" else "" } ?: "没对上") +
            "，${SystemClock.uptimeMillis() - t0}ms")
        return match?.let { MediaSourceFinder.bytesToRaw(it.bytes, if (it.own) "图片记着的网址" else "列表数据里的网址") }
    }

    override fun close() {
        closed = true
        pool.shutdownNow()
    }

    private fun stopped() = closed || cancelled() || SystemClock.uptimeMillis() >= deadline

    /** 后台线程。没转过码的原图在前，取不到再用原来的网址。 */
    private fun fetch(link: Link): Match? = ImageUrlUpgrader.candidates(link.url).firstNotNullOfOrNull { url ->
        if (stopped()) return null
        val bytes = WebImages.download(reachable(url), null, null, deadline, watchdog, cookies = false) { start -> !stopped() && fits(start, link) != null }
        bytes?.let { b -> fits(b, link)?.let { head -> compare(b, head, link) } }
    }

    private fun fits(start: ByteArray, link: Link): AnimatedImageHead? = AnimatedImageHead.parse(start)?.takeIf { head ->
        // 画面是纯色时没法比，只收图片自己记着、尺寸又完全相同的
        if (wanted.isEmpty()) link.own && frames.any { it.width == head.width && it.height == head.height }
        else frames.any { head.sameShape(it.width, it.height) }
    }

    private fun compare(bytes: ByteArray, head: AnimatedImageHead, link: Link): Match? {
        if (wanted.isEmpty()) return Match(bytes, head, link.own, -1f)
        val error = matcher.error(bytes, head.webp)
        return if (error <= FrameMatcher.CLOSE) Match(bytes, head, link.own, error) else null
    }

    /** 应用不许走明文时，它自己也是换成 https 取的。 */
    private fun reachable(url: String): String {
        if (!url.startsWith("http://")) return url
        val host = runCatching { URI(url).host }.getOrNull() ?: return url
        return if (NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(host)) url else "https://" + url.substring(7)
    }

    private companion object {
        const val TAG = StockFetcher.TAG
        const val MAX_LINKS = 12
        const val PARALLEL = 3
        const val GRACE_MS = 400L
    }
}
