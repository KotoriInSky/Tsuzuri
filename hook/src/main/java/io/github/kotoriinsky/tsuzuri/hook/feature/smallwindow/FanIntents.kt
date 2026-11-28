package io.github.kotoriinsky.tsuzuri.hook.feature.smallwindow

import android.app.ActivityOptions
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.IntentTargets
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.feature.gesture.SystemUiEnv

/**
 * 老式快捷方式（`ACTION_CREATE_SHORTCUT` 回传的 `intent:...`）启动器。
 *
 * 与 [FanLinks] 分离：用户手填 `link:` 仍只允许隐式 scheme，本类仅解析 [IntentTargets] 校验过的
 * 快捷方式 Intent，并强制剥离 URI 授权标志（`FLAG_GRANT_*_URI_PERMISSION`）。
 */
internal object FanIntents {

    private const val GRANT_FLAGS =
        Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION

    private val UNSAFE_SCHEMES = setOf("file", "data", "javascript", "blob")

    /** 校验并解析为可安全启动的 Intent；不合法返回 null 并记日志。 */
    fun parseSafeIntent(hook: HookContext, rawKey: String): Intent? {
        val bad = IntentTargets.check(rawKey)
        if (bad != null) {
            hook.log(Log.WARN, "快捷方式 Intent 未通过校验（${bad.name}），不启动：$rawKey")
            return null
        }
        val uri = IntentTargets.intentUriOf(rawKey) ?: return null
        val intent = try {
            Intent.parseUri(uri, Intent.URI_INTENT_SCHEME)
        } catch (t: Throwable) {
            hook.log(Log.WARN, "快捷方式 Intent 解析失败：$rawKey（${t.javaClass.simpleName}）", t)
            return null
        }
        val scheme = intent.data?.scheme?.lowercase()
        if (scheme != null && scheme in UNSAFE_SCHEMES) {
            hook.log(Log.WARN, "快捷方式 Intent 包含不安全 scheme=$scheme，拒绝启动：$rawKey")
            return null
        }
        intent.flags = (intent.flags and GRANT_FLAGS.inv()) or Intent.FLAG_ACTIVITY_NEW_TASK
        return intent
    }

    /**
     * 启动快捷方式 Intent：
     * - [freeform] = true：走 MIUI 小窗 → 公开 API 小窗 → 全屏兜底三级降级；
     * - [freeform] = false：直接全屏启动（指纹快捷全屏模式用）。
     */
    fun launch(
        hook: HookContext,
        context: Context,
        target: FanTarget,
        freeform: Boolean = true,
    ): Int {
        val intent = parseSafeIntent(hook, target.key) ?: return FanShortcuts.LEVEL_FAILED
        if (!freeform) {
            return try {
                context.startActivity(Intent(intent))
                FanShortcuts.LEVEL_LINK_PLAIN
            } catch (t: Throwable) {
                logFailure(hook, target.key, "全屏", t)
                FanShortcuts.LEVEL_FAILED
            }
        }

        val host = target.packageName.takeIf { it.isNotEmpty() }
            ?: intent.component?.packageName
            ?: intent.`package`

        if (host != null) {
            val opts = FanShortcuts.miuiOptions(context, host)
                ?.also { SystemUiEnv.forceLaunchNewTask(hook, it) }
                ?.also { SystemUiEnv.applyFanPlacement(hook, context, it) }
            if (opts != null && tryStart(hook, context, intent, opts, target.key, "MIUI 小窗")) {
                return FanShortcuts.LEVEL_LINK_FREEFORM
            }
        }

        val publicOpts = FanShortcuts.publicOptions(context)
            ?.also { SystemUiEnv.applyFanPlacement(hook, context, it) }
        if (publicOpts != null && tryStart(hook, context, intent, publicOpts, target.key, "公开小窗")) {
            return FanShortcuts.LEVEL_LINK_PUBLIC
        }

        return if (tryStart(hook, context, intent, null, target.key, "全屏兜底")) {
            FanShortcuts.LEVEL_LINK_PLAIN
        } else {
            FanShortcuts.LEVEL_FAILED
        }
    }

    private fun tryStart(
        hook: HookContext,
        context: Context,
        intent: Intent,
        options: ActivityOptions?,
        rawKey: String,
        stage: String,
    ): Boolean = try {
        context.startActivity(Intent(intent), options?.toBundle())
        true
    } catch (t: Throwable) {
        logFailure(hook, rawKey, stage, t)
        false
    }

    private fun logFailure(hook: HookContext, rawKey: String, stage: String, t: Throwable) {
        val reason = when (t) {
            is ActivityNotFoundException -> "找不到目标组件"
            is SecurityException -> "目标未导出或权限不足"
            else -> t.javaClass.simpleName
        }
        hook.log(Log.WARN, "快捷方式 Intent 启动失败（$stage / $reason）：$rawKey", t)
    }
}
