package io.github.kotoriinsky.tsuzuri.capture

import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Handler
import android.os.SystemClock
import android.util.Base64
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebView
import io.github.kotoriinsky.tsuzuri.capture.engine.AnimatedImageHead
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * WebView 里的图片：Flyme 识屏有专门的 `WebViewInfoPicker`，我们原来遇到 WebView
 * 只能退回截图像素算法去猜。
 *
 * 在来源应用进程里对它的 WebView 跑一段只读脚本，列出视口里的 `<img>` 和 CSS 背景图：
 * 位置换成屏幕坐标交给全局识别，地址留在本进程，用户选中某张图时按地址把**原文件**取回来
 * （带上页面自己的 Cookie、UA 和 Referer，与页面加载那张图时是同一个请求）。
 *
 * 只覆盖 `android.webkit.WebView`；X5、XWeb 等自带内核的 WebView 不是它的子类，列图时只记日志。
 * 页面关了 JavaScript 时脚本不执行，回调拿到 null，按「没有图」处理。
 */
internal object WebImages {

    /** [rect] 是露出来的部分，[whole] 是整张图的范围，都是屏幕坐标。 */
    class Item(val rect: Rect, val src: String, val whole: Rect)

    /** 文件超过这个大小就不取（原图再大也不该在一次点选里搬几十 MB）。 */
    private const val MAX_BYTES = 24 shl 20

    /** 收到这么多就够认格式和尺寸了。 */
    private const val HEAD_BYTES = AnimatedImageHead.BYTES

    /** 最多跟几次跳转（图床常有一跳到 CDN）。 */
    private const val MAX_REDIRECTS = 3

    /** 列表在多久内可以直接复用（选图时不必再跑一次脚本）。 */
    private const val CACHE_MS = 30_000L

    /** 网页里比这还小（CSS 像素）的图不列，大多是图标、跟踪像素。 */
    private const val MIN_CSS = 16

    /** 最多扫多少个元素：长页面也不能把来源应用的主线程拖住。 */
    private const val MAX_ELEMENTS = 4000

    /** 长按时，占到视口这么多的背景图、点不到的整页图是底图或水印，不是要的那张。 */
    private const val MAX_PAGE_RATIO = 0.8f

    private class Cached(val at: Long, val items: List<Item>)

    private val cache = WeakHashMap<View, Cached>()
    private val evalMethodCache = WeakHashMap<Class<*>, java.lang.reflect.Method?>()

    /** 判断 [v] 是否为系统 `WebView` 或具备 `evaluateJavascript` 的三方内核（X5 / XWeb / UC 等）。 */
    fun isSupportedWebView(v: View): Boolean =
        v is WebView || findEvalMethod(v.javaClass) != null

    private fun findEvalMethod(cls: Class<*>): java.lang.reflect.Method? {
        if (evalMethodCache.containsKey(cls)) return evalMethodCache[cls]
        val found = runCatching {
            var c: Class<*>? = cls
            var hit: java.lang.reflect.Method? = null
            while (c != null && hit == null && c != View::class.java && c != Any::class.java) {
                hit = c.methods.firstOrNull { m ->
                    m.name == "evaluateJavascript" &&
                        m.parameterTypes.size == 2 &&
                        m.parameterTypes[0] == String::class.java &&
                        m.parameterTypes[1].isInterface
                }
                c = c.superclass
            }
            hit
        }.getOrNull()
        evalMethodCache[cls] = found
        return found
    }

    private fun evalJs(wv: View, script: String, onResult: (String?) -> Unit) {
        if (wv is WebView) {
            wv.evaluateJavascript(script) { onResult(it) }
            return
        }
        val method = findEvalMethod(wv.javaClass) ?: run { onResult(null); return }
        val cbType = method.parameterTypes[1]
        val proxy = java.lang.reflect.Proxy.newProxyInstance(
            cbType.classLoader,
            arrayOf(cbType),
        ) { self, m, args ->
            when (m.name) {
                "onReceiveValue" -> { onResult(args?.firstOrNull() as? String); null }
                // 对方可能把回调放进集合里：这几个返回 null 会在它那边抛空指针
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args?.firstOrNull()
                "toString" -> "JsResult"
                else -> null
            }
        }
        method.invoke(wv, script, proxy)
    }

    fun readUserAgent(wv: View): String? =
        if (wv is WebView) {
            runCatching { wv.settings.userAgentString }.getOrNull()
        } else {
            runCatching {
                val settings = wv.javaClass.getMethod("getSettings").invoke(wv) ?: return@runCatching null
                settings.javaClass.getMethod("getUserAgentString").invoke(settings) as? String
            }.getOrNull()
        }

