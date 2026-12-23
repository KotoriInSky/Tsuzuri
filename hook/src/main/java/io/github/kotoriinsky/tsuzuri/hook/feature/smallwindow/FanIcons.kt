package io.github.kotoriinsky.tsuzuri.hook.feature.smallwindow

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.drawable.Drawable
import android.util.Log
import io.github.kotoriinsky.tsuzuri.core.geometry.IconShapeParams
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 扇形图标的位图：**清单发布时在后台画好**，展开时直接取。
 *
 * 为什么（真机 perfetto，120Hz）：原来每次展开都在主线程现画，每个图标两份尺寸，16 项就是 32 张，
 * `show()` 一次占住主线程 41–85ms。动画的时钟这时已经起跑，用户看到的就是开头缺一截、直接蹦出来。
 *
 * 缓存只认 Drawable 的**实例**：`FanTargets` 按应用缓存图标，换图标包、改单项覆盖时会换新实例，
 * 所以不必另外记版本。尺寸或形状变了整份作废。只留当前清单里的图标，不会越攒越多。
 */
internal class FanIcons {

    /** 一项的两份位图。[selected] 为 null = 选中不放大，与 [rest] 同尺寸。 */
    class Entry(val rest: Bitmap, val selected: Bitmap?)

    private class Sheet(val rest: Int, val selected: Int, val shape: IconShapeParams) {
        val entries = ConcurrentHashMap<Drawable, Entry>()

        fun fits(rest: Int, selected: Int, shape: IconShapeParams): Boolean =
            this.rest == rest && this.selected == selected &&
                this.shape.shape == shape.shape &&
                this.shape.cornerFraction == shape.cornerFraction &&
                this.shape.exponent == shape.exponent &&
                this.shape.teardropPointsBottomRight == shape.teardropPointsBottomRight
    }

    /** 每画一个图标拿一次。后台预画时主线程最多等一个图标，不会等一整批。 */
    private val lock = Any()
    private val clip = Path()
    private val clipSelected = Path()
    private val unusedEdge = Path()

    @Volatile
    private var sheet: Sheet? = null

    @Volatile
    private var released = false

    /** 按 [spec] 把 [pages] 的图标画好。**后台线程**；清单没变时什么都不做。 */
    fun prewarm(spec: FanSpec, pages: List<List<FanTarget>>) {
        val next = sheetFor(spec)
        val old = sheet?.takeIf { it.fits(next.rest, next.selected, next.shape) }
        for (page in pages) for (t in page) {
            if (released) return
            val d = t.icon ?: continue
            if (next.entries.containsKey(d)) continue
            val e = old?.entries?.get(d) ?: draw(next, d) ?: continue
            next.entries[d] = e
        }
        sheet = next
        if (released) sheet = null
    }

    /** 取一项的位图；没预画到（清单刚换、后台还没画完）就当场画一张。取不到图标返回 null。 */
    fun get(spec: FanSpec, target: FanTarget): Entry? {
        val d = target.icon ?: return null
        val want = sheetFor(spec)
        val current = sheet?.takeIf { it.fits(want.rest, want.selected, want.shape) } ?: want.also { sheet = it }
        current.entries[d]?.let { return it }
        return draw(current, d)?.also { current.entries[d] = it }
    }

    /** 卸载：丢掉全部位图，正在跑的预画也停下。可从任何线程调。 */
    fun release() {
        released = true
        sheet = null
    }

    private fun sheetFor(spec: FanSpec) = Sheet(restSize(spec), selectedSize(spec), spec.iconShapeParams)

    private fun draw(s: Sheet, d: Drawable): Entry? = synchronized(lock) {
        val clipIcons = prepareClip(s.shape, clip, s.rest)
        val rest = render(d, s.rest, clip, clipIcons) ?: return@synchronized null
        val selected = if (s.selected > s.rest) {
            prepareClip(s.shape, clipSelected, s.selected)
            render(d, s.selected, clipSelected, clipIcons)
        } else {
            null
        }
        Entry(rest, selected)
    }

    private fun prepareClip(shape: IconShapeParams, out: Path, size: Int): Boolean =
        IconShapeMask.prepare(shape, out, unusedEdge, size.toFloat(), CLIP_INSET_PX, 0f).clipIcons

