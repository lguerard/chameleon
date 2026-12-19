package fr.guerard.palettewall

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.format.DateUtils
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val dp by lazy { resources.displayMetrics.density }
    private fun px(v: Int) = (v * dp).toInt()

    private val dark by lazy {
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    }
    private val bg by lazy { if (dark) 0xFF101414.toInt() else 0xFFF3F6F4.toInt() }
    private val card by lazy { if (dark) 0xFF1C2222.toInt() else Color.WHITE }
    private val fg by lazy { if (dark) 0xFFE6EAE8.toInt() else 0xFF1A1F1D.toInt() }
    private val subtext by lazy { if (dark) 0xFF9AA5A1.toInt() else 0xFF5F6B67.toInt() }
    private val accent by lazy {
        if (Build.VERSION.SDK_INT >= 31)
            getColor(if (dark) android.R.color.system_accent1_200 else android.R.color.system_accent1_600)
        else 0xFF1E9E7A.toInt()
    }
    private val ok = 0xFF43A047.toInt()
    private val bad = 0xFFE53935.toInt()

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var setup: LinearLayout
    private lateinit var currentSection: LinearLayout
    private var lastChange: TextView? = null
    private var triggerSummary: TextView? = null
    private var sourceSummary: TextView? = null
    private var immichSummary: TextView? = null
    private var syncSummary: TextView? = null
    private var syncRowView: LinearLayout? = null
    private var paletteSummary: TextView? = null
    private var intervalEdit: EditText? = null
    private var suppressIntervalWatch = false
    private var syncingImmich = false
    private val saveIntervalRunnable = Runnable { commitInterval(normalize = false) }

    private val mediaPermission =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES
        else Manifest.permission.READ_EXTERNAL_STORAGE

    private val grantCommand =
        "adb shell pm grant fr.guerard.palettewall android.permission.WRITE_SECURE_SETTINGS"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.migrateIfNeeded(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(16), px(16), px(24))
        }

        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(context).apply {
                setImageResource(R.drawable.logo)
                background = rounded(card, 18)
                clipToOutline = true // rounded corners from the background shape
                layoutParams = LinearLayout.LayoutParams(px(72), px(72)).apply { marginEnd = px(14) }
            })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply {
                    this.text = "Chameleon"
                    textSize = 30f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(accent)
                })
                addView(TextView(context).apply {
                    this.text = "Your Gallery & Immich favourites, with matching colours."
                    textSize = 14f
                    setTextColor(subtext)
                })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        })

        setup = section(col, "Setup")

        val options = section(col, "Behaviour")
        options.addView(switchRow(
            "Change automatically",
            "Picture changes silently while screen is off",
            Prefs.enabled(this)
        ) {
            Prefs.setEnabled(this, it)
            PaletteService.instance?.onSettingsChanged()
        })

        options.addView(pickerRow("When to update colours", triggerLabel(Prefs.triggerMode(this))) { sub ->
            triggerSummary = sub
            showTriggerPicker()
        }.also { triggerSummary = it.second }.first)

        options.addView(pickerRow("Photo source", sourceLabel()) { sub ->
            sourceSummary = sub
            showSourcePicker()
        }.also { sourceSummary = it.second }.first)

        options.addView(pickerRow("Immich server", immichStatusLabel()) { sub ->
            immichSummary = sub
            showImmichDialog()
        }.also { immichSummary = it.second }.first)

        val syncPair = pickerRow("Sync local favourites → Immich", "Mark your Gallery favourites on Immich") { sub ->
            syncSummary = sub
            startImmichSync()
        }
        syncRowView = syncPair.first
        syncSummary = syncPair.second
        options.addView(syncPair.first)

        options.addView(switchRow(
            "Portrait photos only",
            "Skip landscape photos and wide screenshots",
            Prefs.portraitOnly(this)
        ) {
            Prefs.setPortraitOnly(this, it)
            refresh()
        })

        options.addView(pickerRow("Suggested palette", paletteLabel(Prefs.paletteIndex(this))) { sub ->
            paletteSummary = sub
            showPalettePicker()
        }.also { paletteSummary = it.second }.first)

        options.addView(switchRow(
            "Also set the lock screen", null, Prefs.lockToo(this)
        ) { Prefs.setLockToo(this, it) })
        options.addView(switchRow(
            "Apply the palette to app icons", null, Prefs.iconsToo(this)
        ) { Prefs.setIconsToo(this, it) })
        options.addView(switchRow(
            "Hide Wallpaper and style",
            "Cover the screen with the new picture while colours update",
            Prefs.hideFlash(this)
        ) { Prefs.setHideFlash(this, it) })

        val interval = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(Prefs.intervalMinutes(this@MainActivity).toString())
            setTextColor(fg)
            gravity = Gravity.CENTER
            // Debounced autosave while typing; invalid/empty values are restored on focus loss / pause.
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(e: Editable?) {
                    if (suppressIntervalWatch) return
                    handler.removeCallbacks(saveIntervalRunnable)
                    handler.postDelayed(saveIntervalRunnable, 600L)
                }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
            setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus) commitInterval(normalize = true)
            }
            layoutParams = LinearLayout.LayoutParams(px(80), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        intervalEdit = interval
        val intervalRow = row().apply {
            addView(label("Minimum minutes between changes", null), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(interval)
        }
        options.addView(intervalRow)

        currentSection = section(col, "Current")

        val actions = section(col, "Actions")
        actions.addView(bigButton("Change wallpaper now", true) {
            val s = PaletteService.instance
            if (s == null) toast("Turn on the accessibility service first") else s.runNow()
        })
        actions.addView(bigButton("Only re-apply the palette", false) {
            val s = PaletteService.instance
            if (s == null) toast("Turn on the accessibility service first") else s.refreshPalette()
        })

        actions.addView(bigButton("Copy debug log", false) {
            val themeState = runCatching {
                Settings.System.getInt(contentResolver, "wallpapertheme_state", -1)
            }.getOrDefault(-1)
            val batteryOk = getSystemService(PowerManager::class.java)
                .isIgnoringBatteryOptimizations(packageName)
            val immichFavs = ImmichClient.loadCachedFavourites(this).size
            val header = "state: enabled=${Prefs.enabled(this)}, trigger=${Prefs.triggerMode(this)}, " +
                "sourceMode=${Prefs.sourceMode(this)}, album=${Prefs.albumFilter(this) ?: "none"}, " +
                "immich=${Prefs.immichConfigured(this)}, immichFavs=$immichFavs, " +
                "portraitOnly=${Prefs.portraitOnly(this)}, paletteIdx=${Prefs.paletteIndex(this)}, " +
                "interval=${Prefs.intervalMinutes(this)}min, batteryOk=$batteryOk, " +
                "directActivity=${Prefs.paletteActivityClass(this) ?: "none"}, " +
                "excluded=${Prefs.excludedKeys(this).size}, history=${Prefs.historyKeys(this).size}, " +
                "pending=${Prefs.palettePending(this)}, retries=${Prefs.paletteRetries(this)}, " +
                "themeState=$themeState, service=${PaletteService.instance != null}"
            // An app can read its own log lines without adb.
            val lines = runCatching {
                Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-s", "Chameleon")).inputStream
                    .bufferedReader().readText().lines().filter { it.isNotBlank() }.takeLast(150)
            }.getOrDefault(emptyList())
            val log = (listOf(header) + lines).joinToString("\n")
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("Chameleon log", log))
            toast("Log copied: paste it somewhere")
        })

        setContentView(ScrollView(this).apply {
            setBackgroundColor(bg)
            addView(col)
            // Edge-to-edge on Android 15: keep content clear of the system bars.
            setOnApplyWindowInsetsListener { _, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                col.setPadding(px(16), bars.top + px(16), px(16), bars.bottom + px(24))
                insets
            }
        })
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onPause() {
        commitInterval(normalize = true)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        PaletteService.instance?.onSettingsChanged()
        refresh()
        // Carry on with the sync that asked for photo location access (granted or not).
        if (code == REQ_SYNC_LOCATION) startImmichSync(askLocation = false)
    }

    private fun commitInterval(normalize: Boolean) {
        handler.removeCallbacks(saveIntervalRunnable)
        val edit = intervalEdit ?: return
        val parsed = edit.text?.toString()?.toIntOrNull()
        if (parsed != null && parsed >= 1) {
            if (Prefs.intervalMinutes(this) != parsed) {
                Prefs.setIntervalMinutes(this, parsed)
                PaletteService.instance?.onSettingsChanged()
            }
        } else if (normalize) {
            suppressIntervalWatch = true
            edit.setText(Prefs.intervalMinutes(this).toString())
            edit.setSelection(edit.text.length)
            suppressIntervalWatch = false
        }
        lastChange?.text = lastChangeText()
    }

    /** Rebuilds the setup checklist and current wallpaper card; tapping a missing item does the fix. */
    private fun refresh() {
        val sourceMode = Prefs.sourceMode(this)
        val immichConfigured = Prefs.immichConfigured(this)
        triggerSummary?.text = triggerLabel(Prefs.triggerMode(this))
        sourceSummary?.text = sourceLabel()
        immichSummary?.text = immichStatusLabel()
        syncRowView?.visibility = if (immichConfigured) android.view.View.VISIBLE else android.view.View.GONE
        paletteSummary?.text = paletteLabel(Prefs.paletteIndex(this))

        setup.removeAllViews()
        val hasPhotos = checkSelfPermission(mediaPermission) == PackageManager.PERMISSION_GRANTED
        val candidateCount = if (hasPhotos || sourceMode == Prefs.SOURCE_IMMICH_FAVS) {
            runCatching { Wallpapers.candidateKeys(this, allowNetwork = false).size }.getOrDefault(-1)
        } else {
            -1
        }
        val album = Prefs.albumFilter(this)
        val photoSubtitle = when {
            !hasPhotos && sourceMode == Prefs.SOURCE_IMMICH_FAVS -> "Optional — needed for Gallery or syncing favourites"
            !hasPhotos -> "Tap and choose \"Allow all\""
            candidateCount < 0 -> "Photos unknown"
            sourceMode == Prefs.SOURCE_IMMICH_FAVS -> "$candidateCount Immich favourites"
            sourceMode == Prefs.SOURCE_BOTH_FAVS -> "$candidateCount combined favourites"
            album == null -> "$candidateCount favourites found"
            else -> "$candidateCount photos in $album"
        }

        setup.addView(statusRow(
            hasPhotos || sourceMode == Prefs.SOURCE_IMMICH_FAVS,
            if (hasPhotos) "Photo access" else "Allow photo access",
            photoSubtitle
        ) { if (!hasPhotos) requestPermissions(arrayOf(mediaPermission), 1) })

        if (sourceMode != Prefs.SOURCE_LOCAL || immichConfigured) {
            setup.addView(statusRow(
                immichConfigured,
                if (immichConfigured) "Immich connected" else "Connect Immich server",
                immichStatusLabel()
            ) { showImmichDialog() })
        }

        val service = PaletteService.instance != null
        setup.addView(statusRow(
            service,
            if (service) "Accessibility service on" else "Turn on the accessibility service",
            if (service) null else "Tap, then enable Chameleon"
        ) { if (!service) startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })

        val secure = checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
        setup.addView(statusRow(
            secure,
            if (secure) "Can open Wallpaper and style" else "Grant secure settings once",
            if (secure) null else "Tap to copy the adb command, run it on a computer"
        ) {
            if (!secure) {
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("adb", grantCommand))
                toast("Command copied")
            }
        })

        val batteryOk = getSystemService(PowerManager::class.java)
            .isIgnoringBatteryOptimizations(packageName)
        setup.addView(statusRow(
            batteryOk,
            if (batteryOk) "Unrestricted battery" else "Allow unrestricted battery",
            if (batteryOk) null else "Tap so Samsung won't stop Chameleon in background"
        ) { if (!batteryOk) requestUnrestrictedBattery() })

        if (Build.VERSION.SDK_INT >= 33 &&
            (Prefs.triggerMode(this) == Prefs.TRIGGER_NOTIFICATION ||
                Prefs.triggerMode(this) == Prefs.TRIGGER_HOME_PILL) &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            setup.addView(statusRow(
                false,
                "Allow notifications",
                "Tap so pending colour updates can notify you"
            ) { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2) })
        }

        val hasSources = hasPhotos || (sourceMode == Prefs.SOURCE_IMMICH_FAVS && immichConfigured)
        rebuildCurrentSection(hasSources)
    }

    private fun rebuildCurrentSection(hasSources: Boolean) {
        currentSection.removeAllViews()
        val preview = Wallpapers.loadPreviewBitmap(this, px(128))
        val (shown, total) = if (hasSources) {
            runCatching { Wallpapers.queueProgress(this) }.getOrDefault(0 to 0)
        } else {
            0 to 0
        }

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (hasSources && total > 0) {
                addView(TextView(context).apply {
                    text = "$shown of $total in this round"
                    textSize = 15f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(fg)
                    setPadding(0, 0, 0, px(4))
                })
            }
            val statusTv = TextView(context).apply {
                text = lastChangeText()
                textSize = 13.5f
                setTextColor(subtext)
            }
            lastChange = statusTv
            addView(statusTv)
        }

        currentSection.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, px(6), 0, px(8))
            addView(ImageView(context).apply {
                background = rounded(bg, 12)
                clipToOutline = true
                scaleType = ImageView.ScaleType.CENTER_CROP
                if (preview != null) setImageBitmap(preview)
                layoutParams = LinearLayout.LayoutParams(px(64), px(96)).apply { marginEnd = px(14) }
            })
            addView(infoCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        })

        val hasHistory = Prefs.historyKeys(this).isNotEmpty()
        val hasCurrent = Prefs.lastKey(this) != null
        currentSection.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, px(4), 0, px(4))
            addView(
                smallButton("Previous", hasHistory) {
                    if (!hasHistory) {
                        toast("No previous wallpaper")
                    } else {
                        val s = PaletteService.instance
                        if (s == null) toast("Turn on the accessibility service first") else s.runPrevious()
                    }
                },
                LinearLayout.LayoutParams(0, px(42), 1f).apply { marginEnd = px(6) }
            )
            addView(
                smallButton("Exclude photo", hasCurrent) {
                    if (!hasCurrent) {
                        toast("No wallpaper set yet")
                    } else {
                        val s = PaletteService.instance
                        if (s == null) toast("Turn on the accessibility service first") else s.runExcludeAndNext()
                    }
                },
                LinearLayout.LayoutParams(0, px(42), 1f).apply { marginStart = px(6) }
            )
        })

        val excludedCount = Prefs.excludedKeys(this).size
        if (excludedCount > 0) {
            currentSection.addView(TextView(this).apply {
                text = "$excludedCount excluded · tap to restore"
                textSize = 13.5f
                setTextColor(accent)
                setPadding(0, px(8), 0, px(4))
                setOnClickListener {
                    Prefs.clearExcluded(this@MainActivity)
                    refresh()
                    toast("Excluded photos restored")
                }
            })
        }
    }

    private fun requestUnrestrictedBattery() {
        val direct = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName")
        )
        runCatching { startActivity(direct) }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    // --- pickers ------------------------------------------------------------

    private fun triggerLabel(mode: Int) = when (mode) {
        Prefs.TRIGGER_NOTIFICATION -> "Silent notification & tile only"
        Prefs.TRIGGER_HOME_AUTO -> "Automatic when home is idle (5 s)"
        else -> "Home pill & notification (recommended)"
    }

    private fun sourceLabel(): String = when (Prefs.sourceMode(this)) {
        Prefs.SOURCE_IMMICH_FAVS -> "Immich favourites"
        Prefs.SOURCE_BOTH_FAVS -> "Gallery + Immich favourites"
        else -> Prefs.albumFilter(this) ?: "All Gallery favourites"
    }

    private fun immichStatusLabel(): String {
        if (!Prefs.immichConfigured(this)) return "Not configured"
        val host = runCatching { Uri.parse(Prefs.immichUrl(this)).host }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: Prefs.immichUrl(this)
        val count = ImmichClient.loadCachedFavourites(this).size
        return if (Prefs.immichSyncedAt(this) > 0L) "$host · $count favourites" else host
    }

    private fun paletteLabel(index: Int) = when (index) {
        1 -> "Colour 2"
        2 -> "Colour 3"
        3 -> "Colour 4"
        else -> "Colour 1 (default)"
    }

    private fun showTriggerPicker() {
        val modes = intArrayOf(
            Prefs.TRIGGER_HOME_PILL,
            Prefs.TRIGGER_NOTIFICATION,
            Prefs.TRIGGER_HOME_AUTO
        )
        val labels = arrayOf(
            "Home pill & notification (recommended)",
            "Silent notification & tile only",
            "Automatic when home is idle (5 s)"
        )
        val checked = modes.indexOf(Prefs.triggerMode(this)).let { if (it >= 0) it else 0 }
        AlertDialog.Builder(this)
            .setTitle("When to update colours")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val selected = modes[which]
                Prefs.setTriggerMode(this, selected)
                if ((selected == Prefs.TRIGGER_NOTIFICATION || selected == Prefs.TRIGGER_HOME_PILL) &&
                    Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
                }
                PaletteService.instance?.onSettingsChanged()
                refresh()
                dialog.dismiss()
            }
            .show()
    }

    private fun showSourcePicker() {
        val hasPhotos = checkSelfPermission(mediaPermission) == PackageManager.PERMISSION_GRANTED
        val albums = if (hasPhotos) runCatching { Wallpapers.albums(this) }.getOrDefault(emptyList()) else emptyList()

        val labels = mutableListOf(
            "All Gallery favourites",
            "Immich favourites",
            "Gallery + Immich favourites"
        )
        val choices = mutableListOf<Pair<Int, String?>>(
            Prefs.SOURCE_LOCAL to null,
            Prefs.SOURCE_IMMICH_FAVS to null,
            Prefs.SOURCE_BOTH_FAVS to null
        )
        for ((name, count) in albums) {
            labels += "$name ($count)"
            choices += Prefs.SOURCE_LOCAL to name
        }

        val curMode = Prefs.sourceMode(this)
        val curAlbum = if (curMode == Prefs.SOURCE_LOCAL) Prefs.albumFilter(this) else null
        val checked = choices.indexOfFirst { it.first == curMode && it.second == curAlbum }.let { if (it >= 0) it else 0 }

        AlertDialog.Builder(this)
            .setTitle("Photo source")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                val (mode, album) = choices[which]
                Prefs.setSourceMode(this, mode)
                Prefs.setAlbumFilter(this, album)
                Prefs.setQueueKeys(this, emptyList())
                PaletteService.instance?.onSettingsChanged()
                refresh()
                dialog.dismiss()
                if (mode != Prefs.SOURCE_LOCAL) {
                    if (!Prefs.immichConfigured(this)) {
                        showImmichDialog()
                    } else {
                        refreshImmichInBackground()
                    }
                }
            }
            .show()
    }

    private fun showImmichDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(12), px(20), px(4))
        }
        val urlInput = EditText(this).apply {
            hint = "https://immich.example.com"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(Prefs.immichUrl(this@MainActivity))
            setSingleLine(true)
        }
        val keyInput = EditText(this).apply {
            hint = "API key (asset.read, asset.view, asset.update)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(Prefs.immichApiKey(this@MainActivity))
            setSingleLine(true)
        }
        container.addView(TextView(this).apply {
            text = "Immich → Account Settings → API Keys.\nScopes: asset.read, asset.view (plus asset.update for syncing local favourites)."
            textSize = 12.5f
            setTextColor(subtext)
            setPadding(0, 0, 0, px(10))
        })
        container.addView(urlInput)
        container.addView(keyInput)

        val builder = AlertDialog.Builder(this)
            .setTitle("Immich server")
            .setView(container)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save & test") { _, _ ->
                val rawUrl = urlInput.text?.toString().orEmpty()
                val rawKey = keyInput.text?.toString().orEmpty()
                val normalized = ImmichClient.normalizeBaseUrl(rawUrl)
                if (normalized.isEmpty() || rawKey.isBlank()) {
                    toast("Enter both server URL and API key")
                    return@setPositiveButton
                }
                Prefs.setImmichUrl(this, normalized)
                Prefs.setImmichApiKey(this, rawKey)
                immichSummary?.text = "Testing connection…"
                refresh()
                Thread {
                    val res = ImmichClient.fetchFavourites(normalized, rawKey)
                    runOnUiThread {
                        res.onSuccess { list ->
                            ImmichClient.saveCachedFavourites(this, list)
                            toast("Connected: ${list.size} favourite photos")
                            refresh()
                        }.onFailure { e ->
                            toast("Immich error: ${e.message ?: e.javaClass.simpleName}")
                            refresh()
                        }
                    }
                }.start()
            }

        if (Prefs.immichConfigured(this)) {
            builder.setNeutralButton("Disconnect") { _, _ ->
                Prefs.setImmichUrl(this, "")
                Prefs.setImmichApiKey(this, "")
                ImmichClient.clearCache(this)
                if (Prefs.sourceMode(this) != Prefs.SOURCE_LOCAL) {
                    Prefs.setSourceMode(this, Prefs.SOURCE_LOCAL)
                    Prefs.setQueueKeys(this, emptyList())
                }
                toast("Immich disconnected")
                refresh()
            }
        }
        builder.show()
    }

    private fun refreshImmichInBackground() {
        if (!Prefs.immichConfigured(this)) return
        Thread {
            val res = ImmichClient.refreshFavouritesIfStale(this, force = true)
            runOnUiThread {
                res.onFailure { e ->
                    toast("Immich sync failed: ${e.message ?: e.javaClass.simpleName}")
                }
                refresh()
            }
        }.start()
    }

    private fun startImmichSync(askLocation: Boolean = true) {
        if (syncingImmich) return
        if (!Prefs.immichConfigured(this)) {
            showImmichDialog()
            return
        }
        if (checkSelfPermission(mediaPermission) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(mediaPermission), 1)
            return
        }
        // Photo location access lets the sync hash the untouched files; without it
        // every geotagged photo looks "not on server".
        if (askLocation &&
            checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_MEDIA_LOCATION), REQ_SYNC_LOCATION)
            return
        }
        syncingImmich = true
        syncSummary?.text = "Syncing local favourites…"
        Thread {
            val res = ImmichClient.syncLocalFavouritesToImmich(this)
            runOnUiThread {
                syncingImmich = false
                if (res.error != null) {
                    syncSummary?.text = "Error: ${res.error}"
                    toast("Sync failed: ${res.error}")
                } else {
                    val msg = "Synced ${res.synced} · ${res.alreadyFavourite} already in Immich · ${res.notOnServer} not on server"
                    syncSummary?.text = msg
                    toast(msg)
                }
                refresh()
            }
        }.start()
    }

    private fun showPalettePicker() {
        val labels = arrayOf(
            "Colour 1 (default)",
            "Colour 2",
            "Colour 3",
            "Colour 4"
        )
        val current = Prefs.paletteIndex(this)
        AlertDialog.Builder(this)
            .setTitle("Suggested palette")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                Prefs.setPaletteIndex(this, which)
                refresh()
                dialog.dismiss()
            }
            .show()
    }

    /** "Last change: 12 minutes ago · next in 108 min" (or "due while screen is off"). */
    private fun lastChangeText(): String {
        val last = Prefs.lastChange(this)
        val pending = if (Prefs.palettePending(this)) " · colours pending" else ""
        if (last == 0L) return "No wallpaper change yet$pending"
        val now = System.currentTimeMillis()
        val ago = DateUtils.getRelativeTimeSpanString(last, now, DateUtils.MINUTE_IN_MILLIS)
        val left = (last + Prefs.intervalMinutes(this) * 60_000L - now) / 60_000
        return "Last change: $ago · " +
            (if (left > 0) "next possible in $left min" else "due while screen is off") +
            pending
    }

    // --- view helpers -------------------------------------------------------

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius * dp
    }

    /** Adds a titled card to [parent] and returns its content column. */
    private fun section(parent: LinearLayout, title: String): LinearLayout {
        parent.addView(TextView(this).apply {
            this.text = title.uppercase()
            textSize = 12f
            letterSpacing = 0.1f
            setTypeface(null, Typeface.BOLD)
            setTextColor(subtext)
            setPadding(px(4), px(16), 0, px(6))
        })
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(card, 20)
            setPadding(px(16), px(8), px(16), px(8))
        }
        parent.addView(inner)
        return inner
    }

    private fun row() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, px(8), 0, px(8))
    }

    private fun label(title: String, subtitle: String?) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(context).apply { this.text = title; textSize = 16f; setTextColor(fg) })
        if (subtitle != null) addView(TextView(context).apply {
            this.text = subtitle; textSize = 13f; setTextColor(subtext)
        })
    }

    private fun pickerRow(title: String, initialValue: String, onClick: (TextView) -> Unit): Pair<LinearLayout, TextView> {
        val subView = TextView(this).apply { text = initialValue; textSize = 13f; setTextColor(accent) }
        val r = row().apply {
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply { text = title; textSize = 16f; setTextColor(fg) })
                addView(subView)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            setOnClickListener { onClick(subView) }
        }
        return r to subView
    }

    private fun switchRow(title: String, subtitle: String?, on: Boolean, onChange: (Boolean) -> Unit) =
        row().apply {
            addView(label(title, subtitle), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(Switch(context).apply {
                isChecked = on
                setOnCheckedChangeListener { _, v -> onChange(v) }
            })
        }

    private fun statusRow(good: Boolean, title: String, subtitle: String?, onClick: () -> Unit) =
        row().apply {
            addView(TextView(context).apply {
                this.text = if (good) "✓" else "!"
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = rounded(if (good) ok else bad, 100)
                layoutParams = LinearLayout.LayoutParams(px(26), px(26)).apply { marginEnd = px(14) }
            })
            addView(label(title, subtitle), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            setOnClickListener { onClick() }
        }

    private fun smallButton(label: String, enabledState: Boolean, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 13.5f
        alpha = if (enabledState) 1f else 0.45f
        setTextColor(accent)
        background = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setStroke((1.5f * dp).toInt().coerceAtLeast(1), accent)
            cornerRadius = 12 * dp
        }
        setOnClickListener { onClick() }
    }

    private fun bigButton(label: String, primary: Boolean, onClick: () -> Unit) = Button(this).apply {
        this.text = label
        isAllCaps = false
        textSize = 15f
        setTextColor(if (primary) (if (dark) Color.BLACK else Color.WHITE) else accent)
        background = if (primary) rounded(accent, 14) else GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setStroke(px(2), accent)
            cornerRadius = 14 * dp
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, px(52)
        ).apply { topMargin = px(6); bottomMargin = px(6) }
        setOnClickListener { onClick() }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val REQ_SYNC_LOCATION = 3
    }
}
