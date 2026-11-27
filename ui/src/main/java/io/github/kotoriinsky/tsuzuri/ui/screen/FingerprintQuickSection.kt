package io.github.kotoriinsky.tsuzuri.ui.screen

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.FeatureSpec
import io.github.kotoriinsky.tsuzuri.core.FingerprintQuickOpen
import io.github.kotoriinsky.tsuzuri.core.PrefSpec
import io.github.kotoriinsky.tsuzuri.core.Prefs
import io.github.kotoriinsky.tsuzuri.core.geometry.FingerSensor
import io.github.kotoriinsky.tsuzuri.core.geometry.FingerprintQuickGeometry
import io.github.kotoriinsky.tsuzuri.hook.feature.smallwindow.FanIconPreview
import io.github.kotoriinsky.tsuzuri.ui.fpString
import io.github.kotoriinsky.tsuzuri.ui.kit.FingerprintQuickPreviewCanvas
import io.github.kotoriinsky.tsuzuri.ui.kit.FingerprintSlotVisual
import io.github.kotoriinsky.tsuzuri.ui.kit.FpEmphasis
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
import io.github.kotoriinsky.tsuzuri.ui.state.ShortcutCatalog
import io.github.kotoriinsky.tsuzuri.ui.state.ShortcutIconStore
import io.github.kotoriinsky.tsuzuri.ui.state.iconPackKey
import io.github.kotoriinsky.tsuzuri.ui.state.loadAppCatalog
import io.github.kotoriinsky.tsuzuri.ui.state.peekAppCatalog
import io.github.kotoriinsky.tsuzuri.ui.state.readShortcutCatalog
import io.github.kotoriinsky.tsuzuri.ui.state.rememberScreenShape
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 「指纹快捷」详情页正文：
 *  1. 1:1 锁屏长按呼出分区预览（读取当前壁纸切片 + 硬件指纹位置 + 1–5 格交互弧）；
 *  2. 选中槽位操作栏（左移 / 右移 / 换图标 / 移除 + 撤销）；
 *  3. 快速添加面板（聚合支付 / 全局识别 / 超级小爱 / 手电筒 / 高频扫码付款 + 应用/快捷方式/链接/活动）；
 *  4. 启动方式（全屏 / 小窗）与整体图标包。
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

    val items = remember(prefs, itemsSpec) {
        FingerprintQuickOpen.effectiveItems(FanItems.read(prefs, itemsSpec))
    }

    var selectedIndex by rememberSaveable { mutableIntStateOf(0) }
    var removed by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var addSheetOpen by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(items.size) {
        if (items.isEmpty()) {
            selectedIndex = 0
        } else if (selectedIndex !in items.indices) {
            selectedIndex = items.lastIndex
        }
        if (items.size >= FingerprintQuickOpen.MAX_SLOTS) {
            addSheetOpen = false
        }
    }

    // 读取真实屏幕尺寸与硬件指纹坐标
    val metrics = context.resources.displayMetrics
    val screen = rememberScreenShape()
    val density = metrics.density
    val screenW = screen?.width ?: metrics.widthPixels.toFloat()
    val screenH = screen?.height ?: metrics.heightPixels.toFloat()
    val sensor = remember(context, screenW, screenH) { readHardwareFingerSensor(context, screenW, screenH) }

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

    // 应用名与快捷方式名目录
    var appCatalog by remember { mutableStateOf<AppCatalog>(peekAppCatalog() ?: AppCatalog.Loading) }
    LaunchedEffect(context) { appCatalog = loadAppCatalog(context) }
    val installedLabels = remember(appCatalog) { FanItemRef.installedLabels(appCatalog) }
    val shortcutCatalog = readShortcutCatalog()
    val shortcutLabels = remember(shortcutCatalog) { FanItemRef.shortcutLabels(shortcutCatalog) }

    // 解析与真机完全一致的图标（含单项裁剪图 / 图标包 / 快捷方式自带图 / 内置徽标）
    val overrides = IconOverridesStore.observe(prefs, spec.key)
    val packName = prefs.rawStringSet(iconPackKey(spec.key)).sorted().firstOrNull()
    val slotIcons by produceState<List<ImageBitmap?>>(
        initialValue = List(items.size) { null },
        key1 = items,
        key2 = overrides,
        key3 = packName,
    ) {
        value = loadFingerprintSlotIcons(context, spec.key, items, prefs, overrides)
    }

    val refs = remember(items) { FanItemRef.of(items) }
    val showAddSlot = items.size < FingerprintQuickOpen.MAX_SLOTS
    val canvasSlotCount = when {
        items.isEmpty() -> FingerprintQuickOpen.MAX_SLOTS
        showAddSlot -> items.size + 1
        else -> items.size
    }
    val layout = remember(screenW, screenH, density, canvasSlotCount, sensor) {
        FingerprintQuickGeometry.solve(screenW, screenH, density, canvasSlotCount, sensor)
    }

    val visuals = remember(items, refs, slotIcons, installedLabels, shortcutLabels, showAddSlot) {
        if (items.isEmpty()) {
            List(FingerprintQuickOpen.MAX_SLOTS) { idx ->
                FingerprintSlotVisual(
                    title = "",
                    subtitle = "",
                    isAddSlot = idx == 2,
                    isPlaceholder = idx != 2,
                )
            }
        } else {
            val filled = items.mapIndexed { i, key ->
                val title = refs[i].label(installedLabels, shortcutLabels)
                val sub = subtitleOf(key, refs[i], installedLabels)
                FingerprintSlotVisual(
                    title = title,
                    subtitle = sub,
                    icon = slotIcons.getOrNull(i),
                    badgeColor = badgeColorOf(key),
                )
            }
            if (showAddSlot) {
                filled + FingerprintSlotVisual(title = "", subtitle = "", isAddSlot = true)
            } else {
                filled
            }
        }
    }

    val activeVisual = visuals.getOrNull(selectedIndex)?.takeIf { !it.isAddSlot && !it.isPlaceholder }
    val headerTitle = activeVisual?.title ?: fpString("fod_quick.preview.default_title")
    val headerSubtitle = activeVisual?.subtitle ?: fpString("fod_quick.preview.default_subtitle")

    kit.VSpace(FpSpace.m)

    // ── 1. 1:1 锁屏长按呼出分区预览 ─────────────────────────────────────────
    Column(Modifier.padding(horizontal = FpSpace.m)) {
        FingerprintQuickPreviewCanvas(
            layout = layout,
            slots = visuals,
            selectedIndex = if (items.isEmpty()) -1 else selectedIndex,
            wallpaper = wallpaper.bitmap,
            headerTitle = headerTitle,
            headerSubtitle = headerSubtitle,
            onSelectSlot = { idx ->
                if (idx in items.indices) selectedIndex = idx
            },
            onTapAdd = {
                if (enabled && items.size < FingerprintQuickOpen.MAX_SLOTS) {
                    addSheetOpen = !addSheetOpen
                }
            },
        )
        PreviewWallpaperReason(wallpaper)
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
                if (items.size < FingerprintQuickOpen.MAX_SLOTS) {
                    FanItems.write(itemsSpec.key, FanItems.inserted(items, index, key))
                    selectedIndex = index.coerceIn(0, items.size)
                }
                removed = null
            },
        )
    }

    // ── 3. 选中槽位编辑卡（移位 / 换图标 / 删除 / 添加） ──────────────────────
    kit.VSpace(FpSpace.m)
    kit.Card {
        if (items.isNotEmpty() && selectedIndex in items.indices) {
            val currentKey = items[selectedIndex]
            val currentLabel = refs[selectedIndex].label(installedLabels, shortcutLabels)
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = FpSpace.l, vertical = FpSpace.m),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    kit.Body(
                        text = fpString("fod_quick.slot.header", selectedIndex + 1, items.size, currentLabel),
                        style = FpTextStyle.TITLE,
                    )
                    Spacer(Modifier.weight(1f))
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        kit.Button(
                            text = fpString("fod_quick.slot.move_left"),
                            enabled = enabled && selectedIndex > 0,
                            onClick = {
                                val next = FingerprintQuickOpen.moveSlot(items, selectedIndex, -1)
                                FanItems.write(itemsSpec.key, next)
                                selectedIndex -= 1
                            },
                        )
                    }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        kit.Button(
                            text = fpString("fod_quick.slot.move_right"),
                            enabled = enabled && selectedIndex < items.lastIndex,
                            onClick = {
                                val next = FingerprintQuickOpen.moveSlot(items, selectedIndex, +1)
                                FanItems.write(itemsSpec.key, next)
                                selectedIndex += 1
                            },
                        )
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        kit.Button(
                            text = fpString("fan_items.menu.icon"),
                            enabled = enabled,
                            onClick = { onNavigate(Dest.FanIconOverrides(itemsSpec, focusKey = currentKey)) },
                        )
                    }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        kit.Button(
                            text = fpString("fan_items.remove"),
                            enabled = enabled,
                            onClick = {
                                val idx = selectedIndex
                                val key = items[idx]
                                FanItems.write(itemsSpec.key, FanItems.without(items, key))
                                removed = key to idx
                                selectedIndex = (idx - 1).coerceAtLeast(0)
                            },
                        )
                    }
                }
            }
            if (showAddSlot) kit.Divider()
        }

        if (showAddSlot) {
            kit.ActionRow(
                title = fpString("fod_quick.add.entry"),
                summary = fpString("fod_quick.add.count", items.size, FingerprintQuickOpen.MAX_SLOTS),
                trailingText = null,
                navigates = false,
                enabled = enabled,
                onClick = { addSheetOpen = !addSheetOpen },
            )
        }
    }

    // ── 4. 添加面板（锁屏常用直选 + 应用/快捷方式/链接/活动） ──────────────────
    if (addSheetOpen && showAddSlot && enabled) {
        kit.VSpace(FpSpace.m)
        kit.SectionHeader(fpString("fod_quick.add.presets"))
        kit.Card {
            val presets = remember(shortcutCatalog) { buildQuickPresets(shortcutCatalog) }
            presets.forEachIndexed { i, preset ->
                if (i > 0) kit.Divider()
                val added = preset.key in items
                kit.ActionRow(
                    title = preset.title,
                    summary = preset.summary,
                    trailingText = if (added) fpString("fod_quick.added") else null,
                    navigates = false,
                    enabled = !added && items.size < FingerprintQuickOpen.MAX_SLOTS,
                    onClick = {
                        if (!added && items.size < FingerprintQuickOpen.MAX_SLOTS) {
                            val next = FanItems.appended(items, preset.key)
                            FanItems.write(itemsSpec.key, next)
                            selectedIndex = next.lastIndex
                            if (next.size >= FingerprintQuickOpen.MAX_SLOTS) addSheetOpen = false
                        }
                    },
                )
            }
        }

        kit.VSpace(FpSpace.m)
        kit.SectionHeader(fpString("fod_quick.add.more"))
        kit.Card {
            kit.ActionRow(
                title = fpString("fan_items.add.apps"),
                summary = null,
                trailingText = null,
                navigates = true,
                onClick = { onNavigate(Dest.AppPicker(itemsSpec)) },
            )
            kit.Divider()
            kit.ActionRow(
                title = fpString("fan_items.add.shortcuts"),
                summary = null,
                trailingText = null,
                navigates = true,
                onClick = { onNavigate(Dest.AddItem(itemsSpec)) },
            )
            kit.Divider()
            kit.ActionRow(
                title = fpString("fan_items.add.link"),
                summary = null,
                trailingText = null,
                navigates = true,
                onClick = { onNavigate(Dest.LinkImport(itemsSpec)) },
            )
            kit.Divider()
            kit.ActionRow(
                title = fpString("fan_items.add.activity"),
                summary = null,
                trailingText = null,
                navigates = true,
                onClick = { onNavigate(Dest.ActivityImport(itemsSpec)) },
            )
        }
    }

    // ── 5. 启动方式 + 整体图标包 ─────────────────────────────────────────────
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

