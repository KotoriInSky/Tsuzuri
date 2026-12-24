package io.github.kotoriinsky.tsuzuri.hook.compat

import android.os.SystemClock
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * 负一屏「小爱建议」卡片数据的反射封装。找不到符号时 [of] 返回 null，由调用方放弃改卡片。
 */
internal class ServiceDeliveryCompat private constructor(
    /** 推送、拉取、复用三条路都会过的一步，返回值就是交给桌面的卡片数据。 */
    val filter: Method,
    private val entityCls: Class<*>,
    private val infoList: Field,
    private val finishTime: Field,
    private val companion: Any,
    private val getInstance: Method,
    private val getCurrent: Method,
    private val gson: Any,
    private val toJson: Method,
    private val fromJson: Method,
) {

    /**
     * 逐张卡片改字段。[patch] 收到 topicName 与读字段的函数，返回要写的字段。
     * @return 有没有改动
     */
    fun patch(entity: Any?, patch: (topic: String, slot: (String) -> String?) -> Map<String, String>): Boolean {
        val list = entity?.let { infoList.get(it) } as? List<*> ?: return false
        var changed = false
        for (info in list) {
            val slots = info?.let { fieldOf(it, "slots") } ?: continue
            val topic = fieldOf(info, "extraInfo")?.let { readString(it, "topicName") }.orEmpty()
            for ((k, v) in patch(topic) { readString(slots, it) }) {
                slots.javaClass.getMethod("addProperty", String::class.java, String::class.java).invoke(slots, k, v)
                changed = true
            }
        }
        return changed
    }

    /** 最近一次交出去的卡片数据的副本；原对象别的线程还在用，不能改。时间戳换新，否则桌面当成旧数据忽略。 */
    fun copyOfCurrent(): Any? {
        val current = getCurrent.invoke(getInstance.invoke(companion)) ?: return null
        val copy = fromJson.invoke(gson, toJson.invoke(gson, current), entityCls) ?: return null
        finishTime.setLong(copy, SystemClock.elapsedRealtime())
        return copy
    }

    fun json(entity: Any): String = toJson.invoke(gson, entity) as String

    private fun fieldOf(target: Any, name: String): Any? = target.javaClass.getField(name).get(target)

    private fun readString(obj: Any, key: String): String? {
        val el = obj.javaClass.getMethod("get", String::class.java).invoke(obj, key) ?: return null
        // JsonNull / 数组 / 对象没有字符串值，按没有处理
        return runCatching { el.javaClass.getMethod("getAsString").invoke(el) as? String }.getOrNull()
    }

    companion object {
        const val CLS_PROCESSOR =
            "com.miui.personalassistant.service.servicedelivery.repository.ServiceDeliveryDataProcessor"
        private const val CLS_ENTITY = "com.miui.miuiwidget.servicedelivery.bean.ServiceDeliveryEntity"
        private const val CLS_GSON = "com.google.gson.Gson"

        fun of(loader: ClassLoader): ServiceDeliveryCompat? = runCatching {
            val processor = Class.forName(CLS_PROCESSOR, false, loader)
            val entity = Class.forName(CLS_ENTITY, false, loader)
            val gsonCls = Class.forName(CLS_GSON, false, loader)
            val companionField = processor.getDeclaredField("Companion").apply { isAccessible = true }
            ServiceDeliveryCompat(
                filter = processor.getDeclaredMethod("filterForceStopIntent", entity).apply { isAccessible = true },
                entityCls = entity,
                infoList = entity.getField("intentServiceInfoList"),
                finishTime = entity.getField("finishTime"),
                companion = companionField.get(null)!!,
                getInstance = companionField.type.getMethod("getInstance"),
                getCurrent = processor.getMethod("getCurrentServiceDeliveryEntity"),
                gson = gsonCls.getConstructor().newInstance(),
                toJson = gsonCls.getMethod("toJson", Any::class.java),
                fromJson = gsonCls.getMethod("fromJson", String::class.java, Class::class.java),
            )
        }.getOrNull()
    }
}
