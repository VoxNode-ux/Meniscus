package dev.meniscus.app

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class MeniscusTileService : TileService() {

    override fun onStartListening() = refresh()

    override fun onClick() {
        if (MeniscusService.instance == null) {
            // Accessibility service isn't running: send the user to enable it.
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= 34) {
                // Android 14+ requires the PendingIntent overload.
                startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)   // Android 11-13 (minSdk 30): the Intent overload is the only one
            }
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
