package io.github.kotoriinsky.tsuzuri.hook.feature.smallwindow

import android.content.ComponentName
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.FreeformEnhance
import io.github.kotoriinsky.tsuzuri.core.FreeformJumpPolicy
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 轻量小窗「不显示在最近任务卡片」（`system_server` 侧，挂在 [FreeformJumpFeature] 内一并装卸）：
 *
 * 覆盖**任意方式**呼出的小窗（底角扇形、超级岛下拉、通知下拉、侧边栏、小窗跳转、分享小窗、系统自带小窗等）：
 *  - hook `com.android.server.wm.RecentTasks#add(Task)`、`remove(Task)`、`isVisibleRecentTask(Task)`；
 *  - 新开的小窗任务（此前不在最近任务中）记入 `lightweightTasks`，在 `isVisibleRecentTask` 返回 `false`，
 *    使其在**运行期间及关闭后均不出现在最近任务卡片**；
 *  - 打开小窗前原本已在后台运行的任务记在 `preExistingTasks`，在默认「仅临时拉起的小窗」模式下保留原卡片；
 *  - 一旦轻量小窗被**最大化全屏 / 双击互换升为主屏**（`windowingMode == FULLSCREEN`），
 *    立即摘除轻量标记并转入 `preExistingTasks`，恢复正常出现在最近任务卡片中。
 */
internal object FreeformLightweightRecents {

    private const val TAG = "FP-LightRecents"

    private const val RECENT_TASKS_CLS = "com.android.server.wm.RecentTasks"
    private const val TASK_CLS = "com.android.server.wm.Task"
    private const val SNAPSHOT_CTRL_CLS = "com.android.server.wm.TaskSnapshotController"
    private const val LOG_LIMIT = 24

    private val seeded = AtomicBoolean(false)
    private val hiddenHits = AtomicInteger()
    private val promotedHits = AtomicInteger()
    private val snapshotProtectedHits = AtomicInteger()

    /** 已作为正式任务存在于最近任务里的 taskId 集合。 */
    private val preExistingTasks = ConcurrentHashMap.newKeySet<Int>()

    /** 全新以小窗拉起的轻量任务 taskId 集合（全屏化后自动移除转正）。 */
    private val lightweightTasks = ConcurrentHashMap.newKeySet<Int>()

    @Volatile
    private var members: Members? = null

    @Volatile
    private var broken = false

