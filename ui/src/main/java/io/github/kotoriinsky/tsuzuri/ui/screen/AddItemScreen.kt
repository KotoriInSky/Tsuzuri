package io.github.kotoriinsky.tsuzuri.ui.screen

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import io.github.kotoriinsky.tsuzuri.ui.kit.LocalFpMessageHost
import io.github.kotoriinsky.tsuzuri.ui.kit.showToast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.delay
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.Animatable
import kotlinx.coroutines.launch
import io.github.kotoriinsky.tsuzuri.ui.state.PinyinIndex
import io.github.kotoriinsky.tsuzuri.ui.kit.fpRowFeedback
import io.github.kotoriinsky.tsuzuri.ui.kit.LetterBubble
import io.github.kotoriinsky.tsuzuri.ui.kit.letterBarGutter
import io.github.kotoriinsky.tsuzuri.ui.kit.LetterBarMinItems
import io.github.kotoriinsky.tsuzuri.ui.kit.LetterBar
import io.github.kotoriinsky.tsuzuri.core.LetterIndex
import androidx.compose.ui.Alignment
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.lazy.rememberLazyListState
import io.github.kotoriinsky.tsuzuri.ui.kit.onLongPressFirst
import io.github.kotoriinsky.tsuzuri.ui.kit.Paragraph
import io.github.kotoriinsky.tsuzuri.ui.kit.FpTextStyle
import io.github.kotoriinsky.tsuzuri.ui.kit.FpSpace
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import io.github.kotoriinsky.tsuzuri.core.ActivityPresets
import io.github.kotoriinsky.tsuzuri.core.ActivityTargets
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.FingerprintQuickOpen
import io.github.kotoriinsky.tsuzuri.core.IntentTargets
import io.github.kotoriinsky.tsuzuri.core.Keys
import io.github.kotoriinsky.tsuzuri.core.LinkTargets
import io.github.kotoriinsky.tsuzuri.core.PrefSpec
import io.github.kotoriinsky.tsuzuri.ui.R
import io.github.kotoriinsky.tsuzuri.ui.fpString
import io.github.kotoriinsky.tsuzuri.ui.kit.FpEmphasis
import io.github.kotoriinsky.tsuzuri.ui.kit.FpErrorState
import io.github.kotoriinsky.tsuzuri.ui.kit.FpIconPlate
import io.github.kotoriinsky.tsuzuri.ui.kit.FpLoadingState
import io.github.kotoriinsky.tsuzuri.ui.kit.FpRowIconCorner
import io.github.kotoriinsky.tsuzuri.ui.kit.FpRowIconSize
import io.github.kotoriinsky.tsuzuri.ui.kit.LocalFpKit
import io.github.kotoriinsky.tsuzuri.ui.nav.Dest
import io.github.kotoriinsky.tsuzuri.ui.state.AppCatalog
import io.github.kotoriinsky.tsuzuri.ui.state.peekAppCatalog
import io.github.kotoriinsky.tsuzuri.ui.state.AppIconLoader
import io.github.kotoriinsky.tsuzuri.ui.state.ConfigStore
import io.github.kotoriinsky.tsuzuri.ui.state.FanItems
import io.github.kotoriinsky.tsuzuri.ui.state.InstalledApp
import io.github.kotoriinsky.tsuzuri.ui.state.ShortcutCatalog
import io.github.kotoriinsky.tsuzuri.ui.state.ShortcutCreatorEntry
import io.github.kotoriinsky.tsuzuri.ui.state.loadAppCatalog
import io.github.kotoriinsky.tsuzuri.ui.state.loadAuxiliaryAppCatalog
import io.github.kotoriinsky.tsuzuri.ui.state.loadShortcutCreators
import io.github.kotoriinsky.tsuzuri.ui.state.readShortcutCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 「添加」：一个页面放进清单的**全部**来源。
 *
 * 原来是四个入口（选择应用 / 导入快捷方式 / 填链接 / 填「包名/活动类名」），最后一项要用户自己查类名。
 * 现在：搜索 → 点一个应用展开 → 列出它能放进清单的全部内容，只点选，不填字符串：
 *  - **应用本身**；
 *  - 它**发布的快捷方式**（SystemUI 枚举后交过来的目录，见 ShortcutCatalogStore）；
 *  - 常用页面预置（[ActivityPresets]，每条真机验证过）；
 *  - 它**对外开放的页面**（导出的 Activity）。借鉴 Activity Launcher 的做法，设置界面自己用
 *    `PackageManager` 读，不引入其代码；只在展开时读，两百个应用不会一起解析。
 *
 * 填链接 / 填类名两个旧入口留在页底给熟悉的人用 —— 它们是「目录里没有」时的出路，不能删。
 * 勾上 = 追加到清单末尾（不打断已有顺序），取消 = 从清单去掉；改完立刻生效（配置通道）。
 */
