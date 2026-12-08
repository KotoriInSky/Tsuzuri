package io.github.kotoriinsky.tsuzuri.ui.screen

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import io.github.kotoriinsky.tsuzuri.core.Catalog
import io.github.kotoriinsky.tsuzuri.core.FreeformEnhance
import io.github.kotoriinsky.tsuzuri.core.Keys
import io.github.kotoriinsky.tsuzuri.core.PrefSpec
import io.github.kotoriinsky.tsuzuri.ui.fpString
import io.github.kotoriinsky.tsuzuri.ui.kit.FpEmphasis
import io.github.kotoriinsky.tsuzuri.ui.kit.FpIllustrationColors
import io.github.kotoriinsky.tsuzuri.ui.kit.FpImageToggle
import io.github.kotoriinsky.tsuzuri.ui.kit.FpTextStyle
import io.github.kotoriinsky.tsuzuri.ui.kit.LocalFpKit
import io.github.kotoriinsky.tsuzuri.ui.nav.Dest
import io.github.kotoriinsky.tsuzuri.ui.state.ConfigStore

/**
 * 轻量打开：照 Flyme「设置 › 应用小窗 › 轻量打开」，**按场景**给开关（docs/111）。
 *
 * 一张卡 = 一个场景（示意图 + 名称 + 勾选），点整张卡切换。用户理解的是「从哪来」，
 * 不是「去哪个 App」，所以这里没有逐 App 名单；例外走页底的「排除应用」。
 *
 * 场景开关本身仍是 Catalog 里的 Toggle（`freeform_light_open` 组，详情页不暴露），
 * 键、默认值、hook 读取方式都不变 —— 这一页只换了编辑它们的界面。
 */
@Composable
fun LightOpenScreen(padding: PaddingValues, onNavigate: (Dest) -> Unit) {
    val kit = LocalFpKit.current
    val prefs = ConfigStore.observe()
    val feature = Catalog.require(Catalog.FREEFORM_ENHANCE)
    val enabled = prefs.isEnabled(feature.key)

    val scenes = SCENES.mapNotNull { scene ->
        val spec = feature.prefs.firstOrNull { it.key == Keys.pref(feature.key, scene.pref) } as? PrefSpec.Toggle
        spec?.let { scene to it }
    }
    val blocklist = feature.prefs.firstOrNull {
        it.key == Keys.pref(feature.key, FreeformEnhance.PREF_JUMP_BLOCKLIST)
    } as? PrefSpec.AppList

    Column(
        Modifier
            .fillMaxSize()
            .padding(padding)
            .verticalScroll(rememberScrollState()),
    ) {
        kit.VSpace(8.dp)
        if (!enabled) {
            kit.Banner(fpString("light_open.not_enabled"), FpEmphasis.WARNING)
            kit.VSpace(4.dp)
        }
        Column(Modifier.padding(horizontal = 16.dp)) {
            kit.Body(fpString("light_open.header"), style = FpTextStyle.CAPTION)
        }
        kit.ImageToggleGrid(
            options = scenes.map { (scene, spec) ->
                FpImageToggle(
                    label = fpString(scene.labelKey),
                    checked = prefs.value(spec),
                    tag = scene.tagKey?.let { fpString(it) },
                    draw = { colors -> drawScene(colors, scene.glyph) },
                )
            },
            onToggle = { index, checked -> ConfigStore.putBoolean(scenes[index].second.key, checked) },
            enabled = enabled,
        )
        if (blocklist != null) {
            kit.VSpace(8.dp)
            kit.Card {
                val count = prefs.value(blocklist).size
                kit.ActionRow(
                    title = fpString(blocklist.labelKey),
                    summary = blocklist.hintKey?.let { fpString(it) },
                    trailingText = if (count == 0) {
                        fpString("app_picker.state.unblocked")
                    } else {
                        fpString("app_picker.state.count", count)
                    },
                    onClick = if (enabled) ({ onNavigate(Dest.AppListPicker(blocklist)) }) else null,
                    enabled = enabled,
                    navigates = true,
                )
            }
        }
        kit.VSpace(24.dp)
    }
}