    /**
     * 把一个应用图标渲染成**用户选的形状**的位图（缺省是正圆）。
     *
     * ## 依据（HyperGesture `xposed/FanOverlayView.java`）
     *
     * ```
     * 底座   **没有白底**；它画的是一个近全透明的黑圆 + 投影（`showBackdrop` 另有角部径向渐变）
     *        0x01000000 + shadowLayer(9dp, dy 3dp, 0x5C000000)          :115-116,412-414
     * 裁切   图标按 **cover 放大到 1.16 × 直径**，再被「半径 = 直径/2」的圆裁掉
     *        target = 1.16 * diameter; scale = max(target/iw, target/ih)  :642-647
     *        iconClipPath.addCircle(cx, cy, diameter/2) + clipPath()      :652-657
     * 描边   半径 − 0.5dp 处一条 1dp、53% 白（0x88FFFFFF）的细边         :117-119,423-426
     * 圆角   **没有圆角半径这个参数**，就是纯圆（`addCircle` 做 clipPath）  :652-657
     * ```
     *
     * ## 形状是后加的**一层**（原来的「纯圆」是它的缺省值）
     *
     * 参照实现与我们的缺省都是正圆 —— `icon_shape` 没声明时走的就是原来那条
     * `addCircle` 分支（逐字保留），所以**不配形状 = 和加这个参数之前一模一样**。
     * 用户选了别的形状时，[IconShapeMask] 把轮廓换成对应的多边形
     * （采样在契约层，和设置界面的预览**共用同一个函数**，所以预览与真机逐点一致）。
     *
     * ⚠️ 形状**不参与「谁赢」**：这里收到的 [d] 已经是
     * 「单项覆盖 > 单项图标包 > 整体图标包 > 自带图标」那条链的最终结果，
     * 这一步只是把它裁一刀（见 [IconShapeMask] 的类注释）。
     *
     * ## 为什么扇形这边没有「图标圆角半径」设置项
     *
     * 侧滑索引那边有 `icon_radius`（0–18dp，`core/Catalog.kt` 的 `SIDE_INDEX`）—— 那条
     * pref 对的是**Flyme 侧滑索引把图标直贴、不裁圆角**的形态。扇形这边的形状是
     * **枚举**（圆 / 圆角方 / 超椭圆 / 水滴 / 方），不是一个半径量程：两条证据
     *
     *  1. 参照实现只有 `force_circular_icons` 这个**布尔**（`ConfigContract.java:222`），
     *     形状永远是纯圆，没有任何半径量程；
     *  2. 魅族真机截图里的圆是**正圆**：`meizu-04-corner-clean.png` 上图标边界在 8 个方向
     *     的半径 = 70…74px（均值 ≈72、标准差 ≈1.2），换算是 1.7% —— 圆角方形的轴/对角
     *     半径会差 20% 上下，这里是圆。
     *
     * ```
     *
     * ## ⚠️ 上一版这里是「白底圆 + 缩到 0.76 的图标」，两处都错
     *
     *  - **没有白底**。魅族真机截图（`research/compare/meizu-04-corner-clean.png`）的径向
     *    像素剖线：微信图标从圆心到半径 ≈72px 都是绿色（`100,192,138`），到 72px 直接
     *    变成背景灰 `196,196,196`，**中间没有白色环**；QQ 的白色圆盘半径同样是 ≈72px。
     *    也就是说那些看着像「白底圆」的图标（QQ / AI / VSCode）**是应用图标自己的白底
     *    被裁成了圆**，浮层没有额外画底。参照片（微信绿底铺满整个圆）与参照代码一致。
     *  - **不是 0.76 的「安全区」**，是**放大到 1.16 倍再裁**（`max()` 取 cover，故意让它
     *    出血）。0.76 那个数没有出处 —— 上一版注释写的「启动器画自适应图标的常规安全区」
     *    是我按常识猜的；真机上图标是铺满整个圆的（微信绿底一直长到圆边）。
     *
     * 细白边保留（宽度/开不开现在可调，见 [FanIconEdge]）：去掉白底之后，它是图标边界
     * 唯一的视觉来源 —— 深色图标压在深色壁纸上会糊成一片，而选中描环是画在 `r + 6dp` 上的
     * （在图标**外面**），救不了边界。
     * 它比裁切轮廓**再缩进半个线宽**画，让整条边留在位图里（上游是让边压住裁切圆，
     * 外缘会超出裁切圆半个线宽；我们的位图尺寸就 = 图标直径，超出会被位图边界切掉）。
     *
     * ⚠️ **细白边不在这里画**（2026-09-19 解耦）：它由 `FanView.drawSlot`
     * 用 `FanOverlay.iconEdgePaint` 单独描一笔，**不经过位图、不经过 `iconPaint`**，所以
     * `icon_alpha` 怎么调它都恒为 53% —— 见那里的完整论证。
     * 这里只负责「drawable 转成形状」这一件事。
     *
     * **调用方持 [lock]**：同一个 Drawable 的 bounds 是共享可变状态，两个线程不能同时画它。
     */
    private fun render(d: Drawable, size: Int, clip: Path, clipIcons: Boolean): Bitmap? {
        return try {
            val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = Canvas(b)
            val center = size / 2f
            // cover：取 max 而不是 min，图标溢出形状的边界，由下面的 clipPath 裁掉。
            // intrinsic 为 0 的 drawable（部分自适应图标）会让除法炸掉，兜成 1。
            val cover = COVER_SCALE * size
            val iw = max(1, d.intrinsicWidth)
            val ih = max(1, d.intrinsicHeight)
            val scale = max(cover / iw, cover / ih)
            val dw = (iw * scale).roundToInt()
            val dh = (ih * scale).roundToInt()
            c.save()
            // 轮廓由 [prepareClip] 建好；方形那一档**不裁**（保留原图边界）
            if (clipIcons) {
                c.clipPath(clip)
                // ── 抗锯齿底（2026-09-19 加）───────────────────────────────────
                // 为什么在这里：`clipPath` 是**带抗锯齿**的，圆周那圈像素只有部分覆盖，
                // 于是它们的 alpha 是从 1 渐降到 0 的中间值（典型 0.3–0.6）。
                // 这圈像素紧接着被 `drawSlot` 的 `drawBitmap` **缩放采样**（`diameter` 是
                // 动态的：展开动画 0.78→1.0、选中放大、脉冲），采样又会把邻近的几个
                // 半透明像素混在一起 → 边界整圈带着「发虚」的观感。
                //
                // 更关键的是：这圈混色**不是 `icon_alpha` 造成的**，所以它也**修不掉** ——
                // `icon_alpha` 走 `Paint.setAlpha`，是**乘性**的（`结果 = 位图alpha × paint alpha`），
                // 100% 时乘 1，边缘该多少还是多少。用户报的「拉到 100% 还是有点透明」
                // 就是这个：圆内部是实心的，只有边界那圈是半透明。
                //
                // 在 clip 之后铺一层**近全透明的白**，把这些像素的 alpha 抬到 1（本来就
                // 该是 1 —— 它们在圆内），同时色相影响小到看不见。`ALPHA_8` 那种
                // 「直接把 alpha 拍平」的做法在这里不可行：底图是 `ARGB_8888`，
                // 而且我们要保留 drawable 自己的半透明区域（部分图标带透明边）。
                c.drawColor(AA_BACKING_COLOR)
            }
            d.setBounds(
                (center - dw / 2f).roundToInt(),
                (center - dh / 2f).roundToInt(),
                (center + dw / 2f).roundToInt(),
                (center + dh / 2f).roundToInt(),
            )
            d.draw(c)
            c.restore()
            // ⚠️ **细白边不在这里画**（2026-09-19 解耦）：
            //
            // 上一版把它和 drawable 画进**同一张位图**，于是位图整体由 `iconPaint`
            // （alpha = `icon_alpha`）画出去时边也跟着淡 —— 结果是「`icon_alpha` 拉满、
            // 图标依然有点透明」，因为 `ICON_EDGE_COLOR` 自带 `0x88`（53%）的 alpha。
            // 边现在改由 `FanView.drawSlot` 用 `iconEdgePaint` **单独描一笔**，
            // 不经过位图、不经过 `iconPaint`，所以**恒为 53%**。
            // 理由与「为什么不再烙进位图」的完整论证见 `FanOverlay.iconEdgePaint`。
            b
        } catch (t: Throwable) {
            Log.w(TAG, "图标转形状失败，改用占位圆", t)
            null
        }
    }

