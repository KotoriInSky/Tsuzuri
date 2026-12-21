package io.github.kotoriinsky.tsuzuri.hook.feature.backtap

import android.app.BroadcastOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.LauncherApps
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.ActivityTargets
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.GlobalRecognition
import io.github.kotoriinsky.tsuzuri.core.IntentTargets
import io.github.kotoriinsky.tsuzuri.core.Keys
import io.github.kotoriinsky.tsuzuri.core.LinkTargets
import io.github.kotoriinsky.tsuzuri.core.OrderedItems
import io.github.kotoriinsky.tsuzuri.core.ScopeTarget
import io.github.kotoriinsky.tsuzuri.core.ShortcutEntries
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 后背敲击（`system_server`）：
 *
 * 直接复用小米系统自带的 `MiuiBackTapGestureService` 与硬件 `dbtap_v2`（type `33171045`）传感器，
 * 零额外功耗且继承原生触摸防误触与游戏模式过滤。
 * 监听配置变更后即时调用 `updateBackTapFeatureState()` 刷新传感器注册，无需再次开关屏幕。
 */
internal object BackTapFeature : Feature(Catalog.require(Catalog.BACK_TAP)) {

    private const val TAG = "FP-BackTap"
    private const val SERVICE_CLS = "com.miui.server.input.MiuiBackTapGestureService"
    private const val LISTENER_CLS = "com.miui.server.input.MiuiBackTapGestureService\$1"
    private const val SHORTCUT_UTILS_CLS = "com.miui.server.input.util.ShortCutActionsUtils"

    private val KEY_ENABLE = Keys.enabled(Catalog.BACK_TAP)
    private val KEY_DOUBLE = Keys.pref(Catalog.BACK_TAP, "double_tap")
    private val KEY_DOUBLE_TARGETS = Keys.pref(Catalog.BACK_TAP, "double_tap_targets")
    private val KEY_TRIPLE = Keys.pref(Catalog.BACK_TAP, "triple_tap")
    private val KEY_TRIPLE_TARGETS = Keys.pref(Catalog.BACK_TAP, "triple_tap_targets")
    private val KEY_PREF_PREFIX = Keys.pref(Catalog.BACK_TAP, "")

    private val torchOn = AtomicBoolean(false)
    @Volatile
    private var torchCallbackRegistered = false
    @Volatile
    private var serviceContext: Context? = null
    @Volatile
    private var serviceRef: WeakReference<Any>? = null
    private var hookCtx: HookContext? = null
    private var prefListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    override fun supportsProcess(processName: String, isSystemServer: Boolean) = isSystemServer

    override fun install(ctx: HookContext): InstallReport {
        hookCtx = ctx
        val cl = ctx.classLoader
        val serviceCls = runCatching { Class.forName(SERVICE_CLS, false, cl) }.getOrNull()
            ?: return InstallReport(0, notes = listOf("missing:$SERVICE_CLS"))
        val listenerCls = runCatching { Class.forName(LISTENER_CLS, false, cl) }.getOrNull()
            ?: return InstallReport(0, notes = listOf("missing:$LISTENER_CLS"))

        var hooked = 0

        // 1. 若模块配置了任一动作，checkEmpty("none") 返回 false，使亮屏时自动注册传感器监听
        hooked += runCatching {
            val m = serviceCls.getDeclaredMethod("checkEmpty", String::class.java)
            m.isAccessible = true
            track(
                ctx.module.hook(m).intercept { chain ->
                    chain.thisObject?.let { serviceRef = WeakReference(it) }
                    if (HookRegistry.prefs().isEnabled(key) && hasCustomAction()) {
                        false
                    } else {
                        chain.proceed()
                    }
                },
            )
            1
        }.getOrDefault(0)

        // 2. 拿取服务实例与 Context
        hooked += runCatching {
            val m = serviceCls.getDeclaredMethod("init", Context::class.java)
            m.isAccessible = true
            track(
                ctx.module.hook(m).intercept { chain ->
                    val res = chain.proceed()
                    val svc = chain.thisObject
                    if (svc != null) {
                        serviceRef = WeakReference(svc)
                        serviceContext = readField(svc, "mContext") as? Context
                    }
                    res
                },
            )
            1
        }.getOrDefault(0)

        // 3. 双击 / 三击回调接管
        hooked += hookTapCallback(ctx, listenerCls, "onBackDoubleTap", "back_double_tap", KEY_DOUBLE, KEY_DOUBLE_TARGETS)
        hooked += hookTapCallback(ctx, listenerCls, "onBackTripleTap", "back_triple_tap", KEY_TRIPLE, KEY_TRIPLE_TARGETS)

        // 4. 配置变更实时刷新传感器注册状态（修改动作后立即注册/注销）
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changedKey ->
            if (changedKey == null || changedKey == KEY_ENABLE || changedKey.startsWith(KEY_PREF_PREFIX)) {
                refreshSensorRegistration(ctx)
            }
        }
        prefListener = listener
        runCatching { ctx.store?.registerOnSharedPreferenceChangeListener(listener) }
        refreshSensorRegistration(ctx)

