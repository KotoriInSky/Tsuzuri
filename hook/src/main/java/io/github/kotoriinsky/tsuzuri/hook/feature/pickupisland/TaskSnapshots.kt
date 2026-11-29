package io.github.kotoriinsky.tsuzuri.hook.feature.pickupisland

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.hardware.HardwareBuffer

/**
 * 取某个 Task 的系统快照（离开页面时 WMS 自动存的那张，原生分辨率、不含状态栏，docs/102 §2.7.2）。
 *
 * 调用方要有 `READ_FRAME_BUFFER`：传送门 `com.miui.contentextension` 有（2026-11-29 `dumpsys package` 实测）。
 *
 * A17 起快照接口挪了（services `ActivityTaskManagerService.getTaskSnapshotManager()` →
 * `SnapshotController.SnapshotManagerService`）：`ITaskSnapshotManager.getTaskSnapshot(int taskId, long latestCaptureTime,
 * int retrieveResolution)`，`latestCaptureTime = 0` 取缓存里有的，`retrieveResolution = 2` 是低清、[HIGH_RES] 高清。
 * 先走新接口，拿不到再试旧版 `IActivityTaskManager.getTaskSnapshot(int, boolean[, boolean])`。
 */
internal object TaskSnapshots {

    private const val HIGH_RES = 1

    @Volatile var route: String? = null
        private set

    fun bitmap(taskId: Int, warn: (String, Throwable?) -> Unit): Bitmap? {
        val atm = runCatching {
            Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
        }.getOrNull() ?: return null.also { warn("ActivityTaskManager.getService() 为 null", null) }
        val snap = viaSnapshotManager(atm, taskId, warn) ?: viaLegacy(atm, taskId, warn) ?: return null
        return try {
            toBitmap(snap)
        } catch (t: Throwable) {
            warn("快照转位图失败 task=$taskId", t)
            null
        }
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