    companion object {
        private const val TAG = "FP-Fan"

        /** 静止尺寸位图的边长：与 `FanOverlay.prepareShape` 的轮廓同一个表达式，否则轮廓与位图差半个像素。 */
        fun restSize(spec: FanSpec): Int = max(1f, spec.iconDiameter).toInt()

        /**
         * 选中尺寸位图的边长（选中放大 ≤ 1 时与静止尺寸相同，不另画）。
         *
         * 为什么要第二份（2026-10-29，用户：「拉到 100% 图标还是发虚」）：只有静止尺寸的话，
         * 选中那一项要放大到 `selectionScale`（默认 122%），等于把小图拉大来画，必然发糊。
         */
        fun selectedSize(spec: FanSpec): Int =
            max(restSize(spec), (spec.iconDiameter * spec.selectionScale).roundToInt())

        /**
         * 图标按 **cover** 放大到「图标直径 × 它」再裁圆（`FanOverlayView.java:642`）。
         *
         * 1.16 不是拍脑袋的：等价于「只保留图标原始尺寸的中央 1/1.16 ≈ 86%」，
         * 也就是**故意让图标出血**、由圆去裁。上一版这里是 0.76（缩到安全区内），
         * 方向正好相反 —— 见 [render] 的证据段。
         */
        // 值定义在 FanIconPreview：设置界面的预览要用**同一个**系数，
        // 否则同一张图标在预览与真机上大小不一样。这里只做转发，**不许再写一个 1.16**
        const val COVER_SCALE = FanIconPreview.COVER_SCALE

        /**
         * 裁切轮廓相对位图边缘的缩进（**px**）。
         *
         * ⚠️ 它是 px 不是 dp，这是**有意保留**的历史值：上一版这里写的是
         * `iconClip.addCircle(center, center, center - 0.5f)` —— 那个 0.5 是像素。
         * 改成 `0.5dp`（本机 1.625px）看着更「对」，但会把所有图标的裁切半径改小 1.6px，
         * 也就是**顺手改了渲染**。这次改动只加形状，不动缺省形状的样子。
         */
        const val CLIP_INSET_PX = 0.5f

        /**
         * 裁切边缘的**抗锯齿底**：`0xF0FFFFFF`（94% 白）。
         *
         * ## 它解决什么（用户报的「拉到 100% 还是有点透明」）
         *
         * `clipPath(clip)` 带抗锯齿 → 圆周那圈像素只有部分覆盖 → alpha 是中间值
         * （0.3–0.6）。而 `drawSlot` 的 `drawBitmap` 几乎**总在缩放**这张位图
         * （`diameter = iconDiameter × (0.78 + 0.22 × reveal) × 选中放大 × 脉冲`），
         * 缩放采样又把这几个半透明像素混在一起 → 边界整圈发虚。
         *
         * 这圈混色**不是 `icon_alpha` 造成的，所以也修不掉**：那个参数走
         * `Paint.setAlpha`，是**乘性**的（`结果 = 位图alpha × paint alpha`），
         * 100% 时乘 1，边缘该多少还是多少。圆内部本来就是实心的 ——
         * 用户看到的「透明」全在边界那一圈上。完整链路见 [render]。
         *
         * ## 为什么是这个值（两个约束把它夹出来的）
         *
         *  - **alpha 要够高**：底是画在 drawable **下面**的，最终像素 = `底 × (1−a) + 图 × a`，
         *    其中 `a` 是被覆盖的比例。想把 0.4 的覆盖抬到接近 1，底色 alpha 得 0.9 以上 ——
         *    取 94% 时最差的 0.3 覆盖也能抬到 `0.94 + 0.06×0.3 ≈ 0.96`。
         *  - **色相要够淡**：它只在**圆内**可见（clip 之外被裁掉），而圆内像素马上会被
         *    drawable 自己盖住 —— drawable 是 **cover 放大 1.16 倍**画的，必然铺满整个圆。
         *    所以底色实际上**只在抗锯齿那圈露出来**，也就是它唯一的作用范围。
         *
         * ## 为什么不写纯白（`0xFFFFFFFF`）
         *
         * 那样就没给自己留余地了：`drawable` 如果**自带透明边**（部分图标是这样，
         * 也是我们刻意保留的），纯白底会在那些位置透出一圈白。留 6% 的余量让它淡一点，
         * 既够抬 alpha、又不至于把「图标自己的透明」变成白。
         *
         * ## 与 `icon_edge` 的关系
         *
         * **两者独立，互不替代**：这条底解决「边缘发虚」（抗锯齿混色），
         * 细白边解决「深色图标压在深色壁纸上糊成一片」（对比度）。
         * 底是**无条件的**（只要裁切就有混色，与用户开不开描边无关）；
         * 描边由用户决定。这就是「两个都做、但底更淡」的组合。
         */
        const val AA_BACKING_COLOR = 0xF0FFFFFF.toInt()
    }
}
