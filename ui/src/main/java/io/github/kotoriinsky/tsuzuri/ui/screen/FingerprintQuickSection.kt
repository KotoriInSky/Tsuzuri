package io.github.kotoriinsky.tsuzuri.ui.screen

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.FeatureSpec
import io.github.kotoriinsky.tsuzuri.core.FingerprintQuickOpen
import io.github.kotoriinsky.tsuzuri.core.Keys
import io.github.kotoriinsky.tsuzuri.core.PrefSpec
import io.github.kotoriinsky.tsuzuri.core.Prefs
import io.github.kotoriinsky.tsuzuri.core.geometry.FingerSensor
import io.github.kotoriinsky.tsuzuri.core.geometry.FingerprintQuickGeometry
import io.github.kotoriinsky.tsuzuri.hook.feature.smallwindow.FanIconPreview
import io.github.kotoriinsky.tsuzuri.ui.R
import io.github.kotoriinsky.tsuzuri.ui.fpString
import io.github.kotoriinsky.tsuzuri.ui.kit.FingerprintQuickPreviewCanvas
import io.github.kotoriinsky.tsuzuri.ui.kit.FingerprintSlotVisual
import io.github.kotoriinsky.tsuzuri.ui.kit.FpEmphasis
import io.github.kotoriinsky.tsuzuri.ui.kit.FpPopupAction
import io.github.kotoriinsky.tsuzuri.ui.kit.FpSpace
import io.github.kotoriinsky.tsuzuri.ui.kit.FpTextStyle
import io.github.kotoriinsky.tsuzuri.ui.kit.LocalFpKit
import io.github.kotoriinsky.tsuzuri.ui.kit.Paragraph
import io.github.kotoriinsky.tsuzuri.ui.nav.Dest
import io.github.kotoriinsky.tsuzuri.ui.state.AppCatalog
import io.github.kotoriinsky.tsuzuri.ui.state.AppSettings
import io.github.kotoriinsky.tsuzuri.ui.state.FanItemRef
import io.github.kotoriinsky.tsuzuri.ui.state.FanItems
import io.github.kotoriinsky.tsuzuri.ui.state.IconOverridesStore
import io.github.kotoriinsky.tsuzuri.ui.state.PreviewWallpaper
import io.github.kotoriinsky.tsuzuri.ui.state.ShortcutIconStore
import io.github.kotoriinsky.tsuzuri.ui.state.iconPackKey
import io.github.kotoriinsky.tsuzuri.ui.state.loadAppCatalog
import io.github.kotoriinsky.tsuzuri.ui.state.peekAppCatalog
import io.github.kotoriinsky.tsuzuri.ui.state.readShortcutCatalog
import io.github.kotoriinsky.tsuzuri.ui.state.rememberScreenShape
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 记录用户点击哪个空槽位 `+` 进入添加页，便于新增项精准落入该位置（跨 AddItem → LinkImport/ActivityImport 共享）。
 */
internal object FingerprintSlotTarget {
    private val FOD_ITEMS_KEY = Keys.pref(Catalog.AGG_PAYMENT, FingerprintQuickOpen.PREF_ITEMS)

    @Volatile
    var pendingSlot: Int? = null

    fun isFodItemsSpec(spec: PrefSpec.OrderedList): Boolean = spec.key == FOD_ITEMS_KEY

    fun consume(): Int? {
        val v = pendingSlot
        pendingSlot = null
        return v
    }
}

/**
 * 「指纹快捷」详情页正文：
 *  1. 1:1 锁屏长按呼出分区预览（固定 5 槽位自由放置：点 `+` 进添加页落入该格，红 `-` 速删，拖动换位，长按弹浮层菜单）；
 *  2. 撤销横幅（仅刚删除时出现，恢复到原槽位）；
 *  3. 启动方式（OverlayDropdownPreference）与整体图标包。
 */
