package io.github.kotoriinsky.tsuzuri.hook.feature.smallwindow

import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.util.Log
import android.view.SurfaceControl
import android.view.View
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.FreeformEnhance
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 超级岛下拉小窗丝滑动画优化（SystemUI 侧，归属 [Catalog.FREEFORM_ENHANCE] 的 `smooth_island_anim`）：
 *
 * 针对实测与反编译 `DynamicIslandWindowAnimController` / `DynamicWindowAnimator` 的五处卡顿与硬切根因：
 *  1. **消除松手到展开之间的掉频/延迟**：原生仅在回调入口做 200ms 默认模式 boost，尚未进入展开动画即失效。
 *     我们在 `openFreeform` 与 `onRemoteAnimStart` 两处触发高主频 CPU/GPU boost 及主线程/渲染线程提权，
 *     覆盖「松手 → PendingIntent 启动 → 首帧 → 弹簧展开」完整窗口；
 *  2. **修复非等比拉伸变形**：原生 `access$freeformAnimDoing` 仅在 `scaleX >= scaleY` 时统一缩放比，
 *     套用自定义/Flyme 小窗比例出现 `scaleX < scaleY` 时会被非等比拉伸并在收尾弹回。改为恒定等比缩放
 *     `s = max(scaleX, scaleY)` + 精确裁剪与 `cornerRadius = animRadius / s`，落地零跳变；
 *  3. **柔顺弹簧曲线与无缝交叉淡入淡出**：替换偏硬的 `(0.95, 0.35)` 为 `(0.86, 0.40)` / `(0.88, 0.38)`，
 *     去掉小窗首帧 50ms 延迟与 `alpha=1` 突兀闪切，改为从 `0.08 → 1.0` 与岛身 `1.0 → 0.0` 丝滑交接；
 *  4. **对齐真实小窗圆角**：读取 `MiuiMultiWindowUtils.getFreeformRoundCorner(context)` 替代写死的 `18dp`，
 *     避免动画收尾移交 WM Shell 时边框/圆角闪烁；
 *  5. **防视频类应用提前撤岛硬切**（如 B站国内版/国际版回到前台 ~50ms 即停 `BackgroundMusicService` 取消通知）：
 *     原生在 `openFreeform` 发出到 `onRemoteAnimStart` 到达之间没有延寿保护，一旦应用自撤通知或媒体会话，
 *     `DynamicIslandController` 收到 `action_back_remove_island` 会直接把 `runner.hadBeenRemoved = true`
 *     并 `finishFreeformAnim()` 砍死动画导致硬切闪现。
 *     我们在 `openFreeform` 至 `onAnimComplete`/`fail`/`timeout`（最长 1600ms 兜底）内为目标包提供
 *     通知延寿 + 延迟撤岛回放 + `onAnimationStart` 首帧防闪现，动画结束后立即回放原删除调用，零残留。
 */
internal object DynamicIslandFreeformAnimPolish {

    private const val TAG = "FP-IslandAnim"

    private const val ANIM_CTRL_CLS = "com.android.systemui.statusbar.notification.DynamicIslandWindowAnimController"
    private const val ISLAND_CTRL_CLS = "com.android.systemui.statusbar.notification.DynamicIslandController"
    private const val LIFETIME_EXTENDER_CLS =
        "com.android.systemui.statusbar.notification.policy.DynamicIslandLifetimeController\$lifetimeExtender\$1"
    private const val MEDIA_ISLAND_CTRL_CLS =
        "com.android.systemui.statusbar.notification.mediaisland.MiuiIslandMediaControllerImpl"
    private const val ON_REMOTE_START_CLS =
        "com.android.systemui.statusbar.notification.DynamicIslandWindowAnimController\$openFreeform\$1\$onRemoteAnimStart\$1"
    private const val ON_TIMEOUT_CLS =
        "com.android.systemui.statusbar.notification.DynamicIslandWindowAnimController\$openFreeform\$1\$onTimeout\$1"
    private const val RUNNER_CLS =
        "com.android.systemui.statusbar.notification.anim.DynamicIslandAnimationRunner"
    private const val DYN_ANIMATOR_CLS = "com.android.systemui.statusbar.notification.DynamicWindowAnimator"
    private const val BOOST_HELPER_CLS = "com.miui.utils.BoostHelper"
    private const val EASE_MANAGER_CLS = "miuix.animation.utils.EaseManager"
    private const val MULTI_WINDOW_UTILS_CLS = "android.util.MiuiMultiWindowUtils"

    private const val LOG_LIMIT = 24
    private const val OPEN_PROTECT_TIMEOUT_MS = 1600L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val polishedHits = AtomicInteger()
    private val shieldHits = AtomicInteger()
    private val errors = AtomicInteger()

    /** 正在等待或播放超级岛下拉展开动画的包保护表（key = packageName）。 */
    private val protectedOpens = ConcurrentHashMap<String, ProtectEntry>()

    private val replayingMediaRemove = ThreadLocal<Boolean>()
    private val replayingIslandRemove = ThreadLocal<Boolean>()

    @Volatile
    private var refs: Refs? = null

    @Volatile
    private var shieldRefs: ShieldRefs? = null

    @Volatile
    private var broken = false

    fun install(ctx: HookContext, track: (XposedInterface.HookHandle) -> Unit): Int {
        var count = 0
        count += hookOpenFreeformBoost(ctx, track)
        count += hookOnRemoteAnimStart(ctx, track)
        count += hookFreeformAnimDoing(ctx, track)
        count += hookOpenEndReleases(ctx, track)
        count += hookLifetimeExtender(ctx, track)
        count += hookMediaIslandRemove(ctx, track)
        count += hookIslandViewRemove(ctx, track)
        count += hookRunnerFirstFrameHide(ctx, track)
        return count
    }

    fun reset() {
        val entries = ArrayList(protectedOpens.values)
        protectedOpens.clear()
        for (entry in entries) {
            mainHandler.removeCallbacks(entry.timeoutTask)
        }
        refs = null
        shieldRefs = null
        broken = false
        polishedHits.set(0)
        shieldHits.set(0)
        errors.set(0)
    }

    private fun isEnabled(): Boolean {
        val prefs = HookRegistry.prefs()
        return prefs.isEnabled(Catalog.FREEFORM_ENHANCE) &&
            FreeformEnhance.from(prefs).smoothIslandAnim
    }

