package io.github.kotoriinsky.tsuzuri.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.kotoriinsky.tsuzuri.core.LockscreenNowBar
import io.github.kotoriinsky.tsuzuri.core.LockscreenTweaks
import io.github.kotoriinsky.tsuzuri.core.Prefs
import io.github.kotoriinsky.tsuzuri.core.geometry.LockscreenNowBarGeometry
import io.github.kotoriinsky.tsuzuri.ui.fpString
import io.github.kotoriinsky.tsuzuri.ui.kit.FpSpace
import io.github.kotoriinsky.tsuzuri.ui.kit.LocalFpKit
import io.github.kotoriinsky.tsuzuri.ui.kit.LockscreenNowBarPreviewCanvas
import io.github.kotoriinsky.tsuzuri.ui.kit.NowBarPreviewMode
import io.github.kotoriinsky.tsuzuri.ui.kit.NowBarPreviewTone
import io.github.kotoriinsky.tsuzuri.ui.state.AppSettings
import io.github.kotoriinsky.tsuzuri.ui.state.PreviewWallpaper
import io.github.kotoriinsky.tsuzuri.ui.state.rememberScreenShape

/**
 * 锁屏实时窗与锁屏视觉精简的下半屏实时预览台。
 *
 * 支持「收起 / 展开 / 堆叠」三态与「深色壁纸 / 浅色壁纸 / 息屏」外观切换，
 * 实时响应快捷对齐、宽度、高度、距底偏移、圆角、材质，以及指纹/底部文字/通知下沉等锁屏增强项。
 */
@Composable
internal fun LockscreenNowBarPreviewSection(prefs: Prefs) {
    val kit = LocalFpKit.current
    val context = LocalContext.current
    val metrics = context.resources.displayMetrics
    val screen = rememberScreenShape()
    val density = metrics.density
    val screenW = screen?.width ?: metrics.widthPixels.toFloat()
    val screenH = screen?.height ?: metrics.heightPixels.toFloat()
    val sensor = remember(context, screenW, screenH) { readHardwareFingerSensor(screenW, screenH) }

    val nowBar = remember(prefs) { LockscreenNowBar.from(prefs) }
    val tweaks = remember(prefs) { LockscreenTweaks.from(prefs) }

    val layout = remember(
        screenW,
        screenH,
        density,
        sensor,
        nowBar.widthPercent,
        nowBar.heightDp,
        nowBar.bottomOffsetDp,
        nowBar.cornerRadiusDp,
        nowBar.alignShortcuts,
    ) {
        LockscreenNowBarGeometry.solve(
            screenWidthPx = screenW,
            screenHeightPx = screenH,
            density = density,
            widthPercent = nowBar.widthPercent,
            heightDp = nowBar.heightDp,
            bottomOffsetDp = nowBar.bottomOffsetDp,
            cornerRadiusDp = nowBar.cornerRadiusDp,
            alignShortcuts = nowBar.alignShortcuts,
            sensor = sensor,
        )
    }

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

    var mode by rememberSaveable { mutableStateOf(NowBarPreviewMode.COLLAPSED) }
    var tone by rememberSaveable { mutableStateOf(NowBarPreviewTone.DARK) }

    Column(Modifier.fillMaxWidth().padding(horizontal = FpSpace.m)) {
        LockscreenNowBarPreviewCanvas(
            layout = layout,
            material = nowBar.material,
            mode = mode,
            tone = tone,
            wallpaper = wallpaper.bitmap,
            hideFodIcon = tweaks.hideFodIcon,
            hideBottomText = tweaks.hideBottomText,
            avoidNotifications = nowBar.avoidNotifications,
            notifSinkDp = tweaks.notifSinkDp,
            overlapWarningText = fpString("lockscreen_preview_overlap"),
        )
        kit.VSpace(FpSpace.s)
        PreviewSegmentedBar(
            items = listOf(
                NowBarPreviewMode.COLLAPSED to fpString("lockscreen_preview_collapsed"),
                NowBarPreviewMode.EXPANDED to fpString("lockscreen_preview_expanded"),
                NowBarPreviewMode.STACKED to fpString("lockscreen_preview_stacked"),
            ),
            selected = mode,
            onSelect = { mode = it },
        )
        kit.VSpace(FpSpace.xs)
        PreviewSegmentedBar(
            items = listOf(
                NowBarPreviewTone.DARK to fpString("lockscreen_preview_tone_dark"),
                NowBarPreviewTone.LIGHT to fpString("lockscreen_preview_tone_light"),
                NowBarPreviewTone.AOD to fpString("lockscreen_preview_tone_aod"),
            ),
            selected = tone,
            onSelect = { tone = it },
        )
    }
}

@Composable
private fun <T> PreviewSegmentedBar(
    items: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
) {
    val colors = LocalFpKit.current.colors()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surfaceVariant.copy(alpha = 0.55f))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for ((value, label) in items) {
            val isSelected = selected == value
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (isSelected) colors.surface else Color.Transparent)
                    .clickable { onSelect(value) }
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    color = if (isSelected) colors.onSurface else colors.muted,
                    fontSize = 12.sp,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
        }
    }
}
