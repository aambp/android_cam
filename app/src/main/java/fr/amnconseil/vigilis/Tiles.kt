package fr.amnconseil.vigilis

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

abstract class BaseTile : TileService() {
    abstract val active: Boolean
    abstract val action: String
    open fun onActiveClick() {}

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply { state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE; updateTile() }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        if (active) { onActiveClick(); qsTile?.apply { state = Tile.STATE_INACTIVE; updateTile() }; return }
        val i = Intent(this, MainActivity::class.java).setAction(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34)
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        else @Suppress("DEPRECATION") startActivityAndCollapse(i)
    }
}

class CamTile : BaseTile() {
    override val active get() = AppState.cam.value.recording
    override val action = "fr.amnconseil.vigilis.CAM"
    override fun onActiveClick() = RecordingService.stop(this)
}

class BubbleTile : BaseTile() {
    override val active get() = AppState.overlay.value.active
    override val action = "fr.amnconseil.vigilis.BUBBLE"
    override fun onActiveClick() { startService(Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_STOP)) }
    override fun onClick() {
        if (!active && android.provider.Settings.canDrawOverlays(this)) { startBubble(this); qsTile?.apply { state = Tile.STATE_ACTIVE; updateTile() } }
        else super.onClick()
    }
}

object Tiles {
    fun enable(c: Context, on: Boolean) {
        val st = if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        listOf(CamTile::class.java, BubbleTile::class.java).forEach {
            c.packageManager.setComponentEnabledSetting(ComponentName(c, it), st, PackageManager.DONT_KILL_APP)
        }
    }
}
