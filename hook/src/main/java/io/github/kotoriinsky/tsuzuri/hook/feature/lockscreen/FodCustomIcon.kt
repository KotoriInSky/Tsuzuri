package io.github.kotoriinsky.tsuzuri.hook.feature.lockscreen

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.IconOverrideEntries
import io.github.kotoriinsky.tsuzuri.core.Keys
import io.github.kotoriinsky.tsuzuri.core.LockscreenTweaks
import io.github.kotoriinsky.tsuzuri.core.Prefs
import java.util.concurrent.ConcurrentHashMap

/**
 * 自定义屏下指纹图标的取图与合成（纯函数式小工具，hook 挂在 [LockscreenTweaksFeature]）。
 *
 * 原生链路：`MiuiGxzwAnimView.drawFingerprintIcon` → `MiuiGxzwFrameAnimation.draw(resId)`
 * → 后台线程 `decodeBitmap(Integer resId, false)` → 按图高回算 `mGxzwIconYOffset` → 画到 Surface。
 * 只在 `decodeBitmap` 这一处把 `finger_circle_image_*` 换成用户的图，且**输出与原图同尺寸**，
 * 位置与偏移计算原封不动。录入指纹时的 `*_enroll` 与识别动画帧（`gxzw_*_anim_*`）都不碰。
 */
internal object FodCustomIcon {

    private const val TAG = "FP-LockTweaks"
    private const val AUTHORITY = "io.github.kotoriinsky.tsuzuri.iconfile"
    private const val SEGMENT = "icon"
    private const val PREFIX = "finger_circle_image_"
    private const val MAX_SRC_PX = 512

    /** 资源 id → 是否是可替换的指纹静态图（只缓存判定结果，避免每帧查资源名）。 */
    private val replaceable = ConcurrentHashMap<Int, Boolean>()

    @Volatile private var cachedValue: String? = null
    @Volatile private var cachedSource: Bitmap? = null

    /** 当前配置下的自定义图标值（`文件名␂指纹`）；没开总开关 / 没设 → null。 */
    fun currentValue(prefs: Prefs): String? {
        if (!prefs.isEnabled(LockscreenTweaks.KEY)) return null
        val raw = runCatching {
            prefs.rawStringSet(Keys.pref(LockscreenTweaks.KEY, "icon_overrides"))
        }.getOrNull() ?: return null
        if (raw.isEmpty()) return null
        val entry = IconOverrideEntries.decode(raw)[LockscreenTweaks.FOD_ICON_TARGET] ?: return null
        return entry.value.takeIf { entry.kind == IconOverrideEntries.KIND_FILE && it.isNotEmpty() }
    }

    fun isReplaceable(context: Context, resId: Int): Boolean = replaceable.getOrPut(resId) {
        val name = runCatching { context.resources.getResourceEntryName(resId) }.getOrNull().orEmpty()
        name.startsWith(PREFIX) && !name.contains("enroll")
    }

    /**
     * 按原图尺寸合成一张新图（每次新建：SystemUI 会把它挂到 Surface 上，不能共享同一个实例）。
     * 取不到用户图 → null（调用方退回原图）。**后台线程调**。
     */
    fun compose(context: Context, value: String, original: Bitmap): Bitmap? {
        val src = source(context, value) ?: return null
        val w = original.width
        val h = original.height
        if (w <= 0 || h <= 0) return null
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val side = minOf(w, h)
        val left = (w - side) / 2
        val top = (h - side) / 2
        Canvas(out).drawBitmap(
            src,
            null,
            Rect(left, top, left + side, top + side),
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG),
        )
        return out
    }

    private fun source(context: Context, value: String): Bitmap? {
        if (value == cachedValue) cachedSource?.let { return it }
        val name = IconOverrideEntries.fileName(value)
        val uri = Uri.parse("content://$AUTHORITY/$SEGMENT/$name")
        val bmp = try {
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
        } catch (t: Throwable) {
            Log.w(TAG, "读自定义指纹图标失败（$name）：" + t.javaClass.simpleName + "：" + t.message)
            null
        } ?: return null
        val clamped = if (bmp.width <= MAX_SRC_PX && bmp.height <= MAX_SRC_PX) bmp
        else Bitmap.createScaledBitmap(bmp, MAX_SRC_PX, MAX_SRC_PX, true)
        cachedSource = clamped
        cachedValue = value
        Log.i(TAG, "自定义指纹图标已载入：$name（${clamped.width}×${clamped.height}）")
        return clamped
    }
}
