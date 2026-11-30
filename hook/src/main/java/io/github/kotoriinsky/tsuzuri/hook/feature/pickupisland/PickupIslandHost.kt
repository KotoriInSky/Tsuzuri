package io.github.kotoriinsky.tsuzuri.hook.feature.pickupisland

import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.PickupIsland
import io.github.kotoriinsky.tsuzuri.core.ScopeTarget
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import io.github.kotoriinsky.tsuzuri.hook.feature.globalrecognition.GlobalRecognitionTrigger
import io.github.kotoriinsky.tsuzuri.hook.feature.portal.OnnxOcrClient
import io.github.kotoriinsky.tsuzuri.hook.feature.portal.PortalOcrSelect

/**
 * 取码上岛的传送门一半：截整屏（手动）或取 Task 快照（自动，[PickupIsland.EXTRA_TASK]）→ 端侧 OCR →
 * [PickupIsland.extract] → 把结果广播回 SystemUI。
 *
 * 与全局识别共用同一个入口 `ContentCatcherReceiver.onReceive`（清单里 exported，显式广播能把进程拉起来），
 * 只截 [PickupIsland.ACTION_CAPTURE] 且发送方是 SystemUI 的那条，其余原样放行 ——
 * 全局识别在同一个方法上的拦截互不影响。
 *
 * 不开窗、不留图：截图只在识别线程里用完即回收。
 */
internal object PickupIslandHost : Feature(Catalog.require(Catalog.PICKUP_ISLAND)) {

    private const val TAG = "FP-PickupIsland"
    private const val CAPTURE_CLS = "com.miui.contentextension.utils.DisplayCaptureUtils"
    private const val OCR_CLS = "com.miui.contentextension.utils.ContentExtentionOcrUtils"

    override val installId: String get() = "pickup_island:portal"

    override fun supportsProcess(processName: String, isSystemServer: Boolean) =
        !isSystemServer && processName == ScopeTarget.CONTENT_EXTENSION.packageName

    private var hookCtx: HookContext? = null
    private var classLoader: ClassLoader? = null
    private var capture: java.lang.reflect.Method? = null
    private var thread: HandlerThread? = null
    private var worker: Handler? = null

    override fun install(ctx: HookContext): InstallReport {
        capture = runCatching {
            Class.forName(CAPTURE_CLS, false, ctx.classLoader).getMethod("getFullScreenshot", Context::class.java)
        }.getOrNull() ?: return InstallReport(0, listOf("$CAPTURE_CLS.getFullScreenshot(Context)"))
        val onReceive = runCatching {
            Class.forName(GlobalRecognitionTrigger.RECEIVER_CLS, false, ctx.classLoader)
                .getDeclaredMethod("onReceive", Context::class.java, Intent::class.java)
        }.getOrNull() ?: return InstallReport(0, listOf("${GlobalRecognitionTrigger.RECEIVER_CLS}.onReceive"))

        hookCtx = ctx
        classLoader = ctx.classLoader
        val t = HandlerThread("fp-pickup-island").apply { start() }
        thread = t
        worker = Handler(t.looper)

        track(
            ctx.module.hook(onReceive).intercept { chain ->
                val intent = chain.args[1] as? Intent
                if (intent?.action != PickupIsland.ACTION_CAPTURE) return@intercept chain.proceed()
                try {
                    val receiver = chain.thisObject as BroadcastReceiver
                    val context = chain.args[0] as Context
                    val sender = if (Build.VERSION.SDK_INT >= 34) receiver.sentFromUid else -1
                    val sysui = runCatching { context.packageManager.getPackageUid(ScopeTarget.SYSTEM_UI.packageName, 0) }.getOrDefault(-2)
                    when {
                        sender != sysui -> ctx.log(Log.WARN, "[$TAG] 拒绝来源 uid=$sender")
                        !HookRegistry.prefs().isEnabled(key) -> Unit
                        // 预热：进程已经起来了，hook 也已挂好，什么都不用做
                        intent.getBooleanExtra(PickupIsland.EXTRA_WARM, false) -> Unit
                        else -> start(
                            context.applicationContext ?: context,
                            intent.getIntExtra(PickupIsland.EXTRA_REQUEST, 0),
                            intent.getIntExtra(PickupIsland.EXTRA_TASK, -1),
                            intent.extras?.getBinder(TaskSnapshots.EXTRA_SNAPSHOTS),
                        )
                    }
                } catch (t: Throwable) {
                    ctx.log(Log.WARN, "[$TAG] 处理截屏请求失败", t)
                }
                null
            },
        )
        ctx.log(Log.INFO, "[$TAG] 传送门侧已挂上 hooked=$installedHooks")
        return InstallReport(hooked = installedHooks, notes = listOf("rules=${io.github.kotoriinsky.tsuzuri.core.PickupRules.summary}"))
    }

