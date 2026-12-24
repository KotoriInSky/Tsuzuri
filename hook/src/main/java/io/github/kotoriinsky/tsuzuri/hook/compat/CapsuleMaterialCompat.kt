package io.github.kotoriinsky.tsuzuri.hook.compat

import android.content.Context
import android.content.res.Configuration
import android.graphics.Outline
import android.graphics.Point
import android.provider.Settings
import android.view.View
import android.view.ViewOutlineProvider
import java.lang.reflect.Method

/**
 * 小爱建议胶囊同款系统材质：窗口根视图负责模糊采样，胶囊自身做混色、光边与弥散阴影。
 *
 * 只反射调用 framework 给 `View` 加的接口，不加载小爱的代码；数值取自 4.12.26 实机使用的
 * 「Pured-thick」（浅色）与「Pured-extra-thick」（深色）。系统不支持、用户关了高级材质或任一必需
 * 接口缺失时返回 false，由调用方退回纯色背景。
 */
internal object CapsuleMaterialCompat {
    private const val BLUR_RADIUS_DP = 100f

    private class Blend(val colors: IntArray, val modes: IntArray)
    private val light = Blend(intArrayOf(0x99FFFFFF.toInt(), 0xBFFFFFFF.toInt()), intArrayOf(15, 3))
    private val dark = Blend(intArrayOf(0xCC191919.toInt(), 0x54313131), intArrayOf(28, 121))

    /** 光边参数，第 0、6 项是 dp，应用时按密度换算。 */
    private val bloom = floatArrayOf(
        1.2f, 180f, 1f, 1f, 1f, 0.1f,
        1.2f, 0.2f, 0.5f, 0f, 1f, 1f, 1f, 0.7f,
        0.8f, 0.9f, 0f, 1f, 1f, 1f, 0.7f,
    )

    private const val SHADOW_COLOR = 0x59000000
    private const val SHADOW_OFFSET_Y = 4f
    private const val SHADOW_RADIUS = 80f
    private const val SHADOW_DISPERSION = 0.5f

    /** 阴影在胶囊外晕开的范围，窗口四周至少要留这么多，否则会被窗口边缘切出硬边。 */
    const val SHADOW_ROOM_DP = 28f

    private val int = Int::class.javaPrimitiveType
    private val float = Float::class.javaPrimitiveType
    private val boolean = Boolean::class.javaPrimitiveType
    private fun method(name: String, vararg types: Class<*>?): Method? =
        runCatching { View::class.java.getMethod(name, *types) }.getOrNull()

    private val setBackgroundBlurMode by lazy { method("setMiBackgroundBlurMode", int) }
    private val setBackgroundBlurRadius by lazy { method("setMiBackgroundBlurRadius", int) }
    private val setViewBlurMode by lazy { method("setMiViewBlurMode", int) }
    private val setPassWindowBlur by lazy { method("setPassWindowBlurEnabled", boolean) }
    private val setBlendColors by lazy { method("setMiBackgroundBlendColors", ArrayList::class.java) }
    private val clearBlendColor by lazy { method("clearMiBackgroundBlendColor") }
    private val setBloomStroke by lazy { method("setMiBloomStroke", FloatArray::class.java) }
    private val setShadow by lazy { method("setMiShadow", int, float, float, float, float, boolean) }

    private val blurSupported by lazy {
        runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java, String::class.java)
                .invoke(null, "persist.sys.background_blur_supported", "false") == "true"
        }.getOrDefault(false)
    }

    private fun enabled(context: Context): Boolean = blurSupported && runCatching {
        Settings.Secure.getInt(context.contentResolver, "background_blur_enable", 0) == 1
    }.getOrDefault(false)

    /** 让 [host] 成为模糊采样源；必须在它已附着到窗口后调用。 */
    fun applyHost(host: View): Boolean {
        if (!host.isAttachedToWindow || !enabled(host.context) || setBlendColors == null) return false
        return runCatching {
            val radius = (BLUR_RADIUS_DP * host.resources.displayMetrics.density + 0.5f).toInt().coerceAtMost(400)
            val mode = requireNotNull(setBackgroundBlurMode)
            mode.invoke(host, 1)
            requireNotNull(setBackgroundBlurRadius).invoke(host, radius)
            requireNotNull(setViewBlurMode).invoke(host, 0)
            mode.invoke(host, 2)
            requireNotNull(setPassWindowBlur).invoke(host, true)
            true
        }.getOrElse {
            clearHost(host)
            false
        }
    }

    fun clearHost(host: View) {
        runCatching { setPassWindowBlur?.invoke(host, false) }
        runCatching { setViewBlurMode?.invoke(host, 0) }
        runCatching { setBackgroundBlurMode?.invoke(host, 0) }
    }

    /** 胶囊本体的混色与光边；[applyHost] 成功后才有意义。 */
    fun applyPill(pill: View): Boolean = runCatching {
        val night = (pill.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val blend = if (night) dark else light
        requireNotNull(setViewBlurMode).invoke(pill, 1)
        requireNotNull(setBlendColors).invoke(pill, ArrayList(blend.colors.zip(blend.modes) { color, mode -> Point(color, mode) }))
        runCatching {
            val density = pill.resources.displayMetrics.density
            setBloomStroke?.invoke(pill, bloom.copyOf().also {
                it[0] = it[0] * density + 0.5f
                it[6] = it[6] * density + 0.5f
            })
        }
        true
    }.getOrElse {
        clearPill(pill)
        false
    }

    /** 弥散阴影；磨砂与纯色两种背景都用同一套。 */
    fun applyShadow(pill: View) {
        runCatching {
            setShadow?.invoke(pill, SHADOW_COLOR, 0f, SHADOW_OFFSET_Y, SHADOW_RADIUS, SHADOW_DISPERSION, true)
        }
    }

    fun clearPill(pill: View) {
        runCatching { setViewBlurMode?.invoke(pill, 0) }
        runCatching { clearBlendColor?.invoke(pill) }
        runCatching { setBloomStroke?.invoke(pill, FloatArray(bloom.size)) }
        runCatching { setShadow?.invoke(pill, 0, 0f, 0f, 0f, 1f, true) }
    }

    /** 磨砂胶囊没有背景图，轮廓要自己给；半径不超过半高，缩成图标时自然变正圆。 */
    fun outline(radius: Int): ViewOutlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, minOf(radius.toFloat(), view.height / 2f))
        }
    }
}
