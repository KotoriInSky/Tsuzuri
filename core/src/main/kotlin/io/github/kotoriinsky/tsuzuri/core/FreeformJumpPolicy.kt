package io.github.kotoriinsky.tsuzuri.core

/**
 * Flyme 风格「小窗跳转」的纯判定逻辑（无 Android 依赖，供 `system_server` hook 与单测共用）。
 *
 * 覆盖五类跳转场景（全部受 [FreeformEnhance.Config] 对应子开关与排除名单控制）：
 *  1. **小窗内跨应用保持小窗**（补 HyperOS 只继承同包小窗的缺口）；
 *  2. **应用内跳系统设置走小窗**（`android.settings.*`，自动跳过电池优化/输入法/通知使用权）；
 *  3. **划词 / 文本网页搜索走小窗**（`android.intent.action.WEB_SEARCH`）；
 *  4. **游戏内跨应用跳转走小窗**（游戏模式下调起微信/QQ 登录、支付、攻略等第三方应用）；
 *  5. **通用跨应用跳转走小窗**（全屏非系统应用跳转另一应用，默认关闭，支持排除名单）。
 */
object FreeformJumpPolicy {

    const val WINDOWING_MODE_FULLSCREEN = 1
    const val WINDOWING_MODE_FREEFORM = 5

    /** 桌面冷启后极短时间内的链式跨包启动（如 Gemini 壳 → Google 宿主），视为跳板直接全屏放行。 */
    const val LAUNCHER_TRAMPOLINE_FAST_MS = 1500L

    /** 桌面冷启后若来源 Activity 正在 finish 或透明无界面，放宽到此时间窗内仍视为跳板。 */
    const val LAUNCHER_TRAMPOLINE_WINDOW_MS = 3000L

    /** 判定本次跨包跳转是否为刚从桌面冷启的跳板壳转交。 */
    fun isLauncherTrampoline(
        elapsedSinceLauncherMs: Long,
        sourceFinishing: Boolean,
        sourceTransparent: Boolean,
    ): Boolean {
        if (elapsedSinceLauncherMs < 0L || elapsedSinceLauncherMs > LAUNCHER_TRAMPOLINE_WINDOW_MS) {
            return false
        }
        return elapsedSinceLauncherMs <= LAUNCHER_TRAMPOLINE_FAST_MS || sourceFinishing || sourceTransparent
    }

    private const val SETTINGS_PACKAGE = "com.android.settings"

    /** 与 Flyme `mSkipSettingList` 对齐：这些系统设置页依赖全屏交互或特殊授权，不改小窗。 */
    val SKIP_SETTINGS_ACTIONS: Set<String> = setOf(
        "android.settings.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
        "android.settings.INPUT_METHOD_SETTINGS",
        "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS",
    )

    /** 权限、系统选择器、相机拍照、文件/相册选取等交互页不拦截进小窗。 */
    val SKIP_ACTIONS: Set<String> = setOf(
        "android.content.pm.action.REQUEST_PERMISSIONS",
        "android.intent.action.CHOOSER",
        "android.intent.action.PICK",
        "android.intent.action.GET_CONTENT",
        "android.intent.action.OPEN_DOCUMENT",
        "android.intent.action.OPEN_DOCUMENT_TREE",
        "android.intent.action.CREATE_DOCUMENT",
        "android.provider.action.PICK_IMAGES",
        "android.media.action.IMAGE_CAPTURE",
        "android.media.action.VIDEO_CAPTURE",
        "android.media.action.STILL_IMAGE_CAMERA",
        "android.media.action.VIDEO_CAMERA",
        "android.bluetooth.adapter.action.REQUEST_ENABLE",
        "android.bluetooth.adapter.action.REQUEST_DISCOVERABLE",
    )

    /** 系统弹窗 / 权限 / 选人 / 应用锁 / 双开选择类 Activity 不改小窗。 */
    private val SKIP_CLASS_TOKENS: List<String> = listOf(
        "ResolverActivity",
        "ChooserActivity",
        "GrantPermissionsActivity",
        "AppLockActivity",
        "ConfirmDeviceCredential",
        "ConfirmLockPassword",
        "ConfirmLockPattern",
        "XSpaceResolveActivity",
        "PhotoPickerActivity",
        "DocumentsActivity",
        "BiometricPrompt",
    )

