package io.github.kotoriinsky.tsuzuri.hook.feature.aggpayment

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Region
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.ImageView
import io.github.kotoriinsky.tsuzuri.core.ActivityTargets
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.FingerprintQuickOpen
import io.github.kotoriinsky.tsuzuri.core.GlobalRecognition
import io.github.kotoriinsky.tsuzuri.core.IntentTargets
import io.github.kotoriinsky.tsuzuri.core.Keys
import io.github.kotoriinsky.tsuzuri.core.LinkTargets
import io.github.kotoriinsky.tsuzuri.core.OrderedItems
import io.github.kotoriinsky.tsuzuri.core.ScopeTarget
import io.github.kotoriinsky.tsuzuri.core.ShortcutEntries
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import io.github.kotoriinsky.tsuzuri.hook.feature.gesture.SystemUiEnv
import io.github.kotoriinsky.tsuzuri.hook.feature.smallwindow.ActivityRootLauncher
import io.github.kotoriinsky.tsuzuri.hook.feature.smallwindow.FanIconPreview
import io.github.kotoriinsky.tsuzuri.hook.feature.smallwindow.FanLinks
import io.github.kotoriinsky.tsuzuri.hook.feature.smallwindow.FanShortcuts
import io.github.kotoriinsky.tsuzuri.hook.feature.smallwindow.FanTarget
import io.github.kotoriinsky.tsuzuri.hook.feature.smallwindow.IconOverrides
import io.github.kotoriinsky.tsuzuri.hook.feature.smallwindow.IconPackResolver
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 锁屏长按指纹快捷环（`agg_payment`）：
 *
 * - 支持 1–5 格全自定义（应用 / 快捷方式 / 活动 / 链接 / 内置动作），清单为空时保持小米原生 5 格；
 * - 复用本模块静态快捷方式 `io.github.kotoriinsky.tsuzuri/agg_payment` 启动既有 Flyme 形态聚合支付小窗
 *   （[PaymentWindow]），同时保留桌面快捷方式直达入口；
 * - 图标遵循与扇形一致的四级优先级（单项图片 > 单项图标包 > 整体图标包 > 自带图标），
 *   裁成圆形贴合 `MiuiGxzwQuickOpenView` 原生槽位；
 * - 保留小米原生展开/收回动画、模糊背景、震动与 `fod_auth_fingerprint` 应用锁直通；
 * - 总开关与所有配置项均热生效（`RestartPolicy.HOT`），关态完全卸载。
 */
object AggregatePayment : Feature(Catalog.require(Catalog.AGG_PAYMENT)) {

    private const val TAG = "FP-AggPay"

    private const val CLS_UTIL = "com.miui.keyguard.biometrics.fod.MiuiGxzwQuickOpenUtil"
    private const val CLS_VIEW = "com.miui.keyguard.biometrics.fod.MiuiGxzwQuickOpenView"
    private const val CLS_ITEM = "com.miui.keyguard.biometrics.fod.item.IQuickOpenItem"
    private const val CLS_WECHAT_ITEM = "com.miui.keyguard.biometrics.fod.item.WechatPayItem"

    private const val M_GENERATE = "generateQuickOpenItem"
    private const val M_COMMIT = "handleQucikOpenItemTouchUp" // MIUI 原拼写（少了 i）
    private const val M_GET_VIEW = "getView"
    private const val M_GET_TITLE = "getTitle"
    private const val M_GET_SUBTITLE = "getSubTitle"
    private const val M_GET_TAG = "getTag"
    private const val M_GET_INTENT = "getIntent"
    private const val M_DISABLE_TEACH = "disableShowQuickOpenTeach"

    private const val SHELL_ITEM_ID = 1001
    private const val SKIP_PKG = "com.android.tsuzuri.skip"
    private const val SKIP_CLS = "com.android.tsuzuri.skip.Skip"

    private val KEY_ITEMS = Keys.pref(Catalog.AGG_PAYMENT, FingerprintQuickOpen.PREF_ITEMS)
    private val KEY_LAUNCH_MODE = Keys.pref(Catalog.AGG_PAYMENT, FingerprintQuickOpen.PREF_LAUNCH_MODE)
    private val KEY_ICON_PACK = Keys.pref(Catalog.AGG_PAYMENT, "icon_pack")
    private val KEY_PREFIX = Keys.pref(Catalog.AGG_PAYMENT, "")

    private data class SlotMeta(
        val key: String,
        val title: String,
        val subtitle: String,
        val icon: Bitmap?,
    )

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 活跃自定义槽位：原生 `WechatPayItem` 壳实例（identity 比较）→ 对应的自定义项。 */
    private val slotBindings: MutableMap<Any, SlotMeta> =
        Collections.synchronizedMap(IdentityHashMap())