@Composable
internal fun FingerprintQuickDetailContent(
    spec: FeatureSpec,
    prefs: Prefs,
    onNavigate: (Dest) -> Unit,
) {
    val kit = LocalFpKit.current
    val context = LocalContext.current
    val enabled = prefs.isEnabled(spec)
    val itemsSpec = remember(spec) { spec.prefs.filterIsInstance<PrefSpec.OrderedList>().single() }
    val modeSpec = remember(spec) { spec.prefs.filterIsInstance<PrefSpec.Choice>().single() }

    val slots = remember(prefs, itemsSpec) {
        FingerprintQuickOpen.decodeSlots(FanItems.read(prefs, itemsSpec))
    }

    var selectedIndex by rememberSaveable { mutableIntStateOf(-1) }
    var removed by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var menuSlotIndex by remember { mutableIntStateOf(-1) }
    var menuHostSlotIndex by remember { mutableIntStateOf(-1) }

    LaunchedEffect(slots) {
        if (selectedIndex !in slots.indices || slots[selectedIndex] == null) {
            selectedIndex = slots.indexOfFirst { it != null }
        }
        if (menuSlotIndex !in slots.indices || slots[menuSlotIndex] == null) {
            menuSlotIndex = -1
        }
        if (menuHostSlotIndex !in slots.indices || slots[menuHostSlotIndex] == null) {
            menuHostSlotIndex = -1
        }
    }

    // 读取真实屏幕尺寸与硬件指纹坐标
    val metrics = context.resources.displayMetrics
    val screen = rememberScreenShape()
    val density = metrics.density
    val screenW = screen?.width ?: metrics.widthPixels.toFloat()
    val screenH = screen?.height ?: metrics.heightPixels.toFloat()
    val sensor = remember(context, screenW, screenH) { readHardwareFingerSensor(screenW, screenH) }

    // 复用统一壁纸通道（自定义底图 > SystemUI 推送系统壁纸 > 中性底）
    val wallpaperRev = PreviewWallpaper.revision
    val useWallpaper = AppSettings.previewWallpaper
    val wallpaper by produceState(
        initialValue = PreviewWallpaper.Result.NONE,
        key1 = context,
        key2 = wallpaperRev,
        key3 = useWallpaper,
    ) {
        value = if (useWallpaper) PreviewWallpaper.load(context) else PreviewWallpaper.Result.NONE
    }

    var appCatalog by remember { mutableStateOf<AppCatalog>(peekAppCatalog() ?: AppCatalog.Loading) }
    LaunchedEffect(context) { appCatalog = loadAppCatalog(context) }
    val installedLabels = remember(appCatalog) { FanItemRef.installedLabels(appCatalog) }
    val shortcutCatalog = readShortcutCatalog()
    val shortcutLabels = remember(shortcutCatalog) { FanItemRef.shortcutLabels(shortcutCatalog) }

    val overrides = IconOverridesStore.observe(prefs, spec.key)
    val packName = prefs.rawStringSet(iconPackKey(spec.key)).sorted().firstOrNull()
    val shortcutIconRev = ShortcutIconStore.revision(context)
    val slotIcons by produceState<Map<String, ImageBitmap?>>(
        initialValue = emptyMap(),
        key1 = slots,
        key2 = overrides,
        key3 = packName to shortcutIconRev,
    ) {
        val filled = slots.filterNotNull()
        val bitmaps = loadFingerprintSlotIcons(context, spec.key, filled, prefs, overrides)
        value = filled.indices.associate { idx -> filled[idx] to bitmaps.getOrNull(idx) }
    }

    // 始终固定 5 个弧形位置：自由放置，空位显示 `+`
    val layout = remember(screenW, screenH, density, sensor) {
        FingerprintQuickGeometry.solve(screenW, screenH, density, FingerprintQuickOpen.MAX_SLOTS, sensor)
    }

    val visuals = remember(slots, slotIcons, installedLabels, shortcutLabels) {
        List(FingerprintQuickOpen.MAX_SLOTS) { i ->
            val key = slots[i]
            if (key != null) {
                val ref = FanItemRef(key)
                FingerprintSlotVisual(
                    title = ref.label(installedLabels, shortcutLabels),
                    subtitle = subtitleOf(key, ref, installedLabels),
                    icon = slotIcons[key],
                    badgeColor = badgeColorOf(key),
                )
            } else {
                FingerprintSlotVisual(title = "", subtitle = "", isAddSlot = true)
            }
        }
    }

    val activeVisual = visuals.getOrNull(selectedIndex)?.takeIf { !it.isAddSlot }
    val headerTitle = activeVisual?.title ?: fpString("fod_quick.preview.default_title")
    val headerSubtitle = activeVisual?.subtitle ?: fpString("fod_quick.preview.default_subtitle")

    val editIconLabel = fpString("fan_items.menu.icon")
    val removeLabel = fpString("fan_items.remove")

    val deleteSlot: (Int) -> Unit = { idx ->
        val key = slots.getOrNull(idx)
        if (key != null) {
            menuSlotIndex = -1
            val next = FingerprintQuickOpen.clearSlot(slots, idx)
            FanItems.write(itemsSpec.key, FingerprintQuickOpen.encodeSlots(next))
            removed = key to idx
        }
    }

    val menuActions = remember(menuHostSlotIndex, slots, enabled) {
        val key = slots.getOrNull(menuHostSlotIndex)
        if (!enabled || key == null) {
            emptyList()
        } else {
            val idx = menuHostSlotIndex
            listOf(
                FpPopupAction(editIconLabel) {
                    onNavigate(Dest.FanIconOverrides(itemsSpec, focusKey = key))
                },
                FpPopupAction(removeLabel, destructive = true) {
                    deleteSlot(idx)
                },
            )
        }
    }

    kit.VSpace(FpSpace.m)

    // ── 1. 1:1 锁屏长按呼出分区预览（与上下卡片同边距 kit.cardMargin 对齐） ───
    Column(Modifier.padding(horizontal = kit.cardMargin)) {
        FingerprintQuickPreviewCanvas(
            layout = layout,
            slots = visuals,
            selectedIndex = selectedIndex,
            wallpaper = wallpaper.bitmap,
            headerTitle = headerTitle,
            headerSubtitle = headerSubtitle,
            editable = enabled,
            menuSlotIndex = menuSlotIndex,
            menuHostSlotIndex = menuHostSlotIndex,
            menuActions = menuActions,
            onDismissMenu = { menuSlotIndex = -1 },
            onSelectSlot = { idx ->
                if (slots.getOrNull(idx) != null) selectedIndex = idx
            },
            onQuickDeleteSlot = deleteSlot,
            onLongPressSlot = { idx ->
                if (slots.getOrNull(idx) != null) {
                    selectedIndex = idx
                    menuHostSlotIndex = idx
                    menuSlotIndex = idx
                }
            },
            onSwapSlots = { from, to ->
                if (enabled && from in slots.indices && to in slots.indices && from != to) {
                    val next = FingerprintQuickOpen.swapSlots(slots, from, to)
                    FanItems.write(itemsSpec.key, FingerprintQuickOpen.encodeSlots(next))
                    selectedIndex = to
                }
            },
            onTapAdd = { slotIdx ->
                if (enabled && slots.count { it != null } < FingerprintQuickOpen.MAX_SLOTS) {
                    FingerprintSlotTarget.pendingSlot = slotIdx
                    onNavigate(Dest.AddItem(itemsSpec))
                }
            },
        )
        PreviewWallpaperReason(wallpaper)
        kit.VSpace(FpSpace.xs)
        kit.Paragraph(
            text = fpString("fod_quick.preview.hint"),
            emphasis = FpEmphasis.MUTED,
            style = FpTextStyle.CAPTION,
        )
    }

    // ── 2. 移除撤销横幅 ──────────────────────────────────────────────────────
    removed?.let { (key, index) ->
        kit.VSpace(FpSpace.s)
        val label = FanItemRef(key).label(installedLabels, shortcutLabels)
        kit.Banner(
            text = fpString("fan_items.removed", label),
            emphasis = FpEmphasis.MUTED,
            actionLabel = fpString("fan_items.undo"),
            onAction = {
                val next = FingerprintQuickOpen.placeInSlot(slots, key, preferredSlot = index)
                FanItems.write(itemsSpec.key, FingerprintQuickOpen.encodeSlots(next))
                selectedIndex = next.indexOf(key)
                removed = null
            },
        )
    }

    // ── 3. 启动方式（OverlayDropdownPreference）+ 整体图标包 ──────────────────
    kit.VSpace(FpSpace.m)
    kit.Card {
        PrefRow(modeSpec, prefs, enabled = enabled, onNavigate = onNavigate)
        kit.Divider()
        kit.ActionRow(
            title = fpString("fod_quick.icon_pack"),
            summary = packName,
            trailingText = null,
            navigates = true,
            enabled = enabled,
            onClick = { onNavigate(Dest.IconPackPicker(itemsSpec)) },
        )
    }

    kit.VSpace(FpSpace.huge)
}

