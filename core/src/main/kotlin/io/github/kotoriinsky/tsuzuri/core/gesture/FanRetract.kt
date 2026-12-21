package io.github.kotoriinsky.tsuzuri.core.gesture

/**
 * 扇形的撤回：手指往起手点收，扇子跟着收拢；收过一半松手就撤回，没过一半松手弹回去。
 *
 * 纯计算，[fold] 跑在输入线程上（只有一次开方），其余在主线程画帧时用。
 */
object FanRetract {

    /** 手指离起手点的距离降到「呼出距离 × 它」时开始收拢。小于 1：刚弹出那一刻不能就在收。 */
    const val START_FRACTION = 0.85f

    /** 降到「呼出距离 × 它」时收到底。 */
    const val END_FRACTION = 0.35f

    /** 收拢区最远只到「最内圈图标内沿 × 它」，选图标时不会误收。 */
    const val INNER_REACH_FRACTION = 0.6f

    /** 收拢过这个比例，松手 = 撤回。 */
    const val COMMIT_FOLD = 0.5f

    /** 手指还按着时最多收到这里：留一点轮廓，用户看得见还能推回去。 */
    const val HELD_MAX = 0.7f

    /** 相邻两层自转的错峰（占全程的比例）。外层先转、内层后转，与展开相反。 */
    const val RING_LAG = 0.12f

    /** 跟手收拢后松手，收完剩下那段 / 弹回展开的基时长。没跟手的收起是展开的倒放，用时同展开。 */
    const val EXIT_BASE_MS = 200f

    /** 选中启动时原地淡掉的时长。不跟随「展开速度」：调慢展开的人也不想让扇子盖着小窗。 */
    const val LAUNCH_HIDE_MS = 90L
    private const val MIN_MS = 80f
    private const val MAX_MS = 400f

    /**
     * 当前收拢了多少，`0..1`。
     *
     * @param distance 手指离起手点的距离
     * @param triggerPx 呼出距离
     * @param innerReachPx 弧心到最内圈图标内沿的距离
     */
    fun fold(distance: Float, triggerPx: Float, innerReachPx: Float): Float {
        if (!distance.isFinite() || !(triggerPx > 0f)) return 0f
        val start = minOf(triggerPx * START_FRACTION, innerReachPx * INNER_REACH_FRACTION)
        if (!(start > 0f)) return 0f
        val end = start * (END_FRACTION / START_FRACTION)
        return ((start - distance) / (start - end)).coerceIn(0f, 1f)
    }

    /** 松手时算不算撤回。 */
    fun commits(fold: Float): Boolean = fold >= COMMIT_FOLD

    /** 第 [ring] 层（0 = 内层）在整体收拢 [collapse] 时自转走了多少。 */
    fun ringCollapse(collapse: Float, ring: Int, ringCount: Int): Float {
        val c = collapse.coerceIn(0f, 1f)
        val lagTotal = RING_LAG * (ringCount - 1).coerceAtLeast(0)
        val lag = RING_LAG * (ringCount - 1 - ring).coerceIn(0, (ringCount - 1).coerceAtLeast(0))
        return (c * (1f + lagTotal) - lag).coerceIn(0f, 1f)
    }

    /** 收拢 [collapse] 时整体的不透明度：前段基本不褪、后段褪完，看得清是「收回去」而不是「淡掉」。 */
    fun alpha(collapse: Float): Float {
        val c = collapse.coerceIn(0f, 1f)
        return 1f - c * c
    }

    /** 从收拢 [from] 走到 [to] 要多久。跟随「展开速度」，剩得少就短。 */
    fun durationMs(baseMs: Float, from: Float, to: Float, speedPercent: Float): Long {
        val speed = if (speedPercent.isFinite() && speedPercent > 0f) speedPercent else 100f
        val span = kotlin.math.abs(to - from).coerceIn(0f, 1f)
        return (baseMs * 100f / speed * span).coerceIn(MIN_MS, MAX_MS).toLong()
    }
}
