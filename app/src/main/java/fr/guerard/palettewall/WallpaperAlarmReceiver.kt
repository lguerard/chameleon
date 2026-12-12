package fr.guerard.palettewall

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class WallpaperAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.i(TAG, "Scheduled screen-off alarm fired")
        PaletteService.instance?.onScheduledAlarm()
    }
}
