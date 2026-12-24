package io.github.kotoriinsky.tsuzuri.capture.engine

/**
 * 全局识别向来源应用要「某块屏幕区域里那张图的源位图」的通道约定。
 *
 * 发送方：传送门进程（`com.miui.contentextension`，全局识别窗口所在）。
 * 接收方：来源应用进程里的影子抓取器（`:capture` 的 `SourceImageServer`）。
 *
 * 请求是指定包名的广播，要求发送方持有 [SENDER_PERMISSION]（系统签名权限，第三方应用拿不到），
 * extras 里带屏幕矩形与一个回调 Binder。应答经回调 Binder 单向发回：成功时附一个管道读端，
 * 接收方往写端写 PNG；失败时附原因。两端都只读，不改来源应用的任何对象。
 */
object SourceImageContract {
    const val ACTION = "io.github.kotoriinsky.tsuzuri.action.SOURCE_IMAGE"

    /** 传送门持有、第三方应用拿不到的签名权限，用作广播的发送方门槛。 */
    const val SENDER_PERMISSION = "android.permission.INTERNAL_SYSTEM_WINDOW"

    /** IntArray(4)：left, top, right, bottom，屏幕坐标。 */
    const val EXTRA_RECT = "rect"

    /** Bundle.getBinder：应答用的回调。 */
    const val EXTRA_CALLBACK = "callback"

    const val DESCRIPTOR = "io.github.kotoriinsky.tsuzuri.ISourceImageCallback"

    /**
     * 成功：int 宽、int 高、String 来源说明、FileDescriptor 管道读端。
     * 管道里是一个完整的图片文件：控件位图、视频帧编码成 PNG；网页图片是原文件（JPEG / WebP 等），
     * 接收方用 `BitmapFactory.decodeStream` 统一解码。
     */
    const val TX_RESULT = 1

    /** 失败：String 原因。 */
    const val TX_FAIL = 2

    /**
     * 请求种类（int）。缺省为 [MODE_FETCH]：取 [EXTRA_RECT] 那张图的源位图。
     * [MODE_LIST]：列出本进程屏幕上所有「真画着位图」的控件位置（与 Flyme 识屏一样按内容判断，不看类名）。
     */
    const val EXTRA_MODE = "mode"
    const val MODE_FETCH = 0
    const val MODE_LIST = 1

    /**
     * 长按专用：只要 [EXTRA_RECT] 那张图的**动图**，不要位图、视频帧和实况；原文件找不到时是录下来的一圈。
     * 应答只有三种：[TX_MEDIA]（拿到了）、[TX_FAIL]（不是动图，或没拿到）、
     * [TX_WORKING]（确实在动，正在找，之后还会再应答一次）。
     * 屏幕上没有窗口的进程不应答：多进程应用每个进程都会收到广播，后台进程抢答会盖掉真正的结果。
     */
    const val MODE_ANIMATED = 2

    /** [MODE_ANIMATED] 判断「在不在动」最多看这么久，到点还没动静就回 [TX_FAIL]。 */
    const val ANIMATED_WATCH_MS = 700L

    /** 不再需要 [EXTRA_CALLBACK] 对应的那次 [MODE_ANIMATED] 结果；没有应答。 */
    const val MODE_STOP = 3

    /** [MODE_ANIMATED] 找原文件的上限，含下载与翻缓存。 */
    const val ANIMATED_BUDGET_MS = 6000L

    /** [MODE_ANIMATED] 从 [TX_WORKING] 到最终应答的上限：录制最长 8 秒，加上收尾。 */
    const val ANIMATED_TOTAL_MS = 9500L

    /** [MODE_LIST] 的最小边长（int，像素）：比它小的控件不列。 */
    const val EXTRA_MIN_SIDE = "minSide"

    /** 列表应答：int 个数 n，IntArray(4n) 屏幕矩形，String 说明（耗时、是否因超时截断）。 */
    const val TX_LIST = 3

    /**
     * 原文件媒体应答（v2，向后兼容 [TX_RESULT]）：
     * int 宽、int 高、String mime（如 `image/gif`、`image/webp`、`image/jpeg`）、
     * int animated（1 = 动图，0 = 静图）、String 来源说明、FileDescriptor 管道读端。
     * 管道里是未经重压的原始文件字节（GIF / 动态 WebP / AVIF / HEIC / 原画 JPEG・PNG）。
     */
    const val TX_MEDIA = 4

    /**
     * 实况照片（Live Photo）双轨应答（v3）：
     * int 宽、int 高、String imageMime、String 来源说明、
     * FileDescriptor imagePipe（主静图字节）、FileDescriptor videoPipe（伴随短视频 MP4 字节）。
     */
    const val TX_LIVE = 5

    /** [MODE_ANIMATED] 的中间应答，无数据：画面确实在动，正在找原文件，同时录制。 */
    const val TX_WORKING = 6
}
