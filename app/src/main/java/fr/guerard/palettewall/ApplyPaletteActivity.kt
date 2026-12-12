package fr.guerard.palettewall

import android.app.Activity
import android.app.NotificationManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast

/**
 * Transparent trampoline launched by the pending-palette notification and the
 * Quick Settings tile to trigger [PaletteService] safely on Android 12-17.
 */
class ApplyPaletteActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        getSystemService(NotificationManager::class.java).cancel(PaletteService.NOTIF_ID)

        val service = PaletteService.instance
        if (service == null) {
            Toast.makeText(this, "Turn on the accessibility service first", Toast.LENGTH_SHORT).show()
        } else {
            when (intent?.getStringExtra(EXTRA_ACTION)) {
                ACTION_NEXT_WALLPAPER -> service.runNow(fromHome = true)
                else -> service.refreshPalette(fromHome = true)
            }
        }

        finish()
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        const val EXTRA_ACTION = "action"
        const val ACTION_APPLY_PALETTE = "apply_palette"
        const val ACTION_NEXT_WALLPAPER = "next_wallpaper"
    }
}
