package fr.guerard.palettewall

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast

class ChameleonTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
    }

    private fun updateTileState() {
        val tile = qsTile ?: return
        val connected = PaletteService.instance != null
        val pending = Prefs.palettePending(this)
        tile.label = getString(R.string.app_name)
        tile.state = when {
            !connected -> Tile.STATE_UNAVAILABLE
            pending -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        tile.subtitle = when {
            !connected -> "Service off"
            pending -> "Apply colours"
            else -> {
                val last = Prefs.lastChange(this)
                val leftMin = (last + Prefs.intervalMinutes(this) * 60_000L - System.currentTimeMillis()) / 60_000
                if (last > 0L && leftMin > 0L) "Next in ${leftMin}m" else "Next wallpaper"
            }
        }
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (PaletteService.instance == null) {
            Toast.makeText(this, "Turn on the accessibility service first", Toast.LENGTH_SHORT).show()
            return
        }
        val action = if (Prefs.palettePending(this)) {
            ApplyPaletteActivity.ACTION_APPLY_PALETTE
        } else {
            ApplyPaletteActivity.ACTION_NEXT_WALLPAPER
        }
        val intent = Intent(this, ApplyPaletteActivity::class.java)
            .putExtra(ApplyPaletteActivity.EXTRA_ACTION, action)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        unlockAndRun {
            if (Build.VERSION.SDK_INT >= 34) {
                val pi = PendingIntent.getActivity(
                    this,
                    10,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }
    }

    companion object {
        fun requestUpdate(c: Context) {
            runCatching {
                requestListeningState(c, ComponentName(c, ChameleonTileService::class.java))
            }
        }
    }
}