    fun readUrl(wv: View): String? =
        if (wv is WebView) {
            runCatching { wv.url }.getOrNull()
        } else {
            runCatching { wv.javaClass.getMethod("getUrl").invoke(wv) as? String }.getOrNull()
        }

    /** 从元素上取图片地址：`<img>` 取最清晰的那个，其他元素取 CSS 背景图。 */
    private val SOURCE_JS = """
          function bestSrcset(ss,base){
            if(!ss)return null;var parts=ss.split(','),bestUrl=null,bestScore=-1;
            for(var i=0;i<parts.length;i++){
              var seg=parts[i].trim();if(!seg)continue;
              var sp=seg.split(/\s+/),u=sp[0],d=sp[1]||'',sc=1;
              if(/^\d+w$/.test(d))sc=parseInt(d,10);
              else if(/^\d+(\.\d+)?x$/.test(d))sc=parseFloat(d)*1000;
              if(sc>bestScore){try{bestUrl=new URL(u,base).href;bestScore=sc;}catch(x){}}
            }
            return bestUrl;
          }
          function bestImgSrc(e,doc){
            var best=null;
            if(e.parentElement&&e.parentElement.tagName==='PICTURE'){
              var srcs=e.parentElement.getElementsByTagName('SOURCE');
              for(var k=0;k<srcs.length;k++){
                var cand=bestSrcset(srcs[k].getAttribute('srcset'),doc.baseURI);
                if(cand){best=cand;break;}
              }
            }
            return best||bestSrcset(e.getAttribute('srcset'),doc.baseURI)||e.currentSrc||e.src;
          }
          function bg(e,doc){var s=doc.defaultView.getComputedStyle(e).backgroundImage;
            if(!s||s==='none')return null;var m=/url\(["']?([^"')]+)["']?\)/.exec(s);
            if(!m)return null;try{return new URL(m[1],doc.baseURI).href}catch(x){return null}}
    """

    /**
     * 只读脚本：返回视口尺寸、视觉视口偏移（CSS 像素）和视口内每张图的 [左, 上, 右, 下, 地址]，
     * 坐标相对布局视口；同源 iframe 里的图加上 iframe 的位置。不定义全局变量、不改 DOM。
     */
    private val SCRIPT = """
        (function(){try{
          var vv=window.visualViewport,W=vv?vv.width:innerWidth,H=vv?vv.height:innerHeight,
              ox=vv?vv.offsetLeft:0,oy=vv?vv.offsetTop:0,out=[],seen=0;
          $SOURCE_JS
          function walk(doc,dx,dy,d){
            var all=doc.getElementsByTagName('*');
            for(var i=0;i<all.length&&seen<$MAX_ELEMENTS;i++){
              var e=all[i];seen++;var r=e.getBoundingClientRect();
              var l=r.left+dx,t=r.top+dy,rr=r.right+dx,b=r.bottom+dy;
              if(r.width<$MIN_CSS||r.height<$MIN_CSS||rr<=ox||b<=oy||l>=ox+W||t>=oy+H)continue;
              var tag=e.tagName,src=null;
              if(tag==='IMG'){if(e.complete&&e.naturalWidth>=$MIN_CSS)src=bestImgSrc(e,doc)}
              else if(tag==='IFRAME'){if(d<3){try{var cd=e.contentDocument;if(cd)walk(cd,l+e.clientLeft,t+e.clientTop,d+1)}catch(x){}}continue}
              else src=bg(e,doc);
              if(src)out.push([l,t,rr,b,src]);
            }
          }
          walk(document,0,0,0);
          return JSON.stringify({w:W,h:H,ox:ox,oy:oy,items:out});
        }catch(x){return null}})()
    """.trimIndent()