@Composable
fun AddItemScreen(spec: PrefSpec.OrderedList, padding: PaddingValues, onNavigate: (Dest) -> Unit) {
    val kit = LocalFpKit.current
    val context = LocalContext.current
    val prefs = ConfigStore.observe()
    val rawItems = FanItems.read(prefs, spec)
    val isFodSlots = FingerprintSlotTarget.isFodItemsSpec(spec)
    val items = remember(rawItems, isFodSlots) {
        if (isFodSlots) FingerprintQuickOpen.filledKeys(rawItems) else rawItems
    }
    val selected = remember(items) { items.toSet() }

    var attempt by remember { mutableStateOf(0) }
    var catalog by remember { mutableStateOf<AppCatalog>(peekAppCatalog() ?: AppCatalog.Loading) }
    var pinyin by remember { mutableStateOf<PinyinIndex?>(null) }
    LaunchedEffect(context, attempt) {
        val loaded = loadAppCatalog(context)
        // 拼音键在清单发布之前算好（同 AppPickerScreen：避免先按名称序画一帧再跳）
        pinyin = if (loaded is AppCatalog.Ready) PinyinIndex.build(loaded.apps) else null
        catalog = loaded
    }
    val feedback = fpRowFeedback()
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var activeLetter by remember { mutableStateOf<String?>(null) }

    val shortcuts = readShortcutCatalog()
    val byPackage = remember(shortcuts) {
        (shortcuts as? ShortcutCatalog.Ready)?.items.orEmpty().groupBy { it.packageName }
    }
    val auxApps by produceState<List<InstalledApp>>(initialValue = emptyList(), context, attempt) {
        value = loadAuxiliaryAppCatalog(context)
    }
    val creatorsByPkg by produceState<Map<String, List<ShortcutCreatorEntry>>>(initialValue = emptyMap(), context, attempt) {
        value = loadShortcutCreators(context).groupBy { it.packageName }
    }
    val createShortcutSummary = fpString("add_item.kind.create_shortcut")
    val createShortcutAddedFmt = fpString("add_item.create_shortcut.added", "{name}")
    val createShortcutFailed = fpString("add_item.create_shortcut.failed")
    val maxReachedText = if (spec.maxCount < Int.MAX_VALUE) fpString("app_picker.max.reached", spec.maxCount) else null

    val iconPx = with(LocalDensity.current) { FpRowIconSize.roundToPx() }
    val icons = remember(context, iconPx) { AppIconLoader(context, iconPx) }
    var query by rememberSaveable { mutableStateOf("") }
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    // 自动收起（用户 2026-10-22）：搜索词变了，或展开的应用连同子项整组滚出视野，就收起。
    // 只看「这一组还有没有任何一行在屏上」，滚动中途子项还露着一截时不收，免得手感突兀
    LaunchedEffect(query) { expanded = null }
    LaunchedEffect(expanded) {
        val pkg = expanded ?: return@LaunchedEffect
        snapshotFlow {
            listState.layoutInfo.visibleItemsInfo.any { info ->
                val k = info.key as? String ?: return@any false
                k == pkg || k.startsWith("$pkg#")
            }
        }.collect { onScreen -> if (!onScreen) expanded = null }
    }

    val toggle: (String, Boolean) -> Unit = { key, on ->
        if (isFodSlots) {
            val slots = FingerprintQuickOpen.decodeSlots(rawItems)
            if (on) {
                if (items.size < spec.maxCount && key !in selected) {
                    val next = FingerprintQuickOpen.placeInSlot(slots, key, FingerprintSlotTarget.consume())
                    FanItems.write(spec.key, FingerprintQuickOpen.encodeSlots(next))
                }
            } else {
                val next = FingerprintQuickOpen.removeKey(slots, key)
                FanItems.write(spec.key, FingerprintQuickOpen.encodeSlots(next))
            }
        } else if (!on || items.size < spec.maxCount || key in items) {
            FanItems.write(spec.key, if (on) FanItems.appended(items, key) else FanItems.without(items, key))
        }
    }

    val messages = LocalFpMessageHost.current
    val toastScope = rememberCoroutineScope()
    var pendingCreatorPkg by rememberSaveable { mutableStateOf<String?>(null) }
    val createShortcutLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { res ->
        val creatorPkg = pendingCreatorPkg
        pendingCreatorPkg = null
        if (res.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val data = res.data
        val normalized = data?.let { normalizeCreatedShortcut(context, it, creatorPkg) }
        if (normalized == null) {
            toastScope.launch { messages.showToast(createShortcutFailed) }
            return@rememberLauncherForActivityResult
        }
        val (storedKey, displayName) = normalized
        if (storedKey !in selected && items.size >= spec.maxCount) {
            toastScope.launch { messages.showToast(maxReachedText ?: createShortcutFailed) }
            return@rememberLauncherForActivityResult
        }
        toggle(storedKey, true)
        toastScope.launch { messages.showToast(createShortcutAddedFmt.replace("{name}", displayName)) }
    }

    Column(Modifier.fillMaxSize().padding(padding)) {
        kit.VSpace(8.dp)
        kit.SearchField(
            value = query,
            placeholder = fpString("app_picker.search.hint"),
            onValueChange = { query = it },
            onClear = { query = "" },
        )
        kit.VSpace(6.dp)
        // 长按看不出来，必须写明（用户 2026-10-22）
        Box(Modifier.padding(horizontal = FpSpace.m)) {
            kit.Paragraph(fpString("add_item.gestures"), FpEmphasis.MUTED, FpTextStyle.CAPTION)
        }
        kit.VSpace(4.dp)
        when (val c = catalog) {
            is AppCatalog.Loading -> FpLoadingState(hintKey = "app_picker.loading.hint", modifier = Modifier.weight(1f))
            is AppCatalog.Unavailable -> FpErrorState(
                titleKey = "app_picker.failed",
                hintKey = "app_picker.failed.hint",
                detail = c.reason,
                actionLabel = fpString("state.action.retry"),
                onAction = { attempt++ },
                modifier = Modifier.weight(1f),
            )
            is AppCatalog.Ready -> {
                val q = query.trim().lowercase()
                val sorted = pinyin?.apps ?: c.apps
                val apps = remember(sorted, auxApps, q) {
                    if (q.isEmpty()) {
                        sorted
                    } else {
                        val primary = sorted.filter { it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q) }
                        val seen = primary.mapTo(HashSet()) { it.packageName }
                        val extra = auxApps.filter {
                            it.packageName !in seen &&
                                (it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q))
                        }
                        primary + extra
                    }
                }
                // 字母分组 + 右侧索引条（用户 2026-10-22：「加一个滑动条定位」），做法与 AppPickerScreen 一致
                val groups = remember(apps, pinyin, q) {
                    if (q.isNotEmpty()) emptyList()
                    else pinyin?.let { index -> LetterIndex.group(apps, { it.label }, index::letterOf) }.orEmpty()
                }
                val rows = remember(groups) { LetterIndex.rows(groups) }
                val barLetters = remember(groups) { groups.map { it.letter } }
                val showBar = barLetters.size >= 2 && apps.size >= LetterBarMinItems
                // 展开的那个应用的对外页面：展开时才读（PackageManager 解析在 IO 线程）
                val pages by produceState<List<Pair<String, String>>>(initialValue = emptyList(), expanded) {
                    val pkg = expanded
                    value = if (pkg == null) emptyList() else withContext(Dispatchers.IO) { exportedPages(context, pkg) }
                }
                val presetKeys = remember(expanded) {
                    ActivityPresets.ALL.filter { it.packageName == expanded }.map { ActivityTargets.PREFIX + it.target }.toSet()
                }
                fun androidx.compose.foundation.lazy.LazyListScope.appItems(list: List<InstalledApp>) {
                    for (app in list) {
                        val pkg = app.packageName
                        item(key = pkg) {
                            AppHeaderRow(
                                app = app,
                                selected = selected,
                                icons = icons,
                                onToggle = toggle,
                                onLongPress = { expanded = if (expanded == pkg) null else pkg },
                                modifier = Modifier.animateItem(placementSpec = ExpandSpring),
                            )
                        }
                        if (expanded != pkg) continue
                        // 子项：从应用创建（ACTION_CREATE_SHORTCUT）→ 快捷方式 → 预置页面 → 对外页面。
                        // 每项一行，逐个错开淡入下落；下面的应用由 animateItem 的弹簧推下去，与 HyperOS 设置的列表一致
                        val creators = creatorsByPkg[pkg].orEmpty()
                        creators.forEachIndexed { i, creator ->
                            item(key = "$pkg#creator#${creator.activityName}") {
                                StaggeredIn(index = i, modifier = Modifier.animateItem(placementSpec = ExpandSpring)) {
                                    Box(Modifier.padding(start = 24.dp)) {
                                        kit.ActionRow(
                                            title = creator.label,
                                            summary = createShortcutSummary,
                                            trailingText = null,
                                            navigates = true,
                                            onClick = {
                                                pendingCreatorPkg = creator.packageName
                                                val launchIntent = Intent(Intent.ACTION_CREATE_SHORTCUT)
                                                    .setComponent(ComponentName(creator.packageName, creator.activityName))
                                                runCatching { createShortcutLauncher.launch(launchIntent) }
                                                    .onFailure {
                                                        pendingCreatorPkg = null
                                                        toastScope.launch { messages.showToast(createShortcutFailed) }
                                                    }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        val children = buildList {
                            byPackage[pkg].orEmpty().forEach { add(ChildEntry(it.key, it.display, null, "add_item.kind.shortcut", null)) }
                            ActivityPresets.ALL.filter { it.packageName == pkg }.forEach {
                                add(ChildEntry(ActivityTargets.PREFIX + it.target, null, it.labelKey, "add_item.kind.page", null))
                            }
                            pages.filter { it.first !in presetKeys }.forEach { (key, label) ->
                                add(ChildEntry(key, label, null, null, key.substringAfterLast('.')))
                            }
                        }
                        children.forEachIndexed { i, child ->
                            item(key = "$pkg#${child.key}") {
                                StaggeredIn(index = creators.size + i, modifier = Modifier.animateItem(placementSpec = ExpandSpring)) {
                                    Box(Modifier.padding(start = 24.dp)) {
                                        kit.CheckRow(
                                            title = child.title ?: fpString(child.titleKey!!),
                                            summary = child.summary ?: child.summaryKey?.let { fpString(it) },
                                            checked = child.key in selected,
                                            onCheckedChange = { on -> toggle(child.key, on) },
                                        )
                                    }
                                }
                            }
                        }
                        item(key = "$pkg#divider") { kit.Divider() }
                    }
                }
                val isFodQuick = spec.key == Keys.pref(Catalog.AGG_PAYMENT, FingerprintQuickOpen.PREF_ITEMS)
                val showFodExtras = isFodQuick && q.isEmpty()
                // 常用快捷组（1 标题 + 4 行）+ 链接与活动（1 标题 + 2 行）= 8 个前导 LazyColumn item
                val leadingItemCount = if (showFodExtras) 8 else 0
                val aggPayBmp = remember(context, iconPx, showFodExtras) {
                    if (showFodExtras) loadAppDrawableBitmap(context, R.drawable.ic_shortcut_agg_payment, iconPx)?.asImageBitmap()
                    else null
                }
                val globalRecBmp = remember(context, iconPx, showFodExtras) {
                    if (showFodExtras) loadAppDrawableBitmap(context, R.drawable.ic_shortcut_global_recognition, iconPx)?.asImageBitmap()
                    else null
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    kit.Card(Modifier.fillMaxHeight().padding(end = if (showBar) letterBarGutter() else 0.dp)) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            if (showFodExtras) {
                                item(key = "fod:header:builtin") {
                                    kit.SectionHeader(fpString("fod_quick.add.builtin"))
                                }
                                item(key = FingerprintQuickOpen.SHORTCUT_AGG_PAYMENT) {
                                    kit.CheckRow(
                                        title = fpString("agg_payment_shortcut"),
                                        summary = null,
                                        checked = FingerprintQuickOpen.SHORTCUT_AGG_PAYMENT in selected,
                                        onCheckedChange = { toggle(FingerprintQuickOpen.SHORTCUT_AGG_PAYMENT, it) },
                                        leading = { FpIconPlate(aggPayBmp, FpRowIconSize, FpRowIconCorner) },
                                    )
                                }
                                item(key = FingerprintQuickOpen.SHORTCUT_GLOBAL_RECOGNITION) {
                                    kit.CheckRow(
                                        title = fpString("global_recognition_shortcut"),
                                        summary = null,
                                        checked = FingerprintQuickOpen.SHORTCUT_GLOBAL_RECOGNITION in selected,
                                        onCheckedChange = { toggle(FingerprintQuickOpen.SHORTCUT_GLOBAL_RECOGNITION, it) },
                                        leading = { FpIconPlate(globalRecBmp, FpRowIconSize, FpRowIconCorner) },
                                    )
                                }
                                item(key = FingerprintQuickOpen.ACTION_XIAOAI) {
                                    kit.CheckRow(
                                        title = "超级小爱",
                                        summary = null,
                                        checked = FingerprintQuickOpen.ACTION_XIAOAI in selected,
                                        onCheckedChange = { toggle(FingerprintQuickOpen.ACTION_XIAOAI, it) },
                                        leading = { RowAppIcon(icons, "com.miui.voiceassist") },
                                    )
                                }
                                item(key = FingerprintQuickOpen.ACTION_TORCH) {
                                    kit.CheckRow(
                                        title = "手电筒",
                                        summary = null,
                                        checked = FingerprintQuickOpen.ACTION_TORCH in selected,
                                        onCheckedChange = { toggle(FingerprintQuickOpen.ACTION_TORCH, it) },
                                    )
                                }
                                item(key = "fod:header:advanced") {
                                    kit.SectionHeader(fpString("fod_quick.add.advanced"))
                                }
                                item(key = "fod:link") {
                                    kit.ActionRow(
                                        title = fpString("fan_items.add.link"),
                                        summary = null,
                                        trailingText = null,
                                        navigates = true,
                                        onClick = { onNavigate(Dest.LinkImport(spec)) },
                                    )
                                }
                                item(key = "fod:activity") {
                                    kit.ActionRow(
                                        title = fpString("fan_items.add.activity"),
                                        summary = null,
                                        trailingText = null,
                                        navigates = true,
                                        onClick = { onNavigate(Dest.ActivityImport(spec)) },
                                    )
                                }
                            }
                            if (groups.isEmpty()) {
                                appItems(apps)
                            } else {
                                // 一组 = 1 个标题行 + N 个应用行（LetterIndex.Rows 的假设）。展开的子项会让行号偏移，
                                // 所以拖索引条时先收起（见下面 onPick）
                                groups.forEach { group ->
                                    item(key = "letter:" + group.letter) { kit.SectionHeader(group.letter) }
                                    appItems(group.items)
                                }
                            }
                        }
                    }
                    if (showBar) {
                        LetterBar(
                            letters = barLetters,
                            activeLetter = activeLetter,
                            onPick = { letter ->
                                if (activeLetter != letter) {
                                    activeLetter = letter
                                    feedback()
                                    expanded = null
                                    rows.rowOf(letter)?.let { row -> scope.launch { listState.scrollToItem(row + leadingItemCount) } }
                                }
                            },
                            onRelease = { activeLetter = null },
                            modifier = Modifier.align(Alignment.CenterEnd),
                        )
                    }
                    activeLetter?.let { LetterBubble(it, Modifier.align(Alignment.Center)) }
                }
            }
        }
        kit.VSpace(8.dp)
    }
}

/** 展开子项的一行；标题 / 副标题要么是现成文字，要么是文案键。 */
private class ChildEntry(
    val key: String,
    val title: String?,
    val titleKey: String?,
    val summaryKey: String?,
    val summary: String?,
)

/** 子项出现与下方让位共用的弹簧：低刚度、轻阻尼，慢而不拖（接近 HyperOS 列表的展开手感）。 */
private val ExpandSpring = spring<IntOffset>(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow)

/** 每个子项比上一个晚 [STAGGER_MS] 出现，从上方 12dp 处落下并淡入。 */
private const val STAGGER_MS = 40L

@Composable
private fun StaggeredIn(index: Int, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        // 屏外的项（index 很大）没必要排队等：最多错开 8 个
        delay(STAGGER_MS * index.coerceAtMost(8))
        progress.animateTo(1f, spring(dampingRatio = 0.9f, stiffness = Spring.StiffnessLow))
    }
    Box(
        modifier.graphicsLayer {
            alpha = progress.value
            translationY = (1f - progress.value) * -12.dp.toPx()
        },
    ) { content() }
}

/**
 * 应用这一行：点一下 = 加 / 去掉应用本身（最常用，一步完成）；长按 = 展开它的快捷方式与页面
 * （用户 2026-10-22）。副标题写这个应用下另外加了几项：收起时也能看出「加过它的快捷方式」。
 */
@Composable
private fun AppHeaderRow(
    app: InstalledApp,
    selected: Set<String>,
    icons: AppIconLoader,
    onToggle: (String, Boolean) -> Unit,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val kit = LocalFpKit.current
    val pkg = app.packageName
    val extras = selected.count { it != pkg && ownerOf(it) == pkg }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    Box(
        modifier.onLongPressFirst {
            haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
            onLongPress()
        },
    ) {
        kit.CheckRow(
            title = app.label,
            summary = if (extras > 0) fpString("add_item.added.extras", extras) else null,
            checked = pkg in selected,
            onCheckedChange = { onToggle(pkg, it) },
            leading = { RowAppIcon(icons, pkg) },
        )
    }
}

/**
 * 应用对外开放（exported、启用）的页面，按标签排序；存储形式见 [ActivityTargets.stored]。
 * 读不到（应用刚被卸载、包可见性不足）返回空 —— 只是这一组少几行，不报错。
 */
private fun exportedPages(context: Context, pkg: String): List<Pair<String, String>> = runCatching {
    val pm = context.packageManager
    val info = pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(PackageManager.GET_ACTIVITIES.toLong()))
    info.activities.orEmpty()
        .filter { it.exported && it.enabled && ActivityTargets.check(pkg + "/" + it.name) == null }
        .map { ActivityTargets.stored(pkg, it.name) to it.loadLabel(pm).toString().ifBlank { it.name.substringAfterLast('.') } }
        .distinctBy { it.first }
        .sortedBy { it.second }
}.getOrDefault(emptyList())

/** 清单项属于哪个应用：活动 / Intent 项取宿主包名，链接项不属于任何应用（空串），其余按包名拆。 */
private fun ownerOf(key: String): String = when {
    ActivityTargets.isActivity(key) -> ActivityTargets.targetOf(key).substringBefore('/')
    IntentTargets.isIntent(key) -> IntentTargets.packageOf(key).orEmpty()
    else -> FanItems.packageOf(key)
}

/**
 * 将 `ACTION_CREATE_SHORTCUT` 回调的 `EXTRA_SHORTCUT_INTENT` 归一为持久存储键：
 *  1. 纯无参导出 Activity → `activity:pkg/cls`；
 *  2. 纯安全隐式 URI → `link:<uri>`；
 *  3. 其余带参数 / Action 的 Intent → 剥离 URI 临时授权后编码为 `intent:<hostPkg>|<label>|intent:#Intent;...;end`。
 */
private fun normalizeCreatedShortcut(
    context: Context,
    data: Intent,
    creatorPkg: String?,
): Pair<String, String>? {
    @Suppress("DEPRECATION")
    val shortcutIntent = data.getParcelableExtra(Intent.EXTRA_SHORTCUT_INTENT, Intent::class.java) ?: return null
    @Suppress("DEPRECATION")
    val rawName = data.getStringExtra(Intent.EXTRA_SHORTCUT_NAME)?.trim().orEmpty()

    val clean = Intent(shortcutIntent)
    clean.flags = clean.flags and (
        Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        ).inv()

    val comp = clean.component
    val extrasEmpty = runCatching { clean.extras == null || clean.extras!!.isEmpty }.getOrDefault(false)
    val simpleAction = clean.action == null || clean.action == Intent.ACTION_MAIN || clean.action == Intent.ACTION_VIEW

    if (comp != null && clean.data == null && clean.type == null && extrasEmpty && simpleAction && clean.categories.isNullOrEmpty()) {
        val target = "${comp.packageName}/${comp.className}"
        if (ActivityTargets.check(target) == null) {
            val ai = runCatching { context.packageManager.getActivityInfo(comp, 0) }.getOrNull()
            if (ai != null && ai.exported && ai.enabled) {
                val label = rawName.ifBlank { ActivityTargets.fallbackLabel(comp.className) }
                return ActivityTargets.stored(comp.packageName, comp.className) to label
            }
        }
    }

    val dataStr = clean.dataString
    if (comp == null && clean.`package` == null && clean.type == null && extrasEmpty &&
        (clean.action == null || clean.action == Intent.ACTION_VIEW) &&
        !dataStr.isNullOrBlank() && LinkTargets.check(dataStr) == null
    ) {
        val label = rawName.ifBlank { LinkTargets.fallbackLabel(dataStr) }
        return LinkTargets.stored(dataStr) to label
    }

    val resolvedPkg = comp?.packageName
        ?: clean.`package`
        ?: runCatching { context.packageManager.resolveActivity(clean, 0)?.activityInfo?.packageName }.getOrNull()
        ?: creatorPkg
    val uri = runCatching { clean.toUri(Intent.URI_INTENT_SCHEME) }.getOrNull() ?: return null
    val stored = IntentTargets.stored(resolvedPkg, rawName.ifBlank { null }, uri) ?: return null
    val display = rawName.ifBlank { IntentTargets.fallbackLabel(stored) }
    return stored to display
}

@Composable
private fun RowAppIcon(loader: AppIconLoader, packageName: String) {
    val image by produceState<ImageBitmap?>(initialValue = null, packageName, loader) { value = loader.load(packageName) }
    FpIconPlate(image, FpRowIconSize, FpRowIconCorner)
}