    /** 1. 松手触发 `openFreeform` 时立刻高优提频并开启防提前撤岛保护期。 */
    private fun hookOpenFreeformBoost(ctx: HookContext, track: (XposedInterface.HookHandle) -> Unit): Int {
        val cls = runCatching { ctx.classLoader.loadClass(ANIM_CTRL_CLS) }.getOrNull() ?: return 0
        val method = cls.declaredMethods.firstOrNull {
            it.name == "openFreeform" && it.parameterTypes.size == 2
        } ?: return 0
        method.isAccessible = true

        return runCatching {
            track(
                ctx.module.hook(method).intercept { chain ->
                    if (!broken && isEnabled()) {
                        val pkg = chain.args.firstOrNull() as? String
                        if (!pkg.isNullOrBlank()) {
                            beginOpenProtect(ctx, pkg)
                        }
                        runCatching {
                            val r = refs ?: resolve(ctx)
                            val ctrl = chain.thisObject
                            if (r != null && ctrl != null) {
                                val view = (r.ctrlFakeView.get(ctrl) as? View)
                                    ?: (r.ctrlIslandView.get(ctrl) as? View)
                                boostRelease(r, view, cpuMs = 800L, gpuMs = 650L)
                            }
                        }
                    }
                    chain.proceed()
                },
            )
            1
        }.onFailure {
            ctx.log(Log.WARN, "[$TAG] hook openFreeform boost 失败", it)
        }.getOrDefault(0)
    }

    /** 2. `onRemoteAnimStart` 同一主线程消息内重配更丝滑的弹簧曲线、初始交叉淡入与真实小窗圆角。 */
    private fun hookOnRemoteAnimStart(ctx: HookContext, track: (XposedInterface.HookHandle) -> Unit): Int {
        val cls = runCatching { ctx.classLoader.loadClass(ON_REMOTE_START_CLS) }.getOrNull() ?: return 0
        val runMethod = cls.declaredMethods.firstOrNull {
            it.name == "run" && it.parameterTypes.isEmpty()
        } ?: return 0
        runMethod.isAccessible = true

        return runCatching {
            track(
                ctx.module.hook(runMethod).intercept { chain ->
                    if (broken || !isEnabled()) return@intercept chain.proceed()
                    val self = chain.thisObject ?: return@intercept chain.proceed()
                    val r = refs ?: resolve(ctx) ?: return@intercept chain.proceed()
                    val classId = runCatching { r.startClassId.getInt(self) }.getOrDefault(-1)
                    if (classId != 0) return@intercept chain.proceed()

                    val ctrl = runCatching { r.startThis0.get(self) }.getOrNull()
                    if (ctrl != null) {
                        val view = (r.ctrlFakeView.get(ctrl) as? View)
                            ?: (r.ctrlIslandView.get(ctrl) as? View)
                        boostRelease(r, view, cpuMs = 650L, gpuMs = 550L)
                    }

                    val res = chain.proceed()

                    if (ctrl != null) {
                        runCatching {
                            retargetSilkySpring(ctx, r, ctrl)
                        }.onFailure { t ->
                            if (errors.incrementAndGet() <= LOG_LIMIT) {
                                ctx.log(Log.WARN, "[$TAG] 重配超级岛下拉弹簧降级", t)
                            }
                        }
                    }
                    res
                },
            )
            1
        }.onFailure {
            ctx.log(Log.WARN, "[$TAG] hook onRemoteAnimStart 失败", it)
        }.getOrDefault(0)
    }

    /** 3. 接管 `FREEFORM_PULL_TO_OPEN` 帧更新，修复非等比拉伸与圆角交接跳变。 */
    private fun hookFreeformAnimDoing(ctx: HookContext, track: (XposedInterface.HookHandle) -> Unit): Int {
        val cls = runCatching { ctx.classLoader.loadClass(ANIM_CTRL_CLS) }.getOrNull() ?: return 0
        val method = cls.declaredMethods.firstOrNull {
            it.name == "access\$freeformAnimDoing" && it.parameterTypes.size == 1
        } ?: return 0
        method.isAccessible = true

        return runCatching {
            track(
                ctx.module.hook(method).intercept { chain ->
                    if (broken || !isEnabled()) return@intercept chain.proceed()
                    val ctrl = chain.args.firstOrNull() ?: return@intercept chain.proceed()
                    val r = refs ?: resolve(ctx) ?: return@intercept chain.proceed()
                    val stateName = (r.ctrlAnimState.get(ctrl) as? Enum<*>)?.name
                    if (stateName != "FREEFORM_PULL_TO_OPEN") {
                        return@intercept chain.proceed()
                    }
                    val handled = runCatching {
                        applyUniformFreeformFrame(r, ctrl)
                    }.onFailure { t ->
                        if (errors.incrementAndGet() <= LOG_LIMIT) {
                            ctx.log(Log.WARN, "[$TAG] 等比帧更新降级，回退系统原逻辑", t)
                        }
                    }.getOrDefault(false)
                    if (handled) null else chain.proceed()
                },
            )
            1
        }.onFailure {
            ctx.log(Log.WARN, "[$TAG] hook access\$freeformAnimDoing 失败", it)
        }.getOrDefault(0)
    }

