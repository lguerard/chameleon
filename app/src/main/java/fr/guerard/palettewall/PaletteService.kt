package fr.guerard.palettewall

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.Bitmap
import android.hardware.HardwareBuffer
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Rotates the wallpaper while the screen is off (both on screen-off and on an
 * [AlarmManager] schedule during long idle periods), waits for Android's
 * [WallpaperColors] to update, and refreshes One UI's full colour palette via
 * a discreet non-blocking home pill / silent notification / Quick Settings tile
 * (or optionally when the home desktop sits untouched for 5 s) behind a frozen
 * screenshot cover:
 *
 *  Wallpaper and style -> Colour palette ->
 *  (if on: switch OFF + Apply) -> switch ON, icons option, Colour N + Apply -> exit.
 *
 * Buttons are matched by resource IDs (from a uiautomator dump on One UI 9) and
 * driven by a linear 50 ms poller instead of fixed delays or event races.
 */
class PaletteService : AccessibilityService() {

    private enum class Outcome { SUCCESS, FAILED, CANCELLED_BY_USER, SCREEN_OFF }

    private val main = Handler(Looper.getMainLooper())
    private var running = false
    private var runId = 0
    private var launchedFromHome = false
    private var runStartMs = 0L
    private var lastNote = ""
    private var turnedOffInRun = false
    private var retriedOnInRun = false

    private var activeTask: Runnable? = null
    private var leaveRunnable: Runnable? = null
    private var overlay: View? = null
    private var homePill: View? = null
    private var cachedPreview: Bitmap? = null
    /** Backs the screenshot shown by the cover; released once the cover is gone. */
    private var screenshotBuffer: HardwareBuffer? = null
    private val hideRunnable = Runnable { hideOverlay() }

    /** A wallpaper is being decoded, set, and awaited for WallpaperColors. */
    private var preparing = false

    /** Unlock / home-screen trigger state for the current unlocked session. */
    private var attemptedThisUnlock = false
    private var userTouchedHome = false
    private var pillShownThisUnlock = false
    private var lastLauncherClass: String? = null
    /** When the pill started waiting for the home desktop (0: not waiting). */
    private var pillWaitStartMs = 0L
    private var lastPillBlocker: String? = null

