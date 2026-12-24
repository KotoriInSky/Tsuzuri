package io.github.kotoriinsky.tsuzuri.hook.feature.globalrecognition

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import io.github.kotoriinsky.tsuzuri.capture.engine.SourceImageContract
import io.github.kotoriinsky.tsuzuri.core.ReplyBox
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 向前台应用要某块屏幕区域里那张图的源位图（接收端在 `:capture` 的 `SourceImageServer`）。
 *
 * 阻塞调用，只能在后台线程用。拿不到（应用里没有接收端、找不到控件、超时）就返回 null 并说明原因，
 * 调用方退回截图裁图。
 */
internal object SourceImageClient {

    private const val MAX_MEDIA_BYTES = 24 shl 20
    private const val MAX_VIDEO_BYTES = 16 shl 20

    class Result(
        val bitmap: Bitmap?,
        val detail: String,
        /** 未经重压的原文件字节（GIF / 动态 WebP / HEIF・AVIF / 无损原图）；走旧协议或截图时为 null。 */
        val rawBytes: ByteArray? = null,
        val mime: String? = null,
        val animated: Boolean = false,
        /** 实况照片伴随的短视频 MP4 字节（与 [rawBytes] 主静图配对合成 Motion Photo）。 */
        val liveVideoBytes: ByteArray? = null,
    )

    private val main = Handler(Looper.getMainLooper())

    class ListResult(val rects: List<Rect>?, val detail: String)

