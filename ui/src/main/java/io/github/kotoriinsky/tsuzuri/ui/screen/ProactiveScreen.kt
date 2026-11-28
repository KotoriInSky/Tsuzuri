package io.github.kotoriinsky.tsuzuri.ui.screen

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import io.github.kotoriinsky.tsuzuri.core.CapsuleBehavior
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.ContentCapabilities
import io.github.kotoriinsky.tsuzuri.core.FeatureGroup
import io.github.kotoriinsky.tsuzuri.core.Keys
import io.github.kotoriinsky.tsuzuri.core.isVisible
import io.github.kotoriinsky.tsuzuri.core.settingsFeatures
import io.github.kotoriinsky.tsuzuri.ui.fpString
import io.github.kotoriinsky.tsuzuri.ui.kit.FpSpace
import io.github.kotoriinsky.tsuzuri.ui.kit.LocalFpKit
import io.github.kotoriinsky.tsuzuri.ui.nav.Dest
import io.github.kotoriinsky.tsuzuri.ui.state.ConfigStore
import io.github.kotoriinsky.tsuzuri.ui.state.ReloadController
import kotlinx.coroutines.launch

/**
 * 「建议与胶囊」聚合二级页：
 *  1. 胶囊退出（小爱建议 / 传送门分项 + 统一停留时长，即时热生效）；
 *  2. 场景建议（打开新应用 / 打开音乐应用 / 临时屏幕常亮）；
 *  3. 传送门胶囊（单行复制提醒 + 8 项胶囊显隐入口，与「识屏样式」共用底层键）。
 */
@Composable
fun ProactiveScreen(padding: PaddingValues, navigate: (Dest) -> Unit) {
    val kit = LocalFpKit.current
    val basePrefs = ConfigStore.observe()
    var draft by remember { mutableStateOf<Map<String, Float>>(emptyMap()) }
    val prefs = remember(basePrefs, draft) { basePrefs.withFloats(draft) }
    var reloading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val capsuleSpec = Catalog.require(Catalog.SUGGESTION_CAPSULE)
    val lookSpec = Catalog.require(Catalog.RECOGNITION_LOOK)
    val sceneFeatures = Catalog.settingsFeatures.filter {
        it.group == FeatureGroup.CLIPBOARD &&
            it.key != Catalog.PASSCODE_ISLAND &&
            it.key != Catalog.SUGGESTION_CAPSULE
    }

    fun commitDraft(key: String) {
        val value = draft[key] ?: return
        ConfigStore.putFloat(key, value)
        draft = draft - key
    }

    Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())) {
        // ── 1. 胶囊退出（统一控制小爱建议与传送门胶囊的超时退出与停留时长） ────
        kit.SectionHeader(title = fpString("proactive.section.capsule"))
        ScopeRequirement(capsuleSpec) { navigate(Dest.Setup) }
        val capsuleOn = prefs.isEnabled(capsuleSpec)
        kit.Card {
            FeatureToggleRow(capsuleSpec, prefs)
            capsuleSpec.prefs.forEach { pref ->
                val show = capsuleOn && pref.isVisible(prefs, capsuleSpec.key)
                CollapsiblePref(show) {
                    Column {
                        kit.Divider()
                        PrefRow(
                            spec = pref,
                            prefs = prefs,
                            enabled = capsuleOn,
                            onNavigate = navigate,
                            onDraftFloat = { key, value -> draft = draft + (key to value) },
                            onCommitFloat = ::commitDraft,
                        )
                    }
                }
            }
        }

        // ── 2. 场景建议（打开新应用 / 打开音乐应用 / 临时屏幕常亮） ────────────
        kit.SectionHeader(title = fpString("proactive.section.scenes"))
        kit.Card {
            for (spec in sceneFeatures) {
                ScopedFeatureRow(spec, prefs) { navigate(Dest.FeatureDetail(spec.key)) }
            }
        }

        // ── 3. 传送门胶囊（单行样式 + 8 项显隐过滤） ─────────────────────────
        kit.SectionHeader(title = fpString("proactive.section.portal"))
        ScopeRequirement(lookSpec) { navigate(Dest.Setup) }
        val lookReady = featureScopeReady(lookSpec)
        val singleLineOn = ContentCapabilities.on(prefs, Catalog.RECOGNITION_LOOK, "capsule")
        val hideCount = CapsuleBehavior.portalHideCount(prefs)
        kit.Card {
            kit.SwitchRow(
                title = fpString("pref.recognition_look.capsule"),
                summary = fpString("pref.recognition_look.capsule.hint"),
                checked = singleLineOn,
                enabled = lookReady,
                onCheckedChange = { enable ->
                    if (enable) {
                        val writes = CapsuleBehavior.enablePortalCapabilityWrites(prefs, "capsule")
                        writes.filterKeys { !it.startsWith("f.") }.forEach { (k, v) -> ConfigStore.putBoolean(k, v) }
                        writes.filterKeys { it.startsWith("f.") }.forEach { (k, v) -> ConfigStore.putBoolean(k, v) }
                    } else {
                        ConfigStore.putBoolean(Keys.pref(Catalog.RECOGNITION_LOOK, "capsule"), false)
                    }
                },
            )
            kit.Divider()
            kit.ActionRow(
                title = fpString("proactive.portal.hide.title"),
                summary = fpString("proactive.portal.hide.summary"),
                trailingText = if (hideCount > 0) fpString("proactive.portal.hide.count", hideCount) else null,
                navigates = true,
                enabled = lookReady,
                onClick = { navigate(Dest.FeatureSection(Catalog.RECOGNITION_LOOK, "portal_capsules")) },
            )
        }
        if (ConfigStore.isReloadPending(Catalog.RECOGNITION_LOOK)) {
            kit.VSpace(FpSpace.m)
            kit.Card {
                kit.ActionRow(
                    title = fpString("feature.reload.pending"),
                    summary = null,
                    trailingText = null,
                    enabled = !reloading,
                    onClick = {
                        reloading = true
                        scope.launch {
                            val outcome = ReloadController.reloadAll()
                            reloading = false
                            if (!outcome.anyReloaded) navigate(Dest.Setup)
                        }
                    },
                )
            }
        }

        kit.VSpace(FpSpace.huge)
    }
}