    /**
     * 只读脚本：触点上用户看得见的最上面那张图，格式与 [SCRIPT] 相同，最多一项。
     * 从上往下看叠着的元素，碰到不透明的底色就停：图被弹窗盖住时不算按到它。
     * 不接收触摸的图（网页常用来防长按保存）不在这份名单里，按它最近的父元素的层次算。
     */
    private fun pressScript(fx: Float, fy: Float) = """
        (function(){try{
          var vv=window.visualViewport,W=vv?vv.width:innerWidth,H=vv?vv.height:innerHeight,
              ox=vv?vv.offsetLeft:0,oy=vv?vv.offsetTop:0,out=[],seen=0;
          $SOURCE_JS
          function solid(c){var m=/^rgba?\(([^)]+)\)/.exec(c||'');if(!m)return false;
            var p=m[1].split(/[ ,\/]+/);return p.length<4||parseFloat(p[3])>=0.5}
          function style(e){return e.ownerDocument.defaultView.getComputedStyle(e)}
          function shown(e){if(style(e).visibility!=='visible')return false;
            for(var a=1;e;e=e.parentElement||(e.getRootNode&&e.getRootNode().host)){a*=parseFloat(style(e).opacity);if(a<0.5)return false}
            return true}
          function image(e,dx,dy,passive){
            var r=e.getBoundingClientRect();if(r.width<$MIN_CSS||r.height<$MIN_CSS)return null;
            var isImg=e.tagName==='IMG',src=isImg?(e.complete&&e.naturalWidth>=$MIN_CSS?bestImgSrc(e,e.ownerDocument):null):bg(e,e.ownerDocument);
            if(!src||!shown(e))return null;
            var l=r.left+dx,t=r.top+dy,rr=r.right+dx,b=r.bottom+dy;
            var w=Math.min(rr,ox+W)-Math.max(l,ox),h=Math.min(b,oy+H)-Math.max(t,oy);
            if((!isImg||passive)&&w*h>=W*H*$MAX_PAGE_RATIO)return null;
            return [l,t,rr,b,src];
          }
          function at(root,x,y,dx,dy,d){
            var stack=root.elementsFromPoint(x,y),passive=[],all=root.querySelectorAll('*');
            for(var i=0;i<all.length&&seen<$MAX_ELEMENTS;i++){
              var e=all[i];seen++;var r=e.getBoundingClientRect();
              if(x<r.left||x>=r.right||y<r.top||y>=r.bottom||stack.indexOf(e)>=0||style(e).pointerEvents!=='none')continue;
              var hit=image(e,dx,dy,true);if(!hit)continue;
              var up=e.parentElement;while(up&&stack.indexOf(up)<0)up=up.parentElement;
              passive.push([up,hit]);
            }
            for(var j=0;j<stack.length;j++){
              var s=stack[j];
              if(s.getRootNode&&s.getRootNode()!==root)continue;
              for(var k=passive.length-1;k>=0;k--)if(passive[k][0]===s)return passive[k][1];
              if(d<3&&s.shadowRoot){var inner=at(s.shadowRoot,x,y,dx,dy,d+1);if(inner!==null)return inner}
              if(s.tagName==='IFRAME'){
                if(d>=3)return false;
                var q=s.getBoundingClientRect(),cx=q.left+s.clientLeft,cy=q.top+s.clientTop,cd=null;
                try{cd=s.contentDocument}catch(x1){}
                return cd?at(cd,x-cx,y-cy,dx+cx,dy+cy,d+1):false;
              }
              var own=image(s,dx,dy,false);if(own)return own;
              if(solid(style(s).backgroundColor)&&shown(s))return false;
            }
            for(var n=passive.length-1;n>=0;n--)if(!passive[n][0])return passive[n][1];
            return null;
          }
          var found=at(document,ox+$fx*W,oy+$fy*W,0,0,0);
          if(found)out.push(found);
          return JSON.stringify({w:W,h:H,ox:ox,oy:oy,items:out});
        }catch(x){return null}})()
    """.trimIndent()

    /** 主线程调用。[wv] 里屏幕坐标 ([x], [y]) 处看得见的那张图；[done] 在主线程回调，没有就是 null。 */
    fun press(wv: View, x: Float, y: Float, done: (Item?) -> Unit) {
        try {
            val origin = IntArray(2).also { wv.getLocationOnScreen(it) }
            evalJs(wv, pressScript((x - origin[0]) / wv.width, (y - origin[1]) / wv.width)) { raw ->
                done(runCatching { parse(wv, raw, 0) }.getOrDefault(emptyList()).firstOrNull())
            }
        } catch (t: Throwable) {
            done(null)
        }
    }

    /** 主线程调用。列出 [wv] 视口里的图片，屏幕坐标、按可见矩形裁过；[done] 在主线程回调。 */
    fun query(wv: View, done: (List<Item>) -> Unit) {
        try {
            evalJs(wv, SCRIPT) { raw ->
                val items = runCatching { parse(wv, raw) }.getOrDefault(emptyList())
                cache[wv] = Cached(SystemClock.uptimeMillis(), items)
                done(items)
            }
        } catch (t: Throwable) {
            done(emptyList())
        }
    }

