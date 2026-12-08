package io.github.kotoriinsky.tsuzuri.hook.feature.smallwindow

import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.FreeformEnhance
import io.github.kotoriinsky.tsuzuri.core.Keys
import io.github.kotoriinsky.tsuzuri.core.Prefs
import io.github.kotoriinsky.tsuzuri.core.ScopeTarget
import io.github.kotoriinsky.tsuzuri.core.geometry.FreeformNativeWidth
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicInteger

/**
 * 小窗「与全屏同宽」（[FreeformEnhance.PREF_NATIVE_WIDTH]）—— 照 Flyme 的 dpi 处理方式。
 *
 * ## 现象（2026-12-08 真机，Xiaomi 17 Pro）
 *
 * 小窗打开设置：Task bounds `(122,404)-(1516,2813)` = 1394×2409，比 1220 的屏幕还宽，
 * App 拿到 **sw429dp**（全屏 sw375dp），屏上靠 freeformScale 0.7 缩成 976 宽。
 * 结果是一进小窗 App 就换成更宽的另一套排版。Flyme 的小窗逻辑宽度恒等于屏宽（sw369dp，与全屏一致），
 * 只在 leash 上等比缩小（docs/110 §4.1）。
 *
 * ## 改哪里（`research/decompiled/miui-framework-full/.../MiuiMultiWindowUtils.java`）
 *
 * MIUI 小窗的逻辑尺寸与缩放只有两个源头，system_server（MiuiFreeFormManagerService / MiuiFreeformServiceImpl）
 * 与 SystemUI（wm-shell miuifreeform）都从这里取：
 *
 * - `getPossibleBounds(ctx, vertical, landscape, pkg, isNormal, dw, dh, screenType)`：普通竖屏小窗宽 =
 *   短边 × originalRatio。→ **改成短边，高度同比缩**。
 * - 私有 `getFreeFormScale(...9 参)`：所有 scale（含 `getOriFreeformScale`）都经过它。
 *   → **乘以同一个倍数**，再按 MIUI 自己的 `reviewFreeFormBounds` 夹一次。
 *
 * 屏上可见尺寸 = bounds × scale 不变，所以 MIUI 里按可见尺寸摆位、按倍率算缩放上下限
 * （`getMaxWidth` = 上限倍率 × bounds 宽 × 原始 scale）、迷你小窗（`getMiniFreeformScale` = 目标宽 / bounds 宽）
 * 全部自动一致。
 *
 * ## 只动哪些窗
 *
 * 手机（screenType 1）、竖屏显示、竖向小窗、MIUI 判为「普通小窗」。横向小窗（视频）、平板、
 * 非普通小窗（MIUI 本来就给整屏 bounds）、桌面模式一律原样放行。
 *
 * ## 生效范围
 *
 * 只影响之后新算出的尺寸（新开的小窗、转屏重算）。已经开着的小窗保持原 bounds。
 * 关掉开关或总开关 = 这两个 hook 立刻卸掉，与未安装一致。
 *
 * ## 崩溃面
 *
 * 两个都是静态工具函数、调用频繁：先 proceed，再在 try 里改，异常一律吞掉返回 MIUI 原值。
 */
internal object FreeformNativeWidthHook : Feature(Catalog.require(Catalog.FREEFORM_ENHANCE)) {

    private const val UTILS = "android.util.MiuiMultiWindowUtils"

    /** `MiuiMultiWindowUtils.getScreenType`：非折叠非平板 = 1。 */
    private const val SCREEN_TYPE_PHONE = 1

    private const val LOG_LIMIT = 8

    override val installId: String get() = "freeform_enhance:native_width"

    override fun supportsProcess(processName: String, isSystemServer: Boolean): Boolean =
        isSystemServer || processName == ScopeTarget.SYSTEM_UI.packageName

    override fun wanted(prefs: Prefs): Boolean = active(prefs)

    private fun active(prefs: Prefs): Boolean =
        prefs.isEnabled(Catalog.FREEFORM_ENHANCE) &&
            prefs.rawBoolean(
                Keys.pref(Catalog.FREEFORM_ENHANCE, FreeformEnhance.PREF_NATIVE_WIDTH),
                FreeformEnhance.DEFAULT_NATIVE_WIDTH,
            )

    /** getFreeFormScale 进行中时，由内部的 getPossibleBounds 回填这次的换算结果。 */
    private class ScaleFrame {
        var fit: FreeformNativeWidth.Fit? = null
    }

    private val frame = ThreadLocal<ScaleFrame?>()

    private val boundsHits = AtomicInteger()
    private val scaleHits = AtomicInteger()

    @Volatile
    private var review: Method? = null

    @Volatile
    private var accessibleArea: Method? = null