private fun subtitleOf(key: String, ref: FanItemRef, installed: Map<String, String>): String {
    if (FingerprintQuickOpen.isAggPaymentShortcut(key)) return "微信 / 支付宝 · 付款码与扫一扫"
    if (FingerprintQuickOpen.isGlobalRecognitionShortcut(key)) return "识别当前屏幕文字与图片"
    when (FingerprintQuickOpen.actionId(key)) {
        "xiaoai" -> return "语音与识屏助手"
        "torch" -> return "开关闪光灯"
    }
    if (ref.isLink) return "直达链接"
    if (ref.isShortcut || ref.isActivity || ref.isIntent) return installed[ref.packageName] ?: ref.packageName
    return "快捷打开"
}

private fun badgeColorOf(key: String): Color = when {
    FingerprintQuickOpen.isAggPaymentShortcut(key) -> Color(0xFFFF8A00)
    FingerprintQuickOpen.isGlobalRecognitionShortcut(key) -> Color(0xFF3482FF)
    FingerprintQuickOpen.actionId(key) == "xiaoai" -> Color(0xFF6366F1)
    FingerprintQuickOpen.actionId(key) == "torch" -> Color(0xFFFFB020)
    else -> Color(0xFF4A80F7)
}

private suspend fun loadFingerprintSlotIcons(
    context: Context,
    featureKey: String,
    keys: List<String>,
    prefs: Prefs,
    overrides: Map<String, IconOverridesStore.Entry>,
): List<ImageBitmap?> = withContext(Dispatchers.IO) {
    if (keys.isEmpty()) return@withContext emptyList()
    FanIconPreview.attach(context)
    val baseBitmaps = runCatching {
        FanIconPreview.bitmaps(context, featureKey, keys, prefs, 128)
    }.getOrElse { List(keys.size) { null } }

    keys.mapIndexed { i, key ->
        if (overrides.containsKey(key)) {
            return@mapIndexed baseBitmaps.getOrNull(i)?.asImageBitmap()
        }
        if (FingerprintQuickOpen.isAggPaymentShortcut(key)) {
            return@mapIndexed loadAppDrawableBitmap(context, R.drawable.ic_shortcut_agg_payment, 128)?.asImageBitmap()
        }
        if (FingerprintQuickOpen.isGlobalRecognitionShortcut(key)) {
            return@mapIndexed loadAppDrawableBitmap(context, R.drawable.ic_shortcut_global_recognition, 128)?.asImageBitmap()
        }
        when (FingerprintQuickOpen.actionId(key)) {
            "xiaoai" -> {
                val xiaoaiIcon = runCatching {
                    FanIconPreview.bitmaps(context, featureKey, listOf("com.miui.voiceassist"), prefs, 128).firstOrNull()
                }.getOrNull()
                return@mapIndexed (xiaoaiIcon ?: renderCircleBadge(128, 0xFF6366F1.toInt(), 0xFF4F46E5.toInt(), "爱")).asImageBitmap()
            }
            "torch" -> return@mapIndexed renderCircleBadge(128, 0xFFFFB020.toInt(), 0xFFF57C00.toInt(), "灯").asImageBitmap()
        }
        val shortcutBmp = ShortcutIconStore.load(context, key)
        if (shortcutBmp != null) return@mapIndexed shortcutBmp.asImageBitmap()

        baseBitmaps.getOrNull(i)?.asImageBitmap()
            ?: renderCircleBadge(128, 0xFF2BB9C8.toInt(), 0xFF1F8FA8.toInt(), "链").asImageBitmap()
    }
}

