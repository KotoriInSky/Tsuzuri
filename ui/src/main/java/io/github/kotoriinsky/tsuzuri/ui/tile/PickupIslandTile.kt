package io.github.kotoriinsky.tsuzuri.ui.tile

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * 下拉快捷开关「取码上岛」：点一下识别当前屏幕上的取餐码 / 取件码并上岛。
 *
 * 请求经 [PickupIslandRequest] 发给 SystemUI，由它收起控制中心再截屏 —— 在这里直接截，截到的是控制中心自己。
 * 特性关着时 SystemUI 侧没有接收器，点了什么都不发生。锁屏时先解锁。
 */
class PickupIslandTile : TileService() {

    override fun onStartListening() {
        val tile = qsTile ?: return
        tile.state = Tile.STATE_INACTIVE
        tile.updateTile()
    }

    override fun onClick() {
        if (isLocked) unlockAndRun { PickupIslandRequest.send(this) } else PickupIslandRequest.send(this)
    }
}