    /** 留空槽位（自由 5 位放置中未填入的位置）：保持 5 格弧角坐标不变，清空触摸 Region 并全透明隐藏。 */
    private val blankShells: MutableSet<Any> =
        Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap()))

    /** 后台预解析的槽位元信息与圆形位图缓存：itemKey → SlotMeta。 */
    private val preparedSlots = ConcurrentHashMap<String, SlotMeta>()

    @Volatile
    private var preparedSlotsList: List<String?> = List(FingerprintQuickOpen.MAX_SLOTS) { null }

    @Volatile
    private var preparedLaunchMode: String = FingerprintQuickOpen.LAUNCH_FULLSCREEN

    @Volatile
    private var shortcutCatalog: FanShortcuts.Catalog? = null

    @Volatile
    private var panel: PaymentPanel? = null

    @Volatile
    private var repository: ShortcutRepository? = null

    @Volatile
    private var cachedPaymentItems: List<PaymentShortcut> = emptyList()

    @Volatile
    private var lastLoadFailure: String? = null

    @Volatile
    private var lastLoadAt = 0L

    private val loading = AtomicBoolean(false)
    private var pendingOpen = false

    @Volatile
    private var unlockReceiver: BroadcastReceiver? = null

    @Volatile
    private var receiverContext: Context? = null

    @Volatile
    private var prefListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    @Volatile
    private var listenedStore: SharedPreferences? = null

    @Volatile
    private var generation = 0

    private val torchOn = AtomicBoolean(false)

    @Volatile
    private var torchCallbackRegistered = false

    @Volatile
    private var torchCallback: CameraManager.TorchCallback? = null

    @Volatile
    private var torchCameraManager: CameraManager? = null

    @Volatile
    private var loader: java.util.concurrent.ExecutorService? = null

    private fun ensureLoader(): java.util.concurrent.ExecutorService {
        loader?.takeIf { !it.isShutdown }?.let { return it }
        synchronized(this) {
            loader?.takeIf { !it.isShutdown }?.let { return it }
            return Executors.newSingleThreadExecutor { r ->
                Thread(r, "fp-aggpay-load").apply {
                    isDaemon = true
                    priority = Thread.MIN_PRIORITY
                }
            }.also { loader = it }
        }
    }

    @Volatile
    var lastShortcutResult: String = "idle"
        private set

    override fun supportsProcess(processName: String, isSystemServer: Boolean): Boolean =
        !isSystemServer && processName == ScopeTarget.SYSTEM_UI.packageName

    override fun install(ctx: HookContext): InstallReport {
        teardown()
        val app = SystemUiEnv.context()
            ?: return InstallReport(0, notes = listOf("no context"))

        val utilCls = loadClass(ctx, CLS_UTIL) ?: return missing(CLS_UTIL, ctx)
        val viewCls = loadClass(ctx, CLS_VIEW) ?: return missing(CLS_VIEW, ctx)
        val itemCls = loadClass(ctx, CLS_ITEM) ?: return missing(CLS_ITEM, ctx)
        val wechatItemCls = loadClass(ctx, CLS_WECHAT_ITEM) ?: return missing(CLS_WECHAT_ITEM, ctx)

        val mGenerate = utilCls.declaredMethods.firstOrNull {
            it.name == M_GENERATE && it.parameterTypes.size == 4 &&
                it.parameterTypes[3] == Int::class.javaPrimitiveType &&
                it.returnType == itemCls
        } ?: return missing("$M_GENERATE(RectF,Region,Context,int)", ctx)

        val mCommit = viewCls.declaredMethods.firstOrNull {
            it.name == M_COMMIT && it.parameterTypes.size == 1 && it.parameterTypes[0] == itemCls
        } ?: return missing(M_COMMIT, ctx)

        val mGetView = method(itemCls, M_GET_VIEW) ?: return missing("$CLS_ITEM#$M_GET_VIEW", ctx)
        val mTitle = method(wechatItemCls, M_GET_TITLE) ?: return missing(M_GET_TITLE, ctx)
        val mSubTitle = method(wechatItemCls, M_GET_SUBTITLE) ?: return missing(M_GET_SUBTITLE, ctx)
        val mTag = method(wechatItemCls, M_GET_TAG) ?: return missing(M_GET_TAG, ctx)
        val mIntent = method(wechatItemCls, M_GET_INTENT) ?: return missing(M_GET_INTENT, ctx)
        val mDisableTeach = runCatching {
            utilCls.getDeclaredMethod(M_DISABLE_TEACH, Context::class.java).apply { isAccessible = true }
        }.getOrNull()

        val p = PaymentPanel(
            context = app,
            onPick = { item -> launchPayment(item, ctx) },
            onInfo = { item -> ctx.log(Log.INFO, "面板长按：${item.key}") },
        )
        panel = p
        repository = ShortcutRepository(app)

        val missingList = ArrayList<String>(4)
        var hooked = 0

        // ① 提交：接管所有自定义槽位；留空槽位直接吞掉不启动任何内容
        val hCommit = hookOrNull(ctx, mCommit) { chain ->
            val item = chain.getArg(0)
            if (item != null && blankShells.contains(item)) {
                return@hookOrNull null
            }
            val bound = if (item != null) slotBindings[item] else null
            if (bound != null) {
                val fingerId = readFingerId(chain.thisObject)
                runCatching { mDisableTeach?.invoke(null, app) }
                mainHandler.post { launchSlot(bound.key, app, fingerId, ctx) }
                true
            } else {
                chain.proceed()
            }
        }
        if (hCommit != null) hooked++ else missingList.add(M_COMMIT)

        // ② 生成：支持 5 个固定弧形位置自由放置；全空时透传原生 5 格
        val hGenerate = hookOrNull(ctx, mGenerate) { chain ->
            val rectF = chain.getArg(0) as? RectF
            val region = chain.getArg(1) as? Region
            val id = chain.getArg(3) as? Int
            val slots = currentSlots()
            if (!FingerprintQuickOpen.hasAnySlot(slots) || id == null) {
                return@hookOrNull chain.proceed()
            }
            val slotIndex = FingerprintQuickOpen.DEFAULT_SLOT_IDS.indexOf(id)
            if (slotIndex !in 0 until FingerprintQuickOpen.MAX_SLOTS) {
                return@hookOrNull chain.proceed()
            }

            val key = slots[slotIndex]
            // 渲染阶段若该位置留空：清空 Region 令手指滑过绝不选中/高亮，同时借用透明壳保住 5 格标准弧角
            if (key == null && rectF != null && !rectF.isEmpty) {
                region?.setEmpty()
            }

            // 始终借用 WechatPayItem（id=1001）作为壳实例，只需 hook 一个子类的方法
            val shell = chain.proceed(arrayOf(chain.getArg(0), chain.getArg(1), chain.getArg(2), SHELL_ITEM_ID))
                ?: return@hookOrNull null

            if (key == null) {
                blankShells.add(shell)
                if (rectF != null && !rectF.isEmpty) {
                    runCatching {
                        val view = mGetView.invoke(shell) as? ImageView
                        if (view != null) {
                            view.setImageDrawable(null)
                            view.background = null
                            view.alpha = 0f
                            view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        }
                    }
                }
                return@hookOrNull shell
            }

            val meta = resolveSlotMetaFast(app, key)
            slotBindings[shell] = meta
            // 非空 rectF = 真正渲染阶段（空 rectF 只是 startShowQuickOpenItemAnimation 的探针阶段）
            if (rectF != null && !rectF.isEmpty) {
                runCatching {
                    val view = mGetView.invoke(shell) as? ImageView
                    val bmp = meta.icon ?: fallbackIcon(app, key)
                    if (view != null && bmp != null) {
                        view.alpha = 1f
                        view.setImageDrawable(BitmapDrawable(app.resources, bmp))
                    }
                }.onFailure { ctx.log(Log.WARN, "设置指纹快捷图标失败($key)", it) }
            }
            shell
        }
        if (hGenerate != null) hooked++ else missingList.add(M_GENERATE)

        // ③ 探针 Intent：自由 5 位模式下 5 格探针全部放行（保留完整 5 格弧角布局），留空格靠空 Region + 全透明隐藏
        val hIntent = hookOrNull(ctx, mIntent) { chain ->
            val self = chain.thisObject
            when {
                self != null && (slotBindings.containsKey(self) || blankShells.contains(self)) ->
                    Intent(Intent.ACTION_VIEW).setPackage(FingerprintQuickOpen.MODULE_PACKAGE)
                else -> chain.proceed()
            }
        }
        if (hIntent != null) hooked++ else missingList.add(M_GET_INTENT)

        // ④ 文案：标题 / 副标题 / 埋点 tag
        val hTitle = hookOrNull(ctx, mTitle) { chain ->
            val self = chain.thisObject
            when {
                self != null && blankShells.contains(self) -> ""
                self != null -> slotBindings[self]?.title ?: chain.proceed()
                else -> chain.proceed()
            }
        }
        if (hTitle != null) hooked++ else missingList.add(M_GET_TITLE)

        val hSubTitle = hookOrNull(ctx, mSubTitle) { chain ->
            val self = chain.thisObject
            when {
                self != null && blankShells.contains(self) -> ""
                self != null -> slotBindings[self]?.subtitle ?: chain.proceed()
                else -> chain.proceed()
            }
        }
        if (hSubTitle != null) hooked++ else missingList.add(M_GET_SUBTITLE)

        val hTag = hookOrNull(ctx, mTag) { chain ->
            val self = chain.thisObject
            when {
                self != null && blankShells.contains(self) -> "TsuzuriFod:empty"
                self != null -> slotBindings[self]?.let { "TsuzuriFod:${it.key}" } ?: chain.proceed()
                else -> chain.proceed()
            }
        }
        if (hTag != null) hooked++ else missingList.add(M_GET_TAG)

        if (hCommit == null || hGenerate == null || hIntent == null) {
            uninstall()
            ctx.log(Log.ERROR, "FOD 关键落点没挂上，整个入口撤销：$missingList")
            return InstallReport(0, missingList, notes = listOf("fod hook 不完整，已回滚"))
        }

        // 保留既有 Flyme 形态聚合支付小窗与桌面快捷方式直达入口
        hooked += PaymentWindow.install(ctx, app, { track(it) }) { mainHandler.post { openWindow(ctx) } }

        refreshConfigSnapshot()
        watchPrefs(ctx, app)
        registerUnlockRetry(ctx, app)
        preloadAll(ctx, app, force = true)

        val filledCount = preparedSlotsList.count { it != null }
        ctx.log(
            Log.INFO,
            "指纹快捷已挂上：hooked=$hooked slots=$filledCount launchMode=$preparedLaunchMode",
        )
        return InstallReport(
            hooked = hooked,
            missing = missingList,
            notes = listOf("slots=$filledCount", "mode=$preparedLaunchMode"),
        )
    }

    override fun uninstall() {
        teardown()
        super.uninstall()
    }

    private fun teardown() {
        generation++
        prefListener?.let { l -> runCatching { listenedStore?.unregisterOnSharedPreferenceChangeListener(l) } }
        prefListener = null
        listenedStore = null
        unlockReceiver?.let { r -> runCatching { receiverContext?.unregisterReceiver(r) } }
        unlockReceiver = null
        receiverContext = null
        val oldTorchCb = torchCallback
        val oldTorchCm = torchCameraManager
        torchCallback = null
        torchCameraManager = null
        torchCallbackRegistered = false
        if (oldTorchCb != null && oldTorchCm != null) {
            runCatching { oldTorchCm.unregisterTorchCallback(oldTorchCb) }
        }
        val oldLoader = synchronized(this) { loader.also { loader = null } }
        oldLoader?.shutdownNow()
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.post { pendingOpen = false }
        slotBindings.clear()
        blankShells.clear()
        preparedSlots.clear()
        preparedSlotsList = List(FingerprintQuickOpen.MAX_SLOTS) { null }
        shortcutCatalog = null
        PaymentWindow.teardown()
        val oldPanel = panel
        panel = null
        if (oldPanel != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                oldPanel.release()
            } else {
                mainHandler.post { oldPanel.release() }
            }
        }
        repository = null
        cachedPaymentItems = emptyList()
        lastLoadFailure = null
        lastLoadAt = 0L
        lastShortcutResult = "idle"
    }

    // ── 配置热监听 ────────────────────────────────────────────────────

    private fun currentSlots(): List<String?> {
        val raw = HookRegistry.prefs().rawString(KEY_ITEMS, null)
        return FingerprintQuickOpen.decodeSlots(OrderedItems.decode(raw))
    }

    private fun currentItems(): List<String> = currentSlots().filterNotNull()

    private fun currentLaunchMode(): String {
        val raw = HookRegistry.prefs().rawString(KEY_LAUNCH_MODE, FingerprintQuickOpen.LAUNCH_FULLSCREEN)
        return if (raw == FingerprintQuickOpen.LAUNCH_FREEFORM) {
            FingerprintQuickOpen.LAUNCH_FREEFORM
        } else {
            FingerprintQuickOpen.LAUNCH_FULLSCREEN
        }
    }

    private fun refreshConfigSnapshot() {
        preparedSlotsList = currentSlots()
        preparedLaunchMode = currentLaunchMode()
    }

    private fun watchPrefs(ctx: HookContext, app: Context) {
        val store = ctx.store ?: return
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
            if (changed == null || !changed.startsWith(KEY_PREFIX)) return@OnSharedPreferenceChangeListener
            refreshConfigSnapshot()
            val filledCount = preparedSlotsList.count { it != null }
            ctx.log(Log.INFO, "指纹快捷配置已更新：$changed slots=$filledCount mode=$preparedLaunchMode")
            preloadAll(ctx, app, force = true)
        }
        runCatching {
            store.registerOnSharedPreferenceChangeListener(listener)
            prefListener = listener
            listenedStore = store
        }.onFailure { ctx.log(Log.WARN, "指纹快捷注册配置监听失败", it) }
    }

    // ── 后台预加载（快捷方式目录 + 槽位标题与圆形图标 + 聚合支付条目） ──

    private fun preloadAll(ctx: HookContext, app: Context, force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastLoadAt < RELOAD_MIN_INTERVAL_MS) return
        if (!loading.compareAndSet(false, true)) return
        lastLoadAt = now
        val myGen = generation

        try {
            ensureLoader().execute {
                val items = currentItems()
                val prefs = HookRegistry.prefs()

                // 1. 聚合支付默认四项（用于聚合支付小窗）
                val payLoad = try {
                    repository?.load(codeFirst = true) ?: ShortcutRepository.Load(emptyList(), "no repo")
                } catch (t: Throwable) {
                    ShortcutRepository.Load(emptyList(), "load: " + t.javaClass.simpleName)
                }

                // 2. 枚举快捷方式目录并同步给设置页（不依赖扇形小窗是否开启）
                val supplementPkgs = items.mapNotNull { key ->
                    val pkg = ShortcutEntries.packageOf(key)
                    pkg.ifEmpty { null }
                } + listOf(FingerprintQuickOpen.MODULE_PACKAGE)
                val cat = try {
                    FanShortcuts.loadCatalog(app, supplementPkgs).also { c ->
                        if (c.ok) {
                            c.publish(app)
                            if (items.isNotEmpty()) FanShortcuts.publishIcons(app, c, items)
                        }
                    }
                } catch (t: Throwable) {
                    ctx.log(Log.WARN, "指纹快捷枚举快捷方式失败", t)
                    null
                }

                // 3. 预解析 1–5 个槽位的标题、副标题与圆形位图
                val built = LinkedHashMap<String, SlotMeta>(items.size)
                if (items.isNotEmpty()) {
                    IconPackResolver.attach(app)
                    val overrides = IconOverrides.read(prefs, Catalog.AGG_PAYMENT)
                    val pack = configuredPack(app, prefs)
                    val overrideCache = HashMap<String, Drawable?>()
                    for (key in items) {
                        built[key] = buildSlotMeta(app, key, cat, overrides, overrideCache, pack)
                    }
                }

                mainHandler.post {
                    loading.set(false)
                    if (myGen != generation) return@post
                    cachedPaymentItems = payLoad.items
                    lastLoadFailure = payLoad.failure
                    shortcutCatalog = cat
                    preparedSlotsList = currentSlots()
                    preparedLaunchMode = currentLaunchMode()
                    preparedSlots.clear()
                    preparedSlots.putAll(built)
                    lastShortcutResult = "pay=${payLoad.items.size} slots=${built.size} catalog=${cat?.size ?: 0}"
                    ctx.log(Log.INFO, "指纹快捷预加载完成：$lastShortcutResult")
                    if (pendingOpen) {
                        pendingOpen = false
                        openNow(ctx)
                    }
                }
            }
        } catch (t: Throwable) {
            loading.set(false)
            mainHandler.post {
                if (pendingOpen) {
                    pendingOpen = false
                    openNow(ctx)
                }
            }
        }
    }

    private fun resolveSlotMetaFast(app: Context, key: String): SlotMeta {
        preparedSlots[key]?.let { return it }
        // 首次尚未预加载完成时的轻兜底（不走磁盘/图标包，仅本地信息）
        val (title, subtitle) = resolveTitles(app, key, shortcutCatalog)
        return SlotMeta(key = key, title = title, subtitle = subtitle, icon = fallbackIcon(app, key))
    }

    private fun buildSlotMeta(
        app: Context,
        key: String,
        catalog: FanShortcuts.Catalog?,
        overrides: IconOverrides.Set,
        overrideCache: MutableMap<String, Drawable?>,
        pack: IconPackResolver.Pack?,
    ): SlotMeta {
        val (title, subtitle) = resolveTitles(app, key, catalog)
        val bmp = resolveCircularIcon(app, key, catalog, overrides, overrideCache, pack)
        return SlotMeta(key = key, title = title, subtitle = subtitle, icon = bmp)
    }

    private fun resolveTitles(
        app: Context,
        key: String,
        catalog: FanShortcuts.Catalog?,
    ): Pair<String, String> {
        if (FingerprintQuickOpen.isAggPaymentShortcut(key)) {
            return "聚合支付" to "微信 / 支付宝 · 付款码与扫一扫"
        }
        if (FingerprintQuickOpen.isGlobalRecognitionShortcut(key)) {
            return "全局识别" to "识别当前屏幕文字与图片"
        }
        when (FingerprintQuickOpen.actionId(key)) {
            "xiaoai" -> return "超级小爱" to "语音与识屏助手"
            "torch" -> return "手电筒" to "点击开关闪光灯"
        }
        if (IntentTargets.isIntent(key)) {
            val host = IntentTargets.packageOf(key).orEmpty()
            val sub = if (host.isNotEmpty()) appLabelOf(app, host) else "快捷方式"
            return IntentTargets.fallbackLabel(key) to sub
        }
        if (LinkTargets.isLink(key)) {
            val uri = LinkTargets.uriOf(key)
            return LinkTargets.fallbackLabel(uri) to "直达链接"
        }
        if (ActivityTargets.isActivity(key)) {
            val res = ActivityTargets.parse(key)
            if (res is ActivityTargets.Result.Ok) {
                val appLabel = appLabelOf(app, res.packageName)
                return ActivityTargets.fallbackLabel(res.activityName) to appLabel
            }
            return key to "页面"
        }
        val parsed = ShortcutEntries.parse(key)
        val appLabel = appLabelOf(app, parsed.pkg)
        if (parsed.kind == ShortcutEntries.Kind.SHORTCUT && parsed.id != null) {
            val si = catalog?.get(parsed.pkg, parsed.id!!)
            val sLabel = si?.shortLabel?.toString()?.takeIf { it.isNotBlank() }
                ?: si?.longLabel?.toString()?.takeIf { it.isNotBlank() }
                ?: if (ActivityTargets.looksLikeActivity(parsed.id!!)) ActivityTargets.fallbackLabel(parsed.id!!) else parsed.id!!
            return sLabel to appLabel
        }
        return appLabel to "快捷打开"
    }

    private fun appLabelOf(app: Context, pkg: String): String {
        if (pkg.isEmpty()) return ""
        return runCatching {
            val ai = app.packageManager.getApplicationInfo(pkg, 0)
            app.packageManager.getApplicationLabel(ai).toString().ifBlank { pkg }
        }.getOrDefault(pkg)
    }

    private fun resolveCircularIcon(
        app: Context,
        key: String,
        catalog: FanShortcuts.Catalog?,
        overrides: IconOverrides.Set,
        overrideCache: MutableMap<String, Drawable?>,
        pack: IconPackResolver.Pack?,
    ): Bitmap? {
        // ① ② 单项覆盖（相册图 / 单项图标包）
        if (overrides.has(key)) {
            overrides.drawable(null, app, key, overrideCache)?.let { return renderCircle(it, FOD_ICON_PX) }
        }
        // 内置快捷方式优先直接复用本应用真实快捷方式图标资源（与桌面/预览严格一致）
        if (FingerprintQuickOpen.isAggPaymentShortcut(key)) {
            loadModuleDrawable(app, "ic_shortcut_agg_payment")?.let { return renderCircle(it, FOD_ICON_PX) }
        }
        if (FingerprintQuickOpen.isGlobalRecognitionShortcut(key)) {
            loadModuleDrawable(app, "ic_shortcut_global_recognition")?.let { return renderCircle(it, FOD_ICON_PX) }
        }
        when (FingerprintQuickOpen.actionId(key)) {
            "xiaoai" -> {
                val resIcon = loadSystemUiDrawable(app, "gxzw_quick_open_xiaoai_super")
                    ?: loadSystemUiDrawable(app, "gxzw_quick_open_xiaoai")
                    ?: runCatching { app.packageManager.getApplicationIcon("com.miui.voiceassist") }.getOrNull()
                if (resIcon != null) return renderCircle(resIcon, FOD_ICON_PX)
                return drawCircleBadge(FOD_ICON_PX, 0xFF6366F1.toInt(), 0xFF4F46E5.toInt(), "爱")
            }
            "torch" -> return drawCircleBadge(FOD_ICON_PX, 0xFFFFB020.toInt(), 0xFFF57C00.toInt(), "灯")
        }
        if (LinkTargets.isLink(key)) {
            return drawCircleBadge(FOD_ICON_PX, 0xFF2BB9C8.toInt(), 0xFF1F8FA8.toInt(), "链")
        }

        val parsed = if (ActivityTargets.isActivity(key)) {
            val r = ActivityTargets.parse(key)
            if (r is ActivityTargets.Result.Ok) ShortcutEntries.Item(key, r.packageName, null, ShortcutEntries.Kind.APP)
            else null
        } else {
            ShortcutEntries.parse(key)
        } ?: return null

        // 快捷方式自带图标（优先于宿主图标，仅在无单项覆盖且无整体图标包命中时）
        if (parsed.kind == ShortcutEntries.Kind.SHORTCUT && parsed.id != null) {
            val si = catalog?.get(parsed.pkg, parsed.id!!)
            if (si != null) {
                val la = runCatching { app.getSystemService(LauncherApps::class.java) }.getOrNull()
                val sd = if (la != null) runCatching { la.getShortcutIconDrawable(si, 0) }.getOrNull() else null
                if (sd != null) return renderCircle(sd, FOD_ICON_PX)
            }
        }

        val pkg = parsed.pkg
        if (pkg.isEmpty()) return null
        val base = runCatching { app.packageManager.getApplicationIcon(pkg) }.getOrNull()
        // ③ 整体图标包
        val finalDrawable = if (pack != null) {
            runCatching { pack.drawable(pkg, null, base) }.getOrDefault(base)
        } else {
            base
        }
        return finalDrawable?.let { renderCircle(it, FOD_ICON_PX) }
    }

    private fun fallbackIcon(app: Context, key: String): Bitmap? {
        if (FingerprintQuickOpen.isAggPaymentShortcut(key)) {
            return loadModuleDrawable(app, "ic_shortcut_agg_payment")?.let { renderCircle(it, FOD_ICON_PX) }
                ?: drawCircleBadge(FOD_ICON_PX, 0xFFFF8A00.toInt(), 0xFFFF6A00.toInt(), "¥")
        }
        if (FingerprintQuickOpen.isGlobalRecognitionShortcut(key)) {
            return loadModuleDrawable(app, "ic_shortcut_global_recognition")?.let { renderCircle(it, FOD_ICON_PX) }
                ?: drawCircleBadge(FOD_ICON_PX, 0xFF3482FF.toInt(), 0xFF2563EB.toInt(), "识")
        }
        return when (FingerprintQuickOpen.actionId(key)) {
            "xiaoai" -> loadSystemUiDrawable(app, "gxzw_quick_open_xiaoai_super")
                ?.let { renderCircle(it, FOD_ICON_PX) }
                ?: runCatching { app.packageManager.getApplicationIcon("com.miui.voiceassist") }.getOrNull()
                    ?.let { renderCircle(it, FOD_ICON_PX) }
                ?: drawCircleBadge(FOD_ICON_PX, 0xFF6366F1.toInt(), 0xFF4F46E5.toInt(), "爱")
            "torch" -> drawCircleBadge(FOD_ICON_PX, 0xFFFFB020.toInt(), 0xFFF57C00.toInt(), "灯")
            else -> {
                val pkg = when {
                    ActivityTargets.isActivity(key) -> (ActivityTargets.parse(key) as? ActivityTargets.Result.Ok)?.packageName
                    LinkTargets.isLink(key) -> null
                    else -> ShortcutEntries.packageOf(key).ifEmpty { null }
                }
                pkg?.let { p -> runCatching { app.packageManager.getApplicationIcon(p) }.getOrNull() }
                    ?.let { renderCircle(it, FOD_ICON_PX) }
                    ?: drawCircleBadge(FOD_ICON_PX, 0xFF4A80F7.toInt(), 0xFF3462CC.toInt(), "快")
            }
        }
    }

    private fun loadModuleDrawable(app: Context, name: String): Drawable? = runCatching {
        val res = app.packageManager.getResourcesForApplication(FingerprintQuickOpen.MODULE_PACKAGE)
        val id = res.getIdentifier(name, "drawable", FingerprintQuickOpen.MODULE_PACKAGE)
        if (id != 0) res.getDrawable(id, null) else null
    }.getOrNull()

    private fun loadSystemUiDrawable(app: Context, name: String): Drawable? = runCatching {
        val id = app.resources.getIdentifier(name, "drawable", app.packageName)
        if (id != 0) app.getDrawable(id) else null
    }.getOrNull()

    private fun configuredPack(context: Context, prefs: io.github.kotoriinsky.tsuzuri.core.Prefs): IconPackResolver.Pack? =
        runCatching {
            prefs.rawStringSet(KEY_ICON_PACK).sorted().firstOrNull()
                ?.let { IconPackResolver.packFor(context, it) }
        }.getOrNull()

    // ── 启动分发 ──────────────────────────────────────────────────────

    private fun launchSlot(key: String, app: Context, fingerId: Int, ctx: HookContext) {
        val freeform = currentLaunchMode() == FingerprintQuickOpen.LAUNCH_FREEFORM
        ctx.log(Log.INFO, "指纹快捷启动：$key freeform=$freeform fingerId=$fingerId")

        if (FingerprintQuickOpen.isAggPaymentShortcut(key)) {
            openWindow(ctx)
            return
        }
        if (FingerprintQuickOpen.isGlobalRecognitionShortcut(key)) {
            runCatching {
                app.sendBroadcast(
                    Intent(GlobalRecognition.ACTION_TILE)
                        .setPackage(ScopeTarget.SYSTEM_UI.packageName)
                        .putExtra(GlobalRecognition.EXTRA_INSTANT, true),
                )
            }.onFailure { ctx.log(Log.WARN, "指纹快捷触发全局识别失败", it) }
            return
        }
        when (FingerprintQuickOpen.actionId(key)) {
            "xiaoai" -> {
                launchXiaoai(app, ctx)
                return
            }
            "torch" -> {
                toggleTorch(app, ctx)
                return
            }
        }
        if (IntentTargets.isIntent(key)) {
            val uri = IntentTargets.intentUriOf(key) ?: return
            val pkg = IntentTargets.packageOf(key).orEmpty()
            val target = FanTarget(packageName = pkg, label = IntentTargets.fallbackLabel(key), icon = null, intentUri = uri, rawKey = key)
            io.github.kotoriinsky.tsuzuri.hook.feature.smallwindow.FanIntents.launch(ctx, app, target, freeform = freeform)
            return
        }
        if (LinkTargets.isLink(key)) {
            val uri = LinkTargets.uriOf(key)
            if (freeform) {
                val target = FanTarget(packageName = "", label = uri, icon = null, linkUri = uri)
                FanLinks.launch(ctx, app, target)
            } else {
                launchLinkFullscreen(app, uri, ctx)
            }
            return
        }
        if (ActivityTargets.isActivity(key)) {
            val res = ActivityTargets.parse(key)
            if (res is ActivityTargets.Result.Ok) {
                launchExplicitActivity(app, res.packageName, res.activityName, freeform, fingerId, ctx)
            }
            return
        }
        val parsed = ShortcutEntries.parse(key)
        when (parsed.kind) {
            ShortcutEntries.Kind.SHORTCUT -> {
                val id = parsed.id ?: return
                if (freeform) {
                    val target = FanTarget(packageName = parsed.pkg, label = id, icon = null, shortcutId = id)
                    FanShortcuts.launch(ctx, app, target)
                } else {
                    launchShortcutFullscreen(app, parsed.pkg, id, fingerId, ctx)
                }
            }
            ShortcutEntries.Kind.APP -> {
                if (freeform) {
                    SystemUiEnv.launchInSmallWindow(ctx, app, parsed.pkg)
                } else {
                    launchAppFullscreen(app, parsed.pkg, fingerId, ctx)
                }
            }
            else -> ctx.log(Log.WARN, "指纹快捷跳过非法条目：$key")
        }
    }

    private fun launchXiaoai(app: Context, ctx: HookContext) {
        val intent = Intent("android.intent.action.ASSIST").apply {
            setPackage("com.miui.voiceassist")
            putExtra("voice_assist_start_from_key", "FOD")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val ok = runCatching {
            val m = Context::class.java.getMethod(
                "startForegroundServiceAsUser",
                Intent::class.java,
                UserHandle::class.java,
            )
            m.invoke(app, intent, Process.myUserHandle())
            true
        }.getOrDefault(false)
        if (!ok) {
            runCatching { app.startForegroundService(intent) }
                .onFailure { ctx.log(Log.WARN, "指纹快捷拉起小爱失败", it) }
        }
    }

    private fun toggleTorch(app: Context, ctx: HookContext) {
        val cm = app.getSystemService(CameraManager::class.java) ?: return
        if (!torchCallbackRegistered) {
            torchCallbackRegistered = true
            runCatching {
                val cb = object : CameraManager.TorchCallback() {
                    override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                        torchOn.set(enabled)
                    }
                }
                cm.registerTorchCallback(cb, mainHandler)
                torchCallback = cb
                torchCameraManager = cm
            }
        }
        val backCamera = runCatching {
            cm.cameraIdList.firstOrNull { id ->
                val c = cm.getCameraCharacteristics(id)
                c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        }.getOrNull() ?: return
        val next = !torchOn.get()
        runCatching {
            cm.setTorchMode(backCamera, next)
            torchOn.set(next)
        }.onFailure { ctx.log(Log.WARN, "指纹快捷切换手电筒失败", it) }
    }

    private fun launchAppFullscreen(app: Context, pkg: String, fingerId: Int, ctx: HookContext) {
        val intent = app.packageManager.getLaunchIntentForPackage(pkg) ?: run {
            ctx.log(Log.WARN, "指纹快捷找不到应用入口：$pkg")
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        attachFodAppLockBypass(app, intent, fingerId)
        startActivityAsCurrentUser(app, intent, ctx)
    }

    private fun launchShortcutFullscreen(
        app: Context,
        pkg: String,
        shortcutId: String,
        fingerId: Int,
        ctx: HookContext,
    ) {
        passFodAuthForAppLock(app, fingerId)
        val la = runCatching { app.getSystemService(LauncherApps::class.java) }.getOrNull()
        if (la != null) {
            val ok = runCatching {
                la.startShortcut(pkg, shortcutId, null, null, Process.myUserHandle())
                true
            }.getOrDefault(false)
            if (ok) return
        }
        if (ActivityTargets.looksLikeActivity(shortcutId)) {
            launchExplicitActivity(app, pkg, shortcutId, freeform = false, fingerId = fingerId, ctx = ctx)
            return
        }
        launchAppFullscreen(app, pkg, fingerId, ctx)
    }

    private fun launchExplicitActivity(
        app: Context,
        pkg: String,
        act: String,
        freeform: Boolean,
        fingerId: Int,
        ctx: HookContext,
    ) {
        if (freeform) {
            val target = FanTarget(packageName = pkg, label = act, icon = null, shortcutId = act)
            if (FanShortcuts.launch(ctx, app, target) > 0) return
        }
        val intent = Intent().apply {
            setClassName(pkg, act)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        attachFodAppLockBypass(app, intent, fingerId)
        if (!startActivityAsCurrentUser(app, intent, ctx)) {
            ActivityRootLauncher.launch(ctx, app, pkg, act)
        }
    }

    private fun launchLinkFullscreen(app: Context, uri: String, ctx: HookContext) {
        if (LinkTargets.check(uri) != null) return
        val intent = runCatching { Intent.parseUri(uri, 0) }.getOrNull() ?: return
        if (intent.component != null || !intent.`package`.isNullOrEmpty()) return
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivityAsCurrentUser(app, intent, ctx)
    }

    /** 复用 MIUI 原生应用锁指纹直通契约（见 `MiuiGxzwQuickOpenView.java:666-673`）。 */
    private fun attachFodAppLockBypass(app: Context, intent: Intent, fingerId: Int) {
        if (fingerId == 0) return
        intent.putExtra("fod_quick_open", true)
        passFodAuthForAppLock(app, fingerId)
    }

    private fun passFodAuthForAppLock(app: Context, fingerId: Int) {
        if (fingerId == 0) return
        runCatching {
            val currentUser = ActivityManager::class.java.getMethod("getCurrentUser").invoke(null) as? Int ?: 0
            val putIntForUser = Settings.Secure::class.java.getMethod(
                "putIntForUser",
                android.content.ContentResolver::class.java,
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            putIntForUser.invoke(null, app.contentResolver, "fod_auth_fingerprint", fingerId, currentUser)
        }
    }

    private fun readFingerId(quickOpenView: Any?): Int = runCatching {
        if (quickOpenView == null) return 0
        val f = quickOpenView.javaClass.getDeclaredField("mFingerID").apply { isAccessible = true }
        f.getInt(quickOpenView)
    }.getOrDefault(0)

    private fun startActivityAsCurrentUser(app: Context, intent: Intent, ctx: HookContext): Boolean {
        val ok = runCatching {
            val m = Context::class.java.getMethod(
                "startActivityAsUser",
                Intent::class.java,
                UserHandle::class.java,
            )
            m.invoke(app, intent, Process.myUserHandle())
            true
        }.getOrDefault(false)
        if (ok) return true
        return runCatching {
            app.startActivity(intent)
            true
        }.onFailure { ctx.log(Log.WARN, "指纹快捷启动 Activity 失败", it) }.getOrDefault(false)
    }

    // ── 聚合支付小窗入口（桌面快捷方式 & 指纹快捷共用） ──────────────

    private fun openWindow(ctx: HookContext) {
        val app = SystemUiEnv.context()
        if (cachedPaymentItems.isEmpty() && repository != null && app != null) {
            pendingOpen = true
            ctx.log(Log.INFO, "聚合支付：缓存为空（${lastLoadFailure ?: "未装载"}），先装载再打开")
            preloadAll(ctx, app, force = true)
            return
        }
        openNow(ctx)
    }

    private fun openNow(ctx: HookContext) {
        if (!PaymentWindow.open(cachedPaymentItems)) {
            showPanel(ctx)
        } else {
            SystemUiEnv.context()?.let { preloadAll(ctx, it, force = false) }
        }
    }

    private fun showPanel(ctx: HookContext) {
        val p = panel ?: return
        val snapshot = cachedPaymentItems
        p.show(snapshot)
        if (snapshot.isEmpty() && lastLoadFailure != null) {
            ctx.log(Log.WARN, "面板没有条目：$lastLoadFailure")
        }
        SystemUiEnv.context()?.let { preloadAll(ctx, it, force = false) }
    }

    private fun launchPayment(item: PaymentShortcut, ctx: HookContext) {
        val repo = repository ?: return
        val ok = repo.start(item)
        ctx.log(Log.INFO, "启动 ${item.key} -> ${if (ok) "已送出" else "失败"}")
    }

    private fun registerUnlockRetry(ctx: HookContext, app: Context) {
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != Intent.ACTION_USER_UNLOCKED) return
                ctx.log(Log.INFO, "指纹快捷：用户已解锁，补查快捷方式与图标")
                preloadAll(ctx, app, force = true)
            }
        }
        runCatching {
            app.registerReceiver(r, IntentFilter(Intent.ACTION_USER_UNLOCKED), null, mainHandler, Context.RECEIVER_EXPORTED)
            unlockReceiver = r
            receiverContext = app
        }.onFailure { ctx.log(Log.WARN, "指纹快捷：注册解锁补查失败", it) }
    }

    // ── 圆形图标绘制 ──────────────────────────────────────────────────

    private fun renderCircle(d: Drawable, sizePx: Int): Bitmap? = try {
        val size = sizePx.coerceIn(48, 512)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val path = Path().apply {
            addCircle(size / 2f, size / 2f, size / 2f, Path.Direction.CW)
        }
        canvas.save()
        canvas.clipPath(path)
        val iw = max(1, d.intrinsicWidth)
        val ih = max(1, d.intrinsicHeight)
        val cover = FanIconPreview.COVER_SCALE * size
        val scale = max(cover / iw, cover / ih)
        val dw = (iw * scale).roundToInt()
        val dh = (ih * scale).roundToInt()
        d.setBounds((size - dw) / 2, (size - dh) / 2, (size + dw) / 2, (size + dh) / 2)
        d.draw(canvas)
        canvas.restore()
        bmp
    } catch (_: Throwable) {
        null
    }

    private fun drawCircleBadge(sizePx: Int, startColor: Int, endColor: Int, glyph: String): Bitmap {
        val size = sizePx.coerceIn(48, 512)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val r = size / 2f
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, size.toFloat(), size.toFloat(), startColor, endColor, Shader.TileMode.CLAMP)
        }
        canvas.drawCircle(r, r, r, fill)
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = size * 0.44f
            typeface = Typeface.DEFAULT_BOLD
        }
        val fm = text.fontMetrics
        canvas.drawText(glyph, r, r - (fm.ascent + fm.descent) / 2f, text)
        return bmp
    }

    // ── hook 工具 ─────────────────────────────────────────────────────

    private fun loadClass(ctx: HookContext, name: String): Class<*>? = try {
        Class.forName(name, false, ctx.classLoader)
    } catch (t: Throwable) {
        ctx.log(Log.WARN, "class not found: $name")
        null
    }

    private fun method(cls: Class<*>, name: String): Method? =
        cls.declaredMethods.firstOrNull { it.name == name && it.parameterTypes.isEmpty() }

    private fun missing(what: String, ctx: HookContext): InstallReport {
        ctx.log(Log.WARN, "FOD 落点缺失：$what，指纹快捷不装")
        return InstallReport(0, missing = listOf(what))
    }

    private inline fun hookOrNull(
        ctx: HookContext,
        m: Method,
        crossinline body: (XposedInterface.Chain) -> Any?,
    ): XposedInterface.HookHandle? = try {
        val h = ctx.module.hook(m).intercept { chain ->
            try {
                body(chain)
            } catch (t: Throwable) {
                ctx.log(Log.ERROR, "指纹快捷 hook ${m.name} 异常，已忽略本次", t)
                chain.proceed()
            }
        }
        track(h)
        ctx.log(Log.INFO, "hooked ${m.declaringClass.simpleName}#${m.name}")
        h
    } catch (t: Throwable) {
        ctx.log(Log.WARN, "hook ${m.declaringClass.simpleName}#${m.name} 失败", t)
        null
    }

    private const val RELOAD_MIN_INTERVAL_MS = 30_000L
    private const val FOD_ICON_PX = 192
}
