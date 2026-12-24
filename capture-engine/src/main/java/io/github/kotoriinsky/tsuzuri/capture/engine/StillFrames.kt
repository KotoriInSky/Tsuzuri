package io.github.kotoriinsky.tsuzuri.capture.engine

/**
 * 拆成一帧帧独立静态图的动图。
 * 系统的动图解码只能按时间播放、不能指定帧，APNG 更是只认第一帧；拆开后逐帧用普通位图解码就行。
 */
class StillFrames internal constructor(val width: Int, val height: Int, val frames: List<Frame>) {

    /** 一帧放完之后画布怎么处理：留着、把这块清成透明、恢复成画这帧之前的样子。 */
    enum class After { KEEP, CLEAR, RESTORE }

    /** [blend] = 叠在已有画面上，否则直接替换这一块。 */
    class Frame internal constructor(
        val x: Int, val y: Int, val width: Int, val height: Int, val delayMs: Int, val blend: Boolean, val after: After, val file: ByteArray,
    )
}
