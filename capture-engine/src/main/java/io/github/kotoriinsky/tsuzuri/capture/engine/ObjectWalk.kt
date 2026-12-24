package io.github.kotoriinsky.tsuzuri.capture.engine

import java.lang.ref.Reference
import java.lang.reflect.Modifier
import java.util.IdentityHashMap

/**
 * 从几个对象出发，顺着字段一层层往外看，近的先看。
 *
 * 不认类名和字段名，图片库被混淆也照样走得通。只读；在来源应用进程里用，对象数和层数都有上限。
 */
object ObjectWalk {
    private const val MAX_OBJECTS = 2000
    private const val MAX_DEPTH = 7

    /** 更长的列表多半是整页数据，不是这一张图的。 */
    private const val SMALL = 8

    /**
     * [visit] 对每个对象调用一次，返回 false 就不再往它里面看；[roots] 自己不经过 [visit]，直接看里面。
     * [cancelled] 返回 true 时立刻停下。
     */
    fun walk(roots: List<Any>, cancelled: () -> Boolean = { false }, visit: (Any) -> Boolean) {
        val seen = IdentityHashMap<Any, Boolean>()
        var layer: List<Any> = roots.filter { seen.put(it, true) == null }
        repeat(MAX_DEPTH) {
            val next = ArrayList<Any>()
            for (owner in layer) for (value in inside(owner)) {
                if (cancelled() || seen.size >= MAX_OBJECTS) return
                if (seen.put(value, true) == null && visit(value)) next += value
            }
            layer = next
        }
    }

    /** 应用可能正在别的线程改这些对象，读不成就当没有。 */
    private fun inside(owner: Any): List<Any> = runCatching {
        when (owner) {
            is Reference<*> -> listOfNotNull(owner.get())
            is Collection<*> -> if (owner.size <= SMALL) owner.filterNotNull() else emptyList()
            is Map<*, *> -> if (owner.size <= SMALL) owner.values.filterNotNull() else emptyList()
            is Array<*> -> if (owner.size <= SMALL) owner.filterNotNull() else emptyList()
            else -> fields(owner)
        }
    }.getOrDefault(emptyList())

    private fun fields(owner: Any): List<Any> = buildList {
        var c: Class<*>? = owner.javaClass
        while (c != null && !isFramework(c)) {
            for (f in runCatching { c.declaredFields }.getOrDefault(emptyArray())) {
                if (Modifier.isStatic(f.modifiers) || f.type.isPrimitive) continue
                runCatching { f.isAccessible = true; f.get(owner) }.getOrNull()?.let(::add)
            }
            c = c.superclass
        }
    }

    /** 系统类的字段读不到也没有用；协程内部会牵出整个调度器。 */
    private fun isFramework(c: Class<*>) = c.isArray || c.isEnum || FRAMEWORK.any(c.name::startsWith)

    private val FRAMEWORK = listOf("android.", "com.android.", "java.", "javax.", "sun.", "jdk.", "dalvik.", "libcore.", "kotlinx.coroutines.")
}