    /** 4. 动画完成 / 启动失败 / 超时出口：立刻解除防撤岛保护并回放暂存的删岛事件。 */
    private fun hookOpenEndReleases(ctx: HookContext, track: (XposedInterface.HookHandle) -> Unit): Int {
        var count = 0
        val ctrlCls = runCatching { ctx.classLoader.loadClass(ANIM_CTRL_CLS) }.getOrNull()
        if (ctrlCls != null) {
            val onComplete = ctrlCls.declaredMethods.firstOrNull {
                it.name == "onAnimComplete" && it.parameterTypes.isEmpty()
            }
            if (onComplete != null) {
                onComplete.isAccessible = true
                runCatching {
                    track(
                        ctx.module.hook(onComplete).intercept { chain ->
                            val res = chain.proceed()
                            val self = chain.thisObject
                            if (self != null && protectedOpens.isNotEmpty()) {
                                val pkg = packageOfCtrl(ctx, self)
                                if (pkg != null && protectedOpens.containsKey(pkg)) {
                                    releaseOpenProtect(ctx, pkg, "onAnimComplete")
                                }
                            }
                            res
                        },
                    )
                    count++
                }.onFailure { ctx.log(Log.WARN, "[$TAG] hook onAnimComplete 失败", it) }
            }

            val onFail = ctrlCls.declaredMethods.firstOrNull {
                it.name == "onOpenFreeformFail" && it.parameterTypes.size == 1
            }
            if (onFail != null) {
                onFail.isAccessible = true
                runCatching {
                    track(
                        ctx.module.hook(onFail).intercept { chain ->
                            val res = chain.proceed()
                            val self = chain.thisObject
                            if (self != null && protectedOpens.isNotEmpty()) {
                                val pkg = packageOfCtrl(ctx, self)
                                if (pkg != null && protectedOpens.containsKey(pkg)) {
                                    releaseOpenProtect(ctx, pkg, "onOpenFreeformFail")
                                }
                            }
                            res
                        },
                    )
                    count++
                }.onFailure { ctx.log(Log.WARN, "[$TAG] hook onOpenFreeformFail 失败", it) }
            }
        }

        val timeoutCls = runCatching { ctx.classLoader.loadClass(ON_TIMEOUT_CLS) }.getOrNull()
        val timeoutRun = timeoutCls?.declaredMethods?.firstOrNull {
            it.name == "run" && it.parameterTypes.isEmpty()
        }
        if (timeoutRun != null) {
            timeoutRun.isAccessible = true
            runCatching {
                track(
                    ctx.module.hook(timeoutRun).intercept { chain ->
                        val res = chain.proceed()
                        val self = chain.thisObject
                        if (self != null && protectedOpens.isNotEmpty()) {
                            runCatching {
                                val sr = shieldRefs ?: resolveShield(ctx)
                                val classId = sr?.timeoutClassId?.getInt(self) ?: -1
                                if (classId == 0) {
                                    val ctrl = sr?.timeoutThis0?.get(self)
                                    val pkg = ctrl?.let { packageOfCtrl(ctx, it) }
                                    if (pkg != null && protectedOpens.containsKey(pkg)) {
                                        releaseOpenProtect(ctx, pkg, "runnerTimeout")
                                    }
                                }
                            }
                        }
                        res
                    },
                )
                count++
            }.onFailure { ctx.log(Log.WARN, "[$TAG] hook onTimeout 失败", it) }
        }
        return count
    }

    /**
     * 5. 通知生命周期防提前撤销：
     *    B站等视频类应用拉到前台 ~50ms 即停 `BackgroundMusicService` 并取消媒体通知；
     *    若此时还没收到 `onRemoteAnimStart`，SystemUI 原生 `DynamicIslandLifetimeController` 尚未标记
     *    `isDynamicIslandWindowAnimating=true`，会放行通知立刻消失。我们在保护期内预先写入该标记，
     *    走系统原生延寿机制，动画结束后由 `releaseOpenProtect` 调原生 `onWindowAnimEnd` 释放。
     */
    private fun hookLifetimeExtender(ctx: HookContext, track: (XposedInterface.HookHandle) -> Unit): Int {
        val cls = runCatching { ctx.classLoader.loadClass(LIFETIME_EXTENDER_CLS) }.getOrNull() ?: return 0
        val method = cls.declaredMethods.firstOrNull {
            it.name == "maybeExtendLifetime" && it.parameterTypes.size == 2
        } ?: return 0
        method.isAccessible = true

        return runCatching {
            track(
                ctx.module.hook(method).intercept { chain ->
                    if (!broken && isEnabled() && protectedOpens.isNotEmpty()) {
                        runCatching {
                            val sr = shieldRefs ?: resolveShield(ctx)
                            val self = chain.thisObject
                            val entry = chain.args.firstOrNull()
                            if (sr != null && self != null && entry != null) {
                                val sbn = sr.notifEntrySbn?.get(entry) as? StatusBarNotification
                                val pkg = sbn?.packageName
                                val key = sbn?.key
                                val protect = pkg?.let { activeProtectOf(it) }
                                if (protect != null && !key.isNullOrEmpty()) {
                                    val lifetimeCtrl = sr.extenderThis0?.get(self)
                                    @Suppress("UNCHECKED_CAST")
                                    val animMap = lifetimeCtrl?.let {
                                        sr.lifetimeAnimMap?.get(it) as? MutableMap<Any?, Any?>
                                    }
                                    if (lifetimeCtrl != null && animMap != null && animMap[key] != true) {
                                        animMap[key] = true
                                        protect.forcedLifetimeKeys.add(ForcedLifetime(lifetimeCtrl, key))
                                        if (shieldHits.incrementAndGet() <= LOG_LIMIT) {
                                            ctx.log(Log.INFO, "[$TAG] 延寿通知防硬切：pkg=$pkg key=$key")
                                        }
                                    }
                                }
                            }
                        }
                    }
                    chain.proceed()
                },
            )
            1
        }.onFailure {
            ctx.log(Log.WARN, "[$TAG] hook DynamicIslandLifetimeController 失败", it)
        }.getOrDefault(0)
    }

    /** 6. 媒体超级岛防提前删岛：保护期内暂存 `removeDynamicIslandView`，动画结束后再回放。 */
    private fun hookMediaIslandRemove(ctx: HookContext, track: (XposedInterface.HookHandle) -> Unit): Int {
        val cls = runCatching { ctx.classLoader.loadClass(MEDIA_ISLAND_CTRL_CLS) }.getOrNull() ?: return 0
        val method = cls.declaredMethods.firstOrNull {
            it.name.startsWith("removeDynamicIslandView") &&
                it.parameterTypes.size == 2 &&
                it.parameterTypes[0] == String::class.java &&
                it.parameterTypes[1] == Boolean::class.javaPrimitiveType
        } ?: return 0
        method.isAccessible = true

        return runCatching {
            track(
                ctx.module.hook(method).intercept { chain ->
                    if (replayingMediaRemove.get() == true || broken || !isEnabled() || protectedOpens.isEmpty()) {
                        return@intercept chain.proceed()
                    }
                    val self = chain.thisObject ?: return@intercept chain.proceed()
                    val key = chain.args.getOrNull(0) as? String ?: return@intercept chain.proceed()
                    val hasAnim = (chain.args.getOrNull(1) as? Boolean) ?: true
                    val pkg = extractPkgFromNotifKey(key) ?: mediaTopPkg(ctx, self)
                    val protect = pkg?.let { activeProtectOf(it) }
                    if (protect != null) {
                        if (protect.deferredMediaRemovals.none { it.key == key }) {
                            protect.deferredMediaRemovals.add(DeferredMediaRemove(self, method, key, hasAnim))
                        }
                        if (shieldHits.incrementAndGet() <= LOG_LIMIT) {
                            ctx.log(Log.INFO, "[$TAG] 暂缓媒体超级岛移除防硬切：pkg=$pkg key=$key")
                        }
                        return@intercept null
                    }
                    chain.proceed()
                },
            )
            1
        }.onFailure {
            ctx.log(Log.WARN, "[$TAG] hook MiuiIslandMediaControllerImpl#removeDynamicIslandView 失败", it)
        }.getOrDefault(0)
    }

