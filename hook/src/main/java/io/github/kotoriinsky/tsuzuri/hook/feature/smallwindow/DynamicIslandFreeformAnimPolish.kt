package io.github.kotoriinsky.tsuzuri.hook.feature.smallwindow

import android.content.Context
import android.graphics.Rect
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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 超级岛下拉小窗丝滑动画优化（SystemUI 侧，归属 [Catalog.FREEFORM_ENHANCE] 的 `smooth_island_anim`）：
 *
 * 针对实测与反编译 `DynamicIslandWindowAnimController` / `DynamicWindowAnimator` 的四处卡顿与生硬根因：
 *  1. **消除松手到展开之间的掉频/延迟**：原生仅在回调入口做 200ms 默认模式 boost，尚未进入展开动画即失效。
 *     我们在 `openFreeform` 与 `onRemoteAnimStart` 两处触发高主频 CPU/GPU boost 及主线程/渲染线程提权，
 *     覆盖「松手 → PendingIntent 启动 → 首帧 → 弹簧展开」完整窗口；
 *  2. **修复非等比拉伸变形**：原生 `access$freeformAnimDoing` 仅在 `scaleX >= scaleY` 时统一缩放比，
 *     套用自定义/Flyme 小窗比例出现 `scaleX < scaleY` 时会被非等比拉伸并在收尾弹回。改为恒定等比缩放
 *     `s = max(scaleX, scaleY)` + 精确裁剪与 `cornerRadius = animRadius / s`，落地零跳变；
 *  3. **柔顺弹簧曲线与无缝交叉淡入淡出**：替换偏硬的 `(0.95, 0.35)` 为 `(0.86, 0.40)` / `(0.88, 0.38)`，
 *     去掉小窗首帧 50ms 延迟与 `alpha=1` 突兀闪切，改为从 `0.08 → 1.0` 与岛身 `1.0 → 0.0` 丝滑交接；
 *  4. **对齐真实小窗圆角**：读取 `MiuiMultiWindowUtils.getFreeformRoundCorner(context)` 替代写死的 `18dp`，
 *     避免动画收尾移交 WM Shell 时边框/圆角闪烁。
 */
internal object DynamicIslandFreeformAnimPolish {

    private const val TAG = "FP-IslandAnim"

    private const val ANIM_CTRL_CLS = "com.android.systemui.statusbar.notification.DynamicIslandWindowAnimController"
    private const val ON_REMOTE_START_CLS =
        "com.android.systemui.statusbar.notification.DynamicIslandWindowAnimController\$openFreeform\$1\$onRemoteAnimStart\$1"
    private const val DYN_ANIMATOR_CLS = "com.android.systemui.statusbar.notification.DynamicWindowAnimator"
    private const val BOOST_HELPER_CLS = "com.miui.utils.BoostHelper"
    private const val EASE_MANAGER_CLS = "miuix.animation.utils.EaseManager"
    private const val MULTI_WINDOW_UTILS_CLS = "android.util.MiuiMultiWindowUtils"

    private const val LOG_LIMIT = 16

    private val polishedHits = AtomicInteger()
    private val errors = AtomicInteger()

    @Volatile
    private var refs: Refs? = null

    @Volatile
    private var broken = false

    fun install(ctx: HookContext, track: (XposedInterface.HookHandle) -> Unit): Int {
        var count = 0
        count += hookOpenFreeformBoost(ctx, track)
        count += hookOnRemoteAnimStart(ctx, track)
        count += hookFreeformAnimDoing(ctx, track)
        return count
    }

    fun reset() {
        refs = null
        broken = false
        polishedHits.set(0)
        errors.set(0)
    }

    private fun isEnabled(): Boolean {
        val prefs = HookRegistry.prefs()
        return prefs.isEnabled(Catalog.FREEFORM_ENHANCE) &&
            FreeformEnhance.from(prefs).smoothIslandAnim
    }

    /** 1. 松手触发 `openFreeform` 时立刻高优提频，压缩松手到首帧的冷/暖启动延迟。 */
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
}