    /** 永远不作为小窗跳转目标的系统核心 / 权限 / 相机包。 */
    private val SKIP_TARGET_PACKAGES: Set<String> = setOf(
        "com.android.systemui",
        "com.miui.home",
        "com.mi.android.globallauncher",
        "com.miui.fliphome",
        "android",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.intentresolver",
        "com.android.photopicker",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.miui.packageinstaller",
        "com.android.camera",
        "com.miui.securitycore",
    )

    /** 系统分享动作（含单条分享与多图/多文件分享）。 */
    val SHARE_ACTIONS: Set<String> = setOf(
        "android.intent.action.SEND",
        "android.intent.action.SEND_MULTIPLE",
    )

    /** 发出系统分享目标启动的分享面板包名。 */
    private val SHARE_CHOOSER_PACKAGES: Set<String> = setOf(
        "com.android.intentresolver",
        "android",
    )

    /** 无独立应用界面或需保持原生弹层的系统分享目标（互传 / 贴背屏 / 蓝牙 / 打印等），不进小窗。 */
    private val SKIP_SHARE_TARGET_PACKAGES: Set<String> = setOf(
        "com.xiaomi.mishare.connectivity",
        "com.xiaomi.subscreencenter",
        "com.android.printspooler",
        "com.android.bluetooth",
        "com.android.nfc",
        "com.xiaomi.mirror",
        "com.xiaomi.aiasst.vision",
        "com.miui.contentextension",
        "com.miui.tsmclient",
        "com.google.android.gms",
    )

    enum class Reason {
        FROM_FREEFORM,
        SHARE,
        TO_SETTINGS,
        TEXT_SEARCH,
        IN_GAME,
        TO_THIRD,
    }

    sealed interface Decision {
        data object Pass : Decision
        data class OpenFreeform(val reason: Reason, val forceNewTask: Boolean = true) : Decision
    }

    data class Request(
        val targetPackage: String,
        val targetClassName: String? = null,
        val action: String? = null,
        val callerPackage: String? = null,
        val sourcePackage: String? = null,
        val sourceWindowingMode: Int = 0,
        val sourceIsHome: Boolean = false,
        val targetIsHome: Boolean = false,
        val targetIsSystem: Boolean = false,
        val callerIsSystem: Boolean = false,
        val callerIsLauncher: Boolean = false,
        val isGameCaller: Boolean = false,
        val underFullPackage: String? = null,
        val hasExplicitWindowingMode: Boolean = false,
        val isKeyguardLocked: Boolean = false,
        val isDesktopMode: Boolean = false,
        val inSplitScreen: Boolean = false,
        val sourceIsLauncherTrampoline: Boolean = false,
    )

