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
    /** 快照还没进缓存时的重试间隔：2026-11-30 实测离开后 0.75s 仍可能为空，0.7s+0.6s 时都取得到。 */
    private val RETRY_MS = longArrayOf(400L, 800L)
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
        val snap = if (handed != null) {
            // 有转交的 Binder 就只走它：传送门自己调新接口必然 SecurityException，再试只是刷屏。
            // 刚离开时快照常常还没进缓存（11-29 21:36、11-30 11:02 / 11:03 实测返回 null），隔一会儿再取，最多两次。
            var got = fromManager(handed, taskId, "SystemUI 转交", warn)
            for ((i, gap) in RETRY_MS.withIndex()) {
                if (got != null) break
                Thread.sleep(gap)
                got = fromManager(handed, taskId, "SystemUI 转交·重试${i + 1}", warn)
            }
            got ?: return null.also { warn("快照为空 task=$taskId", null) }
        } else {
            viaSnapshotManager(atm, taskId, warn) ?: viaLegacy(atm, taskId, warn) ?: return null
        }
        return use(snap, taskId, warn)
    }

    /**
     * SystemUI 侧：给取码岛留凭证用（docs/103 §10）。前台 Task 没有缓存快照，现拍一张
     * （`takeTaskSnapshot(taskId, updateCache = false)`，A17 在快照服务上，旧版在 `IActivityTaskManager` 上）；
     * 拍不到退回缓存里那张（离开时 WMS 存的）。[fresh] = false（Task 已在后台）时直接用缓存：
     * 后台 Task 的界面已经不画了，现拍可能是黑的。**会阻塞，别在主线程调。**
     */
    fun forProof(taskId: Int, fresh: Boolean, warn: (String, Throwable?) -> Unit): Bitmap? {
        val atm = runCatching {
            Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
        }.getOrNull()
        val mgr = atm?.let { runCatching { it.javaClass.getMethod("getTaskSnapshotManager").invoke(it) }.getOrNull() }
        for ((target, how) in listOf(mgr to "ITaskSnapshotManager", atm to "IActivityTaskManager")) {
            if (!fresh) break
            target ?: continue
            val snap = take(target, taskId, how, warn) ?: continue
            use(snap, taskId, warn)?.let { return it }
        }
        return bitmap(taskId, managerBinder(), warn)
    }

    private fun take(target: Any, taskId: Int, how: String, warn: (String, Throwable?) -> Unit): Any? {
        val m = target.javaClass.methods
            .filter { it.name == "takeTaskSnapshot" && it.parameterTypes.firstOrNull() == Int::class.javaPrimitiveType }
            .minByOrNull { it.parameterTypes.size } ?: return null
        return try {
            val args = m.parameterTypes.mapIndexed<Class<*>, Any?> { i, t ->
                when {
                    i == 0 -> taskId
                    t == Boolean::class.javaPrimitiveType -> false
                    t == Int::class.javaPrimitiveType -> 0
                    t == Long::class.javaPrimitiveType -> 0L
                    else -> null
                }
            }
            m.invoke(target, *args.toTypedArray())?.also { route = "$how.takeTaskSnapshot" }
        } catch (t: Throwable) {
            warn("$how.takeTaskSnapshot 失败 task=$taskId", t)
            null
        }
    }

    private fun use(snap: Any, taskId: Int, warn: (String, Throwable?) -> Unit): Bitmap? = try {
        toBitmap(snap) ?: null.also { warn("快照里没有图 task=$taskId", null) }
    } catch (t: Throwable) {
        warn("快照转位图失败 task=$taskId", t)
        null
    } finally {
        // 跨进程传来的快照各自持有一份 HardwareBuffer 引用，用完放掉
        runCatching { snap.javaClass.getMethod("closeBuffer").invoke(snap) }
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

    /**
     * HyperOS 4 的 `TaskSnapshot.getHardwareBuffer()` 对外返回 null（内部 `mSnapshot` 其实在，
     * 外面套了一层 `HwBufCloseMonitor` 引用计数），而 `wrapToBitmap()` 能正常给出原生分辨率位图
     * （2026-11-30 root 探针实测：1220x2656，内容正确）。所以先走 `wrapToBitmap`，再退回原生 AOSP 的取法。
     */
    private fun toBitmap(snap: Any): Bitmap? {
        val cls = snap.javaClass
        val wrapped = runCatching { cls.getMethod("wrapToBitmap").invoke(snap) as? Bitmap }.getOrNull()
        if (wrapped != null) {
            route = "$route·wrapToBitmap"
            return if (wrapped.config == Bitmap.Config.HARDWARE) {
                wrapped.copy(Bitmap.Config.ARGB_8888, false).also { wrapped.recycle() }
            } else {
                wrapped
            }
        }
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
