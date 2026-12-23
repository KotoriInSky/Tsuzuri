package io.github.kotoriinsky.tsuzuri.core.gesture

/**
 * 底角扇形与桌面「上滑回桌面 / 最近任务」之间的裁决：**一次触摸只出一个结果**。纯计算。
 *
 * ## 为什么抢了指针还会回桌面
 *
 * 桌面自己监听同一路触摸。底部手势条里快速一划，它在**第一个 MOVE** 就启动最近任务动画，
 * 我们抢指针带来的 CANCEL 排在那个 MOVE 后面，桌面收到后按「回桌面」把动画播完 ——
 * 于是扇子出来了，人也回了桌面。接管得再早也没用：MOVE 已经在它的队列里。
 *
 * 但桌面启动动画要跨进程请求 SystemUI，请求与扇形判定在同一个线程上排队，
 * 所以在那里拦得住：
 *
 * | 谁先到 | 结果 |
 * | --- | --- |
 * | 扇形先认领 | [blocksRecents]：拒绝桌面的请求 |
 * | 桌面先启动 | [systemWon]：这次不出扇 |
 */
object FanHomeArbiter {

    /**
     * 认领之后还拦多久（ms）。
     *
     * 快划可能在桌面的请求送到之前就抬手，只看「手势还在进行」会漏掉它。
     * 不会误伤下一次手势：新的 DOWN 会把认领时刻清零。
     */
    const val GRACE_MS = 500L

    /**
     * 要不要拒绝桌面启动最近任务动画。
     *
     * @param ownsGesture 扇形正拥有当前这次触摸
     * @param takenAtMs 最近一次认领的时刻；0 = 本次按下之后还没认领过
     */
    fun blocksRecents(ownsGesture: Boolean, takenAtMs: Long, nowMs: Long): Boolean =
        ownsGesture || (takenAtMs != 0L && nowMs - takenAtMs in 0 until GRACE_MS)

    /** 桌面是不是已经在这次触摸里启动了动画（发起后撤不回来，所以让给它）。 */
    fun systemWon(homeStartedAtMs: Long, downAtMs: Long): Boolean =
        downAtMs != 0L && homeStartedAtMs >= downAtMs
}