    fun install(ctx: HookContext, track: (XposedInterface.HookHandle) -> Unit): Int {
        val recentCls = runCatching { ctx.classLoader.loadClass(RECENT_TASKS_CLS) }.getOrNull() ?: return 0
        val taskCls = runCatching { ctx.classLoader.loadClass(TASK_CLS) }.getOrNull() ?: return 0
        val m = resolve(ctx, recentCls, taskCls) ?: return 0

        var count = 0

        // 1. RecentTasks#add(Task) — 追踪新入队任务初始形态（小窗 vs 全屏）
        val addMethod = recentCls.declaredMethods.firstOrNull {
            it.name == "add" && it.parameterTypes.size == 1 && it.parameterTypes[0] == taskCls
        }
        if (addMethod != null) {
            addMethod.isAccessible = true
            runCatching {
                track(
                    ctx.module.hook(addMethod).intercept { chain ->
                        if (!broken) {
                            runCatching {
                                val rt = chain.thisObject
                                val task = chain.args.firstOrNull()
                                if (rt != null) ensureSeeded(m, rt)
                                if (task != null) onTaskAdded(m, task)
                            }
                        }
                        chain.proceed()
                    },
                )
                count++
            }.onFailure { ctx.log(Log.WARN, "[$TAG] hook RecentTasks#add 失败", it) }
        }

        // 2. RecentTasks#remove(Task) — 清理状态防 taskId 复用污染
        val removeMethod = recentCls.declaredMethods.firstOrNull {
            it.name == "remove" && it.parameterTypes.size == 1 && it.parameterTypes[0] == taskCls
        }
        if (removeMethod != null) {
            removeMethod.isAccessible = true
            runCatching {
                track(
                    ctx.module.hook(removeMethod).intercept { chain ->
                        if (!broken) {
                            runCatching {
                                val task = chain.args.firstOrNull()
                                if (task != null) {
                                    val id = m.taskId.getInt(task)
                                    lightweightTasks.remove(id)
                                    preExistingTasks.remove(id)
                                }
                            }
                        }
                        chain.proceed()
                    },
                )
                count++
            }.onFailure { ctx.log(Log.WARN, "[$TAG] hook RecentTasks#remove 失败", it) }
        }

        // 3. RecentTasks#isVisibleRecentTask(Task) — 决定是否显示在最近任务卡片的唯一权威闸门
        val visibleMethod = recentCls.declaredMethods.firstOrNull {
            it.name == "isVisibleRecentTask" && it.parameterTypes.size == 1 && it.parameterTypes[0] == taskCls
        }
        if (visibleMethod != null) {
            visibleMethod.isAccessible = true
            runCatching {
                track(
                    ctx.module.hook(visibleMethod).intercept { chain ->
                        if (broken) return@intercept chain.proceed()
                        val rt = chain.thisObject
                        val task = chain.args.firstOrNull() ?: return@intercept chain.proceed()
                        if (rt != null) ensureSeeded(m, rt)

                        val prefs = HookRegistry.prefs()
                        if (!prefs.isEnabled(Catalog.FREEFORM_ENHANCE)) {
                            return@intercept chain.proceed()
                        }
                        val cfg = FreeformEnhance.from(prefs)
                        if (!cfg.ephemeralRecents) {
                            return@intercept chain.proceed()
                        }

                        val hide = runCatching { shouldHideTask(ctx, m, cfg, task) }.getOrDefault(false)
                        if (hide) false else chain.proceed()
                    },
                )
                count++
            }.onFailure { ctx.log(Log.WARN, "[$TAG] hook RecentTasks#isVisibleRecentTask 失败", it) }
        }

        // 4. TaskSnapshotController#getRecordSnapshotSupplier(Task, int) —
        //    统一拦截 recordSnapshot 与 WM Shell takeTaskSnapshot(updateCache=true) 两条抓图路径，
        //    保护已有全屏卡片快照不被小窗退出截图覆写，同时作为轻量小窗真实全屏化后切后台的转正信号。
        count += hookSnapshotProtect(ctx, m, taskCls, track)

        return count
    }

