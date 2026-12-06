package io.github.kotoriinsky.tsuzuri.ui.screen

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.ui.kit.FpSpace
import io.github.kotoriinsky.tsuzuri.ui.kit.LocalFpKit
import io.github.kotoriinsky.tsuzuri.ui.nav.Dest
import io.github.kotoriinsky.tsuzuri.ui.state.ConfigStore

/** 归入「锁屏」二级页的特性键（第一位用作首页占位锚点）。 */
internal val LOCKSCREEN_FEATURE_KEYS: List<String> = listOf(
    Catalog.LOCKSCREEN_NOWBAR,
    Catalog.LOCKSCREEN_TWEAKS,
)

/** 「锁屏」聚合二级页：顶部 1:1 下半屏实时预览台 + 实时窗与锁屏增强两项开关入口。 */
@Composable
fun LockScreenSettingsScreen(padding: PaddingValues, navigate: (Dest) -> Unit) {
    val kit = LocalFpKit.current
    val prefs = ConfigStore.observe()
    val features = LOCKSCREEN_FEATURE_KEYS.mapNotNull { Catalog.find(it) }
    Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())) {
        kit.VSpace(FpSpace.s)
        LockscreenNowBarPreviewSection(prefs)
        kit.VSpace(FpSpace.m)
        kit.Card {
            for (spec in features) {
                ScopedFeatureRow(spec, prefs) { navigate(Dest.FeatureDetail(spec.key)) }
            }
        }
        kit.VSpace(FpSpace.huge)
    }
}
