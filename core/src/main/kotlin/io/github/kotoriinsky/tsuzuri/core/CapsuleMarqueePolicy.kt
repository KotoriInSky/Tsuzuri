package io.github.kotoriinsky.tsuzuri.core

/**
 * 超级岛胶囊态文字「限宽 + 无缝循环滚动」的判定策略（纯函数，供 hook 层与单测共用）。
 *
 * 背景（2026-12-19 真机）：右侧限宽写死 64dp = 208px，「胜太西路站」14sp 宽 215px，
 * 只超 7px 就被判成要滚动。这里把「放不放得下、限宽取多少、循环多久、内容还算不算同一段」
 * 抽出来，口径可测。
 */
object CapsuleMarqueePolicy {

    /** 胶囊文字字号（sp），也是跑马灯的基准字号。 */
    const val TEXT_SIZE_SP = 14f

    /** 左侧默认限宽（dp）：保持原有行为。 */
    const val DEFAULT_LEFT_MAX_DP = 56f

    /** 右侧默认限宽（dp）：84dp ≈ 6 个汉字，正好放得下「胜太西路站」。 */
    const val DEFAULT_RIGHT_MAX_DP = 84f

    /** 滚动速度（dp/s），周期按双份文本长度换算。 */
    const val SCROLL_SPEED_DP_PER_SEC = 32f

    /** 循环周期下限 / 上限（ms）。 */
    const val MIN_CYCLE_MS = 1_800L
    const val MAX_CYCLE_MS = 9_000L

    /** 系统按取整后的文字宽度定控件宽度，差这么点不算放不下。 */
    const val FIT_SLACK_PX = 2f

    /** 双份文本之间的间隔。 */
    const val GAP = "     "

    /** 同一段内容最多补回双份文本的次数；超过就停动画、回到单份，绝不每帧 setText。 */
    const val MAX_RESTORE = 3

    /**
     * 一次布局下的判定结果。
     * [limitPx] 最终限宽；[scroll] 是否要滚动；[cyclePx] 一个循环的滚动距离；[cycleMs] 循环周期。
     */
    data class Plan(
        val limitPx: Int,
        val scroll: Boolean,
        val cyclePx: Int,
        val cycleMs: Long,
    )

    /** 当前控件里的文字与「应有的循环文本」是什么关系。 */
    enum class ContentMatch {
        /** 正好是双份循环文本。 */
        LOOP,
        /** 还是同一段文字的单份 / 被截断版本，需要补回双份。 */
        SAME_CONTENT,
        /** 已经换成别的文字，应停止动画。 */
        OTHER,
    }

    /**
     * 限宽：默认取配置上限；按实际宽度自适应时，若父布局把控件压得比上限更窄，
     * 以实际宽度为限（[viewWidthPx] <= 0 表示布局还没完成，先用上限）。
     * 左侧保持原样（[adaptiveToViewWidth] = false）。
     */
    fun limitPx(maxLimitPx: Int, viewWidthPx: Int, adaptiveToViewWidth: Boolean): Int {
        val max = maxLimitPx.coerceAtLeast(1)
        if (!adaptiveToViewWidth || viewWidthPx <= 0) return max
        return minOf(max, viewWidthPx)
    }

    /**
     * 判定是否滚动、限宽多少、周期多长。
     *
     * @param singlePx 单份文本的测量宽度
     * @param cyclePx 双份文本（含间隔）的滚动周期像素
     * @param maxLimitPx 该侧配置的限宽（px）
     * @param viewWidthPx 控件实际宽度（px），0 表示还没量到
     * @param adaptiveToViewWidth 是否按实际宽度压缩限宽（右侧 true，左侧 false）
     * @param pxPerSecond 滚动速度（px/s）
     */
    fun plan(
        singlePx: Float,
        cyclePx: Int,
        maxLimitPx: Int,
        viewWidthPx: Int = 0,
        adaptiveToViewWidth: Boolean = true,
        pxPerSecond: Float,
    ): Plan {
        val limit = limitPx(maxLimitPx, viewWidthPx, adaptiveToViewWidth)
        val cycle = cyclePx.coerceAtLeast(1)
        return Plan(
            limitPx = limit,
            scroll = singlePx > limit + FIT_SLACK_PX,
            cyclePx = cycle,
            cycleMs = cycleMs(cycle, pxPerSecond),
        )
    }

    /** 循环周期：按周期像素 / 速度换算，夹在 [MIN_CYCLE_MS]..[MAX_CYCLE_MS]。 */
    fun cycleMs(cyclePx: Int, pxPerSecond: Float): Long {
        if (pxPerSecond <= 0f) return MAX_CYCLE_MS
        val ms = ((cyclePx.coerceAtLeast(1) / pxPerSecond) * 1_000f).toLong()
        return ms.coerceIn(MIN_CYCLE_MS, MAX_CYCLE_MS)
    }

    /** 双份循环文本。 */
    fun loopText(fullText: String, gap: String = GAP): String = "$fullText$gap$fullText"

    /**
     * 判断控件当前文字是否仍属于同一段内容。
     * 系统 `TimerTextEffectView.createSafeText()` 会把文字按父布局宽度截断并补省略号，
     * 所以单份、截断的单份、截断的双份都算「同一段」，只有真正换成别的文字才算 [ContentMatch.OTHER]。
     */
    fun matchContent(current: CharSequence?, fullText: String, gap: String = GAP): ContentMatch {
        if (current == null || fullText.isEmpty()) return ContentMatch.OTHER
        val raw = current.toString()
        val loop = loopText(fullText, gap)
        if (raw == loop) return ContentMatch.LOOP
        val trimmed = raw.trim()
        val clean = trimmed.trimEnd('…', '.')
        if (clean.isEmpty()) return ContentMatch.OTHER
        // 单份完整文本，或被截断的单份（前缀 + 省略号）
        if (trimmed == fullText) return ContentMatch.SAME_CONTENT
        if (clean.length >= 2 && fullText.startsWith(clean)) return ContentMatch.SAME_CONTENT
        // 双份文本被 createSafeText 截断：当前文字仍是循环文本的前缀
        if (clean.length >= 2 && loop.startsWith(clean)) return ContentMatch.SAME_CONTENT
        return ContentMatch.OTHER
    }
}
