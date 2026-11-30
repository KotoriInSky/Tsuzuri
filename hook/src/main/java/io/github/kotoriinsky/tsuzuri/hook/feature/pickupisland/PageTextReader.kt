package io.github.kotoriinsky.tsuzuri.hook.feature.pickupisland

import android.app.assist.AssistContent
import android.app.assist.AssistStructure
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.view.View
import io.github.kotoriinsky.tsuzuri.core.PickupIsland
import io.github.kotoriinsky.tsuzuri.core.PickupReturn

/**
 * 前台页面文字通道（docs/105）：不截图、不 OCR，直接向 App 要它自己的页面结构。
 *
 * `IActivityTaskManager.requestAssistDataForTask(receiver, taskId, …, fetchStructure = true)`：
 * 只查 `GET_TOP_ACTIVITY_INFO`（SystemUI 有，appop `ASSIST_STRUCTURE` = allow），App 侧返回
 * `AssistStructure`。2026-11-30 root 探针实测：原生 App 5–11ms，微信小程序（XWeb）130–300ms，
 * 都比快照 OCR（约 2s）快一个数量级。
 *
 * 局限（都在 docs/105 里有证据）：
 *  - 只在页面**在前台**时有用：后台 App 会被冻结，请求 2s 超时；
 *  - 瑞幸 App 是自绘引擎，结构里没有文字 → 返回空，调用方照旧走快照 OCR；
 *  - 小程序会把整个页面栈（首页、列表、详情…）都交出来，**当前页是深度优先的最后一个 WebView**，只看它。
 *
 * 读到的页面内容只在内存里转成 [PickupIsland.Line]，不落盘、不进日志。
 * 顺带带回「回源线索」[Hints]：当前 WebView 的域名、`AssistContent` 的链接和 Intent 里的字符串参数名，
 * 用来认出支付宝小程序的 appId（docs/103 §11）。只记域名和参数名，不记页面内容。
 */
internal object PageTextReader {

    /** App 没回（冻结、卡住）就放弃；前台正常情况下最慢约 0.3s。 */
    private const val TIMEOUT_MS = 1_500L
    private const val RECEIVER = "android.app.IAssistDataReceiver"
    private const val TX_ASSIST_DATA = IBinder.FIRST_CALL_TRANSACTION

    class Page(
        val lines: List<PickupIsland.Line>,
        val nodes: Int,
        val webViews: Int,
        val elapsedMs: Long,
        val hints: Hints,
    )

    /**
     * 回源线索。[alipayAppId] 认得出就能用 Scheme 回到支付宝小程序；[wechatAppId] 只用于诊断（拉起要备案）。
     * [summary] 进日志：域名、链接主机、Intent 参数名，不含任何参数值。
     */
    class Hints(val alipayAppId: String?, val wechatAppId: String?, val summary: String)

    private var thread: HandlerThread? = null
    private var worker: Handler? = null

    private fun worker(): Handler = worker ?: HandlerThread("fp-pickup-page").let { t ->
        t.start()
        thread = t
        Handler(t.looper).also { worker = it }
    }

    fun stop() {
        worker?.removeCallbacksAndMessages(null)
        thread?.quitSafely()
        thread = null
        worker = null
    }