    /**
     * 让 [pkg] 在它自己的进程里列出屏幕上真画着位图的控件位置。
     * 拿不到（没有接收端、超时）返回 rects=null，调用方退回系统控件树 / 像素算法。
     */
    fun list(context: Context, pkg: String, minSide: Int, timeoutMs: Long): ListResult {
        val t0 = SystemClock.uptimeMillis()
        val latch = CountDownLatch(1)
        var rects: List<Rect>? = null
        var info = ""
        val callback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != SourceImageContract.TX_LIST && code != SourceImageContract.TX_FAIL) {
                    return super.onTransact(code, data, reply, flags)
                }
                try {
                    data.enforceInterface(SourceImageContract.DESCRIPTOR)
                    if (code == SourceImageContract.TX_LIST) {
                        val n = data.readInt()
                        val a = data.createIntArray() ?: IntArray(0)
                        info = data.readString().orEmpty()
                        rects = (0 until minOf(n, a.size / 4)).map { i -> Rect(a[i * 4], a[i * 4 + 1], a[i * 4 + 2], a[i * 4 + 3]) }
                    } else {
                        info = data.readString().orEmpty()
                    }
                } catch (t: Throwable) {
                    info = "应答解析失败：$t"
                } finally {
                    latch.countDown()
                }
                return true
            }
        }
        val intent = Intent(SourceImageContract.ACTION).setPackage(pkg).putExtras(Bundle().apply {
            putBinder(SourceImageContract.EXTRA_CALLBACK, callback)
            putInt(SourceImageContract.EXTRA_MODE, SourceImageContract.MODE_LIST)
            putInt(SourceImageContract.EXTRA_MIN_SIDE, minSide)
        })
        try {
            context.sendBroadcast(intent)
        } catch (t: Throwable) {
            return ListResult(null, "发送请求失败：$t")
        }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            return ListResult(null, "${timeoutMs}ms 内没有应答（$pkg 里可能没有接收端）")
        }
        return ListResult(rects, "$info，全程 ${SystemClock.uptimeMillis() - t0}ms")
    }

    fun fetch(context: Context, pkg: String, rect: Rect, timeoutMs: Long): Result {
        val t0 = SystemClock.uptimeMillis()
        val latch = CountDownLatch(1)
        var pipe: ParcelFileDescriptor? = null
        var videoPipe: ParcelFileDescriptor? = null
        var info = ""
        var failure: String? = null
        var isMedia = false
        var isLive = false
        var mediaMime: String? = null
        var mediaAnimated = false
        val callback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != SourceImageContract.TX_RESULT &&
                    code != SourceImageContract.TX_MEDIA &&
                    code != SourceImageContract.TX_LIVE &&
                    code != SourceImageContract.TX_FAIL
                ) {
                    return super.onTransact(code, data, reply, flags)
                }
                try {
                    data.enforceInterface(SourceImageContract.DESCRIPTOR)
                    when (code) {
                        SourceImageContract.TX_RESULT -> {
                            val w = data.readInt()
                            val h = data.readInt()
                            info = "${w}x$h ${data.readString()}"
                            pipe = data.readFileDescriptor()
                        }
                        SourceImageContract.TX_MEDIA -> {
                            isMedia = true
                            val w = data.readInt()
                            val h = data.readInt()
                            mediaMime = data.readString()
                            mediaAnimated = data.readInt() != 0
                            info = "${w}x$h ${mediaMime.orEmpty()} ${data.readString()}"
                            pipe = data.readFileDescriptor()
                        }
                        SourceImageContract.TX_LIVE -> {
                            isLive = true
                            val w = data.readInt()
                            val h = data.readInt()
                            mediaMime = data.readString()
                            info = "${w}x$h live ${data.readString()}"
                            pipe = data.readFileDescriptor()
                            videoPipe = data.readFileDescriptor()
                        }
                        else -> failure = data.readString()
                    }
                } catch (t: Throwable) {
                    failure = "应答解析失败：$t"
                } finally {
                    latch.countDown()
                }
                return true
            }
        }
        val intent = Intent(SourceImageContract.ACTION).setPackage(pkg).putExtras(Bundle().apply {
            putBinder(SourceImageContract.EXTRA_CALLBACK, callback)
            putIntArray(SourceImageContract.EXTRA_RECT, intArrayOf(rect.left, rect.top, rect.right, rect.bottom))
        })
        try {
            context.sendBroadcast(intent)
        } catch (t: Throwable) {
            return Result(null, "发送请求失败：$t")
        }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            return Result(null, "${timeoutMs}ms 内没有应答（$pkg 里可能没有接收端）")
        }
        failure?.let { return Result(null, it) }
        val fd = pipe ?: return Result(null, "应答里没有数据")
        val vfd = videoPipe
        // 读管道也计入总时限：到点就关掉读端，解码随之结束
        val remaining = (timeoutMs - (SystemClock.uptimeMillis() - t0)).coerceAtLeast(300)
        val guard = Runnable {
            runCatching { fd.close() }
            runCatching { vfd?.close() }
        }
        main.postDelayed(guard, remaining)
        return try {
            when {
                isLive && vfd != null -> {
                    // 双管道并行读取，避免单线程按序读导致另一端写满管道缓冲阻塞
                    val videoFuture = java.util.concurrent.FutureTask { readPipeBytes(vfd, MAX_VIDEO_BYTES) }
                    Thread(videoFuture, "fp-gr-live-read").start()
                    val imgBytes = readPipeBytes(fd, MAX_MEDIA_BYTES)
                    val vidBytes = runCatching { videoFuture.get(remaining + 200, TimeUnit.MILLISECONDS) }.getOrNull()
                    val bmp = decodePreviewBitmap(imgBytes)
                    if (bmp == null) Result(null, "实况主图解码失败（$info）")
                    else Result(
                        bitmap = bmp,
                        detail = "实况照片 $info (图 ${imgBytes.size / 1024}KB + 视频 ${(vidBytes?.size ?: 0) / 1024}KB)，${SystemClock.uptimeMillis() - t0}ms",
                        rawBytes = imgBytes,
                        mime = mediaMime ?: "image/jpeg",
                        animated = false,
                        liveVideoBytes = vidBytes?.takeIf { it.isNotEmpty() },
                    )
                }
                isMedia -> {
                    val bytes = readPipeBytes(fd, MAX_MEDIA_BYTES)
                    val bmp = decodePreviewBitmap(bytes)
                    if (bmp == null) Result(null, "原媒体解码失败（$info）")
                    else Result(
                        bitmap = bmp,
                        detail = "原文件 $info (${bytes.size / 1024}KB)，${SystemClock.uptimeMillis() - t0}ms",
                        rawBytes = bytes,
                        mime = mediaMime,
                        animated = mediaAnimated,
                    )
                }
                else -> {
                    val bmp = ParcelFileDescriptor.AutoCloseInputStream(fd).use { BitmapFactory.decodeStream(it) }
                    if (bmp == null) Result(null, "解码失败（$info）")
                    else Result(bmp, "源位图 $info，${SystemClock.uptimeMillis() - t0}ms")
                }
            }
        } catch (t: Throwable) {
            Result(null, "读取失败（$info）：$t")
        } finally {
            main.removeCallbacks(guard)
            runCatching { vfd?.close() }
        }
    }

    /** 动图；[bytes] 为 null 时 [detail] 是原因。 */
    class Animated(val bytes: ByteArray?, val detail: String)

    /** 应用在这段时间里连「是不是动图」都没答，就当它没有接收端。 */
    private const val ANIMATED_FIRST_MS = SourceImageContract.ANIMATED_WATCH_MS + 600

    /**
     * 长按图片时向 [pkg] 要 [rect] 那张动图（[SourceImageContract.MODE_ANIMATED]）：优先原文件，找不到时是录下来的一圈。
     * 不是动图一秒内返回；确实在动时先回调 [onWorking]，再等它下载、翻缓存或录制。
     * 阻塞调用；线程被中断时抛 [InterruptedException]。
     */
    fun fetchAnimated(context: Context, pkg: String, rect: Rect, onWorking: () -> Unit): Animated {
        class Reply(val pipe: ParcelFileDescriptor?, val detail: String)
        // 不再等了（卡片已关）之后才到的结果要把管道关掉，否则对方会一直卡在写出上
        val replies = ReplyBox<Reply> { runCatching { it.pipe?.close() } }
        val working = Reply(null, "")
        val callback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                try {
                    when (code) {
                        SourceImageContract.TX_WORKING -> {
                            data.enforceInterface(SourceImageContract.DESCRIPTOR)
                            replies.put(working)
                        }
                        SourceImageContract.TX_MEDIA -> {
                            data.enforceInterface(SourceImageContract.DESCRIPTOR)
                            val size = "${data.readInt()}x${data.readInt()}"
                            val mime = data.readString()
                            val animated = data.readInt() != 0
                            val how = data.readString()
                            val pipe = data.readFileDescriptor()
                            if (animated) replies.put(Reply(pipe, "$size $mime $how"))
                            else { pipe?.close(); replies.put(Reply(null, "只有静态原图 $how")) }
                        }
                        SourceImageContract.TX_FAIL -> {
                            data.enforceInterface(SourceImageContract.DESCRIPTOR)
                            replies.put(Reply(null, data.readString().orEmpty()))
                        }
                        // 旧版抓取包不认识这个模式，会当成普通取图回一张位图
                        SourceImageContract.TX_RESULT, SourceImageContract.TX_LIVE -> replies.put(Reply(null, "抓取包版本较旧"))
                        else -> return super.onTransact(code, data, reply, flags)
                    }
                } catch (t: Throwable) {
                    replies.put(Reply(null, "应答解析失败：$t"))
                }
                return true
            }
        }
        fun send(mode: Int) = context.sendBroadcast(Intent(SourceImageContract.ACTION).setPackage(pkg).putExtras(Bundle().apply {
            putBinder(SourceImageContract.EXTRA_CALLBACK, callback)
            putInt(SourceImageContract.EXTRA_MODE, mode)
            putIntArray(SourceImageContract.EXTRA_RECT, intArrayOf(rect.left, rect.top, rect.right, rect.bottom))
        }))
        send(SourceImageContract.MODE_ANIMATED)
        val answer = try {
            var got = replies.poll(ANIMATED_FIRST_MS)
                ?: return Animated(null, "${ANIMATED_FIRST_MS}ms 内没有应答（$pkg 里可能没有接收端）")
            if (got === working) {
                onWorking()
                got = replies.poll(SourceImageContract.ANIMATED_TOTAL_MS)
                    ?: return Animated(null, "应用确认在动，但没有给出结果")
            }
            got
        } catch (e: InterruptedException) {
            // 卡片已关，别让来源应用白录
            runCatching { send(SourceImageContract.MODE_STOP) }
            throw e
        } finally {
            replies.close()
        }
        val pipe = answer.pipe ?: return Animated(null, answer.detail)
        val guard = Runnable { runCatching { pipe.close() } }
        main.postDelayed(guard, 2000)
        return try { Animated(readPipeBytes(pipe, MAX_MEDIA_BYTES), answer.detail) }
        catch (e: Exception) { Animated(null, "读取失败（${answer.detail}）：$e") }
        finally { main.removeCallbacks(guard) }
    }

    private fun readPipeBytes(fd: ParcelFileDescriptor, limit: Int): ByteArray =
        ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(32 shl 10)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > limit) throw IllegalStateException("原文件超过上限 ${limit / (1 shl 20)}MB")
            }
            out.toByteArray()
        }

    /** 把原文件字节解成用于卡片/扫码/编辑的首帧位图；超大图自动降采样防 OOM，原文件字节完整保留在 rawBytes 中。 */
    private fun decodePreviewBitmap(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val maxEdge = maxOf(bounds.outWidth, bounds.outHeight)
        val sample = if (maxEdge > 2048) Integer.highestOneBit(maxEdge / 2048).coerceAtLeast(1) else 1
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}
