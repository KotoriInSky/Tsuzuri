package io.github.kotoriinsky.tsuzuri.hook.compat

import java.lang.ref.Reference

/**
 * 按包名取**本进程里已经加载**的那个包的 ClassLoader。
 *
 * 一个进程可以装着多个 APK（`com.android.networkstack.process` 里就有 NetworkStack 和
 * TetheringNext），而 `ActivityThread.currentApplication()` 只给得出第一个包的。
 *
 * 只查不建：没加载过就返回 null。**不能**换成 `createPackageContext(INCLUDE_CODE)` ——
 * 它在缓存里找不到时会新建一个 ClassLoader，从里面取到的类与宿主正在跑的不是同一份，
 * hook 会显示装上了却永远不触发。
 *
 * 两条路按顺序试，都是 AOSP `ActivityThread` 的隐藏成员（真机 framework.jar 已确认存在）：
 *  1. `peekPackageInfo(String, boolean)` —— 自带锁；
 *  2. `mPackages` 字段 —— 隐藏 API 限制更松，第一条被拦时兜底。
 */
object LoadedPackageCompat {

    fun classLoader(packageName: String): ClassLoader? {
        val thread = runCatching {
            Class.forName("android.app.ActivityThread").getMethod("currentActivityThread").invoke(null)
        }.getOrNull() ?: return null
        val loadedApk = peek(thread, packageName) ?: fromField(thread, packageName) ?: return null
        return runCatching {
            loadedApk.javaClass.getMethod("getClassLoader").invoke(loadedApk) as? ClassLoader
        }.getOrNull()
    }

    private fun peek(thread: Any, packageName: String): Any? = runCatching {
        thread.javaClass
            .getMethod("peekPackageInfo", String::class.java, Boolean::class.javaPrimitiveType)
            .invoke(thread, packageName, true)
    }.getOrNull()

    private fun fromField(thread: Any, packageName: String): Any? = runCatching {
        val packages = thread.javaClass.getDeclaredField("mPackages")
            .apply { isAccessible = true }
            .get(thread) as? Map<*, *>
        (packages?.get(packageName) as? Reference<*>)?.get()
    }.getOrNull()
}
