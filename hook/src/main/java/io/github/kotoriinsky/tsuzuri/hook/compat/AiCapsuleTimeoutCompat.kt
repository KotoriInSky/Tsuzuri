package io.github.kotoriinsky.tsuzuri.hook.compat

import android.app.Application
import android.view.MotionEvent
import java.lang.reflect.Field
import java.lang.reflect.Method

/** 小爱 4.12.26 胶囊外部点击与超时定时器符号封装；版本或符号变化时降级跳过。 */
class AiCapsuleTimeoutCompat private constructor(private val loader: ClassLoader) {
    private fun clazz(name: String): Class<*> = listOf(name, "defpackage.$name").firstNotNullOfOrNull {
        runCatching { Class.forName(it, false, loader) }.getOrNull()
    } ?: error("缺少符号 $name")

    private val containerClass = Class.forName(
        "com.xiaomi.ai.bubble.core.bubbleview.view.BubbleContainerView",
        false,
        loader,
    )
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
