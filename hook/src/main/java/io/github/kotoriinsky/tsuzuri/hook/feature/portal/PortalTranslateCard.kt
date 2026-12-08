package io.github.kotoriinsky.tsuzuri.hook.feature.portal

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.ContentCapabilities
import io.github.kotoriinsky.tsuzuri.core.Prefs
import io.github.kotoriinsky.tsuzuri.core.ScopeTarget
import io.github.kotoriinsky.tsuzuri.hook.Feature
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.kotoriinsky.tsuzuri.hook.InstallReport
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicInteger

/**
 * 传送门「翻译」不跳网页，改弹小爱视觉的翻译卡片。
 *
 * 现象：太极端侧 `translate` 能力未被云端下发时，传送门（胶囊翻译建议 / 文本卡片翻译）退回打开
 * `translator.ai.xiaomi.com` 网页；没装小米浏览器时由第三方浏览器打开，页面报「api为空」。
 * 小爱视觉自带的翻译浮窗（`AiWindowUtilsKt.startAiWindow`，传送门对英译中词条本来就走它）
 * 在线整句可用，所以识别这条网页、取出 `text` 改走浮窗。
 *
 * 拦两处：
 *  - `AppsUtils.startActivity(Context, Intent)`：传送门自己所有跳转的汇合点；
 *  - `ContextWrapper.startActivity(Intent[, Bundle])`：实测 HyperCeiler「传送门链接打开方式」
 *    在 `AppsUtils.generateOpenIntent` 上截胡、自己 `context.startActivity`，根本不经过上一处
 *    （2026-12-08 调用栈：TaplusRecommendAdapter$1.onClick → generateOpenIntent → LinkOpenMode.setOpenIntent
 *    → ContextWrapper.startActivity）。
 *
 * 视觉版本不够、取不到原文或反射失败时一律放行原调用。
 */
object PortalTranslateCard : Feature(Catalog.require(Catalog.SCREEN_TEXT)) {

    override val installId: String get() = "screen_text:translate_card"

    override fun supportsProcess(processName: String, isSystemServer: Boolean) =
        !isSystemServer && processName == ScopeTarget.CONTENT_EXTENSION.packageName

    override fun wanted(prefs: Prefs) = ContentCapabilities.on(prefs, Catalog.SCREEN_TEXT, SUB_ITEM)

    const val SUB_ITEM = "translate_card"

    private const val APPS_UTILS = "com.miui.contentextension.utils.AppsUtils"
    private const val AI_WINDOW = "com.miui.contentextension.utils.AiWindowUtilsKt"
    private const val TRANSLATOR_HOST = "translator.ai.xiaomi.com"

    private val redirected = AtomicInteger(0)
    private val failed = AtomicInteger(0)

    override fun install(ctx: HookContext): InstallReport {
        val aiWindow = runCatching { Class.forName(AI_WINDOW, false, ctx.classLoader) }.getOrNull()
            ?: return InstallReport(hooked = 0, missing = listOf(AI_WINDOW))
        val should = runCatching { aiWindow.getMethod("shouldStartAiWindow", Context::class.java) }.getOrNull()
        val open = runCatching { aiWindow.getMethod("startAiWindow", Context::class.java, String::class.java) }.getOrNull()
        if (should == null || open == null) {
            return InstallReport(hooked = 0, missing = listOf("$AI_WINDOW.shouldStartAiWindow/startAiWindow"))
        }
        val redirect = Redirect(ctx, should, open)

        var hooked = 0
        val missing = mutableListOf<String>()

        val appsStart = runCatching {
            Class.forName(APPS_UTILS, false, ctx.classLoader)
                .getDeclaredMethod("startActivity", Context::class.java, Intent::class.java)
        }.getOrNull()
        if (appsStart == null) {
            missing += "$APPS_UTILS.startActivity(Context, Intent)"
        } else {
            runCatching {
                appsStart.isAccessible = true
                track(
                    ctx.module.hook(appsStart).intercept { chain ->
                        if (redirect(chain.args.getOrNull(0) as? Context, chain.args.getOrNull(1) as? Intent)) null
                        else chain.proceed()
                    },
                )
                hooked++
            }.onFailure { ctx.log(Log.WARN, "hook AppsUtils.startActivity 失败", it) }
        }

        for (sig in listOf(arrayOf<Class<*>>(Intent::class.java), arrayOf(Intent::class.java, Bundle::class.java))) {
            runCatching {
                val m = ContextWrapper::class.java.getDeclaredMethod("startActivity", *sig)
                track(
                    ctx.module.hook(m).intercept { chain ->
                        if (redirect(chain.thisObject as? Context, chain.args.getOrNull(0) as? Intent)) null
                        else chain.proceed()
                    },
                )
                hooked++
            }.onFailure {
                missing += "ContextWrapper.startActivity(${sig.size})"
                ctx.log(Log.WARN, "hook ContextWrapper.startActivity(${sig.size}) 失败", it)
            }
        }

        ctx.log(Log.INFO, "网页翻译改弹卡片：hooked=$hooked missing=$missing")
        return InstallReport(hooked = hooked, missing = missing, notes = listOf("runtimeCounters=redirected/failed"))
    }

    /** 是翻译网页且已改弹卡片 → true（调用方吞掉原跳转）；其余一律 false 放行。 */
    private class Redirect(
        private val ctx: HookContext,
        private val should: Method,
        private val open: Method,
    ) {
        operator fun invoke(context: Context?, intent: Intent?): Boolean {
            if (context == null || intent == null) return false
            val text = translatorText(intent) ?: return false
            return try {
                val app = context.applicationContext ?: context
                if (should.invoke(null, app) != true) {
                    ctx.log(Log.INFO, "小爱视觉版本不支持翻译卡片，放行原网页")
                    return false
                }
                open.invoke(null, app, text)
                val n = redirected.incrementAndGet()
                if (n <= DIAG_LIMIT || n % DIAG_EVERY == 0) {
                    ctx.log(Log.INFO, "网页翻译已改弹卡片（第 $n 次，len=${text.length}）")
                }
                true
            } catch (t: Throwable) {
                val n = failed.incrementAndGet()
                if (n <= DIAG_LIMIT || n % DIAG_EVERY == 0) {
                    ctx.log(Log.WARN, "弹翻译卡片失败，放行原网页（第 $n 次）", t)
                }
                false
            }
        }
    }

    /** 直接的网页链接，或包在 `mibrowser://home?web_url=` 里的同一链接；不是翻译页返回 null。 */
    private fun translatorText(intent: Intent): String? {
        val data = intent.data ?: return null
        val page = if (data.scheme == "mibrowser") {
            data.getQueryParameter("web_url")?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return null
        } else {
            data
        }
        if (page.host != TRANSLATOR_HOST) return null
        return runCatching { page.getQueryParameter("text") }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private const val DIAG_LIMIT = 10
    private const val DIAG_EVERY = 100
}
