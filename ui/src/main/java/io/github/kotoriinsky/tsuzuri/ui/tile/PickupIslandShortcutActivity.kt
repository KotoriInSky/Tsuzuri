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
        PickupIslandRequest.send(this, instant = true)
        finish()
    }
}