/** 一个场景：对应哪个开关、卡片叫什么、画什么。顺序即页面顺序（常用在前，实验项靠后）。 */
private class Scene(
    val pref: String,
    val labelKey: String,
    val glyph: Glyph,
    val tagKey: String? = null,
)

private enum class Glyph { SETTINGS, SEARCH, GAME, IN_FREEFORM, SHARE, CROSS_APP, NOTIFICATION }

private val SCENES = listOf(
    Scene(FreeformEnhance.PREF_UNLOCK_NOTIF_FREEFORM, "light_open.scene.notification", Glyph.NOTIFICATION),
    Scene(FreeformEnhance.PREF_JUMP_TO_SETTINGS, "light_open.scene.settings", Glyph.SETTINGS),
    Scene(FreeformEnhance.PREF_JUMP_SHARE, "light_open.scene.share", Glyph.SHARE),
    Scene(FreeformEnhance.PREF_JUMP_TEXT_SEARCH, "light_open.scene.search", Glyph.SEARCH),
    Scene(FreeformEnhance.PREF_JUMP_IN_GAME, "light_open.scene.game", Glyph.GAME),
    Scene(FreeformEnhance.PREF_JUMP_FROM_FREEFORM, "light_open.scene.in_freeform", Glyph.IN_FREEFORM),
    Scene(FreeformEnhance.PREF_JUMP_TO_THIRD, "light_open.scene.cross_app", Glyph.CROSS_APP, tagKey = "light_open.tag.beta"),
)

/**
 * 场景示意图：左边一台手机（来源），右边叠一个主题色描边的小窗（去向），手机里画场景记号。
 * 全部用线条与色块画，不引入位图资源。
 */
private fun DrawScope.drawScene(c: FpIllustrationColors, glyph: Glyph) {
    val w = size.width
    val h = size.height
    val stroke = 1.5.dp.toPx()
    val phone = Rect(Offset(w * 0.06f, h * 0.02f), Size(w * 0.44f, h * 0.96f))
    val r = CornerRadius(8.dp.toPx())
    drawRoundRect(c.fill, phone.topLeft, phone.size, r)
    drawRoundRect(c.line, phone.topLeft, phone.size, r, style = Stroke(stroke))

    drawGlyph(c, glyph, phone, stroke)

    val win = Rect(Offset(w * 0.44f, h * 0.20f), Size(w * 0.50f, h * 0.64f))
    val wr = CornerRadius(7.dp.toPx())
    drawRoundRect(c.surface, win.topLeft, win.size, wr)
    drawRoundRect(c.accent, win.topLeft, win.size, wr, style = Stroke(2.dp.toPx()))
    // 小窗顶部的把手
    val handleY = win.top + 6.dp.toPx()
    drawLine(c.accent, Offset(win.center.x - win.width * 0.16f, handleY), Offset(win.center.x + win.width * 0.16f, handleY), 2.dp.toPx(), StrokeCap.Round)
    // 小窗里的两行内容
    for (i in 0..1) {
        val y = win.top + win.height * (0.42f + i * 0.2f)
        drawLine(c.line, Offset(win.left + win.width * 0.18f, y), Offset(win.right - win.width * (0.18f + i * 0.2f), y), stroke, StrokeCap.Round)
    }
}

