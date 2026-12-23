package io.github.kotoriinsky.tsuzuri.hook.compat

import android.util.Log
import android.view.SurfaceControl
import android.view.View
import java.lang.reflect.Method

/**
 * 逐帧改一个窗口背后的模糊半径。
 *
 * 公开的 `FLAG_BLUR_BEHIND` + `setBlurBehindRadius` 做不了过渡：真机逐帧量过，出现和消失都是一帧到位，
 * 而且每改一次半径都要走一次窗口重排。这里直接给窗口自己的图层设半径（SystemUI 的通知面板也是这么做的），
 * 与这一帧的画面一起提交。
 *
 * 用到的都是 AOSP 的隐藏方法，任何一个找不到就 [available] = false，调用方退回窗口标志。
 */
object WindowBlurCompat {
    private const val TAG = "FP-WindowBlur"

    private class Api(val viewRoot: Method, val surface: Method, val setRadius: Method)

    private val api: Api? by lazy {
        runCatching {
            Api(
                viewRoot = View::class.java.getMethod("getViewRootImpl"),
                surface = Class.forName("android.view.ViewRootImpl").getMethod("getSurfaceControl"),
                setRadius = SurfaceControl.Transaction::class.java.getMethod(
                    "setBackgroundBlurRadius", SurfaceControl::class.java, Int::class.javaPrimitiveType,
                ),
            )
        }.onFailure { Log.w(TAG, "逐帧模糊不可用，退回窗口标志（没有过渡）", it) }.getOrNull()
    }

    val available: Boolean get() = api != null

    /** 随 [root] 的下一帧把背后的模糊半径改成 [radiusPx]。窗口还没有图层时什么都不做。主线程调。 */
    fun setRadius(root: View, radiusPx: Int) {
        val a = api ?: return
        runCatching {
            val surface = a.surface.invoke(a.viewRoot.invoke(root) ?: return) as? SurfaceControl ?: return
            if (!surface.isValid) return
            val t = SurfaceControl.Transaction()
            a.setRadius.invoke(t, surface, radiusPx.coerceAtLeast(0))
            if (root.rootSurfaceControl?.applyTransactionOnDraw(t) != true) t.apply()
        }.onFailure { Log.w(TAG, "设置模糊半径失败", it) }
    }
}