    /** 最近一次列表（[CACHE_MS] 内），没有返回 null。 */
    fun cached(wv: View): List<Item>? =
        cache[wv]?.takeIf { SystemClock.uptimeMillis() - it.at <= CACHE_MS }?.items

    /** [minVisible]：露出来的不到十分之几就不要。 */
    private fun parse(wv: View, raw: String?, minVisible: Int = 6): List<Item> {
        if (raw == null || raw == "null") return emptyList()
        // 系统内核把脚本返回的字符串再按 JSON 编码了一次，三方内核未必
        val json = when (val value = JSONTokener(raw).nextValue()) {
            is String -> JSONObject(value)
            is JSONObject -> value
            else -> return emptyList()
        }
        val vw = json.getDouble("w")
        if (vw <= 0) return emptyList()
        val k = wv.width / vw
        val ox = json.getDouble("ox")
        val oy = json.getDouble("oy")
        val origin = IntArray(2).also { wv.getLocationOnScreen(it) }
        val clip = Rect(origin[0], origin[1], origin[0] + wv.width, origin[1] + wv.height)
        val arr: JSONArray = json.getJSONArray("items")
        val out = ArrayList<Item>(arr.length())
        for (i in 0 until arr.length()) {
            val a = arr.getJSONArray(i)
            val r = Rect(
                origin[0] + ((a.getDouble(0) - ox) * k).roundToInt(),
                origin[1] + ((a.getDouble(1) - oy) * k).roundToInt(),
                origin[0] + ((a.getDouble(2) - ox) * k).roundToInt(),
                origin[1] + ((a.getDouble(3) - oy) * k).roundToInt(),
            )
            val whole = Rect(r)
            val full = r.width().toLong() * r.height()
            if (full <= 0 || !r.intersect(clip)) continue
            val src = a.getString(4)
            if (!src.startsWith("http://") && !src.startsWith("https://") && !src.startsWith("data:image/") && !src.startsWith("blob:")) continue
            // 被 WebView 边缘裁掉大半的不要（与原生控件同一个门槛）
            if (r.width().toLong() * r.height() < full * minVisible / 10) continue
            out += Item(r, src, whole)
        }
        return out
    }

    /**
     * 主线程调用：在 [wv] 内把 `blob:` 图片异步读成 DataURL 字节数组（兼容 Telegram Web、加密图床与现代 SPA）。
     */
    fun fetchBlob(wv: View, blobUrl: String, done: (ByteArray?) -> Unit) {
        val quoted = JSONObject.quote(blobUrl)
        val js = """
            (function(){
              var k='__tsuzuri_blob_'+Date.now()+'_'+Math.floor(Math.random()*1e6);
              window[k]=null;
              fetch($quoted).then(function(r){return r.blob()}).then(function(b){
                if(b.size>$MAX_BYTES){window[k]='ERR';return;}
                var fr=new FileReader();
                fr.onloadend=function(){window[k]=typeof fr.result==='string'?fr.result:'ERR';};
                fr.onerror=function(){window[k]='ERR';};
                fr.readAsDataURL(b);
              }).catch(function(){window[k]='ERR';});
              return k;
            })()
        """.trimIndent()
        try {
            evalJs(wv, js) { rawKey ->
                val key = runCatching { JSONTokener(rawKey).nextValue() as? String }.getOrNull()
                if (key.isNullOrBlank()) {
                    done(null)
                    return@evalJs
                }
                pollBlob(wv, key, 0, done)
            }
        } catch (_: Throwable) {
            done(null)
        }
    }

    private fun pollBlob(wv: View, key: String, attempt: Int, done: (ByteArray?) -> Unit) {
        if (attempt > 12) {
            done(null)
            return
        }
        wv.postDelayed({
            try {
                val qk = JSONObject.quote(key)
                evalJs(wv, "(function(){var v=window[$qk];if(v!==null&&v!==undefined){delete window[$qk];return v;}return null;})()") { raw ->
                    val v = runCatching { if (raw == null || raw == "null") null else JSONTokener(raw).nextValue() as? String }.getOrNull()
                    when {
                        v == null -> pollBlob(wv, key, attempt + 1, done)
                        v == "ERR" || !v.startsWith("data:") -> done(null)
                        else -> {
                            val comma = v.indexOf(',')
                            val bytes = if (comma > 0 && v.substring(0, comma).endsWith(";base64")) {
                                runCatching { Base64.decode(v.substring(comma + 1), Base64.DEFAULT) }.getOrNull()
                            } else {
                                null
                            }
                            done(bytes)
                        }
                    }
                }
            } catch (_: Throwable) {
                done(null)
            }
        }, 35L)
    }