    override fun install(ctx: HookContext): InstallReport {
        val cls = try {
            Class.forName(UTILS, false, ctx.classLoader)
        } catch (t: Throwable) {
            ctx.log(Log.WARN, "小窗同宽：找不到 $UTILS", t)
            return InstallReport(0, missing = listOf(UTILS))
        }
        val bool = Boolean::class.javaPrimitiveType!!
        val int = Int::class.javaPrimitiveType!!
        val possible = runCatching {
            cls.getDeclaredMethod(
                "getPossibleBounds",
                Context::class.java, bool, bool, String::class.java, bool, int, int, int,
            ).apply { isAccessible = true }
        }.getOrNull()
        val scale = runCatching {
            cls.getDeclaredMethod(
                "getFreeFormScale",
                Context::class.java, bool, bool, int, bool, bool, String::class.java, int, int,
            ).apply { isAccessible = true }
        }.getOrNull()
        // 两个缺一个就都不装：只改其一，屏上大小会变（宽改了缩放没跟上，或反过来）
        if (possible == null || scale == null) {
            val missing = buildList {
                if (possible == null) add("$UTILS#getPossibleBounds/8")
                if (scale == null) add("$UTILS#getFreeFormScale/9")
            }
            ctx.log(Log.WARN, "小窗同宽：缺 $missing，不装")
            return InstallReport(0, missing = missing)
        }
        review = runCatching {
            cls.getMethod("reviewFreeFormBounds", Rect::class.java, Rect::class.java, Float::class.javaPrimitiveType, Rect::class.java)
        }.getOrNull()
        accessibleArea = runCatching {
            cls.getMethod("getFreeFormAccessibleArea", Context::class.java, bool, bool, int, int, int)
        }.getOrNull()

        track(ctx.module.hook(possible).intercept { chain ->
            val result = chain.proceed()
            try {
                if (result is RectF) adjustBounds(ctx, result, chain.args)
            } catch (t: Throwable) {
                if (boundsHits.get() < LOG_LIMIT) ctx.log(Log.WARN, "小窗同宽：bounds 换算异常，按 MIUI 原值放行", t)
            }
            result
        })

        track(ctx.module.hook(scale).intercept { chain ->
            val outer = frame.get()
            val mine = ScaleFrame()
            frame.set(mine)
            val result = try {
                chain.proceed()
            } finally {
                frame.set(outer)
            }
            try {
                val fit = mine.fit
                if (fit != null && result is Float) adjustScale(ctx, result, fit, chain.args) else result
            } catch (t: Throwable) {
                if (scaleHits.get() < LOG_LIMIT) ctx.log(Log.WARN, "小窗同宽：缩放换算异常，按 MIUI 原值放行", t)
                result
            }
        })
        ctx.log(Log.INFO, "小窗同宽：已装（clamp=${review != null && accessibleArea != null}）")
        return InstallReport(2)
    }

    /** args = (ctx, vertical, landscape, pkg, isNormal, displayWidth, displayHeight, screenType)。 */
    private fun adjustBounds(ctx: HookContext, bounds: RectF, args: List<Any?>) {
        if (args[1] != true || args[2] != false || args[4] != true) return
        if (args[7] != SCREEN_TYPE_PHONE) return
        if (!active(HookRegistry.prefs())) return
        val dw = args[5] as? Int ?: return
        val dh = args[6] as? Int ?: return
        val fit = FreeformNativeWidth.fit(bounds.width(), bounds.height(), minOf(dw, dh)) ?: return
        val before = "${bounds.width()}×${bounds.height()}"
        bounds.right = bounds.left + fit.width
        bounds.bottom = bounds.top + fit.height
        frame.get()?.fit = fit
        val n = boundsHits.incrementAndGet()
        if (n <= LOG_LIMIT) {
            ctx.log(Log.INFO, "小窗同宽 #$n：${args[3]} 逻辑尺寸 $before → ${fit.width}×${fit.height}（缩放 ×${fit.scaleFactor}）")
        }
    }

    /**
     * args = (ctx, vertical, landscape, screenType, isNormal, isDesktop, pkg, displayWidth, displayHeight)。
     * MIUI 内部用变窄的 bounds 做过一次夹取（宽变小了，几乎不会触发），这里按最终可见尺寸再夹一次。
     */
    private fun adjustScale(ctx: HookContext, miuiScale: Float, fit: FreeformNativeWidth.Fit, args: List<Any?>): Float {
        if (args[5] == true) return miuiScale
        var scale = miuiScale * fit.scaleFactor
        val r = review
        val area = accessibleArea
        val context = args[0] as? Context
        if (r != null && area != null && context != null) {
            val accessible = area.invoke(null, context, true, false, args[3], args[7], args[8]) as? Rect
            if (accessible != null) {
                val logical = Rect(0, 0, fit.width.toInt(), fit.height.toInt())
                (r.invoke(null, logical, Rect(), scale, accessible) as? Float)?.let { scale = it }
            }
        }
        val n = scaleHits.incrementAndGet()
        if (n <= LOG_LIMIT) ctx.log(Log.INFO, "小窗同宽 #$n：${args[6]} 缩放 $miuiScale → $scale")
        return scale
    }

    override fun uninstall() {
        super.uninstall()
        review = null
        accessibleArea = null
        boundsHits.set(0)
        scaleHits.set(0)
    }
}