internal fun loadAppDrawableBitmap(context: Context, resId: Int, sizePx: Int): Bitmap? = runCatching {
    val d: Drawable = context.getDrawable(resId) ?: return null
    val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    d.setBounds(0, 0, sizePx, sizePx)
    d.draw(canvas)
    bmp
}.getOrNull()

private fun renderCircleBadge(sizePx: Int, startColor: Int, endColor: Int, glyph: String): Bitmap {
    val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    val r = sizePx / 2f
    val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(0f, 0f, sizePx.toFloat(), sizePx.toFloat(), startColor, endColor, Shader.TileMode.CLAMP)
    }
    canvas.drawCircle(r, r, r, fill)
    val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AndroidColor.WHITE
        textAlign = Paint.Align.CENTER
        textSize = sizePx * 0.44f
        typeface = Typeface.DEFAULT_BOLD
    }
    val fm = text.fontMetrics
    canvas.drawText(glyph, r, r - (fm.ascent + fm.descent) / 2f, text)
    return bmp
}

internal fun readHardwareFingerSensor(screenW: Float, screenH: Float): FingerSensor {
    val loc = getSysProp("persist.vendor.sys.fp.fod.location.X_Y")
    val size = getSysProp("persist.vendor.sys.fp.fod.size.width_height")
    val locParts = loc.split(',')
    val sizeParts = size.split(',')
    if (locParts.size == 2 && sizeParts.size == 2) {
        val fx = locParts[0].trim().toIntOrNull()
        val fy = locParts[1].trim().toIntOrNull()
        val fw = sizeParts[0].trim().toIntOrNull()
        val fh = sizeParts[1].trim().toIntOrNull()
        if (fx != null && fy != null && fw != null && fh != null && fw > 0 && fh > 0) {
            return FingerprintQuickGeometry.resolveFingerSensor(
                screenWidthPx = screenW,
                screenHeightPx = screenH,
                physicalWidthPx = screenW.toInt(),
                physicalHeightPx = screenH.toInt(),
                fodX = fx,
                fodY = fy,
                fodWidth = fw,
                fodHeight = fh,
            )
        }
    }
    return FingerprintQuickGeometry.resolveFingerSensor(screenW, screenH)
}

private fun getSysProp(key: String): String = runCatching {
    val cls = Class.forName("android.os.SystemProperties")
    val m = cls.getMethod("get", String::class.java, String::class.java)
    (m.invoke(null, key, "") as? String).orEmpty()
}.getOrDefault("")