private fun DrawScope.drawGlyph(c: FpIllustrationColors, glyph: Glyph, phone: Rect, stroke: Float) {
    // 记号画在手机左半边（右半边被小窗盖住）
    val cx = phone.left + phone.width * 0.38f
    val cy = phone.center.y
    val u = phone.width * 0.16f
    val line = Stroke(stroke, cap = StrokeCap.Round)
    when (glyph) {
        Glyph.SETTINGS -> {
            drawCircle(c.line, u * 0.7f, Offset(cx, cy), style = line)
            for (i in 0 until 6) {
                val a = Math.toRadians(i * 60.0)
                val dx = kotlin.math.cos(a).toFloat()
                val dy = kotlin.math.sin(a).toFloat()
                drawLine(c.line, Offset(cx + dx * u * 0.9f, cy + dy * u * 0.9f), Offset(cx + dx * u * 1.25f, cy + dy * u * 1.25f), stroke * 1.6f, StrokeCap.Round)
            }
        }
        Glyph.SEARCH -> {
            drawCircle(c.line, u * 0.8f, Offset(cx - u * 0.2f, cy - u * 0.2f), style = line)
            drawLine(c.line, Offset(cx + u * 0.38f, cy + u * 0.38f), Offset(cx + u, cy + u), stroke * 1.4f, StrokeCap.Round)
        }
        Glyph.GAME -> {
            val pad = Rect(Offset(cx - u * 1.3f, cy - u * 0.7f), Size(u * 2.6f, u * 1.4f))
            drawRoundRect(c.line, pad.topLeft, pad.size, CornerRadius(u * 0.6f), style = line)
            drawLine(c.line, Offset(cx - u * 0.85f, cy), Offset(cx - u * 0.35f, cy), stroke, StrokeCap.Round)
            drawLine(c.line, Offset(cx - u * 0.6f, cy - u * 0.25f), Offset(cx - u * 0.6f, cy + u * 0.25f), stroke, StrokeCap.Round)
            drawCircle(c.line, u * 0.14f, Offset(cx + u * 0.6f, cy))
        }
        Glyph.IN_FREEFORM -> {
            // 来源本身就是一个小窗
            val src = Rect(Offset(cx - u * 1.1f, cy - u * 1.6f), Size(u * 2.2f, u * 3.2f))
            drawRoundRect(c.line, src.topLeft, src.size, CornerRadius(u * 0.4f), style = line)
            drawLine(c.line, Offset(src.center.x - u * 0.4f, src.top + u * 0.35f), Offset(src.center.x + u * 0.4f, src.top + u * 0.35f), stroke, StrokeCap.Round)
        }
        Glyph.SHARE -> {
            val a = Offset(cx - u * 0.8f, cy)
            val b = Offset(cx + u * 0.6f, cy - u * 0.8f)
            val d = Offset(cx + u * 0.6f, cy + u * 0.8f)
            drawLine(c.line, a, b, stroke)
            drawLine(c.line, a, d, stroke)
            for (p in listOf(a, b, d)) drawCircle(c.line, u * 0.3f, p)
        }
        Glyph.CROSS_APP -> {
            drawRoundRect(c.line, Offset(cx - u * 1.2f, cy - u * 0.5f), Size(u, u), CornerRadius(u * 0.25f), style = line)
            drawLine(c.line, Offset(cx + u * 0.05f, cy), Offset(cx + u * 1.05f, cy), stroke, StrokeCap.Round)
            drawLine(c.line, Offset(cx + u * 0.7f, cy - u * 0.35f), Offset(cx + u * 1.05f, cy), stroke, StrokeCap.Round)
            drawLine(c.line, Offset(cx + u * 0.7f, cy + u * 0.35f), Offset(cx + u * 1.05f, cy), stroke, StrokeCap.Round)
        }
        Glyph.NOTIFICATION -> {
            // 顶部一条通知，向下拉
            val bar = Rect(Offset(phone.left + phone.width * 0.1f, phone.top + phone.height * 0.08f), Size(phone.width * 0.5f, u * 0.9f))
            drawRoundRect(c.line, bar.topLeft, bar.size, CornerRadius(u * 0.3f), style = line)
            drawLine(c.line, Offset(cx, bar.bottom + u * 0.5f), Offset(cx, cy + u), stroke, StrokeCap.Round)
            drawLine(c.line, Offset(cx - u * 0.4f, cy + u * 0.6f), Offset(cx, cy + u), stroke, StrokeCap.Round)
            drawLine(c.line, Offset(cx + u * 0.4f, cy + u * 0.6f), Offset(cx, cy + u), stroke, StrokeCap.Round)
        }
    }
}