    /**
     * 读一次 [taskId] 的页面。[done] 在工作线程回调：拿不到（超时 / 没权限 / 没文字）给 null，
     * [warn] 只用来报接口层面的异常。
     */
    fun read(taskId: Int, warn: (String, Throwable?) -> Unit, done: (Page?) -> Unit) {
        val w = worker()
        val t0 = SystemClock.uptimeMillis()
        var finished = false
        val finish: (Page?) -> Unit = { p ->
            w.post {
                if (!finished) {
                    finished = true
                    done(p)
                }
            }
        }
        val receiver = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != TX_ASSIST_DATA) return code == TX_ASSIST_DATA + 1 || super.onTransact(code, data, reply, flags)
                data.enforceInterface(RECEIVER)
                val bundle = if (data.readInt() != 0) Bundle.CREATOR.createFromParcel(data) else null
                // 解析会向 App 分段要数据（Binder 往返），放工作线程
                w.post {
                    if (finished) return@post
                    val page = runCatching { parse(bundle, t0) }
                        .onFailure { warn("页面结构解析失败 task=$taskId", it) }
                        .getOrNull()
                    finish(page)
                }
                return true
            }
        }
        try {
            val stub = Class.forName("$RECEIVER\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, receiver)
            val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
            val m = atm.javaClass.methods.first { it.name == "requestAssistDataForTask" }
            val ok = when (m.parameterTypes.size) {
                5 -> m.invoke(atm, stub, taskId, "com.android.systemui", null, true)
                else -> m.invoke(atm, stub, taskId, "com.android.systemui", true)
            } as? Boolean ?: true
            if (!ok) {
                finish(null)
                return
            }
        } catch (t: Throwable) {
            warn("requestAssistDataForTask 调用失败 task=$taskId", t)
            finish(null)
            return
        }
        w.postDelayed({ finish(null) }, TIMEOUT_MS)
    }

    private fun parse(bundle: Bundle?, t0: Long): Page? {
        bundle ?: return null
        bundle.classLoader = AssistStructure::class.java.classLoader
        @Suppress("DEPRECATION")
        val structure = bundle.getParcelable<AssistStructure>("structure") ?: return null
        // 先找 WebView：小程序把整个页面栈都交出来，只看最后一个（当前页）
        val webViews = ArrayList<Pair<AssistStructure.ViewNode, Pos>>()
        var nodes = 0
        for (i in 0 until structure.windowNodeCount) {
            val win = structure.getWindowNodeAt(i)
            val root = win.rootViewNode ?: continue
            walk(root, Pos(win.left.toFloat(), win.top.toFloat())) { node, pos ->
                nodes++
                if (node.className?.contains("WebView", ignoreCase = true) == true) webViews += node to pos
            }
        }
        val lines = ArrayList<PickupIsland.Line>()
        var domain: String? = null
        if (webViews.isNotEmpty()) {
            val (root, pos) = webViews.last()
            collect(root, pos, lines)
            domain = webDomainOf(root)
        } else {
            for (i in 0 until structure.windowNodeCount) {
                val win = structure.getWindowNodeAt(i)
                val root = win.rootViewNode ?: continue
                collect(root, Pos(win.left.toFloat(), win.top.toFloat()), lines)
            }
        }
        if (lines.isEmpty()) return null
        return Page(lines, nodes, webViews.size, SystemClock.uptimeMillis() - t0, hintsOf(bundle, domain))
    }

    /** WebView 子树里第一个带域名的节点（Chromium 把域名放在虚拟结构的根上，不一定是 WebView 节点本身）。 */
    private fun webDomainOf(node: AssistStructure.ViewNode): String? {
        node.webDomain?.takeIf { it.isNotBlank() }?.let { return it }
        for (i in 0 until node.childCount) webDomainOf(node.getChildAt(i))?.let { return it }
        return null
    }

    /**
     * App 交来的 `AssistContent`：系统给的默认 Intent 已经去掉了自定义类型的参数（`removeUnsafeExtras`），
     * 剩下的字符串参数里可能有小程序 appId。解析失败就当没有。
     */
    private fun hintsOf(bundle: Bundle, domain: String?): Hints {
        var alipay = PickupReturn.alipayAppId(domain)
        var wechat = PickupReturn.wechatAppId(domain)
        val keys = ArrayList<String>()
        var uriHost: String? = null
        runCatching {
            bundle.classLoader = AssistContent::class.java.classLoader
            @Suppress("DEPRECATION")
            val content = bundle.getParcelable<AssistContent>("content") ?: return@runCatching
            content.webUri?.let { uri ->
                uriHost = uri.host
                alipay = alipay ?: PickupReturn.alipayAppId(uri.host)
                wechat = wechat ?: PickupReturn.wechatAppId(uri.toString())
            }
            val extras = content.intent?.extras ?: return@runCatching
            for (k in extras.keySet()) {
                keys += k
                @Suppress("DEPRECATION")
                val v = extras.get(k) as? String ?: continue
                alipay = alipay ?: PickupReturn.alipayAppId(v).takeIf { k.contains("appid", ignoreCase = true) }
                wechat = wechat ?: PickupReturn.wechatAppId(v)
            }
        }
        val summary = "domain=${domain ?: "-"} uri=${uriHost ?: "-"} extras=${keys.sorted().take(12)}" +
            " alipay=${alipay ?: "-"} wechat=${wechat ?: "-"}"
        return Hints(alipay, wechat, summary)
    }

    /** 节点左上角在屏幕上的位置（父节点位置 + 自己的偏移 − 父节点滚动）。 */
    private class Pos(val x: Float, val y: Float)

    private fun childPos(parent: AssistStructure.ViewNode, parentPos: Pos, child: AssistStructure.ViewNode) =
        Pos(parentPos.x - parent.scrollX + child.left, parentPos.y - parent.scrollY + child.top)

    private fun walk(node: AssistStructure.ViewNode, pos: Pos, visit: (AssistStructure.ViewNode, Pos) -> Unit) {
        visit(node, pos)
        for (i in 0 until node.childCount) {
            val c = node.getChildAt(i)
            walk(c, childPos(node, pos, c), visit)
        }
    }

    /** 可见节点的文字（没有文字时用无障碍描述，瑞幸会在描述里写「订单状态：已完成」）。 */
    private fun collect(node: AssistStructure.ViewNode, pos: Pos, out: MutableList<PickupIsland.Line>) {
        if (node.visibility != View.VISIBLE) return
        val text = node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        if (text != null && node.width > 0 && node.height > 0) {
            out += PickupIsland.Line(
                text.replace('\n', ' '),
                pos.x,
                pos.y,
                pos.x + node.width,
                pos.y + node.height,
            )
        }
        for (i in 0 until node.childCount) {
            val c = node.getChildAt(i)
            collect(c, childPos(node, pos, c), out)
        }
    }
}