    /** 7. 兜底拦截 `action_back_remove_island`：防止插件在动画开始前/中途砍死 runner 并置 `hadBeenRemoved=true`。 */
    private fun hookIslandViewRemove(ctx: HookContext, track: (XposedInterface.HookHandle) -> Unit): Int {
        val cls = runCatching { ctx.classLoader.loadClass(ISLAND_CTRL_CLS) }.getOrNull() ?: return 0
        val method = cls.declaredMethods.firstOrNull {
            it.name == "onIslandViewChanged" &&
                it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == Bundle::class.java
        } ?: return 0
        method.isAccessible = true

        return runCatching {
            track(
                ctx.module.hook(method).intercept { chain ->
                    if (replayingIslandRemove.get() == true || broken || !isEnabled() || protectedOpens.isEmpty()) {
                        return@intercept chain.proceed()
                    }
                    val self = chain.thisObject ?: return@intercept chain.proceed()
                    val bundle = chain.args.firstOrNull() as? Bundle ?: return@intercept chain.proceed()
                    if (bundle.getString("action_key") != "action_back_remove_island") {
                        return@intercept chain.proceed()
                    }
                    val pkg = bundle.getString("extra_back_add_island_pkg")
                    val protect = pkg?.let { activeProtectOf(it) }
                    if (protect != null) {
                        protect.deferredIslandRemoves.add(DeferredIslandRemove(self, method, Bundle(bundle)))
                        if (shieldHits.incrementAndGet() <= LOG_LIMIT) {
                            ctx.log(
                                Log.INFO,
                                "[$TAG] 暂缓 action_back_remove_island 防砍断动画：pkg=$pkg key=${bundle.getString("extra_back_add_island_key")}",
                            )
                        }
                        return@intercept null
                    }
                    chain.proceed()
                },
            )
            1
        }.onFailure {
            ctx.log(Log.WARN, "[$TAG] hook DynamicIslandController#onIslandViewChanged 失败", it)
        }.getOrDefault(0)
    }

    /**
     * 8. 消除 `mode == 0`（MODE_OPENING）首帧全尺寸闪现：
     *    原生 `toRemoteTransition$1#startAnimation` 只给 `mode == 2` 的 leash 设了 `alpha = 0f`，
     *    `mode == 0` 在跨线程切回主线程 `onRemoteAnimStart` 前会闪一帧不透明小窗。
     */
    private fun hookRunnerFirstFrameHide(ctx: HookContext, track: (XposedInterface.HookHandle) -> Unit): Int {
        val cls = runCatching { ctx.classLoader.loadClass(RUNNER_CLS) }.getOrNull() ?: return 0
        val method = cls.declaredMethods.firstOrNull {
            it.name == "onAnimationStart" && it.parameterTypes.size == 5
        } ?: return 0
        method.isAccessible = true

        return runCatching {
            track(
                ctx.module.hook(method).intercept { chain ->
                    if (!broken && isEnabled()) {
                        runCatching {
                            val r = refs ?: resolve(ctx)
                            val sr = shieldRefs ?: resolveShield(ctx)
                            val targets = chain.args.getOrNull(1) as? Array<*>
                            if (r != null && sr != null && targets != null) {
                                for (t in targets) {
                                    if (t == null) continue
                                    val mode = sr.remoteTargetMode?.getInt(t) ?: -1
                                    if (mode == 0 || mode == 2) {
                                        val leash = r.remoteTargetLeash.get(t) as? SurfaceControl
                                        if (leash != null && leash.isValid) {
                                            SurfaceControl.Transaction().use { tx ->
                                                tx.setAlpha(leash, 0f).apply()
                                            }
                                        }
                                        break
                                    }
                                }
                            }
                        }
                    }
                    chain.proceed()
                },
            )
            1
        }.onFailure {
            ctx.log(Log.WARN, "[$TAG] hook DynamicIslandAnimationRunner#onAnimationStart 失败", it)
        }.getOrDefault(0)
    }

    private fun beginOpenProtect(ctx: HookContext, pkg: String) {
        val prev = protectedOpens.remove(pkg)
        if (prev != null) {
            mainHandler.removeCallbacks(prev.timeoutTask)
            flushProtectEntry(ctx, pkg, prev, "superseded")
        }
        val entry = ProtectEntry(
            pkg = pkg,
            deadlineUptimeMs = SystemClock.uptimeMillis() + OPEN_PROTECT_TIMEOUT_MS,
            timeoutTask = Runnable { releaseOpenProtect(ctx, pkg, "timeout_guard") },
        )
        protectedOpens[pkg] = entry
        mainHandler.postDelayed(entry.timeoutTask, OPEN_PROTECT_TIMEOUT_MS)
    }

    private fun activeProtectOf(pkg: String): ProtectEntry? {
        val entry = protectedOpens[pkg] ?: return null
        if (SystemClock.uptimeMillis() > entry.deadlineUptimeMs) {
            return null
        }
        return entry
    }

