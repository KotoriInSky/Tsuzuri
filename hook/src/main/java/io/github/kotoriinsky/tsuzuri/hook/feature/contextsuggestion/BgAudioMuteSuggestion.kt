package io.github.kotoriinsky.tsuzuri.hook.feature.contextsuggestion

import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.CapsuleBehavior
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.ContextSuggestion
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.HookRegistry
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import io.github.kotoriinsky.tsuzuri.hook.compat.ContextCapsuleCompat
import java.util.UUID

/**
 * 多声道同播「临时静音后台播放」的小爱引擎侧胶囊建议（[Catalog.CONTEXT_BG_MUTE]）：
 * 接收 SystemUI 发来的音频冲突广播，弹出带目标后台应用图标的小爱建议胶囊；
 * 用户点击后通知 SystemUI 静音该后台应用，并由 SystemUI 负责前台停播后的自动恢复。
 */
internal object BgAudioMuteSuggestion : Feature(Catalog.require(Catalog.CONTEXT_BG_MUTE)) {

    private const val TAG = "FP-BgAudioMute"
    private const val SYSTEM_UI_PKG = "com.android.systemui"

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var bridge: ContextCapsuleCompat? = null
    @Volatile private var hook: HookContext? = null
    private var receiver: BroadcastReceiver? = null

    private data class PendingCue(
        val id: String,
        val bgUid: Int,
        val bgPkg: String,
        val bgLabel: String,
        val fgUid: Int,
    )

    @Volatile private var activeCue: PendingCue? = null

    override val installId: String get() = "${spec.key}:ai"

    override fun supportsProcess(processName: String, isSystemServer: Boolean): Boolean =
        !isSystemServer && processName == "com.xiaomi.aicr:cognitionService"

    override fun install(ctx: HookContext): InstallReport {
        if (installedHooks > 0) return InstallReport(installedHooks)
        val compat = runCatching { ContextCapsuleCompat.create(ctx.classLoader) }.getOrElse {
            return InstallReport(0, notes = listOf("小爱版本或符号不兼容"))
        }
        bridge = compat
        hook = ctx
        val systemUiUid = runCatching {
            compat.context.packageManager.getApplicationInfo(SYSTEM_UI_PKG, 0).uid
        }.getOrDefault(-1)

        track(
            ctx.module.hook(compat.clickMethod).intercept { chain ->
                val id = chain.args.firstOrNull() as? String
                val current = activeCue
                if (id == null || current == null || id != current.id) {
                    return@intercept chain.proceed()
                }
                main.post { onCapsuleClicked(current) }
                null
            },
        )

        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (systemUiUid < 0 || sentFromUid != systemUiUid) return
                when (intent.action) {
                    BgAudioMuteController.ACTION_CONFLICT -> {
                        val bgUid = intent.getIntExtra(BgAudioMuteController.EXTRA_BG_UID, -1)
                        val bgPkg = intent.getStringExtra(BgAudioMuteController.EXTRA_BG_PKG).orEmpty()
                        val bgLabel = intent.getStringExtra(BgAudioMuteController.EXTRA_BG_LABEL).orEmpty()
                        val fgUid = intent.getIntExtra(BgAudioMuteController.EXTRA_FG_UID, -1)
                        if (bgUid >= 10_000 && bgPkg.isNotBlank() && fgUid >= 10_000) {
                            showCue(bgUid, bgPkg, bgLabel.ifBlank { bgPkg }, fgUid)
                        }
                    }
                    BgAudioMuteController.ACTION_CANCEL -> dismissActiveCue()
                }
            }
        }
        runCatching {
            compat.context.registerReceiver(
                r,
                IntentFilter().apply {
                    addAction(BgAudioMuteController.ACTION_CONFLICT)
                    addAction(BgAudioMuteController.ACTION_CANCEL)
                },
                null,
                main,
                Context.RECEIVER_EXPORTED,
            )
            receiver = r
        }.getOrElse {
            uninstall()
            return InstallReport(0, notes = listOf("后台静音胶囊接收器注册失败：${it.javaClass.simpleName}"))
        }
        return InstallReport(installedHooks, notes = listOf("后台静音胶囊接收器=1"))
    }

    private fun showCue(bgUid: Int, bgPkg: String, bgLabel: String, fgUid: Int) {
        val compat = bridge ?: return
        dismissActiveCue()
        val id = "${ContextSuggestion.CUE_PREFIX}${ContextSuggestion.BG_MUTE}.${UUID.randomUUID()}"
        val cue = PendingCue(id = id, bgUid = bgUid, bgPkg = bgPkg, bgLabel = bgLabel, fgUid = fgUid)
        activeCue = cue
        val timeoutMs = CapsuleBehavior.effectiveAiTimeoutMs(HookRegistry.prefs(), 10_000L)
        val seconds = (timeoutMs / 1000L).toInt().coerceAtLeast(1)
        runCatching {
            compat.show(id, ContextSuggestion.bgMuteTitle(bgLabel), bgPkg, null, BgAudioMuteController.ICON_DRAWABLE, seconds)
        }.onFailure { t ->
            if (activeCue?.id == id) activeCue = null
            hook?.log(Log.WARN, "[$TAG] 后台静音胶囊展示失败：${t.javaClass.simpleName}")
        }
        main.postDelayed(
            { if (activeCue?.id == id) activeCue = null },
            maxOf(timeoutMs + 2_000L, 12_000L),
        )
    }

    private fun onCapsuleClicked(cue: PendingCue) {
        val compat = bridge ?: return
        if (activeCue?.id != cue.id) return
        activeCue = null
        runCatching { compat.dismiss(cue.id) }
        runCatching {
            val intent = Intent(BgAudioMuteController.ACTION_MUTE)
                .setPackage(SYSTEM_UI_PKG)
                .putExtra(BgAudioMuteController.EXTRA_BG_UID, cue.bgUid)
                .putExtra(BgAudioMuteController.EXTRA_BG_PKG, cue.bgPkg)
                .putExtra(BgAudioMuteController.EXTRA_BG_LABEL, cue.bgLabel)
                .putExtra(BgAudioMuteController.EXTRA_FG_UID, cue.fgUid)
            compat.context.sendBroadcast(
                intent,
                null,
                BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle(),
            )
        }.onFailure { t ->
            hook?.log(Log.WARN, "[$TAG] 发送静音执行请求失败：${t.javaClass.simpleName}")
        }
    }

    private fun dismissActiveCue() {
        val current = activeCue ?: return
        activeCue = null
        runCatching { bridge?.dismiss(current.id) }
    }

    override fun uninstall() {
        main.removeCallbacksAndMessages(null)
        dismissActiveCue()
        receiver?.let { r -> runCatching { bridge?.context?.unregisterReceiver(r) } }
        receiver = null
        bridge = null
        hook = null
        super.uninstall()
    }
}