    /**
     * 后台线程调用：取 [src] 的原文件字节，到 [deadline]（uptime）还没取完就放弃。
     * [ua]、[referer] 要在主线程预先读好（WebView 的方法只能在主线程调）。
     *
     * [cookies]：带上 WebView 里的 Cookie。会在来源应用里启动 WebView，不是网页里的图就关掉。
     * [keep]：收到开头一小段后问一次，返回 false 就断开，省得把不要的图下完。
     */
    fun download(
        src: String, ua: String?, referer: String?, deadline: Long, watchdog: Handler,
        cookies: Boolean = true, keep: (ByteArray) -> Boolean = { true },
    ): ByteArray? {
        if (src.startsWith("data:")) {
            val comma = src.indexOf(',')
            if (comma < 0 || !src.substring(0, comma).endsWith(";base64")) return null
            return runCatching { Base64.decode(src.substring(comma + 1), Base64.DEFAULT) }.getOrNull()
        }
        var url = URL(src)
        repeat(MAX_REDIRECTS + 1) {
            val r = fetchOnce(url, ua, referer, deadline, watchdog, cookies, keep) ?: return null
            if (r.bytes != null) return r.bytes
            // 手动跟随跳转：每一跳都重新做地址检查
            url = r.redirect ?: return null
        }
        return null
    }

    private class Hop(val bytes: ByteArray?, val redirect: URL?)

    private fun fetchOnce(
        url: URL, ua: String?, referer: String?, deadline: Long, watchdog: Handler, cookies: Boolean, keep: (ByteArray) -> Boolean,
    ): Hop? {
        if (url.protocol != "http" && url.protocol != "https") return null
        // 与传送门「完整媒体」同一条规矩：不访问本机与局域网地址
        val addrs = runCatching { java.net.InetAddress.getAllByName(url.host) }.getOrNull() ?: return null
        if (addrs.any { it.isLoopbackAddress || it.isSiteLocalAddress || it.isLinkLocalAddress || it.isAnyLocalAddress }) return null
        val left = deadline - SystemClock.uptimeMillis()
        if (left <= 0) return null
        val conn = url.openConnection() as HttpURLConnection
        // 超时只管单次连接 / 单次读；总时限靠到点断开
        val cut = Runnable { runCatching { conn.disconnect() } }
        watchdog.postDelayed(cut, left)
        return try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = left.toInt()
            conn.readTimeout = left.toInt()
            ua?.let { conn.setRequestProperty("User-Agent", it) }
            referer?.let { conn.setRequestProperty("Referer", it) }
            if (cookies) runCatching { CookieManager.getInstance().getCookie(url.toString()) }.getOrNull()?.let { conn.setRequestProperty("Cookie", it) }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location") ?: return null
                return Hop(null, runCatching { URL(url, loc) }.getOrNull() ?: return null)
            }
            if (code !in 200..299) return null
            if (conn.contentLengthLong > MAX_BYTES) return null
            val buf = ByteArrayOutputStream()
            var asked = false
            conn.inputStream.use { input ->
                val chunk = ByteArray(64 shl 10)
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    buf.write(chunk, 0, n)
                    if (buf.size() > MAX_BYTES) return null
                    if (!asked && buf.size() >= HEAD_BYTES) {
                        asked = true
                        if (!keep(buf.toByteArray())) return null
                    }
                }
            }
            Hop(buf.toByteArray(), null)
        } catch (t: Throwable) {
            null
        } finally {
            watchdog.removeCallbacks(cut)
            runCatching { conn.disconnect() }
        }
    }

    /** 只读尺寸，不解码像素；不是位图格式（如 SVG）返回 null。 */
    fun bounds(bytes: ByteArray): Pair<Int, Int>? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        return if (o.outWidth > 0 && o.outHeight > 0) o.outWidth to o.outHeight else null
    }

    /** 屏幕上可见、且不支持 `evaluateJavascript` 的自绘 WebView 类名，给日志用。 */
    fun foreignWebViewName(v: View): String? {
        if (isSupportedWebView(v)) return null
        val n = v.javaClass.name
        return if (n.contains("WebView", ignoreCase = true)) n else null
    }
}