    private fun releaseOpenProtect(ctx: HookContext, pkg: String, reason: String) {
        val entry = protectedOpens.remove(pkg) ?: return
        mainHandler.removeCallbacks(entry.timeoutTask)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            flushProtectEntry(ctx, pkg, entry, reason)
        } else {
            mainHandler.post { flushProtectEntry(ctx, pkg, entry, reason) }
        }
    }

    private fun flushProtectEntry(ctx: HookContext, pkg: String, entry: ProtectEntry, reason: String) {
        val sr = shieldRefs ?: resolveShield(ctx)
        val totalDeferred = entry.forcedLifetimeKeys.size +
            entry.deferredMediaRemovals.size +
            entry.deferredIslandRemoves.size
        if (totalDeferred == 0) return

        // 1. 释放延寿的通知（与原生 DynamicIslandLifetimeController$1#onWindowAnimEnd 逻辑一致）
        for (item in entry.forcedLifetimeKeys) {
            runCatching {
                @Suppress("UNCHECKED_CAST")
                val animMap = sr?.lifetimeAnimMap?.get(item.lifetimeCtrl) as? MutableMap<Any?, Any?>
                animMap?.remove(item.key)
                endForcedLifetimeForKey(sr, item.lifetimeCtrl, item.key)
            }
        }
        entry.forcedLifetimeKeys.clear()

        // 2. 回放被暂缓的媒体超级岛移除（若当前已切回该 key 且正在播放则不误删）
        if (entry.deferredMediaRemovals.isNotEmpty()) {
            val prevReplay = replayingMediaRemove.get() == true
            replayingMediaRemove.set(true)
            try {
                for (item in entry.deferredMediaRemovals) {
                    runCatching {
                        val curKey = sr?.mediaCurrentKey?.get(item.controller) as? String
                        val topData = sr?.mediaTopData?.get(item.controller)
                        val topKey = topData?.let { sr.mediaDataNotifKey?.get(it) as? String }
                        val topPlaying = topData?.let { sr.mediaDataIsPlaying?.get(it) as? Boolean } == true
                        val stillActiveSameKey = topKey == item.key && topPlaying
                        if (!stillActiveSameKey && (curKey == null || curKey == item.key)) {
                            item.method.invoke(item.controller, item.key, item.hasAnim)
                        }
                    }
                }
            } finally {
                if (prevReplay) replayingMediaRemove.set(true) else replayingMediaRemove.remove()
            }
            entry.deferredMediaRemovals.clear()
        }

        // 3. 回放被暂缓的 action_back_remove_island，完整清理 ElementSurface 与控制器映射
        if (entry.deferredIslandRemoves.isNotEmpty()) {
            val prevReplay = replayingIslandRemove.get() == true
            replayingIslandRemove.set(true)
            try {
                for (item in entry.deferredIslandRemoves) {
                    runCatching { item.method.invoke(item.controller, item.bundle) }
                }
            } finally {
                if (prevReplay) replayingIslandRemove.set(true) else replayingIslandRemove.remove()
            }
            entry.deferredIslandRemoves.clear()
        }

        if (shieldHits.incrementAndGet() <= LOG_LIMIT) {
            ctx.log(Log.INFO, "[$TAG] 动画收尾($reason)，已回放 $totalDeferred 条暂缓撤岛事件：pkg=$pkg")
        }
    }

    private fun endForcedLifetimeForKey(sr: ShieldRefs?, lifetimeCtrl: Any, key: String) {
        if (sr == null) return
        val endEntryMethod = sr.lifetimeOnEndEntry ?: return
        val extendMap = sr.lifetimeExtendEntry?.get(lifetimeCtrl) as? MutableMap<*, *> ?: return
        val target = ArrayList(extendMap.keys).firstOrNull { entry ->
            val sbn = entry?.let { sr.notifEntrySbn?.get(it) as? StatusBarNotification }
            sbn?.key == key
        } ?: return
        val cancelRun = extendMap.remove(target) as? Runnable
        cancelRun?.run()
        endEntryMethod.invoke(lifetimeCtrl, target)
    }

    private fun packageOfCtrl(ctx: HookContext, ctrl: Any): String? = runCatching {
        val sr = shieldRefs ?: resolveShield(ctx)
        sr?.ctrlPackageName?.get(ctrl) as? String
    }.getOrNull()

    private fun mediaTopPkg(ctx: HookContext, mediaCtrl: Any): String? = runCatching {
        val sr = shieldRefs ?: resolveShield(ctx)
        val top = sr?.mediaTopData?.get(mediaCtrl) ?: return null
        sr.mediaDataPkg?.get(top) as? String
    }.getOrNull()

    private fun extractPkgFromNotifKey(key: String): String? {
        val parts = key.split('|')
        return if (parts.size >= 2 && parts[1].isNotEmpty()) parts[1] else null
    }

    private fun retargetSilkySpring(ctx: HookContext, r: Refs, ctrl: Any) {
        val endRect = r.ctrlFreeformRect.get(ctrl) as? Rect ?: return
        if (endRect.isEmpty) return

        val context = r.ctrlContext.get(ctrl) as? Context
        val realRadius = resolveFreeformCornerRadiusPx(r, context)
            ?: r.ctrlFreeformRadius.getInt(ctrl).toFloat()
        r.ctrlFreeformRadius.setInt(ctrl, realRadius.roundToInt())

        val dynAnim = r.ctrlDynAnimator.get(ctrl) ?: return
        val stateStyle = r.dynGetAnim.invoke(dynAnim) ?: return
        val baseConfig = r.ctrlWindowAnimConfig.get(ctrl) ?: return

        // 从 0.08 柔和淡入并轻量去模糊，避免首帧 alpha=1 突兀切入与 50ms 死停顿
        val setToArgs = arrayOf<Any>(
            r.propAlphaFreeform, 0.08f,
            r.propBlurFreeform, 32f,
        )
        r.stateSetTo.invoke(stateStyle, setToArgs)

        // 配置柔顺高跟手弹簧：位置 (0.86, 0.40) + 尺寸/圆角 (0.88, 0.38) + 无延迟交叉淡入淡出
        val posEase = r.easeGetStyle.invoke(null, -2, floatArrayOf(0.86f, 0.40f))
        val sizeEase = r.easeGetStyle.invoke(null, -2, floatArrayOf(0.88f, 0.38f))
        val islandFadeEase = r.easeGetStyle.invoke(null, -2, floatArrayOf(0.96f, 0.24f))
        val appFadeEase = r.easeGetStyle.invoke(null, -2, floatArrayOf(0.95f, 0.28f))
        val appBlurEase = r.easeGetStyle.invoke(null, -2, floatArrayOf(0.95f, 0.30f))
        val emptyFloats = FloatArray(0)

        var cfg = r.cfgSetEase.invoke(baseConfig, posEase)
        cfg = r.cfgSetSpecial.invoke(cfg, r.propWidth, sizeEase, emptyFloats)
        cfg = r.cfgSetSpecial.invoke(cfg, r.propHeight, sizeEase, emptyFloats)
        cfg = r.cfgSetSpecial.invoke(cfg, r.propRadius, sizeEase, emptyFloats)
        cfg = r.cfgSetSpecial.invoke(cfg, r.propAlpha, islandFadeEase, emptyFloats)
        cfg = r.cfgSetSpecial.invoke(cfg, r.propShadowAlpha, islandFadeEase, emptyFloats)
        cfg = r.cfgSetSpecial.invoke(cfg, r.propBlur, islandFadeEase, emptyFloats)
        cfg = r.cfgSetSpecialDelay.invoke(cfg, r.propAlphaFreeform, appFadeEase, 0L, emptyFloats)
        cfg = r.cfgSetSpecialDelay.invoke(cfg, r.propBlurFreeform, appBlurEase, 0L, emptyFloats)

        val toArgs = arrayOf<Any>(
            r.propAlpha, 0.0f,
            r.propCenterX, endRect.exactCenterX(),
            r.propCenterY, endRect.exactCenterY(),
            r.propWidth, endRect.width().toFloat(),
            r.propHeight, endRect.height().toFloat(),
            r.propRadius, realRadius,
            r.propBlur, 48.0f,
            r.propAlphaFreeform, 1.0f,
            r.propBlurFreeform, 0.0f,
            r.propShadowAlpha, 0.0f,
            cfg,
        )
        r.stateTo.invoke(stateStyle, toArgs)

        if (polishedHits.incrementAndGet() <= LOG_LIMIT) {
            ctx.log(
                Log.INFO,
                "[$TAG] 超级岛下拉小窗动画已应用丝滑曲线 end=$endRect radius=${realRadius.roundToInt()}px",
            )
        }
    }

    private fun applyUniformFreeformFrame(r: Refs, ctrl: Any): Boolean {
        val runner = r.ctrlRunner.get(ctrl) ?: return false
        val target = r.runnerOpeningTarget.get(runner) ?: return false
        val leash = r.remoteTargetLeash.get(target) as? SurfaceControl ?: return false
        if (!leash.isValid) return false

        val bounds = r.runnerOpeningBounds.get(runner) as? Rect ?: return false
        if (bounds.width() <= 0 || bounds.height() <= 0) return false
        val freeFormScale = r.runnerFreeformScale.getFloat(runner).takeIf { it.isFinite() && it > 0.05f } ?: 1f

        val anim = r.ctrlDynAnimator.get(ctrl) ?: return false
        val alpha = r.animAlphaFreeform.getFloat(anim).coerceIn(0f, 1f)
        val cx = r.animCenterX.getFloat(anim)
        val cy = r.animCenterY.getFloat(anim)
        val w = r.animWidth.getFloat(anim).coerceAtLeast(1f)
        val h = r.animHeight.getFloat(anim).coerceAtLeast(1f)
        val radius = r.animRadius.getFloat(anim).coerceAtLeast(0f)

        val sx = (w / bounds.width().toFloat()) * freeFormScale
        val sy = (h / bounds.height().toFloat()) * freeFormScale
        // 始终等比缩放（取较大轴，另一轴用 windowCrop 裁剪），杜绝套用 Flyme/自定义比例时画面压扁拉伸
        val scale = max(sx, sy).coerceAtLeast(0.001f)
        val cropW = (w / scale).roundToInt().coerceAtLeast(1)
        val cropH = (h / scale).roundToInt().coerceAtLeast(1)
        val surfaceCorner = (radius / scale).coerceAtLeast(0f)

        val posX = cx - w * 0.5f
        val posY = cy - h * 0.5f

        val tx = SurfaceControl.Transaction()
        tx.setAlpha(leash, alpha)
            .setPosition(leash, posX, posY)
            .setScale(leash, scale, scale)
        r.txSetWindowCrop.invoke(tx, leash, Rect(0, 0, cropW, cropH))
        applyCornerRadius(r, tx, leash, surfaceCorner)

        val applierView = r.runnerApplierView.get(runner) as? View
        val vri = applierView?.let { runCatching { r.viewGetViewRootImpl.invoke(it) }.getOrNull() }
        val frameCbCls = r.frameDrawingCallbackCls
        if (vri != null &&
            frameCbCls != null &&
            r.vriRegisterRtFrameCallback != null &&
            r.vriMergeWithNextTransaction != null &&
            r.vriGetSurfaceControl != null
        ) {
            val cb = Proxy.newProxyInstance(frameCbCls.classLoader, arrayOf(frameCbCls)) { proxy, method, args ->
                when (method.name) {
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    "toString" -> "TsuzuriIslandFrameCb"
                    "onFrameDraw" -> {
                        val frame = (args?.lastOrNull() as? Long) ?: 0L
                        try {
                            val vriSc = r.vriGetSurfaceControl.invoke(vri) as? SurfaceControl
                            if (vriSc != null && vriSc.isValid) {
                                r.vriMergeWithNextTransaction.invoke(vri, tx, frame)
                            } else {
                                tx.apply()
                            }
                        } catch (_: Throwable) {
                            runCatching { tx.apply() }
                        } finally {
                            runCatching { tx.close() }
                        }
                        null
                    }
                    else -> null
                }
            }
            r.vriRegisterRtFrameCallback.invoke(vri, cb)
        } else {
            tx.apply()
            tx.close()
        }
        return true
    }

    private fun applyCornerRadius(r: Refs, tx: SurfaceControl.Transaction, sc: SurfaceControl, radius: Float) {
        if (r.txSetCornerRadius2 != null) {
            runCatching {
                r.txSetCornerRadius2.invoke(tx, sc, radius, radius)
                return
            }
        }
        if (r.txSetCornerRadius1 != null) {
            runCatching {
                r.txSetCornerRadius1.invoke(tx, sc, radius)
            }
        }
    }

    private fun resolveFreeformCornerRadiusPx(r: Refs, context: Context?): Float? {
        if (context == null) return null
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        val raw = runCatching { r.getFreeformRoundCorner?.invoke(null, context) as? Float }.getOrNull()
        if (raw != null && raw.isFinite() && raw in (8f * density)..(44f * density)) {
            return raw
        }
        return null
    }

    private fun boostRelease(r: Refs, view: View?, cpuMs: Long, gpuMs: Long) {
        val helper = runCatching { r.boostGetInstance?.invoke(null) }.getOrNull() ?: return
        runCatching { r.boostIncreasePriority?.invoke(helper, 200L) }
        if (view != null) {
            runCatching { r.boostWithCpuFreq?.invoke(helper, cpuMs, view) }
            runCatching { r.boostWithGpuFreq?.invoke(helper, gpuMs, view) }
        }
    }

    private fun resolve(ctx: HookContext): Refs? = synchronized(this) {
        refs?.let { return it }
        if (broken) return null
        val loader = ctx.classLoader
        return try {
            val ctrlCls = Class.forName(ANIM_CTRL_CLS, false, loader)
            val startCls = Class.forName(ON_REMOTE_START_CLS, false, loader)
            val dynCls = Class.forName(DYN_ANIMATOR_CLS, false, loader)
            val runnerCls = Class.forName(
                "com.android.systemui.statusbar.notification.anim.DynamicIslandAnimationRunner",
                false,
                loader,
            )
            val stateCls = Class.forName("miuix.animation.IStateStyle", false, loader)
            val cfgCls = Class.forName("miuix.animation.base.AnimConfig", false, loader)
            val propCls = Class.forName("miuix.animation.property.FloatProperty", false, loader)
            val easeMgrCls = Class.forName(EASE_MANAGER_CLS, false, loader)
            val easeStyleCls = Class.forName("$EASE_MANAGER_CLS\$EaseStyle", false, loader)
            val boostCls = runCatching { Class.forName(BOOST_HELPER_CLS, false, loader) }.getOrNull()
            val mwCls = runCatching { Class.forName(MULTI_WINDOW_UTILS_CLS, false, loader) }.getOrNull()
            val vriCls = runCatching { Class.forName("android.view.ViewRootImpl", false, loader) }.getOrNull()
            val remoteTargetCls = Class.forName("android.view.RemoteAnimationTarget", false, loader)
            val frameCbCls = runCatching {
                Class.forName("android.graphics.HardwareRenderer\$FrameDrawingCallback", false, loader)
            }.getOrNull()

            fun f(c: Class<*>, name: String): Field = c.getDeclaredField(name).apply { isAccessible = true }

            val txCls = SurfaceControl.Transaction::class.java
            Refs(
                ctrlContext = f(ctrlCls, "context"),
                ctrlFakeView = f(ctrlCls, "fakeView"),
                ctrlIslandView = f(ctrlCls, "islandView"),
                ctrlAnimState = f(ctrlCls, "mAnimState"),
                ctrlFreeformRect = f(ctrlCls, "mFreeformRect"),
                ctrlFreeformRadius = f(ctrlCls, "mFreeformRadius"),
                ctrlDynAnimator = f(ctrlCls, "dynamicWindowAnimator"),
                ctrlWindowAnimConfig = f(ctrlCls, "mWindowAnimConfig"),
                ctrlRunner = f(ctrlCls, "dynamicIslandFreeformAnimationRunner"),
                startClassId = f(startCls, "\$r8\$classId"),
                startThis0 = f(startCls, "this\$0"),
                dynGetAnim = dynCls.getMethod("getAnim"),
                animAlphaFreeform = f(dynCls, "animAlphaFreeform"),
                animCenterX = f(dynCls, "animCenterX"),
                animCenterY = f(dynCls, "animCenterY"),
                animWidth = f(dynCls, "animWidth"),
                animHeight = f(dynCls, "animHeight"),
                animRadius = f(dynCls, "animRadius"),
                propAlpha = f(dynCls, "ANIM_ALPHA").get(null)!!,
                propCenterX = f(dynCls, "ANIM_CENTER_X").get(null)!!,
                propCenterY = f(dynCls, "ANIM_CENTER_Y").get(null)!!,
                propWidth = f(dynCls, "ANIM_WIDTH").get(null)!!,
                propHeight = f(dynCls, "ANIM_HEIGHT").get(null)!!,
                propRadius = f(dynCls, "ANIM_RADIUS").get(null)!!,
                propBlur = f(dynCls, "ANIM_BLUR").get(null)!!,
                propAlphaFreeform = f(dynCls, "ANIM_ALPHA_FREEFORM").get(null)!!,
                propBlurFreeform = f(dynCls, "ANIM_BLUR_FREEFORM").get(null)!!,
                propShadowAlpha = f(dynCls, "ANIM_SHADOW_ALPHA").get(null)!!,
                stateSetTo = stateCls.getMethod("setTo", Array<Any>::class.java),
                stateTo = stateCls.getMethod("to", Array<Any>::class.java),
                easeGetStyle = easeMgrCls.getMethod("getStyle", Int::class.javaPrimitiveType, FloatArray::class.java),
                cfgSetEase = cfgCls.getMethod("setEase", easeStyleCls),
                cfgSetSpecial = cfgCls.getMethod("setSpecial", propCls, easeStyleCls, FloatArray::class.java),
                cfgSetSpecialDelay = cfgCls.getMethod(
                    "setSpecial",
                    propCls,
                    easeStyleCls,
                    Long::class.javaPrimitiveType,
                    FloatArray::class.java,
                ),
                runnerOpeningTarget = f(runnerCls, "openingTarget"),
                runnerOpeningBounds = f(runnerCls, "openingTargetBounds"),
                runnerFreeformScale = f(runnerCls, "freeFormScale"),
                runnerApplierView = f(runnerCls, "transactionApplierView"),
                remoteTargetLeash = remoteTargetCls.getField("leash").apply { isAccessible = true },
                txSetWindowCrop = txCls.getMethod("setWindowCrop", SurfaceControl::class.java, Rect::class.java),
                txSetCornerRadius2 = runCatching {
                    txCls.getMethod(
                        "setCornerRadius",
                        SurfaceControl::class.java,
                        Float::class.javaPrimitiveType,
                        Float::class.javaPrimitiveType,
                    )
                }.getOrNull(),
                txSetCornerRadius1 = runCatching {
                    txCls.getMethod(
                        "setCornerRadius",
                        SurfaceControl::class.java,
                        Float::class.javaPrimitiveType,
                    )
                }.getOrNull(),
                viewGetViewRootImpl = View::class.java.getMethod("getViewRootImpl"),
                frameDrawingCallbackCls = frameCbCls,
                vriGetSurfaceControl = vriCls?.let { runCatching { it.getMethod("getSurfaceControl") }.getOrNull() },
                vriRegisterRtFrameCallback = if (vriCls != null && frameCbCls != null) {
                    runCatching { vriCls.getMethod("registerRtFrameCallback", frameCbCls) }.getOrNull()
                } else {
                    null
                },
                vriMergeWithNextTransaction = vriCls?.let {
                    runCatching {
                        it.getMethod(
                            "mergeWithNextTransaction",
                            SurfaceControl.Transaction::class.java,
                            Long::class.javaPrimitiveType,
                        )
                    }.getOrNull()
                },
                boostGetInstance = boostCls?.let { runCatching { it.getMethod("getInstance") }.getOrNull() },
                boostWithCpuFreq = boostCls?.let {
                    runCatching { it.getMethod("boostWithCpuFreq", Long::class.javaPrimitiveType, View::class.java) }.getOrNull()
                },
                boostWithGpuFreq = boostCls?.let {
                    runCatching { it.getMethod("boostWithGpuFreq", Long::class.javaPrimitiveType, View::class.java) }.getOrNull()
                },
                boostIncreasePriority = boostCls?.let {
                    runCatching { it.getMethod("increaseMainAndRenderThreadPriority", Long::class.javaPrimitiveType) }.getOrNull()
                },
                getFreeformRoundCorner = mwCls?.let {
                    runCatching { it.getMethod("getFreeformRoundCorner", Context::class.java) }.getOrNull()
                },
            ).also { refs = it }
        } catch (t: Throwable) {
            broken = true
            ctx.log(Log.WARN, "[$TAG] 反射成员解析失败，超级岛动画优化停用", t)
            null
        }
    }

    private class Refs(
        val ctrlContext: Field,
        val ctrlFakeView: Field,
        val ctrlIslandView: Field,
        val ctrlAnimState: Field,
        val ctrlFreeformRect: Field,
        val ctrlFreeformRadius: Field,
        val ctrlDynAnimator: Field,
        val ctrlWindowAnimConfig: Field,
        val ctrlRunner: Field,
        val startClassId: Field,
        val startThis0: Field,
        val dynGetAnim: Method,
        val animAlphaFreeform: Field,
        val animCenterX: Field,
        val animCenterY: Field,
        val animWidth: Field,
        val animHeight: Field,
        val animRadius: Field,
        val propAlpha: Any,
        val propCenterX: Any,
        val propCenterY: Any,
        val propWidth: Any,
        val propHeight: Any,
        val propRadius: Any,
        val propBlur: Any,
        val propAlphaFreeform: Any,
        val propBlurFreeform: Any,
        val propShadowAlpha: Any,
        val stateSetTo: Method,
        val stateTo: Method,
        val easeGetStyle: Method,
        val cfgSetEase: Method,
        val cfgSetSpecial: Method,
        val cfgSetSpecialDelay: Method,
        val runnerOpeningTarget: Field,
        val runnerOpeningBounds: Field,
        val runnerFreeformScale: Field,
        val runnerApplierView: Field,
        val remoteTargetLeash: Field,
        val txSetWindowCrop: Method,
        val txSetCornerRadius2: Method?,
        val txSetCornerRadius1: Method?,
        val viewGetViewRootImpl: Method,
        val frameDrawingCallbackCls: Class<*>?,
        val vriGetSurfaceControl: Method?,
        val vriRegisterRtFrameCallback: Method?,
        val vriMergeWithNextTransaction: Method?,
        val boostGetInstance: Method?,
        val boostWithCpuFreq: Method?,
        val boostWithGpuFreq: Method?,
        val boostIncreasePriority: Method?,
        val getFreeformRoundCorner: Method?,
    )

    private fun resolveShield(ctx: HookContext): ShieldRefs = synchronized(this) {
        shieldRefs?.let { return it }
        val loader = ctx.classLoader
        fun optField(cls: Class<*>?, name: String): Field? = cls?.let {
            runCatching { it.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
        }
        val ctrlCls = runCatching { Class.forName(ANIM_CTRL_CLS, false, loader) }.getOrNull()
        val timeoutCls = runCatching { Class.forName(ON_TIMEOUT_CLS, false, loader) }.getOrNull()
        val extCls = runCatching { Class.forName(LIFETIME_EXTENDER_CLS, false, loader) }.getOrNull()
        val lifetimeCls = runCatching {
            Class.forName(
                "com.android.systemui.statusbar.notification.policy.DynamicIslandLifetimeController",
                false,
                loader,
            )
        }.getOrNull()
        val notifEntryCls = runCatching {
            Class.forName(
                "com.android.systemui.statusbar.notification.collection.NotificationEntry",
                false,
                loader,
            )
        }.getOrNull()
        val mediaCtrlCls = runCatching { Class.forName(MEDIA_ISLAND_CTRL_CLS, false, loader) }.getOrNull()
        val mediaDataCls = runCatching {
            Class.forName("com.android.systemui.media.controls.shared.model.MediaData", false, loader)
        }.getOrNull()
        val remoteTargetCls = runCatching { Class.forName("android.view.RemoteAnimationTarget", false, loader) }.getOrNull()

        val onEndEntry = if (lifetimeCls != null && notifEntryCls != null) {
            runCatching {
                lifetimeCls.getDeclaredMethod("onEndLifetimeExtension", notifEntryCls).apply { isAccessible = true }
            }.getOrNull()
        } else {
            null
        }

        return ShieldRefs(
            ctrlPackageName = optField(ctrlCls, "packageName"),
            timeoutClassId = optField(timeoutCls, "\$r8\$classId"),
            timeoutThis0 = optField(timeoutCls, "this\$0"),
            extenderThis0 = optField(extCls, "this\$0"),
            lifetimeAnimMap = optField(lifetimeCls, "isDynamicIslandWindowAnimating"),
            lifetimeExtendEntry = optField(lifetimeCls, "extendEntry"),
            lifetimeOnEndEntry = onEndEntry,
            notifEntrySbn = optField(notifEntryCls, "mSbn"),
            mediaCurrentKey = optField(mediaCtrlCls, "currentKey"),
            mediaTopData = optField(mediaCtrlCls, "topMediaData"),
            mediaDataPkg = optField(mediaDataCls, "packageName"),
            mediaDataNotifKey = optField(mediaDataCls, "notificationKey"),
            mediaDataIsPlaying = optField(mediaDataCls, "isPlaying"),
            remoteTargetMode = remoteTargetCls?.let {
                runCatching { it.getField("mode").apply { isAccessible = true } }.getOrNull()
            },
        ).also { shieldRefs = it }
    }

    private class ShieldRefs(
        val ctrlPackageName: Field?,
        val timeoutClassId: Field?,
        val timeoutThis0: Field?,
        val extenderThis0: Field?,
        val lifetimeAnimMap: Field?,
        val lifetimeExtendEntry: Field?,
        val lifetimeOnEndEntry: Method?,
        val notifEntrySbn: Field?,
        val mediaCurrentKey: Field?,
        val mediaTopData: Field?,
        val mediaDataPkg: Field?,
        val mediaDataNotifKey: Field?,
        val mediaDataIsPlaying: Field?,
        val remoteTargetMode: Field?,
    )

    private class ProtectEntry(
        val pkg: String,
        val deadlineUptimeMs: Long,
        val timeoutTask: Runnable,
        val forcedLifetimeKeys: CopyOnWriteArrayList<ForcedLifetime> = CopyOnWriteArrayList(),
        val deferredMediaRemovals: CopyOnWriteArrayList<DeferredMediaRemove> = CopyOnWriteArrayList(),
        val deferredIslandRemoves: CopyOnWriteArrayList<DeferredIslandRemove> = CopyOnWriteArrayList(),
    )

    private class ForcedLifetime(val lifetimeCtrl: Any, val key: String)

    private class DeferredMediaRemove(
        val controller: Any,
        val method: Method,
        val key: String,
        val hasAnim: Boolean,
    )

    private class DeferredIslandRemove(
        val controller: Any,
        val method: Method,
        val bundle: Bundle,
    )
}