    /**
     * 小窗关闭退出到后台时，HyperOS 4 的 WM Shell（`MiuiFreeformModeAnimation#startCloseAnimation` /
     * `exitFreeformWithoutAnimation` / `MiuiFreeformModeController#snapshotAllFreeform`）会直接通过
     * `TaskSnapshotManager#takeTaskSnapshot(taskId, true)` → `TaskSnapshotController#getRecordSnapshotSupplier(Task, int)`
     * 在小窗切回全屏前强行抓一张小窗态 `TaskSnapshot`（带 `freeformScale`）写入缓存和磁盘，
     * 覆盖原有完好的全屏快照，导致最近任务卡片显示不全或缩成小卡片；旧路径 `moveFreeformToFullScreen`
     * 的 `recordSnapshot(Task)` 同样汇聚到此方法。
     *
     * 在 `getRecordSnapshotSupplier(Task, int)` 统一拦截：
     *  - 若任务以 `FULLSCREEN` 态抓图且仍在 `lightweightTasks` 中，说明它已真实全屏运行过并正切后台，立刻转正并放行抓图；
     *  - 若任务处于 `FREEFORM` 态：对原本已有全屏快照的后台任务、冷后台正式任务、以及开启不进卡片的轻量小窗，
     *    直接返回 `null` 跳过小窗态抓图与缓存覆写。
     */
    private fun hookSnapshotProtect(
        ctx: HookContext,
        m: Members,
        taskCls: Class<*>,
        track: (XposedInterface.HookHandle) -> Unit,
    ): Int {
        val snapCls = runCatching { ctx.classLoader.loadClass(SNAPSHOT_CTRL_CLS) }.getOrNull() ?: return 0
        val supplierMethod = snapCls.declaredMethods.firstOrNull {
            it.name == "getRecordSnapshotSupplier" &&
                it.parameterTypes.size == 2 &&
                it.parameterTypes[0] == taskCls &&
                it.parameterTypes[1] == Int::class.javaPrimitiveType
        } ?: snapCls.declaredMethods.firstOrNull {
            it.name == "recordSnapshot" &&
                it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == taskCls
        } ?: return 0
        val getSnapshot3 = runCatching {
            snapCls.declaredMethods.firstOrNull {
                it.name == "getSnapshot" &&
                    it.parameterTypes.size == 3 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[2] == Int::class.javaPrimitiveType
            }?.apply { isAccessible = true }
        }.getOrNull()
        val snapGetWm = runCatching {
            Class.forName("android.window.TaskSnapshot", false, ctx.classLoader)
                .getMethod("getWindowingMode")
        }.getOrNull()
        supplierMethod.isAccessible = true

        return runCatching {
            track(
                ctx.module.hook(supplierMethod).intercept { chain ->
                    if (broken) return@intercept chain.proceed()
                    val prefs = HookRegistry.prefs()
                    if (!prefs.isEnabled(Catalog.FREEFORM_ENHANCE)) return@intercept chain.proceed()
                    val self = chain.thisObject ?: return@intercept chain.proceed()
                    val task = chain.args.firstOrNull() ?: return@intercept chain.proceed()

                    val skip = runCatching {
                        val wm = (m.taskGetWindowingMode.invoke(task) as? Int) ?: 0
                        val id = m.taskId.getInt(task)
                        if (id <= 0) return@runCatching false

                        // 真实全屏运行后切后台触发全屏快照：立即把轻量小窗转正并放行正常全屏截图
                        if (wm == FreeformJumpPolicy.WINDOWING_MODE_FULLSCREEN) {
                            if (lightweightTasks.remove(id)) {
                                preExistingTasks.add(id)
                                if (promotedHits.incrementAndGet() <= LOG_LIMIT) {
                                    ctx.log(
                                        Log.INFO,
                                        "[$TAG] 轻量小窗全屏态截屏，已转正进入最近任务：task=$id pkg=${packageOf(m, task)}",
                                    )
                                }
                            }
                            return@runCatching false
                        }

                        if (wm != FreeformJumpPolicy.WINDOWING_MODE_FREEFORM) return@runCatching false

                        // 1) 若原本已有全屏快照（内存缓存中存在且 windowingMode == FULLSCREEN），绝不用小窗截图覆写
                        val existing = getSnapshot3?.invoke(self, id, 3, 0)
                        val existingWm = existing?.let { snapGetWm?.invoke(it) as? Int }
                        if (existingWm == FreeformJumpPolicy.WINDOWING_MODE_FULLSCREEN) {
                            if (snapshotProtectedHits.incrementAndGet() <= LOG_LIMIT) {
                                ctx.log(Log.INFO, "[$TAG] 保留原全屏卡片快照，跳过小窗覆写：task=$id pkg=${packageOf(m, task)}")
                            }
                            return@runCatching true
                        }
                        // 2) 冷后台原有正式任务（内存缓存已驱逐但磁盘保有原全屏快照），同样跳过小窗态覆写
                        if (existing == null && id in preExistingTasks && id !in lightweightTasks) {
                            if (snapshotProtectedHits.incrementAndGet() <= LOG_LIMIT) {
                                ctx.log(Log.INFO, "[$TAG] 保留冷后台全屏卡片快照，跳过小窗覆写：task=$id pkg=${packageOf(m, task)}")
                            }
                            return@runCatching true
                        }
                        // 3) 轻量小窗且开启不进卡片时无需抓小窗快照
                        val cfg = FreeformEnhance.from(prefs)
                        if (cfg.ephemeralRecents && id in lightweightTasks &&
                            FreeformEnhance.shouldHideFromRecents(cfg, packageOf(m, task), wasInRecentsBefore = false)
                        ) {
                            if (snapshotProtectedHits.incrementAndGet() <= LOG_LIMIT) {
                                ctx.log(Log.INFO, "[$TAG] 轻量小窗不进卡片，跳过小窗快照：task=$id pkg=${packageOf(m, task)}")
                            }
                            return@runCatching true
                        }
                        false
                    }.getOrDefault(false)

                    if (skip) null else chain.proceed()
                },
            )
            ctx.log(Log.INFO, "[$TAG] 小窗快照保护已挂上：$SNAPSHOT_CTRL_CLS#${supplierMethod.name}")
            1
        }.onFailure {
            ctx.log(Log.WARN, "[$TAG] hook $SNAPSHOT_CTRL_CLS#${supplierMethod.name} 失败", it)
        }.getOrDefault(0)
    }

