package io.github.kotoriinsky.tsuzuri.hook.compat

import android.app.Application
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import java.lang.reflect.Field
import java.lang.reflect.Method

/** 小爱 4.12.26 胶囊外部点击、图标退让与超时定时器符号封装；版本或符号变化时降级跳过。 */
class AiCapsuleTimeoutCompat private constructor(private val loader: ClassLoader) {
    private fun clazz(name: String): Class<*> = listOf(name, "defpackage.$name").firstNotNullOfOrNull {
        runCatching { Class.forName(it, false, loader) }.getOrNull()
    } ?: error("缺少符号 $name")

    private val containerClass = Class.forName(
        "com.xiaomi.ai.bubble.core.bubbleview.view.BubbleContainerView",
        false,
        loader,
    )
    private val bubbleViewClass = Class.forName(
        "com.xiaomi.ai.bubble.core.bubbleview.view.BubbleView",
        false,
        loader,
    )
    private val managerClass = clazz("um0")
    private val outsideListenerClass = clazz("ml0")
    private val timerClass = clazz("jt5")
    private val repoClass = clazz("gm0")
    private val cueClass = Class.forName("com.xiaomi.ai.bubble.core.model.CueData", false, loader)

    val dispatchTouchMethod: Method = containerClass
        .getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java)
        .apply { isAccessible = true }

    private val outsideListenerField: Field = containerClass.declaredFields
        .single { it.type == outsideListenerClass }
        .apply { isAccessible = true }

    val startTimerMethod: Method = timerClass
        .getDeclaredMethod("m", String::class.java)
        .apply { isAccessible = true }

    val bubbleClickMethod: Method = managerClass
        .getDeclaredMethod("b", String::class.java)
        .apply { isAccessible = true }

    val bubbleBindMethod: Method = bubbleViewClass
        .getDeclaredMethod("a", cueClass)
        .apply { isAccessible = true }

    private val managerContainerField: Field = managerClass.declaredFields
        .single { it.type == containerClass }
        .apply { isAccessible = true }

    private val managerTimerField: Field = managerClass.declaredFields
        .single { it.type == timerClass }
        .apply { isAccessible = true }

    private val getCueDataMethod: Method = bubbleViewClass.getMethod("getCueData")
    private val getCueIdMethod: Method = cueClass.getMethod("getCueId")

    private val repoField: Field = timerClass.getDeclaredField("d").apply { isAccessible = true }
    private val repoGetMethod: Method = repoClass
        .getDeclaredMethod("b", String::class.java)
        .apply { isAccessible = true }
    private val setAliveTimeMethod: Method = cueClass
        .getMethod("setAliveTime", Int::class.javaPrimitiveType)

    fun getOutsideListener(container: Any): Any? = outsideListenerField.get(container)

    fun setOutsideListener(container: Any, listener: Any?) {
        outsideListenerField.set(container, listener)
    }

    fun getManagerContainer(manager: Any): ViewGroup? =
        managerContainerField.get(manager) as? ViewGroup

    fun restartManagerTimer(manager: Any, cueId: String) {
        val timer = managerTimerField.get(manager) ?: return
        startTimerMethod.invoke(timer, cueId)
    }

    fun bubbleViewsOf(container: ViewGroup): List<ViewGroup> = buildList {
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            if (child is ViewGroup && bubbleViewClass.isInstance(child)) {
                add(child)
            }
        }
    }

    fun cueIdOf(bubbleView: View): String? {
        val cue = runCatching { getCueDataMethod.invoke(bubbleView) }.getOrNull() ?: return null
        return runCatching { getCueIdMethod.invoke(cue) as? String }.getOrNull()
    }

    /** 解析单个 `BubbleView` 的药丸主体、图标与可收缩文本区域，全部通过稳定资源 ID 获取。 */
    internal fun collapseTargetsOf(bubbleView: ViewGroup): CapsuleCollapseAnimator.Targets? {
        val res = bubbleView.resources
        val pkg = bubbleView.context.packageName
        fun id(name: String): Int = res.getIdentifier(name, "id", pkg)

        val pill = bubbleView.findViewById<ViewGroup>(id("collapsed_layout")) ?: return null
        val startIcon = pill.findViewById<View>(id("bubble_icon"))
        val title = pill.findViewById<View>(id("bubble_title"))
        val desc = pill.findViewById<View>(id("bubble_description"))
        val endIcon = pill.findViewById<View>(id("end_icon"))
        val textGroup = (title?.parent as? View)?.takeIf { it !== pill }
            ?: (desc?.parent as? View)?.takeIf { it !== pill }

        val anchorIcon = when {
            startIcon != null && startIcon.visibility == View.VISIBLE -> startIcon
            endIcon != null && endIcon.visibility == View.VISIBLE -> endIcon
            else -> return null
        }

        val collapsible = buildList {
            if (textGroup != null) {
                add(textGroup)
            } else {
                if (title != null) add(title)
                if (desc != null) add(desc)
            }
            if (startIcon != null && startIcon !== anchorIcon) add(startIcon)
            if (endIcon != null && endIcon !== anchorIcon) add(endIcon)
        }
        if (collapsible.isEmpty()) return null
        return CapsuleCollapseAnimator.Targets(
            pill = pill,
            anchorIcon = anchorIcon,
            collapsibleViews = collapsible,
        )
    }

    /** `jt5` 被 R8 合并为多用途类；只处理持有 `gm0` 胶囊仓库的定时器实例。 */
    fun isCapsuleTimer(instance: Any?): Boolean {
        if (instance == null || !timerClass.isInstance(instance)) return false
        return repoClass.isInstance(repoField.get(instance))
    }

    fun overrideAliveSeconds(timerInstance: Any, cueId: String, seconds: Int): Boolean {
        val repo = repoField.get(timerInstance) ?: return false
        if (!repoClass.isInstance(repo)) return false
        val cue = repoGetMethod.invoke(repo, cueId) ?: return false
        setAliveTimeMethod.invoke(cue, seconds)
        return true
    }

    companion object {
        fun create(loader: ClassLoader): AiCapsuleTimeoutCompat {
            val app = Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication")
                .invoke(null) as Application
            @Suppress("DEPRECATION")
            val version = app.packageManager.getPackageInfo("com.xiaomi.aicr", 0)
            check(version.longVersionCode == 2030041226L && version.versionName == "4.12.26") {
                "小爱引擎版本未验证：${version.versionName}"
            }
            val os = Class.forName("android.os.SystemProperties")
                .getMethod("get", String::class.java, String::class.java)
                .invoke(null, "ro.mi.os.version.code", "0") as String
            check(os.toFloatOrNull() == 4f) { "系统版本未验证：$os" }
            return AiCapsuleTimeoutCompat(loader)
        }
    }
}
