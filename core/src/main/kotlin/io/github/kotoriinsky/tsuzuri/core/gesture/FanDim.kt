package io.github.kotoriinsky.tsuzuri.core.gesture

/**
 * 扇形背后那层变暗的进退。返回值都是 `0..1` 的程度，乘 [STRENGTH] 才是不透明度。
 */
object FanDim {

    /** 最暗时的不透明度。Flyme 的数值未实测，取「明显压暗但还看得清」的值。 */
    const val STRENGTH = 0.45f

    /** 选中启动时，变暗退完的时长。比图标淡掉（[FanRetract.LAUNCH_HIDE_MS]）长，背景不会一下子亮回来。 */
    const val LAUNCH_MS = 160L

    /** 展开到 [elapsedMs] 时暗到多少：铺满整段展开动画，起步快、末段放缓。 */
    fun opening(elapsedMs: Float, totalMs: Float): Float {
        if (!(totalMs > 0f)) return 1f
        val left = 1f - (elapsedMs / totalMs).coerceIn(0f, 1f)
        return 1f - left * left
    }

    /** 收起进行到 [progress] 时还剩多少，从开始收的那一刻 [from] 往 0 退，两头都放缓。 */
    fun closing(from: Float, progress: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        return from.coerceIn(0f, 1f) * (1f - p * p * (3f - 2f * p))
    }
}
