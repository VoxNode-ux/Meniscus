package dev.meniscus.app

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast

class MeniscusTileService : TileService() {

    override fun onStartListening() = refresh()

    override fun onClick() {
        if (MeniscusService.instance == null) {
            // Accessibility service isn't running: send the user to enable it.
            if (Build.VERSION.SDK_INT >= 34) {
                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
            } else {
                // Android 11-13 only offer the Intent overload, which Android 14+ rejects and lint flags as deprecated,
                // so on these versions we point the user to the setting instead of launching it.
                Toast.makeText(this, "Turn on Meniscus in Settings > Accessibility", Toast.LENGTH_LONG).show()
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
