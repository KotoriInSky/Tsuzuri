package io.github.kotoriinsky.tsuzuri.hook.compat

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.BlendMode
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView

/**
 * 直接复用 SystemUI 通知中心原生媒体卡 `R.layout.miui_media_session`（HyperOS 4 实测）。
 *
 * 取证来源（反编译 MiuiSystemUI）：
 * - 加载：`NotificationSectionsManager` 把 `miui_media_session` 塞进 `MiuiMediaHeaderView`，
 *   随后 `MiuiMediaViewHolder.create` 按 id 取子视图；
 * - 按钮：`MiuiMediaActionButtonUtils.getActionById`——`action1` 上一首、`action2` 播放/暂停、
 *   `action3` 下一首，`action0` / `action4` 为自定义动作；
 * - 取色：`MiuiMediaViewControllerImpl.updateForegroundColors`，玻璃材质强制走深色上下文。
 *
 * 只在 SystemUI 进程内调用（资源与 `HyperProgressSeekBar` 等类都来自宿主）；
 * 任何一步取不到都返回 null，由调用方退回自绘卡片。
 */
internal object NativeMediaPlayerCompat {
    private const val PKG = "com.android.systemui"

    class Holder(
        val root: View,
        val albumView: View?,
        val albumImage: ImageView,
        val appIcon: ImageView?,
        val title: TextView,
        val artist: TextView?,
        val elapsed: TextView?,
        val total: TextView?,
        val seekBar: SeekBar?,
        val seamless: View?,
        val prev: ImageButton?,
        val playPause: ImageButton,
        val next: ImageButton?,
        val customActions: List<ImageButton>,
    ) {
        val actionButtons: List<ImageButton>
            get() = listOfNotNull(prev, playPause, next) + customActions
    }

    fun inflate(context: Context, parent: ViewGroup): Holder? = runCatching {
        val res = context.resources
        val layoutId = res.getIdentifier("miui_media_session", "layout", PKG)
        if (layoutId == 0) return null
        val root = LayoutInflater.from(context).inflate(layoutId, parent, false)

        fun <T : View> find(name: String): T? {
            val id = res.getIdentifier(name, "id", PKG)
            return if (id != 0) root.findViewById(id) else null
        }

        val albumImage = find<ImageView>("album_art_image") ?: return null
        val title = find<TextView>("header_title") ?: return null
        val playPause = find<ImageButton>("action2") ?: return null
        val holder = Holder(
            root = root,
            albumView = find("album_art"),
            albumImage = albumImage,
            appIcon = find("icon"),
            title = title,
            artist = find("header_artist"),
            elapsed = find("media_elapsed_time"),
            total = find("media_total_time"),
            seekBar = find("media_progress_bar"),
            seamless = find("media_seamless"),
            prev = find("action1"),
            playPause = playPause,
            next = find("action3"),
            customActions = listOfNotNull(find("action0"), find("action4")),
        )

        // 与原生一致：整体跟随语言方向，进度条固定从左到右
        root.layoutDirection = View.LAYOUT_DIRECTION_LOCALE
        holder.seekBar?.layoutDirection = View.LAYOUT_DIRECTION_LTR

        val albumRadius = dimen(context, "album_art_bg_radius")
        holder.albumView?.let { v ->
            if (albumRadius != null) {
                v.outlineProvider = roundRect(albumRadius)
                v.clipToOutline = true
            }
        }
        val iconRadius = dimen(context, "media_app_icon_bg_radius")
        holder.appIcon?.let { v ->
            if (iconRadius != null) {
                v.outlineProvider = roundRect(iconRadius)
                v.clipToOutline = true
            }
        }
        holder
    }.getOrNull()

    fun drawable(context: Context, name: String): Drawable? = runCatching {
        val id = context.resources.getIdentifier(name, "drawable", PKG)
        if (id == 0) null else context.getDrawable(id)?.mutate()
    }.getOrNull()

    /**
     * 对照 `updateForegroundColors`：标题 / 歌手 / 时长 / 按钮 / 进度条全部读宿主资源。
     * [forceDark] 对应原生 `isGlassMaterialType()`（玻璃材质强制深色上下文）。
     */
    fun applyForegroundColors(holder: Holder, context: Context, forceDark: Boolean) {
        val nightNow = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val isDark = nightNow || forceDark
        val colorCtx = if (forceDark) darkContext(context) else context

        color(colorCtx, "media_primary_text")?.let { holder.title.setTextColor(it) }
        color(colorCtx, "media_secondary_text")?.let { holder.artist?.setTextColor(it) }
        color(colorCtx, "media_duration_time_font_color")?.let { c ->
            holder.elapsed?.setTextColor(c)
            holder.total?.setTextColor(c)
        }
        color(colorCtx, "notification_media_action_button_color")?.let { c ->
            val tint = ColorStateList.valueOf(c)
            for (b in holder.actionButtons) {
                b.imageTintBlendMode = BlendMode.SRC_IN
                b.imageTintList = tint
            }
        }
        holder.seekBar?.let { sb ->
            callIntSetter(sb, "setForegroundPrimaryColor", if (isDark) Color.WHITE else inverseIconTint(context))
            color(colorCtx, "media_seekbar_progress_disable_color")?.let {
                callIntSetter(sb, "setForegroundPrimaryDisableColor", it)
            }
            color(colorCtx, "media_seekbar_background_color")?.let {
                callIntSetter(sb, "setBackgroundPrimaryColor", it)
                callIntSetter(sb, "setBackgroundPrimaryDisableColor", it)
            }
        }
    }

    private fun darkContext(context: Context): Context = runCatching {
        val cfg = Configuration(context.resources.configuration)
        cfg.uiMode = (cfg.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
        context.createConfigurationContext(cfg)
    }.getOrDefault(context)

    private fun color(context: Context, name: String): Int? = runCatching {
        val id = context.resources.getIdentifier(name, "color", PKG)
        if (id == 0) null else context.getColor(id)
    }.getOrNull()

    private fun dimen(context: Context, name: String): Float? = runCatching {
        val id = context.resources.getIdentifier(name, "dimen", PKG)
        if (id == 0) null else context.resources.getDimension(id)
    }.getOrNull()

    /** `DarkIconDispatcher.DEFAULT_INVERSE_ICON_TINT`，取不到按黑色处理。 */
    private fun inverseIconTint(context: Context): Int = runCatching {
        val cls = Class.forName(
            "com.android.systemui.plugins.DarkIconDispatcher",
            false,
            context.classLoader,
        )
        cls.getField("DEFAULT_INVERSE_ICON_TINT").getInt(null)
    }.getOrDefault(Color.BLACK)

    private fun callIntSetter(target: Any, name: String, value: Int) {
        runCatching {
            target.javaClass.getMethod(name, Int::class.javaPrimitiveType).invoke(target, value)
        }
    }

    private fun roundRect(radius: Float) = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radius)
        }
    }
}
