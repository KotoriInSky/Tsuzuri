package io.github.kotoriinsky.tsuzuri.hook.feature.pickupisland

import android.service.notification.StatusBarNotification
import android.text.TextUtils
import android.util.Log
import android.widget.TextView
import io.github.kotoriinsky.tsuzuri.hook.HookContext
import io.github.libxposed.api.XposedInterface

/**
 * 取码岛的码号放不下时**滚动**显示，而不是截成「202612071234…」。
 *
 * ## 现象（2026-12-07 真机）
 *
 * 15 位券码 `202612071234567`：展开态 / 浮窗显示成 `202612071234...`，胶囊态原来只放尾 4 位。
 * 9 位的 `8-2-30456` 放得下，不受影响。
 *
 * ## 系统在哪里截的（反编译 miui.systemui.plugin）
 *
 * - **胶囊态 B 区**：`miuix.colorful.texteffect.TimerTextEffectView`（AppCompatTextView 子类）的
 *   `createSafeText(CharSequence)` 按父布局宽度自己调 `TextUtils.ellipsize` 截断。
 * - **展开态 / 浮窗**：`ModuleImageTextHighlightViewHolder` 的 `focusTitle`（普通 TextView），
 *   `adaptTitleContentViews()` 按行宽压缩各 TextView 的宽度，单行省略。
 *
 * 系统没有跑马灯开关（插件里查不到 MARQUEE），所以这里自己开：
 * 只对**我们发的取码岛的码号行**（[PickupIslandPresenter.isCodeLine] / [PickupIslandPresenter.owns]），
 * `createSafeText` 原样返回全文，TextView 切成单行 + MARQUEE + selected，系统自己的宽度约束不动。
 * 放得下时 TextView 不会滚，看起来与原来一样。其他应用的岛一概不碰。
 */
internal object PickupIslandMarquee {

    private const val TAG = "FP-PickupIsland"
    private const val SAFE_TEXT_VIEW = "miuix.colorful.texteffect.TimerTextEffectView"
    private const val HIGHLIGHT_HOLDER = "miui.systemui.notification.focus.moduleV3.ModuleImageTextHighlightViewHolder"
    private const val TEMPLATE = "miui.systemui.notification.focus.model.Template"

    /** hookPlugin 失败会在下一次回调重试：防止重复装出两套 hook。卸载时由 [reset] 清掉。 */
    @Volatile private var installed = false

    fun reset() {
        installed = false
    }

    /** 装在插件类加载器上；返回装上的 hook 数。任何一处对不上就跳过那一处，其余照原样。 */
    fun install(ctx: HookContext, plugin: ClassLoader, handles: MutableList<XposedInterface.HookHandle>): Int {
        if (installed) return 0
        installed = true
        var n = 0
        try {
            val cls = Class.forName(SAFE_TEXT_VIEW, false, plugin)
            val m = cls.getDeclaredMethod("createSafeText", CharSequence::class.java)
            ctx.module.hook(m).intercept { chain ->
                val text = chain.getArg(0) as? CharSequence
                if (!PickupIslandPresenter.isCodeLine(text)) return@intercept chain.proceed()
                (chain.thisObject as? TextView)?.let { tv -> tv.post { runCatching { marquee(tv) } } }
                text
            }.also { handles.add(it); n++ }
        } catch (t: Throwable) {
            ctx.log(Log.WARN, "[$TAG] 滚动：胶囊文字视图对不上，长码仍会截断", t)
        }

        try {
            val holder = Class.forName(HIGHLIGHT_HOLDER, false, plugin)
            val template = Class.forName(TEMPLATE, false, plugin)
            val bind = holder.getDeclaredMethod("bind", template, StatusBarNotification::class.java)
            val adapt = holder.getDeclaredMethod("adaptTitleContentViews")
            val titleField = holder.getDeclaredField("focusTitle").apply { isAccessible = true }
            val ours = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>())

            ctx.module.hook(bind).intercept { chain ->
                val res = chain.proceed()
                val sbn = chain.getArg(1) as? StatusBarNotification
                val self = chain.thisObject
                if (self != null) {
                    if (isOurs(sbn)) ours.add(self) else ours.remove(self)
                    if (self in ours) runCatching { (titleField.get(self) as? TextView)?.let(::marquee) }
                }
                res
            }.also { handles.add(it); n++ }

            // 压缩宽度在 bind 之后、布局时还会再来一次：每次压完重新开滚动
            ctx.module.hook(adapt).intercept { chain ->
                val res = chain.proceed()
                val self = chain.thisObject
                if (self != null && self in ours) runCatching { (titleField.get(self) as? TextView)?.let(::marquee) }
                res
            }.also { handles.add(it); n++ }
        } catch (t: Throwable) {
            ctx.log(Log.WARN, "[$TAG] 滚动：展开态码号视图对不上，长码仍会截断", t)
        }
        ctx.log(Log.INFO, "[$TAG] 滚动：长码跑马灯 hooked=$n")
        return n
    }

    private fun isOurs(sbn: StatusBarNotification?): Boolean =
        sbn != null && sbn.packageName == "com.android.systemui" && PickupIslandPresenter.owns(sbn.id)

    /** 单行 + 跑马灯 + 一直滚。selected 是跑马灯的开关（不需要焦点）。 */
    private fun marquee(tv: TextView) {
        if (tv.ellipsize != TextUtils.TruncateAt.MARQUEE) {
            tv.isSingleLine = true
            tv.ellipsize = TextUtils.TruncateAt.MARQUEE
            tv.marqueeRepeatLimit = -1
            tv.setHorizontallyScrolling(true)
        }
        tv.isSelected = true
    }
}