        ctx.log(Log.INFO, "[$TAG] 已挂载：hooked=$hooked enabled=${HookRegistry.prefs().isEnabled(key)}")
        return InstallReport(hooked)
    }

    private fun refreshSensorRegistration(ctx: HookContext) {
        val svc = serviceRef?.get() ?: return
        runCatching {
            val m = svc.javaClass.getDeclaredMethod("updateBackTapFeatureState")
            m.isAccessible = true
            m.invoke(svc)
            ctx.log(Log.INFO, "[$TAG] 已刷新背部传感器注册状态 hasAction=${hasCustomAction()}")
        }.onFailure { t ->
            ctx.log(Log.WARN, "[$TAG] 刷新传感器注册状态失败", t)
        }
    }

    private fun hookTapCallback(
        ctx: HookContext,
        listenerCls: Class<*>,
        methodName: String,
        shortcutName: String,
        prefKey: String,
        targetsKey: String,
    ): Int = runCatching {
        val m = listenerCls.getDeclaredMethod(methodName, String::class.java)
        m.isAccessible = true
        track(
            ctx.module.hook(m).intercept { chain ->
                if (!HookRegistry.prefs().isEnabled(key)) return@intercept chain.proceed()
                val action = HookRegistry.prefs().rawString(prefKey, "none") ?: "none"
                if (action == "none") return@intercept chain.proceed()

                val listener = chain.thisObject ?: return@intercept chain.proceed()
                val service = readField(listener, "this\$0") ?: return@intercept chain.proceed()
                serviceRef = WeakReference(service)
                val context = (readField(service, "mContext") as? Context) ?: serviceContext
                    ?: return@intercept chain.proceed()

                val isGameMode = (readField(service, "mIsGameMode") as? Boolean) == true
                if (isGameMode) {
                    ctx.log(Log.DEBUG, "[$TAG] 游戏模式中，忽略 $shortcutName")
                    return@intercept null
                }

                val touchHelper = readField(service, "mBackTapTouchHelper")
                val touching = touchHelper?.let {
                    runCatching { it.javaClass.getMethod("checkTouchStatus").invoke(it) as? Boolean }.getOrNull()
                } == true
                if (touching) {
                    ctx.log(Log.DEBUG, "[$TAG] 触摸防误触拦截 $shortcutName")
                    return@intercept null
                }

                executeAction(ctx, context, action, shortcutName, targetsKey)
                null
            },
        )
        1
    }.getOrDefault(0)

    private fun hasCustomAction(): Boolean {
        val prefs = HookRegistry.prefs()
        return (prefs.rawString(KEY_DOUBLE, "none") ?: "none") != "none" ||
            (prefs.rawString(KEY_TRIPLE, "none") ?: "none") != "none"
    }

    private fun executeAction(
        ctx: HookContext,
        context: Context,
        action: String,
        shortcutName: String,
        targetsKey: String,
    ) {
        when (action) {
            "global_recognition" -> triggerGlobalRecognition(ctx, context)
            "flashlight" -> toggleFlashlight(ctx, context, shortcutName)
            "screenshot" -> triggerSystemShortcut(ctx, context, "screen_shot", shortcutName)
            "mute" -> triggerSystemShortcut(ctx, context, "mute", shortcutName)
            "camera" -> triggerSystemShortcut(ctx, context, "launch_camera", shortcutName)
            "recents" -> triggerSystemShortcut(ctx, context, "launch_recents", shortcutName)
            "alipay_scan" -> triggerSystemShortcut(ctx, context, "launch_alipay_scanner", shortcutName)
            "alipay_pay" -> triggerSystemShortcut(ctx, context, "launch_alipay_payment_code", shortcutName)
            "wechat_scan" -> triggerSystemShortcut(ctx, context, "launch_wechat_scanner", shortcutName)
            "wechat_pay" -> triggerSystemShortcut(ctx, context, "launch_wechat_payment_code", shortcutName)
            "launch_app" -> launchConfiguredTarget(ctx, context, targetsKey)
        }
    }

    private fun launchConfiguredTarget(ctx: HookContext, context: Context, targetsKey: String) {
        val raw = HookRegistry.prefs().rawString(targetsKey, null)
        val first = OrderedItems.decode(raw).firstOrNull()
        if (first.isNullOrBlank()) {
            ctx.log(Log.WARN, "[$TAG] 未选择打开目标 ($targetsKey)")
            return
        }

        // 1. 老式快捷方式 Intent (intent:)
        if (IntentTargets.isIntent(first)) {
            val intent = io.github.kotoriinsky.tsuzuri.hook.feature.smallwindow.FanIntents.parseSafeIntent(ctx, first)
            if (intent != null) {
                startActivitySafely(ctx, context, intent, first)
            }
            return
        }

        // 2. 显式页面 (activity:)
        if (ActivityTargets.isActivity(first)) {
            val parsed = ActivityTargets.parse(first)
            if (parsed is ActivityTargets.Result.Ok) {
                val intent = Intent().apply {
                    component = ComponentName(parsed.packageName, parsed.activityName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivitySafely(ctx, context, intent, first)
            }
            return
        }

        // 2. 链接 (link:)
        if (LinkTargets.isLink(first)) {
            val uri = LinkTargets.uriOf(first)
            if (LinkTargets.check(uri) == null) {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivitySafely(ctx, context, intent, first)
            }
            return
        }

        // 3. 应用或快捷方式
        val entry = ShortcutEntries.parse(first)
        when (entry.kind) {
            ShortcutEntries.Kind.SHORTCUT -> {
                val shortcutId = entry.id ?: return
                runCatching {
                    val la = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
                    la?.startShortcut(entry.pkg, shortcutId, null, null, Process.myUserHandle())
                    ctx.log(Log.INFO, "[$TAG] 已启动快捷方式：${entry.pkg}/$shortcutId")
                }.onFailure { t ->
                    ctx.log(Log.WARN, "[$TAG] 启动快捷方式失败：$first", t)
                }
            }
            ShortcutEntries.Kind.APP -> {
                val intent = context.packageManager.getLaunchIntentForPackage(entry.pkg)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (intent != null) {
                    startActivitySafely(ctx, context, intent, entry.pkg)
                } else {
                    ctx.log(Log.WARN, "[$TAG] 找不到应用启动入口：${entry.pkg}")
                }
            }
            ShortcutEntries.Kind.LINK, ShortcutEntries.Kind.INTENT, ShortcutEntries.Kind.ACTIVITY, ShortcutEntries.Kind.INVALID -> Unit
        }
    }

    private fun startActivitySafely(ctx: HookContext, context: Context, intent: Intent, label: String) {
        runCatching {
            val m = context.javaClass.getMethod("startActivityAsUser", Intent::class.java, android.os.UserHandle::class.java)
            val curUser = android.os.UserHandle::class.java.getField("CURRENT").get(null) as android.os.UserHandle
            m.invoke(context, intent, curUser)
            ctx.log(Log.INFO, "[$TAG] 已启动目标：$label")
        }.recoverCatching {
            context.startActivity(intent)
            ctx.log(Log.INFO, "[$TAG] 已启动目标：$label")
        }.onFailure { t ->
            ctx.log(Log.WARN, "[$TAG] 启动目标失败：$label", t)
        }
    }

    private fun triggerGlobalRecognition(ctx: HookContext, context: Context) {
        runCatching {
            val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
            context.sendBroadcast(
                Intent(GlobalRecognition.ACTION_TILE)
                    .setPackage(ScopeTarget.SYSTEM_UI.packageName)
                    .putExtra(GlobalRecognition.EXTRA_INSTANT, true)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
                null,
                options,
            )
            ctx.log(Log.INFO, "[$TAG] 已通过背部敲击触发全局识屏")
        }.onFailure { t ->
            ctx.log(Log.WARN, "[$TAG] 触发全局识屏失败", t)
        }
    }

    /**
     * 优先走小米系统手电筒入口（`ShortCutActionsUtils#triggerFunction("turn_on_torch")` /
     * `miui.intent.action.TOGGLE_TORCH`），这样才能触发系统手电筒状态机与手电筒超级岛。
     * 注意反编译实证 `ShortCutActionsUtils#launchTorch(Bundle extra)` 在 `extra != null` 时会读取
     * `extra_torch_enabled`（缺省 false），因此显式传入翻转后的目标态与 `skip_telecom_check`。
     * 仅在系统入口全部不可用时才回退底层 `CameraManager.setTorchMode`。
     */
    private fun toggleFlashlight(ctx: HookContext, context: Context, shortcutName: String) {
        val isOpen = runCatching {
            Settings.Global.getInt(context.contentResolver, "torch_state", 0) != 0
        }.getOrElse { torchOn.get() }
        val next = !isOpen

        val byShortcut = runCatching {
            val cls = Class.forName(SHORTCUT_UTILS_CLS, false, ctx.classLoader)
            val utils = cls.getMethod("getInstance", Context::class.java).invoke(null, context)
            val m = cls.getMethod(
                "triggerFunction",
                String::class.java,
                String::class.java,
                Bundle::class.java,
                Boolean::class.javaPrimitiveType,
            )
            val extras = Bundle().apply {
                putBoolean("extra_torch_enabled", next)
                putBoolean("skip_telecom_check", true)
            }
            val ok = m.invoke(utils, "turn_on_torch", shortcutName, extras, false) as? Boolean ?: false
            if (ok) {
                torchOn.set(next)
                ctx.log(Log.INFO, "[$TAG] 已通过系统手电筒入口切换：$next ($shortcutName)")
            }
            ok
        }.getOrDefault(false)
        if (byShortcut) return

        val byBroadcast = runCatching {
            val intent = Intent("miui.intent.action.TOGGLE_TORCH").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra("miui.intent.extra.IS_ENABLE", next)
            }
            context.sendBroadcast(intent)
            torchOn.set(next)
            ctx.log(Log.INFO, "[$TAG] 已通过系统广播切换手电筒：$next")
            true
        }.getOrDefault(false)
        if (byBroadcast) return

        runCatching {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
            if (!torchCallbackRegistered) {
                torchCallbackRegistered = true
                cm.registerTorchCallback(
                    object : CameraManager.TorchCallback() {
                        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                            torchOn.set(enabled)
                        }
                    },
                    null,
                )
            }
            val backCameraId = cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                hasFlash && facing == CameraCharacteristics.LENS_FACING_BACK
            } ?: return
            val fallbackNext = !torchOn.get()
            cm.setTorchMode(backCameraId, fallbackNext)
            torchOn.set(fallbackNext)
            ctx.log(Log.INFO, "[$TAG] 系统入口不可用，回退 CameraManager 切换手电筒：$fallbackNext")
        }.onFailure { t ->
            ctx.log(Log.WARN, "[$TAG] 切换手电筒失败", t)
        }
    }

    private fun triggerSystemShortcut(ctx: HookContext, context: Context, function: String, shortcutName: String) {
        runCatching {
            val cls = Class.forName(SHORTCUT_UTILS_CLS, false, ctx.classLoader)
            val utils = cls.getMethod("getInstance", Context::class.java).invoke(null, context)
            val m = cls.getMethod(
                "triggerFunction",
                String::class.java,
                String::class.java,
                Bundle::class.java,
                Boolean::class.javaPrimitiveType,
            )
            m.invoke(utils, function, shortcutName, Bundle(), false)
            ctx.log(Log.INFO, "[$TAG] 已触发系统动作：$function ($shortcutName)")
        }.onFailure { t ->
            ctx.log(Log.WARN, "[$TAG] 触发系统动作失败：$function", t)
        }
    }

    private fun readField(target: Any, name: String): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null) {
            try {
                val f = c.getDeclaredField(name)
                f.isAccessible = true
                return f.get(target)
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            }
        }
        return null
    }

    override fun uninstall() {
        prefListener?.let { l -> runCatching { hookCtx?.store?.unregisterOnSharedPreferenceChangeListener(l) } }
        prefListener = null
        serviceRef = null
        serviceContext = null
        hookCtx = null
        super.uninstall()
    }
}
