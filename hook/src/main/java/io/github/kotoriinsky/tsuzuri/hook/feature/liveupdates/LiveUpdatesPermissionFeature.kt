package io.github.kotoriinsky.tsuzuri.hook.feature.liveupdates

import android.app.Notification
import android.app.NotificationChannel
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.LiveUpdatesBridge
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport

/**
 * Android 16/17 官方 Live Updates 权限放行（`system_server` 侧，[Catalog.LIVE_UPDATES_ISLAND]）。
 *
 * HyperOS 4 设置未向第三方应用暴露 `android.permission.POST_PROMOTED_NOTIFICATIONS` 开关，
 * 导致 Google Maps、Uber 等海外应用调用 `canPostPromotedNotifications()` 返回 `false` 或
 * 发送的 Live Updates 通知在 `fixNotificationWithChannel` 中被剥离 `FLAG_PROMOTED_ONGOING (0x40000)`。
 *
 * 仅在模块开关开启时：
 *  1. `checkPostPromotedNotificationPermission(String, int)` 返回 `true`；
 *  2. `fixNotificationWithChannel(...)` 之后若 `isPromotable(n, ch) == true`，补齐 `FLAG_PROMOTED_ONGOING`。
 */
internal object LiveUpdatesPermissionFeature : Feature(Catalog.require(Catalog.LIVE_UPDATES_ISLAND)) {

    private const val TAG = "FP-LiveUpdatesPerm"
    private const val CLS_NMS = "com.android.server.notification.NotificationManagerService"

    override val installId: String = "${Catalog.LIVE_UPDATES_ISLAND}.permission"

    override fun supportsProcess(processName: String, isSystemServer: Boolean): Boolean = isSystemServer

    override fun install(ctx: HookContext): InstallReport {
        val nmsCls = runCatching { Class.forName(CLS_NMS, false, ctx.classLoader) }.getOrNull()
            ?: return InstallReport(0, missing = listOf(CLS_NMS))

        var hooked = 0
        val missing = mutableListOf<String>()

        val checkPerm = runCatching {
            nmsCls.getDeclaredMethod(
                "checkPostPromotedNotificationPermission",
                String::class.java,
                Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }
        }.getOrNull()
        if (checkPerm != null) {
            track(ctx.module.hook(checkPerm).intercept { chain ->
                if (HookRegistry.prefs().isEnabled(Catalog.LIVE_UPDATES_ISLAND)) {
                    return@intercept true
                }
                chain.proceed()
            })
            hooked++
        } else {
            missing.add("NMS#checkPostPromotedNotificationPermission")
        }

        val isPromotable = runCatching {
            nmsCls.getDeclaredMethod(
                "isPromotable",
                Notification::class.java,
                NotificationChannel::class.java,
            ).apply { isAccessible = true }
        }.getOrNull()

        val fixWithChannel = runCatching {
            nmsCls.getDeclaredMethod(
                "fixNotificationWithChannel",
                Notification::class.java,
                NotificationChannel::class.java,
                Int::class.javaPrimitiveType,
                String::class.java,
            ).apply { isAccessible = true }
        }.getOrNull()

        if (fixWithChannel != null && isPromotable != null) {
            track(ctx.module.hook(fixWithChannel).intercept { chain ->
                val result = chain.proceed()
                if (!HookRegistry.prefs().isEnabled(Catalog.LIVE_UPDATES_ISLAND)) return@intercept result
                val nms = chain.thisObject ?: return@intercept result
                val notif = chain.args.getOrNull(0) as? Notification ?: return@intercept result
                val channel = chain.args.getOrNull(1) as? NotificationChannel ?: return@intercept result
                if ((notif.flags and LiveUpdatesBridge.FLAG_PROMOTED_ONGOING) == 0) {
                    val promotable = runCatching {
                        isPromotable.invoke(nms, notif, channel) as? Boolean
                    }.getOrDefault(false) ?: false
                    if (promotable) {
                        notif.flags = notif.flags or LiveUpdatesBridge.FLAG_PROMOTED_ONGOING
                        val pkg = chain.args.getOrNull(3) as? String ?: ""
                        ctx.log(Log.INFO, "$TAG: 已放行 Live Update 标记 pkg=$pkg")
                    }
                }
                result
            })
            hooked++
        } else {
            missing.add("NMS#fixNotificationWithChannel/isPromotable")
        }

        return InstallReport(hooked, missing)
    }
}