    fun reset() {
        seeded.set(false)
        hiddenHits.set(0)
        promotedHits.set(0)
        snapshotProtectedHits.set(0)
        preExistingTasks.clear()
        lightweightTasks.clear()
        members = null
        broken = false
    }

    private fun ensureSeeded(m: Members, recentTasks: Any) {
        if (!seeded.compareAndSet(false, true)) return
        val list = runCatching { m.recentTasksList.get(recentTasks) as? List<*> }.getOrNull() ?: return
        for (item in list) {
            if (item == null) continue
            val id = runCatching { m.taskId.getInt(item) }.getOrDefault(-1)
            if (id > 0) preExistingTasks.add(id)
        }
    }

    private fun onTaskAdded(m: Members, task: Any) {
        val id = m.taskId.getInt(task)
        if (id <= 0) return
        val wm = (m.taskGetWindowingMode.invoke(task) as? Int) ?: 0
        when (wm) {
            FreeformJumpPolicy.WINDOWING_MODE_FULLSCREEN -> {
                // 轻量小窗关闭退到后台时，HyperOS 会把其 windowingMode 复位成 FULLSCREEN 并移到后台（不可见）；
                // 仅当其真正可见（最大化或从桌面重新全屏启动）时才转正，避免退出瞬间误转正。
                if (id in lightweightTasks && !isTaskVisible(m, task)) return
                lightweightTasks.remove(id)
                preExistingTasks.add(id)
            }
            FreeformJumpPolicy.WINDOWING_MODE_FREEFORM -> {
                if (id !in preExistingTasks) {
                    lightweightTasks.add(id)
                }
            }
        }
    }