private data class QuickPreset(
    val key: String,
    val title: String,
    val summary: String?,
)

private fun buildQuickPresets(shortcutCatalog: ShortcutCatalog): List<QuickPreset> {
    val out = ArrayList<QuickPreset>(8)
    out += QuickPreset(FingerprintQuickOpen.SHORTCUT_AGG_PAYMENT, "聚合支付", "小窗收付款与扫一扫")
    out += QuickPreset(FingerprintQuickOpen.SHORTCUT_GLOBAL_RECOGNITION, "全局识别", "一键识别当前屏幕")
    out += QuickPreset(FingerprintQuickOpen.ACTION_XIAOAI, "超级小爱", "系统原生语音与识屏")
    out += QuickPreset(FingerprintQuickOpen.ACTION_TORCH, "手电筒", "开关后置闪光灯")

    val ready = (shortcutCatalog as? ShortcutCatalog.Ready)?.items.orEmpty()
    val byKey = ready.associateBy { it.key }
    val candidates = listOf(
        "com.tencent.mm/launch_type_scan_qrcode" to "微信 · 扫一扫",
        "com.tencent.mm/launch_type_offline_wallet" to "微信 · 收付款",
        "com.eg.android.AlipayGphone/1001" to "支付宝 · 扫一扫",
        "com.eg.android.AlipayGphone/1002" to "支付宝 · 付款码",
    )
    for ((k, title) in candidates) {
        if (k in byKey) out += QuickPreset(k, title, null)
    }
    return out
}

