package io.github.kotoriinsky.tsuzuri.hook.feature.pickupisland

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.hardware.HardwareBuffer
import android.os.IBinder
import android.os.IInterface

/**
 * 取某个 Task 的系统快照（离开页面时 WMS 自动存的那张，原生分辨率、不含状态栏，docs/102 §2.7.2）。
 *
 * A17 起快照接口挪了（services `ActivityTaskManagerService.getTaskSnapshotManager()` →
 * `SnapshotController.SnapshotManagerService`）：`ITaskSnapshotManager.getTaskSnapshot(int taskId, long latestCaptureTime,
 * int retrieveResolution)`，`latestCaptureTime = 0` 取缓存里有的，`retrieveResolution = 2` 是低清、[HIGH_RES] 高清。
 *
 * **权限**（2026-11-29 21:27 实测）：`getTaskSnapshotManager()` 要求 `MANAGE_ACTIVITY_TASKS` **和** `READ_FRAME_BUFFER`，
 * 传送门只有后者 → `SecurityException`。拿到的 `ITaskSnapshotManager.getTaskSnapshot` 本身不再查权限（Binder 即凭证）。
 * 所以由 SystemUI（两个都有）取 [managerBinder]，放进请求的 [EXTRA_SNAPSHOTS] 交给传送门；
 * 传送门 [bitmap] 优先用这个 Binder，没有再自己试（新接口 → 旧版 `IActivityTaskManager.getTaskSnapshot(int, boolean…)`）。
 */
internal object TaskSnapshots {

    /** [android.os.Bundle.putBinder] 的键：SystemUI 交给传送门的 `ITaskSnapshotManager`。 */
    const val EXTRA_SNAPSHOTS = "snapshots"

    private const val HIGH_RES = 1
    private const val STUB = "android.window.ITaskSnapshotManager\$Stub"

    @Volatile var route: String? = null
        private set

    /** SystemUI 侧调用：快照服务的 Binder；拿不到返回 null（传送门会再自己试）。 */
    fun managerBinder(): IBinder? = runCatching {
        val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
        (atm?.javaClass?.getMethod("getTaskSnapshotManager")?.invoke(atm) as? IInterface)?.asBinder()
    }.getOrNull()

    fun bitmap(taskId: Int, manager: IBinder?, warn: (String, Throwable?) -> Unit): Bitmap? {
        val atm = runCatching {
            Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
        }.getOrNull() ?: return null.also { warn("ActivityTaskManager.getService() 为 null", null) }
        val handed = manager?.let { b ->
            runCatching { Class.forName(STUB).getMethod("asInterface", IBinder::class.java).invoke(null, b) }
                .onFailure { warn("ITaskSnapshotManager.asInterface 失败", it) }
                .getOrNull()
        }
        val snap = handed?.let { fromManager(it, taskId, "SystemUI 转交", warn) }
            ?: viaSnapshotManager(atm, taskId, warn)
            ?: viaLegacy(atm, taskId, warn)
            ?: return null
        return try {
            toBitmap(snap)
        } catch (t: Throwable) {
            warn("快照转位图失败 task=$taskId", t)
            null
        }
    }

    private fun fromManager(mgr: Any, taskId: Int, how: String, warn: (String, Throwable?) -> Unit): Any? = try {
        mgr.javaClass.getMethod(
            "getTaskSnapshot", Int::class.javaPrimitiveType, Long::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        ).invoke(mgr, taskId, 0L, HIGH_RES)?.also { route = "ITaskSnapshotManager($how)" }
    } catch (t: Throwable) {
        warn("ITaskSnapshotManager($how).getTaskSnapshot 失败 task=$taskId", t)
        null
    }

    private fun viaSnapshotManager(atm: Any, taskId: Int, warn: (String, Throwable?) -> Unit): Any? = try {
        val mgr = atm.javaClass.getMethod("getTaskSnapshotManager").invoke(atm)
        val m = mgr?.javaClass?.getMethod(
            "getTaskSnapshot", Int::class.javaPrimitiveType, Long::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        )
        m?.invoke(mgr, taskId, 0L, HIGH_RES)?.also { route = "ITaskSnapshotManager" }
    } catch (_: NoSuchMethodException) {
        null
    } catch (t: Throwable) {
        warn("ITaskSnapshotManager.getTaskSnapshot 失败 task=$taskId", t)
        null
    }

    private fun viaLegacy(atm: Any, taskId: Int, warn: (String, Throwable?) -> Unit): Any? = try {
        val m = atm.javaClass.methods
            .filter { it.name == "getTaskSnapshot" && it.parameterTypes.firstOrNull() == Int::class.javaPrimitiveType }
            .minByOrNull { it.parameterTypes.size }
        if (m == null) {
            warn("两种 getTaskSnapshot 都没有", null)
            null
        } else {
            val args = m.parameterTypes.mapIndexed<Class<*>, Any?> { i, t ->
                when {
                    i == 0 -> taskId
                    t == Boolean::class.javaPrimitiveType -> false
                    t == Int::class.javaPrimitiveType -> 0
                    else -> null
                }
            }
            m.invoke(atm, *args.toTypedArray())?.also { route = "IActivityTaskManager" }
        }
    } catch (t: Throwable) {
        warn("IActivityTaskManager.getTaskSnapshot 失败 task=$taskId", t)
        null
    }

    private fun toBitmap(snap: Any): Bitmap? {
        val cls = snap.javaClass
        val buffer = cls.getMethod("getHardwareBuffer").invoke(snap) as? HardwareBuffer ?: return null
        return try {
            val cs = runCatching { cls.getMethod("getColorSpace").invoke(snap) as? ColorSpace }.getOrNull()
            val hw = Bitmap.wrapHardwareBuffer(buffer, cs) ?: return null
            hw.copy(Bitmap.Config.ARGB_8888, false).also { hw.recycle() }
        } finally {
            buffer.close()
        }
    }
}