    /** The home screen app; watched to show the pill or detect an idle desktop. */
    private val launcher by lazy {
        packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.MATCH_DEFAULT_ONLY
        )?.activityInfo?.packageName
    }
    private val idleHome = Runnable { runIfHomeIdle() }
    private val pillShowRunnable = Runnable { maybeShowHomePill() }
    private val pillAutoHideRunnable = Runnable { hideHomePill() }
    private val pillWatchRunnable = object : Runnable {
        override fun run() {
            if (homePill == null) return
            if (!isHomeDesktopReady() || running || preparing || !Prefs.palettePending(this@PaletteService)) {
                hideHomePill()
            } else {
                main.postDelayed(this, PILL_WATCH_MS)
            }
        }
    }

    /**
     * Separate ground-truth signals that One UI applied a palette change:
     * configuration changes (overlay activation) and theme settings writes.
     */
    private var configChanges = 0
    private var themeSettingWrites = 0
    private val themeObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            themeSettingWrites++
            if (running) Log.i(TAG, "Theme setting written: ${uri?.lastPathSegment}")
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            Log.i(
                TAG,
                "${i.action} (enabled=${Prefs.enabled(c)}, running=$running, preparing=$preparing, " +
                    "due=${Prefs.isDue(c)} [every ${Prefs.intervalMinutes(c)} min, " +
                    "last ${(System.currentTimeMillis() - Prefs.lastChange(c)) / 60_000} min ago], " +
                    "pending=${Prefs.palettePending(c)}, retries=${Prefs.paletteRetries(c)})"
            )
            when (i.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    main.removeCallbacks(idleHome)
                    main.removeCallbacks(pillShowRunnable)
                    hideHomePill()
                    if (running) {
                        Log.w(TAG, "Screen off during the flow: aborting")
                        finish(runId, Outcome.SCREEN_OFF)
                        return
                    }
                    if (!Prefs.enabled(c)) {
                        cancelWallpaperAlarm()
                        return
                    }
                    if (isPowerSave()) {
                        Log.i(TAG, "Skipped rotation: power save mode")
                        scheduleNextWallpaperAlarm()
                        return
                    }
                    if (Prefs.isDue(c) && !preparing) {
                        prepareWallpaper()
                    } else {
                        scheduleNextWallpaperAlarm()
                    }
                }

                Intent.ACTION_USER_PRESENT -> {
                    cancelWallpaperAlarm()
                    attemptedThisUnlock = false
                    userTouchedHome = false
                    pillShownThisUnlock = false
                    pillWaitStartMs = 0L
                    main.removeCallbacks(idleHome)
                    main.removeCallbacks(pillShowRunnable)
                    hideHomePill()
                    when (Prefs.triggerMode(c)) {
                        Prefs.TRIGGER_HOME_PILL -> {
                            if (pillAllowed()) main.postDelayed(pillShowRunnable, PILL_SHOW_DELAY_MS)
                        }
                        Prefs.TRIGGER_HOME_AUTO -> {
                            if (autoRunAllowed()) armIdleHome()
                        }
                    }
                }
            }
        }
    }

    private val timeout = Runnable {
        if (!running) return@Runnable
        val shown = windows.mapNotNull { it.root?.packageName }.joinToString()
        Log.w(
            TAG,
            "Palette flow timed out after ${SystemClock.elapsedRealtime() - runStartMs} ms " +
                "(last '$lastNote', windows: $shown)"
        )
        finish(runId, Outcome.FAILED)
    }

    override fun onServiceConnected() {
        instance = this
        Prefs.migrateIfNeeded(this)
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(NOTIF_CHANNEL, "Colour updates", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(screenReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(screenReceiver, filter)
        }
        // The XML only lists Wallpaper and style; add the home screen app, whose
        // package is only known at runtime, to detect the desktop for the pill / idle mode.
        launcher?.let { home ->
            serviceInfo = serviceInfo.apply { packageNames = arrayOf(DRESSROOM, home) }
        }
        listOf(
            Settings.Secure.getUriFor("theme_customization_overlay_packages"),
            Settings.System.getUriFor("wallpapertheme_state"),
            Settings.System.getUriFor("wallpapertheme_color"),
        ).forEach { uri ->
            runCatching { contentResolver.registerContentObserver(uri, false, themeObserver) }
                .onFailure { Log.w(TAG, "Cannot watch $uri", it) }
        }
        Log.i(TAG, "Service connected (home screen: $launcher, trigger=${Prefs.triggerMode(this)})")
        if (usesNotification() && Prefs.palettePending(this)) {
            showPendingNotification()
        }
        if (!isScreenOn() && Prefs.enabled(this)) {
            if (Prefs.isDue(this) && !isPowerSave()) prepareWallpaper() else scheduleNextWallpaperAlarm()
        }
        ChameleonTileService.requestUpdate(this)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        configChanges++
        if (running) Log.i(TAG, "Configuration changed (new theme)")
    }

    override fun onDestroy() {
        instance = null
        cancelWallpaperAlarm()
        cancelPendingNotification()
        running = false
        runId++
        main.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(screenReceiver) }
        runCatching { contentResolver.unregisterContentObserver(themeObserver) }
        hideHomePill()
        hideOverlay()
        cachedPreview = null
        ChameleonTileService.requestUpdate(this)
        super.onDestroy()
    }

    override fun onInterrupt() {}

    // --- context & notification helpers -------------------------------------

    private fun isScreenOn() = getSystemService(PowerManager::class.java).isInteractive
    private fun isLocked() = getSystemService(KeyguardManager::class.java).isKeyguardLocked
    private fun isPowerSave() = getSystemService(PowerManager::class.java).isPowerSaveMode

    private fun isInCall(): Boolean {
        val mode = getSystemService(AudioManager::class.java).mode
        return mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION ||
            mode == AudioManager.MODE_RINGTONE
    }

    private fun isBusyContext() = isPowerSave() || isInCall()

    private fun usesNotification(): Boolean =
        Prefs.triggerMode(this).let { it == Prefs.TRIGGER_NOTIFICATION || it == Prefs.TRIGGER_HOME_PILL }

    private fun showPendingNotification() {
        if (!usesNotification() || !Prefs.palettePending(this)) return
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "Colour notification not shown: notification permission missing")
            return
        }
        if (!getSystemService(NotificationManager::class.java).areNotificationsEnabled()) {
            Log.w(TAG, "Colour notification not shown: notifications are off for Chameleon")
            return
        }
        val intent = Intent(this, ApplyPaletteActivity::class.java)
            .putExtra(ApplyPaletteActivity.EXTRA_ACTION, ApplyPaletteActivity.ACTION_APPLY_PALETTE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(
            this,
            NOTIF_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val dismissPi = PendingIntent.getBroadcast(
            this,
            NOTIF_DISMISS_REQ,
            Intent(this, WallpaperAlarmReceiver::class.java)
                .setAction(WallpaperAlarmReceiver.ACTION_DISMISS_PENDING),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val skipAction = Notification.Action.Builder(null as Icon?, "Skip", dismissPi).build()
        val thumb = cachedPreview ?: Wallpapers.loadPreviewBitmap(this, 256)
        val notif = Notification.Builder(this, NOTIF_CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setLargeIcon(thumb)
            .setContentTitle("New wallpaper ready")
            .setContentText("Tap to match One UI colours")
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .setDeleteIntent(dismissPi)
            .addAction(skipAction)
            .build()
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notif) }
    }

    private fun cancelPendingNotification() {
        runCatching { getSystemService(NotificationManager::class.java).cancel(NOTIF_ID) }
    }

    fun onNotificationDismissed() {
        cancelPendingNotification()
        hideHomePill()
        Prefs.setPalettePending(this, false)
        ChameleonTileService.requestUpdate(this)
    }

    fun onSettingsChanged() {
        if (usesNotification() && Prefs.palettePending(this)) {
            showPendingNotification()
        } else {
            cancelPendingNotification()
        }
        if (Prefs.triggerMode(this) != Prefs.TRIGGER_HOME_PILL ||
            !Prefs.enabled(this) ||
            !Prefs.palettePending(this)
        ) {
            hideHomePill()
        }
        if (Prefs.triggerMode(this) != Prefs.TRIGGER_HOME_AUTO) {
            main.removeCallbacks(idleHome)
        }
        if (!isScreenOn()) {
            if (Prefs.enabled(this)) {
                scheduleNextWallpaperAlarm()
            } else {
                cancelWallpaperAlarm()
            }
        }
        ChameleonTileService.requestUpdate(this)
    }

    // --- scheduling & wallpaper rotation ------------------------------------

    private fun alarmIntent(): PendingIntent = PendingIntent.getBroadcast(
        this,
        0,
        Intent(this, WallpaperAlarmReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun scheduleNextWallpaperAlarm() {
        cancelWallpaperAlarm()
        if (!Prefs.enabled(this) || isScreenOn()) return
        val delayMs = (Prefs.lastChange(this) + Prefs.intervalMinutes(this) * 60_000L - System.currentTimeMillis())
            .coerceAtLeast(60_000L)
        val triggerAt = SystemClock.elapsedRealtime() + delayMs
        getSystemService(AlarmManager::class.java)
            .setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, alarmIntent())
        Log.i(TAG, "Next screen-off wallpaper alarm in ${delayMs / 60_000} min")
    }

    private fun cancelWallpaperAlarm() {
        getSystemService(AlarmManager::class.java).cancel(alarmIntent())
    }

    fun onScheduledAlarm() {
        if (!Prefs.enabled(this) || running || preparing || isScreenOn() || !Prefs.isDue(this) || isPowerSave()) {
            Log.i(
                TAG,
                "Alarm skipped (enabled=${Prefs.enabled(this)}, running=$running, " +
                    "preparing=$preparing, screenOn=${isScreenOn()}, due=${Prefs.isDue(this)}, powerSave=${isPowerSave()})"
            )
            if (!isScreenOn() && Prefs.enabled(this)) {
                scheduleNextWallpaperAlarm()
            }
            return
        }
        prepareWallpaper()
    }

    /**
     * Runs [action] to set a wallpaper and waits briefly for Android's [WallpaperColors]
     * callback so One UI's palette suggestions are up to date when Dressroom opens.
     */
    private fun setWallpaperAndWaitColors(action: () -> String? = { Wallpapers.setNextFavourite(this) }): String? {
        val wm = getSystemService(WallpaperManager::class.java)
        val latch = CountDownLatch(1)
        val listener = WallpaperManager.OnColorsChangedListener { colors, which ->
            if ((which and WallpaperManager.FLAG_SYSTEM) != 0 && colors != null) {
                latch.countDown()
            }
        }
        val registered = runCatching { wm.addOnColorsChangedListener(listener, main) }.isSuccess
        return try {
            val id = action() ?: return null
            if (registered) {
                val t0 = SystemClock.elapsedRealtime()
                val gotColors = latch.await(COLORS_WAIT_MAX_MS, TimeUnit.MILLISECONDS)
                Log.i(TAG, "WallpaperColors ready=$gotColors in ${SystemClock.elapsedRealtime() - t0} ms")
            }
            id
        } finally {
            if (registered) runCatching { wm.removeOnColorsChangedListener(listener) }
        }
    }

    private fun prepareWallpaper() {
        // Acquire synchronously before launching the thread so the CPU cannot sleep mid-handoff.
        val lock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Chameleon:wallpaper")
        lock.acquire(60_000)
        preparing = true
        Thread {
            var set = false
            var bmp: Bitmap? = null
            try {
                set = setWallpaperAndWaitColors() != null
                if (set) {
                    Prefs.setPalettePending(this, true)
                    bmp = Wallpapers.loadPreviewBitmap(this, 1080)
                }
            } finally {
                if (lock.isHeld) lock.release()
                main.post {
                    preparing = false
                    if (set) {
                        if (bmp != null) cachedPreview = bmp
                        ChameleonTileService.requestUpdate(this)
                        if (usesNotification()) {
                            showPendingNotification()
                        }
                        if (!isScreenOn()) {
                            scheduleNextWallpaperAlarm()
                        }
                    }
                }
            }
        }.start()
    }

    /** Changes the wallpaper now and immediately refreshes the palette. */
    fun runNow(fromHome: Boolean = false) =
        runWallpaperAction(fromHome, "No favourite could be set") { Wallpapers.setNextFavourite(this) }

    /** Restores the previous wallpaper from history and refreshes the palette. */
    fun runPrevious(fromHome: Boolean = false) =
        runWallpaperAction(fromHome, "No previous wallpaper") { Wallpapers.setPreviousWallpaper(this) }

    /** Excludes the current photo locally, picks the next one, and refreshes the palette. */
    fun runExcludeAndNext(fromHome: Boolean = false) =
        runWallpaperAction(fromHome, "No other photo available") { Wallpapers.excludeCurrentAndNext(this) }

    private fun runWallpaperAction(fromHome: Boolean, emptyToast: String, action: () -> String?) {
        if (running || preparing) return
        val lock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Chameleon:wallpaper")
        lock.acquire(60_000)
        preparing = true
        Thread {
            var id: String? = null
            var bmp: Bitmap? = null
            try {
                id = setWallpaperAndWaitColors(action)
                if (id != null) bmp = Wallpapers.loadPreviewBitmap(this, 1080)
            } finally {
                if (lock.isHeld) lock.release()
                main.post {
                    preparing = false
                    if (id == null) {
                        Toast.makeText(this, emptyToast, Toast.LENGTH_LONG).show()
                    } else {
                        if (bmp != null) cachedPreview = bmp
                        Prefs.setPalettePending(this, true)
                        ChameleonTileService.requestUpdate(this)
                        refreshPalette(fromHome = fromHome)
                    }
                }
            }
        }.start()
    }

    // --- home pill & hardened idle desktop triggers -------------------------

    private fun pillAllowed() =
        !running && !preparing && Prefs.enabled(this) && Prefs.palettePending(this) &&
            Prefs.triggerMode(this) == Prefs.TRIGGER_HOME_PILL &&
            !isBusyContext()

    private fun autoRunAllowed() =
        !running && !preparing && Prefs.enabled(this) && Prefs.palettePending(this) &&
            Prefs.paletteRetries(this) < MAX_AUTO_RETRIES &&
            Prefs.triggerMode(this) == Prefs.TRIGGER_HOME_AUTO &&
            !isBusyContext()

    private fun isHomeDesktopReady() = homeDesktopBlocker() == null

    /** Why the unlocked home desktop isn't what's showing right now, or null if it is. */
    private fun homeDesktopBlocker(): String? {
        if (!isScreenOn()) return "screen off"
        if (isLocked()) return "locked"
        val home = launcher ?: return "no home app"
        val active = rootInActiveWindow ?: return "no active window"
        val front = active.packageName?.toString()
        if (front != home) return "in front: $front"
        if (active.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.isEditable == true) return "text field focused"
        val cls = lastLauncherClass
        if (cls != null && NON_DESKTOP_CLASSES.any { cls.contains(it, ignoreCase = true) }) {
            return "launcher screen $cls"
        }
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val rect = Rect()
        var appWindows = 0
        for (w in windows) {
            when (w.type) {
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> return "keyboard"
                AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> return "split screen"

                AccessibilityWindowInfo.TYPE_APPLICATION -> {
                    if (w.root?.packageName?.toString() != packageName) appWindows++
                }

                AccessibilityWindowInfo.TYPE_SYSTEM -> {
                    val sysPkg = w.root?.packageName
                    if (w.isFocused || w.isActive) return "system window active ($sysPkg)"
                    w.getBoundsInScreen(rect)
                    if (rect.height() > screenH / 3 && rect.width() > screenW / 3) {
                        return "large system window ($sysPkg ${rect.width()}x${rect.height()})"
                    }
                }
            }
        }
        if (appWindows > 1) return "$appWindows app windows"
        return null
    }

    private fun maybeShowHomePill() {
        if (homePill != null || pillShownThisUnlock || !pillAllowed()) return
        // Right after unlocking the lock screen may still be fading or a panel
        // closing: keep checking for a few seconds instead of giving up at once.
        val blocker = homeDesktopBlocker()
        if (blocker != null) {
            val now = SystemClock.elapsedRealtime()
            if (pillWaitStartMs == 0L) pillWaitStartMs = now
            if (blocker != lastPillBlocker) {
                lastPillBlocker = blocker
                Log.i(TAG, "Pill waiting: $blocker")
            }
            if (now - pillWaitStartMs < PILL_READY_MAX_MS) {
                main.postDelayed(pillShowRunnable, PILL_RETRY_MS)
            } else {
                Log.i(TAG, "Pill not shown: $blocker")
                pillWaitStartMs = 0L
                lastPillBlocker = null
            }
            return
        }
        pillWaitStartMs = 0L
        lastPillBlocker = null
        pillShownThisUnlock = true
        Log.i(TAG, "Showing the Match colours pill")
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(10), px(8), px(8), px(8))
            elevation = 6f * dp
            background = GradientDrawable().apply {
                setColor(0xE61C2222.toInt())
                cornerRadius = 28f * dp
                setStroke(px(1).coerceAtLeast(1), 0x33FFFFFF)
            }
            alpha = 0f
        }

        val applyClick = View.OnClickListener {
            hideHomePill()
            refreshPalette(fromHome = true)
        }

        val thumb = cachedPreview ?: Wallpapers.loadPreviewBitmap(this, 256)
        if (thumb != null) {
            pill.addView(ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageBitmap(thumb)
                background = GradientDrawable().apply { cornerRadius = 14f * dp }
                clipToOutline = true
                setOnClickListener(applyClick)
                layoutParams = LinearLayout.LayoutParams(px(28), px(28)).apply { marginEnd = px(10) }
            })
        }

        pill.addView(TextView(this).apply {
            text = "Match colours"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, px(2), px(6), px(2))
            setOnClickListener(applyClick)
        })

        pill.addView(TextView(this).apply {
            text = "✕"
            textSize = 14f
            setTextColor(0xFFB0B8B5.toInt())
            setPadding(px(10), px(4), px(10), px(4))
            setOnClickListener { onNotificationDismissed() }
        })

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = px(96)
        }

        runCatching {
            getSystemService(WindowManager::class.java).addView(pill, lp)
            homePill = pill
            pill.animate().alpha(1f).setDuration(180L).start()
            main.postDelayed(pillAutoHideRunnable, PILL_AUTO_HIDE_MS)
            main.postDelayed(pillWatchRunnable, PILL_WATCH_MS)
        }.onFailure { Log.w(TAG, "Home pill not shown", it) }
    }

    private fun hideHomePill() {
        main.removeCallbacks(pillShowRunnable)
        main.removeCallbacks(pillAutoHideRunnable)
        main.removeCallbacks(pillWatchRunnable)
        homePill?.let { v ->
            v.animate().cancel()
            runCatching { getSystemService(WindowManager::class.java).removeView(v) }
        }
        homePill = null
    }

    private fun armIdleHome() {
        main.removeCallbacks(idleHome)
        if (Prefs.triggerMode(this) == Prefs.TRIGGER_HOME_AUTO &&
            autoRunAllowed() && !attemptedThisUnlock && !userTouchedHome
        ) {
            main.postDelayed(idleHome, HOME_IDLE_MS)
        }
    }

    private fun runIfHomeIdle() {
        if (Prefs.triggerMode(this) != Prefs.TRIGGER_HOME_AUTO) return
        if (!autoRunAllowed() || attemptedThisUnlock || userTouchedHome || !isHomeDesktopReady()) return
        attemptedThisUnlock = true
        Log.i(TAG, "Home desktop idle: updating the colours")
        refreshPalette(fromHome = true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        val pkg = e.packageName?.toString() ?: return
        if (running) {
            if (pkg == DRESSROOM && e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                val cls = e.className?.toString()
                Log.i(TAG, "Dressroom screen: $cls")
                if (cls != null && cls.startsWith("$DRESSROOM.") && cls != MAIN_ACTIVITY &&
                    root()?.let { switchBar(it) != null && paletteToggle(it) != null } == true
                ) {
                    val exported = runCatching {
                        packageManager.getActivityInfo(ComponentName(DRESSROOM, cls), 0).exported
                    }.getOrDefault(false)
                    if (exported && Prefs.paletteActivityClass(this) != cls) {
                        Prefs.setPaletteActivityClass(this, cls)
                        Log.i(TAG, "Learned direct palette activity: $cls")
                    }
                }
            }
            return
        }
        if (pkg != launcher) {
            if (homePill != null) hideHomePill()
            return
        }
        val mode = Prefs.triggerMode(this)
        if (mode == Prefs.TRIGGER_NOTIFICATION) return

        // Deliberately ignore TYPE_WINDOW_CONTENT_CHANGED so clocks/widgets/badges
        // never reset idle timing or trigger spurious checks.
        when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                lastLauncherClass = e.className?.toString()
                if (mode == Prefs.TRIGGER_HOME_PILL) {
                    if (!pillShownThisUnlock && pillAllowed()) {
                        pillWaitStartMs = 0L
                        main.removeCallbacks(pillShowRunnable)
                        main.postDelayed(pillShowRunnable, PILL_SHOW_DELAY_MS)
                    }
                } else if (mode == Prefs.TRIGGER_HOME_AUTO && !attemptedThisUnlock && !userTouchedHome) {
                    armIdleHome()
                }
            }

            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                userTouchedHome = true
                main.removeCallbacks(idleHome)
                main.removeCallbacks(pillShowRunnable)
                hideHomePill()
            }
        }
    }

    // --- palette flow -------------------------------------------------------

    /** Refreshes the palette for the current wallpaper. */
    fun refreshPalette(fromHome: Boolean = false) {
        if (running || preparing) return
        running = true
        val id = ++runId
        launchedFromHome = fromHome
        runStartMs = SystemClock.elapsedRealtime()
        lastNote = ""
        turnedOffInRun = false
        retriedOnInRun = false

        cancelPendingNotification()
        hideHomePill()
        main.removeCallbacks(timeout)
        main.removeCallbacks(idleHome)
        main.removeCallbacks(hideRunnable)
        leaveRunnable?.let { main.removeCallbacks(it) }
        leaveRunnable = null
        cancelActiveTask()

        main.postDelayed(timeout, FLOW_TIMEOUT_MS)
        if (Prefs.hideFlash(this)) coverThenOpen(id) else openPalette(id)
    }

    /**
     * Freezes what is on screen (normally the home screen) under a screenshot of
     * itself, so Wallpaper and style opening and the taps underneath can't be seen.
     * Falls back to the new wallpaper if no screenshot comes.
     */
    private fun coverThenOpen(id: Int) {
        var done = false
        fun go(shot: Bitmap?) {
            if (done) return
            done = true
            if (!running || runId != id) return
            showOverlay(shot)
            openPalette(id)
        }
        main.postDelayed({ go(null) }, SCREENSHOT_MAX_MS)
        runCatching {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    val buffer = result.hardwareBuffer
                    if (done) { buffer.close(); return }
                    val bmp = runCatching { Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) }.getOrNull()
                    if (bmp == null) buffer.close() else screenshotBuffer = buffer
                    go(bmp)
                }

                override fun onFailure(errorCode: Int) {
                    Log.i(TAG, "Screenshot failed ($errorCode): covering with the wallpaper")
                    go(null)
                }
            })
        }.onFailure { go(null) }
    }

    private fun openPalette(id: Int) {
        val direct = Prefs.paletteActivityClass(this)
        if (direct != null) {
            val directLaunch = Intent().setClassName(DRESSROOM, direct).addFlags(DRESSROOM_FLAGS)
            if (runCatching { startActivity(directLaunch) }.isSuccess) {
                note("Opening Colour palette directly")
                pollUntil(id, 1_200L, check = {
                    val r = root() ?: return@pollUntil false
                    switchBar(r) != null && paletteToggle(r) != null
                }) { ready ->
                    if (ready) {
                        stepTurnOff(id)
                    } else {
                        Log.i(TAG, "Direct palette activity unavailable; falling back to main screen")
                        Prefs.setPaletteActivityClass(this, null)
                        launchMainAndContinue(id)
                    }
                }
                return
            } else {
                Log.i(TAG, "Direct palette activity unavailable; falling back to main screen")
                Prefs.setPaletteActivityClass(this, null)
            }
        }
        launchMainAndContinue(id)
    }

    private fun launchMainAndContinue(id: Int) {
        // The "Wallpaper and style" screen Settings opens (it has no launcher entry).
        val launch = Intent().setClassName(DRESSROOM, MAIN_ACTIVITY).addFlags(DRESSROOM_FLAGS)
        try {
            startActivity(launch)
        } catch (e: Exception) {
            Log.e(TAG, "Could not open Wallpaper and style", e)
            val manual = !launchedFromHome
            finish(id, Outcome.FAILED)
            // Automatic runs stay silent; the log has the details.
            if (manual) {
                Toast.makeText(this, "Cannot open Wallpaper and style (${e.javaClass.simpleName})", Toast.LENGTH_LONG).show()
            }
            return
        }
        stepOpenPaletteScreen(id) { stepTurnOff(id) }
    }

    private fun stepOpenPaletteScreen(id: Int, onReady: () -> Unit) {
        note("Waiting for Wallpaper and style")
        pollUntil(id, 4_000L, check = {
            val r = root() ?: return@pollUntil false
            (switchBar(r) != null && paletteToggle(r) != null) || byId(r, "color_icon") != null
        }) { found ->
            if (!found) {
                Log.w(TAG, "Wallpaper and style did not appear")
                finish(id, Outcome.FAILED)
                return@pollUntil
            }
            val r = root()
            if (r != null && switchBar(r) != null && paletteToggle(r) != null) {
                onReady()
                return@pollUntil
            }
            note("Main screen: opening colour palette")
            var lastClickMs = 0L
            pollUntil(id, 3_500L, check = check@{
                val cur = root() ?: return@check false
                if (switchBar(cur) != null && paletteToggle(cur) != null) return@check true
                val now = SystemClock.elapsedRealtime()
                if (now - lastClickMs >= 200L) {
                    byId(cur, "color_icon")?.let {
                        if (clickUp(it)) lastClickMs = now
                    }
                }
                false
            }) { opened ->
                if (!opened) {
                    Log.w(TAG, "Colour palette screen did not open")
                    finish(id, Outcome.FAILED)
                } else {
                    onReady()
                }
            }
        }
    }

    private fun stepTurnOff(id: Int) {
        val toggle = root()?.let { paletteToggle(it) }
        if (toggle == null) {
            note("Palette screen: on/off switch not found")
            finish(id, Outcome.FAILED)
            return
        }
        if (!toggle.isChecked) {
            Log.i(TAG, "Palette already off (osState=${wallpaperThemeState()}): skipping OFF apply")
            stepTurnOn(id)
            return
        }
        note("Turning palette off")
        Log.i(TAG, "Palette switch on: turning it off")
        var lastClickMs = 0L
        pollUntil(id, 2_000L, check = {
            val cur = root()?.let { paletteToggle(it) } ?: return@pollUntil false
            if (!cur.isChecked) return@pollUntil true
            val now = SystemClock.elapsedRealtime()
            if (now - lastClickMs >= 250L && clickUp(cur)) lastClickMs = now
            false
        }) { unchecked ->
            if (!unchecked) {
                Log.w(TAG, "Palette switch did not turn off")
                finish(id, Outcome.FAILED)
                return@pollUntil
            }
            val configsBefore = configChanges
            val writesBefore = themeSettingWrites
            note("Applying palette off")
            clickApply(id, "palette off", 3_500L) { applied ->
                if (!applied) {
                    if (wallpaperThemeState() == 0) {
                        Log.i(TAG, "Apply off skipped (osState=0 already)")
                        stepTurnOn(id)
                    } else {
                        finish(id, Outcome.FAILED)
                    }
                    return@clickApply
                }
                val applyDoneMs = SystemClock.elapsedRealtime()
                note("Waiting for palette off commit")
                pollUntil(id, OFF_APPLY_MAX_MS, check = {
                    val elapsed = SystemClock.elapsedRealtime() - applyDoneMs
                    (configChanges > configsBefore) || (
                        elapsed >= 1_200L &&
                            wallpaperThemeState() == 0 &&
                            themeSettingWrites > writesBefore &&
                            root()?.let { switchBar(it) != null && !applyEnabled(it) } == true
                        )
                }) { committed ->
                    turnedOffInRun = true
                    val elapsed = SystemClock.elapsedRealtime() - applyDoneMs
                    Log.i(
                        TAG,
                        "Palette off committed=$committed in $elapsed ms " +
                            "(configChanged=${configChanges > configsBefore}, osState=${wallpaperThemeState()})"
                    )
                    delayRun(id, OFF_SETTLE_MS) {
                        stepOpenPaletteScreen(id) { stepTurnOn(id) }
                    }
                }
            }
        }
    }

    private fun stepTurnOn(id: Int) {
        note("Turning palette on")
        var lastClickMs = 0L
        pollUntil(id, 2_500L, check = {
            val cur = root() ?: return@pollUntil false
            val t = paletteToggle(cur) ?: return@pollUntil false
            if (t.isChecked && byId(cur, "color_palette_container") != null) return@pollUntil true
            if (!t.isChecked) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastClickMs >= 250L && clickUp(t)) lastClickMs = now
            }
            false
        }) { ready ->
            if (!ready) {
                failOrRecoverOn(id, "Palette switch or list did not turn on")
            } else {
                stepConfigureIcons(id)
            }
        }
    }

    private fun stepConfigureIcons(id: Int) {
        val wantIcons = Prefs.iconsToo(this)
        note("Configuring icons option")
        pollUntil(id, 600L, check = { root()?.let { iconToggle(it) } != null }) { found ->
            val cur = root()?.let { iconToggle(it) }
            if (!found || cur == null) {
                Log.i(TAG, "Icons switch not found")
                stepSelectPalette(id)
                return@pollUntil
            }
            val checked = cur.isChecked
            Log.i(TAG, "Icons switch: found=true, checked=$checked, want=$wantIcons")
            when {
                wantIcons && checked -> {
                    // One UI only re-themes the icons when this switch changes in the
                    // same Apply, so cycle it off and back on again.
                    setIconsChecked(id, false) {
                        setIconsChecked(id, true) { stepSelectPalette(id) }
                    }
                }
                checked != wantIcons -> setIconsChecked(id, wantIcons) { stepSelectPalette(id) }
                else -> stepSelectPalette(id)
            }
        }
    }

    private fun setIconsChecked(id: Int, desired: Boolean, then: () -> Unit) {
        var lastClickMs = 0L
        pollUntil(id, 1_500L, check = {
            val t = root()?.let { iconToggle(it) } ?: return@pollUntil false
            if (t.isChecked == desired) return@pollUntil true
            val now = SystemClock.elapsedRealtime()
            if (now - lastClickMs >= 250L && clickUp(t)) lastClickMs = now
            false
        }) { ok ->
            if (!ok) Log.w(TAG, "Icons switch did not reach checked=$desired")
            then()
        }
    }

    private fun stepSelectPalette(id: Int) {
        val idx = Prefs.paletteIndex(this)
        note("Selecting Colour ${idx + 1}")
        val tab = root()?.let { firstTab(it) }
        if (tab != null && !tab.isSelected) {
            var lastClickMs = 0L
            pollUntil(id, 1_500L, check = {
                val cur = root()?.let { firstTab(it) } ?: return@pollUntil false
                if (cur.isSelected) return@pollUntil true
                val now = SystemClock.elapsedRealtime()
                if (now - lastClickMs >= 250L && clickUp(cur)) lastClickMs = now
                false
            }) { _ ->
                pickPalette(id)
            }
        } else {
            pickPalette(id)
        }
    }

    private fun pickPalette(id: Int) {
        pollUntil(id, 2_500L, check = { root()?.let { byId(it, "color_palette_container") } != null }) { hasContainer ->
            if (!hasContainer) {
                failOrRecoverOn(id, "Palette container not found")
                return@pollUntil
            }
            root()?.let { byId(it, "color_palette_container") }
                ?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            val idx = Prefs.paletteIndex(this)
            var lastClickMs = 0L
            var clicked = false
            pollUntil(id, 3_000L, check = check@{
                val choice = root()?.let { paletteChoice(it, idx) } ?: return@check false
                val now = SystemClock.elapsedRealtime()
                if (now - lastClickMs >= 150L) {
                    lastClickMs = now
                    clicked = clickUp(choice)
                }
                clicked
            }) { ok ->
                Log.i(TAG, "Colour ${idx + 1} clicked=$ok")
                stepApplyOn(id)
            }
        }
    }

    private fun stepApplyOn(id: Int) {
        note("Applying palette on")
        val configsBefore = configChanges
        val writesBefore = themeSettingWrites
        clickApply(id, "palette on", 3_000L) { applied ->
            if (!applied) {
                failOrRecoverOn(id, "Apply not pressed (palette on)")
                return@clickApply
            }
            val applyDoneMs = SystemClock.elapsedRealtime()
            note("Waiting for palette on commit")
            pollUntil(id, ON_APPLY_MAX_MS, check = {
                val elapsed = SystemClock.elapsedRealtime() - applyDoneMs
                (configChanges > configsBefore) || (
                    elapsed >= 1_200L &&
                        wallpaperThemeState() == 1 &&
                        themeSettingWrites > writesBefore
                    )
            }) { _ ->
                val osState = wallpaperThemeState()
                val buttonDisabledOnPalette = root()?.let { r ->
                    val b = byId(r, "bottom_button")
                    b != null && !b.isEnabled
                } == true
                val saved = (configChanges > configsBefore) ||
                    (osState == 1 && (themeSettingWrites > writesBefore || buttonDisabledOnPalette))
                Log.i(
                    TAG,
                    "Palette run done in ${SystemClock.elapsedRealtime() - runStartMs} ms: " +
                        "configChanged=${configChanges > configsBefore}, osState=$osState, saved=$saved"
                )
                if (saved) {
                    finish(id, Outcome.SUCCESS)
                } else {
                    failOrRecoverOn(id, "Palette on change did not commit")
                }
            }
        }
    }

    private fun failOrRecoverOn(id: Int, reason: String) {
        if (turnedOffInRun && !retriedOnInRun) {
            retriedOnInRun = true
            Log.w(TAG, "$reason after palette off; retrying ON once")
            stepOpenPaletteScreen(id) { stepTurnOn(id) }
        } else {
            Log.w(TAG, reason)
            finish(id, Outcome.FAILED)
        }
    }

    /**
     * Polls until Apply is enabled and accepts a click, then reports whether it was pressed.
     */
    private fun clickApply(id: Int, label: String, maxMs: Long, onDone: (Boolean) -> Unit) {
        var state = "not found"
        pollUntil(id, maxMs, check = {
            val button = root()?.let { byId(it, "bottom_button") }
            state = when {
                button == null -> "not found"
                !button.isEnabled -> "greyed out"
                else -> "click refused"
            }
            button?.let { it.isEnabled && clickUp(it) } == true
        }) { sent ->
            Log.i(TAG, if (sent) "Applied ($label)" else "Apply not pressed ($label): $state")
            onDone(sent)
        }
    }

    private fun finish(id: Int, outcome: Outcome) {
        if (!running || runId != id) return
        running = false
        val finishedRunId = ++runId
        main.removeCallbacks(timeout)
        main.removeCallbacks(idleHome)
        leaveRunnable?.let { main.removeCallbacks(it) }
        leaveRunnable = null
        cancelActiveTask()

        when (outcome) {
            Outcome.SUCCESS -> {
                Prefs.setPalettePending(this, false)
                cancelPendingNotification()
            }
            Outcome.CANCELLED_BY_USER -> {
                if (Prefs.triggerMode(this) == Prefs.TRIGGER_HOME_AUTO) {
                    // Usually a tap meant for the (frozen) home screen: try again at the
                    // next unlock, but give up after as many tries as for failures.
                    val tries = Prefs.paletteRetries(this) + 1
                    if (tries >= MAX_AUTO_RETRIES) {
                        Prefs.setPalettePending(this, false)
                        cancelPendingNotification()
                    } else {
                        Prefs.setPaletteRetries(this, tries)
                    }
                } else {
                    Prefs.setPalettePending(this, false)
                    cancelPendingNotification()
                }
            }
            Outcome.SCREEN_OFF -> {
                if (root() != null) performGlobalAction(GLOBAL_ACTION_HOME)
                hideOverlay()
                ChameleonTileService.requestUpdate(this)
                return
            }
            Outcome.FAILED -> {
                Log.w(TAG, "Dressroom IDs: ${dumpDressroomIds(root())}")
                val tries = Prefs.paletteRetries(this) + 1
                if (tries >= MAX_AUTO_RETRIES) {
                    Log.w(TAG, "Max auto retries ($MAX_AUTO_RETRIES) reached; pausing until next wallpaper")
                    Prefs.setPalettePending(this, false)
                    cancelPendingNotification()
                } else {
                    Prefs.setPaletteRetries(this, tries)
                }
            }
        }

        ChameleonTileService.requestUpdate(this)
        leaveWallpaperAndStyle(launchedFromHome, finishedRunId)
        val hideDelayMs = when (outcome) {
            Outcome.SUCCESS -> if (Prefs.iconsToo(this)) ICONS_SETTLE_MS else NO_ICONS_SETTLE_MS
            Outcome.FAILED, Outcome.CANCELLED_BY_USER, Outcome.SCREEN_OFF -> 150L
        }
        main.postDelayed(hideRunnable, hideDelayMs)
    }

    /**
     * Returns directly to the home screen when triggered from home, or backs out of
     * Wallpaper and style step by step when triggered manually from Chameleon.
     */
    private fun leaveWallpaperAndStyle(fromHome: Boolean, finishedRunId: Int) {
        if (root() == null) return
        if (fromHome) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            return
        }
        performGlobalAction(GLOBAL_ACTION_BACK)
        scheduleLeaveCheck(180L, finishedRunId) {
            if (root() != null) {
                performGlobalAction(GLOBAL_ACTION_BACK)
                scheduleLeaveCheck(250L, finishedRunId) {
                    if (root() != null) performGlobalAction(GLOBAL_ACTION_HOME)
                }
            }
        }
    }

    private fun scheduleLeaveCheck(delayMs: Long, finishedRunId: Int, block: () -> Unit) {
        leaveRunnable?.let { main.removeCallbacks(it) }
        val r = Runnable {
            leaveRunnable = null
            if (!running && runId == finishedRunId) block()
        }
        leaveRunnable = r
        main.postDelayed(r, delayMs)
    }

    // --- polling & logging helpers ------------------------------------------

    private fun note(msg: String) {
        if (msg != lastNote) {
            lastNote = msg
            Log.i(TAG, msg)
        }
    }

    private fun cancelActiveTask() {
        activeTask?.let { main.removeCallbacks(it) }
        activeTask = null
    }

    private fun delayRun(id: Int, delayMs: Long, block: () -> Unit) {
        cancelActiveTask()
        if (!running || runId != id) return
        val r = Runnable {
            activeTask = null
            if (!running || runId != id) return@Runnable
            block()
        }
        activeTask = r
        main.postDelayed(r, delayMs)
    }

    /**
     * Checks [check] immediately and then every [intervalMs] until it returns true
     * or [maxMs] elapses, guarded by [runId].
     */
    private fun pollUntil(
        id: Int,
        maxMs: Long,
        intervalMs: Long = POLL_MS,
        check: () -> Boolean,
        onDone: (Boolean) -> Unit,
    ) {
        cancelActiveTask()
        if (!running || runId != id) return
        val deadline = SystemClock.elapsedRealtime() + maxMs
        fun step() {
            if (!running || runId != id) return
            val ok = runCatching { check() }.getOrDefault(false)
            if (ok || SystemClock.elapsedRealtime() >= deadline) {
                activeTask = null
                onDone(ok)
            } else {
                val r = Runnable { step() }
                activeTask = r
                main.postDelayed(r, intervalMs)
            }
        }
        step()
    }

    private fun wallpaperThemeState(): Int =
        runCatching { Settings.System.getInt(contentResolver, "wallpapertheme_state", -1) }.getOrDefault(-1)

    private fun dumpDressroomIds(node: AccessibilityNodeInfo?): String {
        if (node == null) return "<no dressroom root>"
        val seen = LinkedHashSet<String>()
        var visited = 0
        fun walk(n: AccessibilityNodeInfo) {
            if (visited >= 200 || seen.size >= 30) return
            visited++
            val res = n.viewIdResourceName
            if (!res.isNullOrEmpty()) {
                val shortId = res.removePrefix("$DRESSROOM:id/")
                val tags = buildString {
                    if (n.isCheckable) append(if (n.isChecked) "[chk=1]" else "[chk=0]")
                    if (!n.isEnabled) append("[en=0]")
                    if (n.isSelected) append("[sel]")
                }
                seen += "$shortId$tags"
            }
            for (i in 0 until n.childCount) {
                val child = n.getChild(i) ?: continue
                walk(child)
            }
        }
        walk(node)
        return if (seen.isEmpty()) "<none>" else seen.joinToString(", ")
    }

    // --- overlay ------------------------------------------------------------

    /**
     * Covers the screen with [shot] (a screenshot of what was showing) or, failing
     * that, the new wallpaper, while the taps run underneath.
     */
    private fun showOverlay(shot: Bitmap?) {
        main.removeCallbacks(hideRunnable) // a new run cancels a pending hide
        if (overlay != null) return
        val view = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            // Escape hatch: a tap abandons the flow and uncovers the screen.
            setOnClickListener {
                Log.i(TAG, "Cancelled by tap")
                finish(runId, Outcome.CANCELLED_BY_USER)
            }
        }
        val bmp = shot ?: cachedPreview ?: Wallpapers.loadPreviewBitmap(this, 1080)?.also { cachedPreview = it }
        if (bmp != null) {
            view.addView(ImageView(this).apply {
                // The screenshot is exactly the screen; the wallpaper needs cropping.
                scaleType = if (shot != null) ImageView.ScaleType.FIT_XY else ImageView.ScaleType.CENTER_CROP
                setImageBitmap(bmp)
            })
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.OPAQUE
        ).apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            // Cover the status and navigation bars too, so the screenshot lines up.
            fitInsetsTypes = 0
            windowAnimations = 0
        }
        runCatching {
            getSystemService(WindowManager::class.java).addView(view, lp)
            overlay = view
        }.onFailure { Log.w(TAG, "Overlay not shown", it) }
    }

    /** Fades the cover out, so the new colours blend in rather than snap. */
    private fun hideOverlay() {
        val v = overlay ?: return
        overlay = null
        val buffer = screenshotBuffer
        screenshotBuffer = null
        v.animate().alpha(0f).setDuration(FADE_MS).withEndAction {
            runCatching { getSystemService(WindowManager::class.java).removeView(v) }
            buffer?.close()
        }.start()
    }

    // --- node helpers -------------------------------------------------------

    /** The Wallpaper and style window, even while our overlay is on top. */
    private fun root(): AccessibilityNodeInfo? {
        rootInActiveWindow?.takeIf { it.packageName?.toString() == DRESSROOM }?.let { return it }
        return windows.mapNotNull { it.root }.firstOrNull { it.packageName?.toString() == DRESSROOM }
    }

    /** First node with this dressroom resource ID inside [node]'s subtree. */
    private fun byId(node: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? =
        node.findAccessibilityNodeInfosByViewId("$DRESSROOM:id/$id").firstOrNull()

    private fun paletteChoice(root: AccessibilityNodeInfo, index: Int): AccessibilityNodeInfo? {
        val container = byId(root, "color_palette_container") ?: return null
        val items = ArrayList<AccessibilityNodeInfo>()
        collectClickables(container, items)
        return items.getOrNull(index) ?: items.firstOrNull()
    }

    private fun collectClickables(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (child.isClickable) {
                out += child
            } else {
                collectClickables(child, out)
            }
        }
    }

    private fun switchBar(root: AccessibilityNodeInfo) = byId(root, "color_theme_switch_bar")
    private fun paletteToggle(root: AccessibilityNodeInfo) = switchBar(root)?.let { byId(it, "switch_toggle") }
    private fun iconToggle(root: AccessibilityNodeInfo) = byId(root, "switch_app_icon")?.let { byId(it, "switch_toggle") }
    private fun firstTab(root: AccessibilityNodeInfo) = byId(root, "color_list_tab_layout")?.getChild(0)?.getChild(0)
    private fun applyEnabled(root: AccessibilityNodeInfo) = byId(root, "bottom_button")?.isEnabled == true

    /** Clicks the node, or its nearest clickable ancestor. */
    private fun clickUp(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        while (n != null) {
            if (n.isClickable) return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            n = n.parent
        }
        return false
    }

    companion object {
        const val POLL_MS = 50L
        /** Opens Wallpaper and style without an animation and keeps it out of Recents. */
        const val DRESSROOM_FLAGS = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or
            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or Intent.FLAG_ACTIVITY_NO_ANIMATION
        const val SCREENSHOT_MAX_MS = 400L
        const val FADE_MS = 250L
        /** How long the home desktop must stay untouched before the optional auto mode runs. */
        const val HOME_IDLE_MS = 5_000L
        const val PILL_SHOW_DELAY_MS = 600L
        const val PILL_RETRY_MS = 400L
        const val PILL_READY_MAX_MS = 5_000L
        const val PILL_AUTO_HIDE_MS = 6_000L
        const val PILL_WATCH_MS = 400L
        const val COLORS_WAIT_MAX_MS = 5_000L
        const val OFF_APPLY_MAX_MS = 5_000L
        const val OFF_SETTLE_MS = 250L
        const val ON_APPLY_MAX_MS = 6_000L
        const val ICONS_SETTLE_MS = 800L
        const val NO_ICONS_SETTLE_MS = 250L
        const val FLOW_TIMEOUT_MS = 28_000L
        const val MAX_AUTO_RETRIES = 2
        const val NOTIF_CHANNEL = "palette_pending"
        const val NOTIF_ID = 1001
        const val NOTIF_DISMISS_REQ = 1002
        const val DRESSROOM = "com.samsung.android.app.dressroom"
        const val MAIN_ACTIVITY = "$DRESSROOM.presentation.settings.WallpaperSettingActivity"
        private val NON_DESKTOP_CLASSES = listOf(
            "dialog", "popup", "settings", "search", "finder",
            "recents", "overview", "folder", "allapps"
        )
        var instance: PaletteService? = null
            private set
    }
}
