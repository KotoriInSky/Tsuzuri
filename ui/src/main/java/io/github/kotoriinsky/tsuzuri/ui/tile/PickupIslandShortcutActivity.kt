package io.github.kotoriinsky.tsuzuri.ui.tile

import android.app.Activity
import android.os.Bundle

/**
 * 「取码上岛」应用快捷方式的跳板：长按桌面图标、放进扇形小窗、指纹快捷都走这里。
 *
 * 自己不显示任何东西（`Theme.NoDisplay`），发完请求立刻结束；SystemUI 只等这个空界面退场就截屏。
 */
class PickupIslandShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 带 code 时是调试上岛（不识别，直接按给定的码挂到给定 Task 上），用来测岛的交互：
        // su -c am start -n io.github.kotoriinsky.tsuzuri/io.github.kotoriinsky.tsuzuri.ui.tile.PickupIslandShortcutActivity         //   --es code 1234 --ei task <taskId> [--es status ready|preparing|done] [--es kind meal|parcel|order]
        PickupIslandRequest.send(this, instant = true, debug = intent)
        finish()
    }
}
