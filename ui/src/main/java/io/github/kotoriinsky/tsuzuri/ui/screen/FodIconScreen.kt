package io.github.kotoriinsky.tsuzuri.ui.screen

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.kotoriinsky.tsuzuri.core.LockscreenTweaks
import io.github.kotoriinsky.tsuzuri.core.PrefSpec
import io.github.kotoriinsky.tsuzuri.ui.fpString
import io.github.kotoriinsky.tsuzuri.ui.kit.FpEmphasis
import io.github.kotoriinsky.tsuzuri.ui.kit.LocalFpKit
import io.github.kotoriinsky.tsuzuri.ui.state.ConfigStore
import io.github.kotoriinsky.tsuzuri.ui.state.IconFileProvider
import io.github.kotoriinsky.tsuzuri.ui.state.IconOverridesStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 自定义屏下指纹图标：预览 + 从图片选择（复用 [IconCropScreen]）+ 恢复原生。
 *
 * 存储复用单项图标覆盖那套：`lockscreen_tweaks.icon_overrides` 里 target = [LockscreenTweaks.FOD_ICON_TARGET]，
 * 图片落在 `icon_overrides/` 目录、SystemUI 经 [IconFileProvider] 读取；备份按 `*.icon_overrides`
 * 自动带上图片文件，不用另开通道。
 */
@Composable
fun FodIconScreen(spec: PrefSpec.Screen, padding: PaddingValues) {
    val kit = LocalFpKit.current
    val context = LocalContext.current
    val prefs = ConfigStore.observe()
    val feature = LockscreenTweaks.KEY
    val target = LockscreenTweaks.FOD_ICON_TARGET
    val entry = IconOverridesStore.observe(prefs, feature)[target]
    val enabled = prefs.isEnabled(feature)

    var result by remember { mutableStateOf<String?>(null) }
    val okText = fpString("fan_icon.image.ok")
    val resetText = fpString("fod_icon.reset.ok")

    var cropUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) cropUri = uri
    }

    val cropping = cropUri
    if (cropping != null) {
        IconCropScreen(
            uri = cropping,
            padding = padding,
            onCancel = { cropUri = null },
            onSaved = {
                cropUri = null
                result = okText
            },
            save = { crop ->
                val r = IconOverridesStore.importImage(context, target, cropping, crop)
                if (r is IconOverridesStore.SaveResult.Ok) {
                    val written = IconOverridesStore.put(
                        feature,
                        target,
                        IconOverridesStore.Entry(IconOverridesStore.KIND_FILE, r.value),
                    )
                    if (written == ConfigStore.WriteResult.FAILED) {
                        return@IconCropScreen IconOverridesStore.SaveResult.Failed(
                            IconOverridesStore.FailReason.WRITE,
                            "指纹图标配置未保存",
                        )
                    }
                }
                r
            },
        )
        return
    }

    // 预览图：自定义 → 我们目录里的 PNG；否则 → SystemUI 自带的那张（与锁屏上看到的是同一份资源）
    val customValue = entry?.takeIf { it.kind == IconOverridesStore.KIND_FILE }?.value
    var image by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(customValue) {
        image = withContext(Dispatchers.IO) {
            (customValue?.let { loadCustom(context, it) } ?: loadNative(context))?.asImageBitmap()
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(padding)
            .verticalScroll(rememberScrollState()),
    ) {
        kit.VSpace(8.dp)
        if (!enabled) {
            kit.Banner(fpString("fod_icon.not_enabled"), FpEmphasis.WARNING)
            kit.VSpace(4.dp)
        }
        result?.let {
            kit.Banner(it, FpEmphasis.ACCENT)
            kit.VSpace(4.dp)
        }
        FodPreview(image)
        kit.VSpace(12.dp)
        kit.Card {
            kit.ActionRow(
                title = fpString("fan_icon.from_image"),
                summary = null,
                trailingText = null,
                onClick = { pickImage.launch("image/*") },
                navigates = true,
            )
            kit.ActionRow(
                title = fpString("fod_icon.reset"),
                summary = null,
                trailingText = null,
                enabled = entry != null,
                onClick = if (entry == null) null else ({
                    IconOverridesStore.remove(feature, target, context)
                    result = resetText
                }),
                destructive = true,
            )
        }
        kit.VSpace(16.dp)
    }
}

/** 锁屏底部那一块：深色渐变底 + 指纹图标，尺寸按原生 158px@440dpi ≈ 57dp。 */
@Composable
private fun FodPreview(image: ImageBitmap?) {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .height(220.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(Brush.verticalGradient(listOf(Color(0xFF2B3446), Color(0xFF0E1118)))),
        contentAlignment = Alignment.BottomCenter,
    ) {
        if (image != null) {
            Image(
                bitmap = image,
                contentDescription = null,
                modifier = Modifier.padding(bottom = 56.dp).size(57.dp),
            )
        }
    }
}

private fun loadCustom(context: Context, value: String): Bitmap? = runCatching {
    val dir = IconFileProvider.dir(context) ?: return null
    val f = File(dir, IconOverridesStore.nameOf(value))
    if (f.isFile) BitmapFactory.decodeFile(f.path) else null
}.getOrNull()

private fun loadNative(context: Context): Bitmap? = runCatching {
    val sys = context.createPackageContext("com.android.systemui", 0)
    val id = sys.resources.getIdentifier("finger_circle_image_normal", "drawable", "com.android.systemui")
    if (id == 0) null else BitmapFactory.decodeResource(sys.resources, id)
}.getOrNull()