    /** [taskId] ≥ 0 = 自动识别：用这个 Task 的系统快照；否则截整屏（手动）。 */
    private fun start(context: Context, request: Int, taskId: Int, snapshots: android.os.IBinder?) {
        val w = worker ?: return
        w.post {
            val t0 = SystemClock.uptimeMillis()
            var shot: Bitmap? = null
            val fromSnapshot = taskId >= 0
            val result = try {
                shot = if (fromSnapshot) {
                    TaskSnapshots.bitmap(taskId, snapshots) { msg, t -> hookCtx?.log(Log.WARN, "[$TAG] $msg", t) }
                } else {
                    (capture?.invoke(null, context) as? Bitmap)?.let { raw ->
                        if (raw.config == Bitmap.Config.HARDWARE) raw.copy(Bitmap.Config.ARGB_8888, false).also { raw.recycle() } else raw
                    }
                }
                val bmp = shot
                if (bmp == null) {
                    hookCtx?.log(Log.WARN, "[$TAG] ${if (fromSnapshot) "取快照失败 task=$taskId" else "截屏失败"}")
                    null
                } else {
                    val glyphs = recognize(context, bmp)
                    val lines = toLines(glyphs.orEmpty())
                    // 快照不含状态栏和岛，不用跳过顶部
                    val inset = if (fromSnapshot) 0f else statusBarHeight(context) * 1.6f
                    val r = PickupIsland.extract(lines, topInset = inset)
                    hookCtx?.log(
                        Log.INFO,
                        "[$TAG] ${if (fromSnapshot) "快照 task=$taskId via=${TaskSnapshots.route}" else "整屏"} ${bmp.width}x${bmp.height}：" +
                            "${lines.size} 行，结果=${r?.let { "${it.kind.id}/${it.status.id}" } ?: "无"}，" +
                            "${SystemClock.uptimeMillis() - t0}ms",
                    )
                    r
                }
            } catch (t: Throwable) {
                // 裸线程里逃出去的异常会带走宿主进程
                hookCtx?.log(Log.WARN, "[$TAG] 识别失败", t)
                null
            } finally {
                shot?.recycle()
            }
            reply(context, request, result)
        }
    }

    /** 逐字结果按行号聚成行：文字按 x 排好拼起来，框取并集。 */
    private fun toLines(glyphs: List<PortalOcrSelect.Glyph>): List<PickupIsland.Line> =
        glyphs.groupBy { it.line }.values.mapNotNull { gs ->
            val sorted = gs.sortedBy { it.box.left }
            val text = sorted.joinToString("") { it.text }.trim()
            if (text.isEmpty()) return@mapNotNull null
            PickupIsland.Line(
                text,
                sorted.minOf { it.box.left },
                sorted.minOf { it.box.top },
                sorted.maxOf { it.box.right },
                sorted.maxOf { it.box.bottom },
            )
        }

    private fun recognize(context: Context, bitmap: Bitmap): List<PortalOcrSelect.Glyph>? {
        // 优先用户启用的 PP-OCRv6；未开启或模型未就绪时回落系统太乙 OCR
        OnnxOcrClient.recognize(context, bitmap)?.let { return it }
        val cl = classLoader ?: return null
        val ocr = runCatching {
            val companion = Class.forName(OCR_CLS, false, cl).getField("Companion").get(null)
            companion.javaClass.getMethod("getINSTANCE").invoke(companion)
        }.getOrNull() ?: return null
        return PortalOcrSelect.recognize(ocr, bitmap)
    }

    private fun reply(context: Context, request: Int, result: PickupIsland.Result?) {
        try {
            val intent = Intent(PickupIsland.ACTION_RESULT)
                .setPackage(ScopeTarget.SYSTEM_UI.packageName)
                .putExtra(PickupIsland.EXTRA_REQUEST, request)
            if (result != null) {
                intent.putExtra(PickupIsland.EXTRA_CODE, result.code)
                    .putExtra(PickupIsland.EXTRA_KIND, result.kind.id)
                    .putExtra(PickupIsland.EXTRA_STATUS, result.status.id)
                    .putExtra(PickupIsland.EXTRA_GLYPH, result.glyph.id)
                    .putExtra(PickupIsland.EXTRA_PLACE, result.place)
            }
            val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
            context.sendBroadcast(intent, null, options)
        } catch (t: Throwable) {
            hookCtx?.log(Log.WARN, "[$TAG] 回传结果失败", t)
        }
    }

    private fun statusBarHeight(context: Context): Int {
        val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id != 0) context.resources.getDimensionPixelSize(id) else 0
    }

    override fun uninstall() {
        thread?.quitSafely()
        thread = null
        worker = null
        hookCtx = null
        classLoader = null
        capture = null
        super.uninstall()
    }
}
