package dev.meniscus.app

import android.app.PendingIntent
import android.content.Intent
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class MeniscusTileService : TileService() {

    override fun onStartListening() = refresh()

    override fun onClick() {
        if (MeniscusService.instance == null) {
            // Accessibility service isn't running: send the user to enable it.
            val pi = PendingIntent.getActivity(
                this, 0, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
            return
        }
        val cur = Prefs.mode(this)
        Prefs.setMode(this, if (cur == Prefs.RENDER_OFF) Prefs.lastActiveMode(this) else Prefs.RENDER_OFF)
        refresh()
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val m = Prefs.mode(this)
        tile.label = "Meniscus"
        tile.subtitle = when {
            MeniscusService.instance == null -> "Service off"
            m == Prefs.RENDER_2D -> "2D"
            m == Prefs.RENDER_OFF -> "Off"
            else -> "3D"
        }
        tile.state = if (m != Prefs.RENDER_OFF && MeniscusService.instance != null) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.updateTile()
    }
}
