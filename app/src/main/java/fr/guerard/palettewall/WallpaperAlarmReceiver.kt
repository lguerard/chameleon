package fr.guerard.palettewall

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class WallpaperAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_DISMISS_PENDING) {
            Log.i(TAG, "Pending palette dismissed from notification")
            val service = PaletteService.instance
            if (service != null) {
                service.onNotificationDismissed()
            } else {
                Prefs.setPalettePending(context, false)
                ChameleonTileService.requestUpdate(context)
            }
            return
        }
        Log.i(TAG, "Scheduled screen-off alarm fired")
        PaletteService.instance?.onScheduledAlarm()
    }

    companion object {
        const val ACTION_DISMISS_PENDING = "fr.guerard.palettewall.ACTION_DISMISS_PENDING"
    }
}