    private fun shouldHideTask(
        ctx: HookContext,
        m: Members,
        cfg: FreeformEnhance.Config,
        task: Any,
    ): Boolean {
        val id = m.taskId.getInt(task)
        if (id <= 0) return false
        val pkg = packageOf(m, task)
        if (pkg != null && pkg in FreeformEnhance.PROTECTED_PACKAGES) return false

        val wm = (m.taskGetWindowingMode.invoke(task) as? Int) ?: 0
        if (wm == FreeformJumpPolicy.WINDOWING_MODE_FULLSCREEN) {
            if (id in lightweightTasks) {
                // HyperOS 退出小窗到后台（fillExitFreeformWct）会执行 reorder(false) + setWindowingMode(0)，
                // 使不可见的后台小窗任务呈现 wm == FULLSCREEN；
                // 仅当任务真实在前台全屏可见（最大化/从桌面全屏打开）时才转正，后台不可见则保持轻量隐藏。
                if (isTaskVisible(m, task)) {
                    lightweightTasks.remove(id)
                    preExistingTasks.add(id)
                    if (promotedHits.incrementAndGet() <= LOG_LIMIT) {
                        ctx.log(Log.INFO, "[$TAG] 轻量小窗转全屏，已转正进入最近任务：task=$id pkg=$pkg")
                    }
                    return false
                }
                val hide = FreeformEnhance.shouldHideFromRecents(cfg, pkg, wasInRecentsBefore = false)
                if (hide && hiddenHits.incrementAndGet() <= LOG_LIMIT) {
                    ctx.log(Log.INFO, "[$TAG] 保持隐藏已退后台的轻量小窗：task=$id pkg=$pkg")
                }
                return hide
            }
            preExistingTasks.add(id)
            return false
        }

        if (wm == FreeformJumpPolicy.WINDOWING_MODE_FREEFORM) {
            if (id !in preExistingTasks) {
                lightweightTasks.add(id)
            }
            val existedBefore = (id in preExistingTasks) && (id !in lightweightTasks)
            val hide = FreeformEnhance.shouldHideFromRecents(cfg, pkg, existedBefore)
            if (hide && hiddenHits.incrementAndGet() <= LOG_LIMIT) {
                ctx.log(Log.INFO, "[$TAG] 隐藏轻量小窗卡片：task=$id pkg=$pkg existedBefore=$existedBefore")
            }
            return hide
        }

        // 关闭动画尾段或非全屏态的已标记轻量小窗，同样保持隐藏不闪卡
        if (id in lightweightTasks) {
            return FreeformEnhance.shouldHideFromRecents(cfg, pkg, wasInRecentsBefore = false)
        }
        return false
    }

    private fun isTaskVisible(m: Members, task: Any): Boolean {
        val visible = runCatching { m.taskIsVisible?.invoke(task) == true }.getOrDefault(false)
        if (visible) return true
        return runCatching { m.taskIsVisibleRequested?.invoke(task) == true }.getOrDefault(false)
    }

    private fun packageOf(m: Members, task: Any): String? {
        val real = runCatching { m.taskRealActivity?.get(task) as? ComponentName }.getOrNull()
        if (real != null && real.packageName.isNotEmpty()) return real.packageName
        return runCatching { m.taskGetBasePackageName?.invoke(task) as? String }.getOrNull()
    }

    private fun resolve(ctx: HookContext, recentCls: Class<*>, taskCls: Class<*>): Members? = synchronized(this) {
        members?.let { return it }
        if (broken) return null
        return try {
            Members(
                recentTasksList = findField(recentCls, "mTasks"),
                taskId = findField(taskCls, "mTaskId"),
                taskGetWindowingMode = findMethod(taskCls, "getWindowingMode"),
                taskIsVisible = runCatching { findMethod(taskCls, "isVisible") }.getOrNull(),
                taskIsVisibleRequested = runCatching { findMethod(taskCls, "isVisibleRequested") }.getOrNull(),
                taskRealActivity = runCatching { findField(taskCls, "realActivity") }.getOrNull(),
                taskGetBasePackageName = runCatching { findMethod(taskCls, "getBasePackageName") }.getOrNull(),
            ).also { members = it }
        } catch (t: Throwable) {
            broken = true
            ctx.log(Log.WARN, "[$TAG] RecentTasks 反射成员解析失败，降级为仅关闭后清理", t)
            null
        }
    }

    private fun findField(start: Class<*>, name: String): Field {
        var c: Class<*>? = start
        while (c != null) {
            runCatching { return c.getDeclaredField(name).apply { isAccessible = true } }
            c = c.superclass
        }
        throw NoSuchFieldException("${start.name}#$name")
    }

    private fun findMethod(start: Class<*>, name: String, vararg params: Class<*>): Method {
        var c: Class<*>? = start
        while (c != null) {
            runCatching { return c.getDeclaredMethod(name, *params).apply { isAccessible = true } }
            c = c.superclass
        }
        throw NoSuchMethodException("${start.name}#$name")
    }

    private class Members(
        val recentTasksList: Field,
        val taskId: Field,
        val taskGetWindowingMode: Method,
        val taskIsVisible: Method?,
        val taskIsVisibleRequested: Method?,
        val taskRealActivity: Field?,
        val taskGetBasePackageName: Method?,
    )
}
