package io.github.kotoriinsky.tsuzuri.core.gesture

/**
 * 底角扇形「起手之后、接管之前」的方向判定。纯计算、零分配，跑在输入分发线程上。
 *
 * ## 认领要早，否决要晚
 *
 * 认领早：系统的回桌面手势走不了多远就会发起，晚一步就是「想划扇形却回了桌面」，
 * 所以总位移过 2dp、朝内过 1dp、方向在锥内就立刻认领。
 *
 * 否决晚：2dp 在本机只有 6px，拇指按下时指腹滚动就能凑出这么点位移，方向是噪声。
 * 原来同一帧里方向不在锥内就直接放弃整条手势，后面划得再标准也不会再判，
 * 表现是「同样的划法时灵时不灵」。所以「太平 / 朝下」要走到 [judge] 的 `settlePx2` 才算数。
 *
 * **太陡不放宽**：朝内已经过了噪声地板、仰角却还超过上界，说明手指就是在往上走（回桌面）。
 * 那一侧推迟否决等于给回桌面手势更多机会蹭进锥里被我们吃掉。
 */
object FanArmPolicy {

    enum class Verdict {
        /** 还看不出来，不消费，等下一帧。 */
        WAIT,

        /** 是扇形，认领。 */
        TAKE,

        /** 不是扇形，整条手势归系统。 */
        REJECT,
    }

    /** tan(90° − 83°)：仰角上界 83°，再陡就是「笔直上滑回桌面」。 */
    const val MIN_INWARD_TO_UPWARD = 0.123f

    /** tan(20°)：仰角下界 20°，再平就是底部横滑。 */
    const val MIN_UPWARD_TO_INWARD = 0.364f

    /** 方向锥。[inward] 朝屏内为正，[upward] 朝上为正。 */
    fun directionOk(inward: Float, upward: Float): Boolean =
        inward > 0f && upward > 0f &&
            inward >= MIN_INWARD_TO_UPWARD * upward &&
            upward >= MIN_UPWARD_TO_INWARD * inward

    /**
     * @param slopPx2 总位移噪声门槛的平方
     * @param minInwardPx 朝内分量的噪声地板
     * @param settlePx2 走到这么远，「太平 / 朝下」才算定论（平方）
     * @param strictPx2 朝内一直没过地板时，走到这么远就放弃（平方）
     */
    fun judge(
        inward: Float,
        upward: Float,
        slopPx2: Float,
        minInwardPx: Float,
        settlePx2: Float,
        strictPx2: Float,
    ): Verdict {
        val d2 = inward * inward + upward * upward
        if (d2 < slopPx2) return Verdict.WAIT
        val ok = directionOk(inward, upward)
        if (inward < minInwardPx) {
            return if (d2 >= strictPx2 && !ok) Verdict.REJECT else Verdict.WAIT
        }
        if (ok) return Verdict.TAKE
        val tooSteep = upward > 0f && inward < MIN_INWARD_TO_UPWARD * upward
        return if (tooSteep || d2 >= settlePx2) Verdict.REJECT else Verdict.WAIT
    }
}
