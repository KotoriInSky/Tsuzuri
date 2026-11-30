package io.github.kotoriinsky.tsuzuri.ui.tile

import android.app.BroadcastOptions
import android.content.Context
import android.content.Intent
import io.github.kotoriinsky.tsuzuri.core.PickupIsland

/**
 * 磁贴和快捷方式共用的「取码上岛」触发：只发一条带身份的广播给 SystemUI（它只受理本模块 uid），
 * 由它记下前台 Task、叫醒传送门截屏识别。
 */
internal object PickupIslandRequest {
    private const val SYSTEM_UI = "com.android.systemui"

    fun send(context: Context, instant: Boolean = false, debug: Intent? = null) {
        val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
        val intent = Intent(PickupIsland.ACTION_TRIGGER)
            .setPackage(SYSTEM_UI)
            .putExtra(PickupIsland.EXTRA_INSTANT, instant)
        // 调试上岛：跳板 Activity 不导出，只有 root / 系统能带这些参数拉起它（见 PickupIslandShortcutActivity）
        debug?.getStringExtra(PickupIsland.EXTRA_CODE)?.takeIf { it.isNotBlank() }?.let { code ->
            intent.putExtra(PickupIsland.EXTRA_CODE, code)
                .putExtra(PickupIsland.EXTRA_TASK, debug.getIntExtra(PickupIsland.EXTRA_TASK, -1))
                .putExtra(PickupIsland.EXTRA_KIND, debug.getStringExtra(PickupIsland.EXTRA_KIND))
                .putExtra(PickupIsland.EXTRA_STATUS, debug.getStringExtra(PickupIsland.EXTRA_STATUS))
        }
        context.sendBroadcast(intent, null, options)
    }
}