    fun decide(config: FreeformEnhance.Config, req: Request): Decision {
        if (!config.needsJumpHooks) return Decision.Pass
        if (req.isKeyguardLocked || req.isDesktopMode || req.inSplitScreen || req.hasExplicitWindowingMode) {
            return Decision.Pass
        }
        if (req.targetPackage.isBlank() || req.targetIsHome) return Decision.Pass
        if (req.targetPackage in SKIP_TARGET_PACKAGES) return Decision.Pass
        if (req.action != null && req.action in SKIP_ACTIONS) return Decision.Pass
        if (isSkippedClass(req.targetClassName)) return Decision.Pass

        val originPkg = req.sourcePackage?.takeIf { it.isNotBlank() } ?: req.callerPackage?.takeIf { it.isNotBlank() }
        if (req.targetPackage in config.jumpBlocklist) return Decision.Pass
        if (originPkg != null && originPkg in config.jumpBlocklist) return Decision.Pass
        if (req.callerPackage != null && req.callerPackage in config.jumpBlocklist) return Decision.Pass

        val action = req.action
        // 0. 分享小窗（优先于 callerIsSystem：系统分享面板 com.android.intentresolver 属于系统包）
        if (config.jumpShare && action != null && action in SHARE_ACTIONS) {
            if (req.targetPackage !in SKIP_SHARE_TARGET_PACKAGES) {
                val fromChooser = req.sourcePackage in SHARE_CHOOSER_PACKAGES
                val shareOrigin = if (fromChooser) req.callerPackage else originPkg
                val sameAsOrigin = shareOrigin != null && shareOrigin == req.targetPackage
                val sameAsUnderFull = !fromChooser && req.underFullPackage != null && req.targetPackage == req.underFullPackage
                if (fromChooser) {
                    if (!sameAsOrigin) {
                        return Decision.OpenFreeform(Reason.SHARE, forceNewTask = true)
                    }
                } else if (!req.sourceIsHome && !req.callerIsLauncher && !sameAsOrigin && !sameAsUnderFull && shareOrigin != null) {
                    return Decision.OpenFreeform(Reason.SHARE, forceNewTask = true)
                }
            }
            return Decision.Pass
        }

        // 1. 小窗内跨应用跳转保持小窗（同包已由 HyperOS 原生 + FreeformTrampolinePlacement 处理）
        if (config.jumpFromFreeform && req.sourceWindowingMode == WINDOWING_MODE_FREEFORM) {
            if (originPkg != null && originPkg != req.targetPackage) {
                // 回跳到当前正显示在底层的全屏主应用时放行，避免在主屏之上叠出重复小窗
                if (req.underFullPackage != null && req.targetPackage == req.underFullPackage) {
                    return Decision.Pass
                }
                return Decision.OpenFreeform(Reason.FROM_FREEFORM, forceNewTask = true)
            }
            return Decision.Pass
        }

        // 以下四类均针对非小窗、非桌面的前台应用发起的跳转
        if (req.sourceIsHome || req.sourceWindowingMode == WINDOWING_MODE_FREEFORM) {
            return Decision.Pass
        }
        // 刚从桌面冷启的壳 / 跳板应用链式拉起真正宿主（如 Gemini → Google），全屏放行
        if (req.sourceIsLauncherTrampoline) {
            return Decision.Pass
        }

        // 2. 应用内跳系统设置走小窗
        if (config.jumpToSettings && action != null && action.startsWith("android.settings.")) {
            if (action !in SKIP_SETTINGS_ACTIONS &&
                originPkg != null &&
                originPkg != SETTINGS_PACKAGE &&
                originPkg != req.targetPackage &&
                !req.callerIsLauncher
            ) {
                return Decision.OpenFreeform(Reason.TO_SETTINGS, forceNewTask = true)
            }
            return Decision.Pass
        }

        // 3. 划词 / 文本网页搜索走小窗
        if (config.jumpTextSearch && action == "android.intent.action.WEB_SEARCH") {
            if (originPkg != null && originPkg != req.targetPackage && !req.callerIsLauncher) {
                return Decision.OpenFreeform(Reason.TEXT_SEARCH, forceNewTask = true)
            }
            return Decision.Pass
        }

        // 4 & 5 均要求来源为非系统、非桌面的第三方应用且跨包跳转，且不回跳底层全屏应用自身
        if (originPkg == null || originPkg == req.targetPackage) return Decision.Pass
        if (req.callerIsSystem || req.callerIsLauncher) return Decision.Pass
        if (req.underFullPackage != null && req.targetPackage == req.underFullPackage) return Decision.Pass

        // 4. 游戏内跨应用跳转走小窗（不拦截纯系统页，保持与 Flyme 一致）
        if (config.jumpInGame && req.isGameCaller) {
            if (!req.targetIsSystem) {
                return Decision.OpenFreeform(Reason.IN_GAME, forceNewTask = true)
            }
            return Decision.Pass
        }

        // 5. 通用跨应用跳转走小窗
        if (config.jumpToThird) {
            return Decision.OpenFreeform(Reason.TO_THIRD, forceNewTask = true)
        }

        return Decision.Pass
    }

    private fun isSkippedClass(className: String?): Boolean {
        if (className.isNullOrBlank()) return false
        return SKIP_CLASS_TOKENS.any { token -> className.contains(token) }
    }
}