private fun subtitleOf(key: String, ref: FanItemRef, installed: Map<String, String>): String {
    if (FingerprintQuickOpen.isAggPaymentShortcut(key)) return "微信 / 支付宝 · 付款码与扫一扫"
    if (FingerprintQuickOpen.isGlobalRecognitionShortcut(key)) return "识别当前屏幕文字与图片"
    when (FingerprintQuickOpen.actionId(key)) {
        "xiaoai" -> return "语音与识屏助手"
        "torch" -> return "点击开关闪光灯"
    }
    if (ref.isLink) return "直达链接"
    if (ref.isShortcut || ref.isActivity) return installed[ref.packageName] ?: ref.packageName
    return "快捷打开"
}

private fun badgeColorOf(key: String): Color = when {
    FingerprintQuickOpen.isAggPaymentShortcut(key) -> Color(0xFFFF8A00)
    FingerprintQuickOpen.isGlobalRecognitionShortcut(key) -> Color(0xFF3E8BFF)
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
        // 有单项覆盖时直接走 FanIconPreview 的解析结果
        if (overrides.containsKey(key)) {
            return@mapIndexed baseBitmaps.getOrNull(i)?.asImageBitmap()
        }
        // 内置特例徽标（与真机 AggregatePayment 绘制一致）
        if (FingerprintQuickOpen.isAggPaymentShortcut(key)) {
            return@mapIndexed renderCircleBadge(128, 0xFFFF8A00.toInt(), 0xFFFF6A00.toInt(), "¥").asImageBitmap()
        }
        if (FingerprintQuickOpen.isGlobalRecognitionShortcut(key)) {
            return@mapIndexed renderCircleBadge(128, 0xFF3E8BFF.toInt(), 0xFF2563EB.toInt(), "识").asImageBitmap()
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
        // 快捷方式自带图标（由 SystemUI 推送到 ShortcutIconStore）
        val shortcutBmp = ShortcutIconStore.load(context, key)
        if (shortcutBmp != null) return@mapIndexed shortcutBmp.asImageBitmap()

        baseBitmaps.getOrNull(i)?.asImageBitmap()
            ?: renderCircleBadge(128, 0xFF2BB9C8.toInt(), 0xFF1F8FA8.toInt(), "链").asImageBitmap()
    }
}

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

private fun readHardwareFingerSensor(context: Context, screenW: Float, screenH: Float): FingerSensor {
    val loc = getSysProp("persist.vendor.sys.fp.fod.location.X_Y")
    val size = getSysProp("persist.vendor.sys.fp.fod.size.width_height")
    val locParts = loc.split(',')
    val sizeParts = size.split(',')
    if (locParts.size == 2 && sizeParts.size == 2) {
        val fx = locParts[0].trim().toIntOrNull()
        val fy = locParts[1].trim().toIntOrNull()
        val fw = sizeParts[0].trim().toIntOrNull()
        val fh = sizeParts[1].trim().toIntOrNull()
        val mode = runCatching {
            context.getSystemService(DisplayManager::class.java)?.getDisplay(0)?.mode
        }.getOrNull()
        val physW = mode?.physicalWidth ?: screenW.toInt()
        val physH = mode?.physicalHeight ?: screenH.toInt()
        if (fx != null && fy != null && fw != null && fh != null) {
            return FingerprintQuickGeometry.resolveFingerSensor(
                screenWidthPx = screenW,
                screenHeightPx = screenH,
                physicalWidthPx = physW,
                physicalHeightPx = physH,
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
