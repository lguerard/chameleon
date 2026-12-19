package fr.guerard.palettewall

import android.app.WallpaperManager
import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import kotlin.math.max
import kotlin.math.roundToInt

const val TAG = "Chameleon"

object Prefs {
    const val TRIGGER_HOME_AUTO = 0
    @Deprecated("Migrated to TRIGGER_HOME_PILL")
    const val TRIGGER_UNLOCK_ONLY = 1
    const val TRIGGER_NOTIFICATION = 2
    const val TRIGGER_HOME_PILL = 3

    const val SOURCE_LOCAL = 0
    const val SOURCE_IMMICH_FAVS = 1
    const val SOURCE_BOTH_FAVS = 2

    private const val FILE = "settings"
    private const val KEY_PREFS_VERSION = "prefs_version"
    private const val PREFS_VERSION = 2
    private const val KEY_INTERVAL_MIN = "interval_min"
    private const val KEY_LAST_CHANGE = "last_change"
    private const val KEY_LAST_ID = "last_id"
    private const val KEY_LAST_KEY = "last_key"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_LOCK_TOO = "lock_too"
    private const val KEY_ICONS_TOO = "icons_too"
    private const val KEY_QUEUE = "queue"
    private const val KEY_HIDE_FLASH = "hide_flash"
    private const val KEY_PALETTE_PENDING = "palette_pending"
    private const val KEY_PALETTE_RETRIES = "palette_retries"
    private const val KEY_TRIGGER_MODE = "trigger_mode"
    private const val KEY_SOURCE_MODE = "source_mode"
    private const val KEY_ALBUM_FILTER = "album_filter"
    private const val KEY_PORTRAIT_ONLY = "portrait_only"
    private const val KEY_PALETTE_INDEX = "palette_index"
    private const val KEY_EXCLUDED = "excluded_ids"
    private const val KEY_HISTORY = "history_ids"
    private const val KEY_PALETTE_ACTIVITY = "palette_activity_class"
    private const val KEY_IMMICH_URL = "immich_url"
    private const val KEY_IMMICH_API_KEY = "immich_api_key"
    private const val KEY_IMMICH_SYNCED_AT = "immich_synced_at"
    private const val MAX_HISTORY = 20

    private fun p(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun migrateIfNeeded(c: Context) {
        val prefs = p(c)
        if (prefs.getInt(KEY_PREFS_VERSION, 1) >= PREFS_VERSION) return
        val cur = prefs.getInt(KEY_TRIGGER_MODE, TRIGGER_HOME_AUTO)
        val editor = prefs.edit().putInt(KEY_PREFS_VERSION, PREFS_VERSION)
        @Suppress("DEPRECATION")
        if (cur == TRIGGER_HOME_AUTO || cur == TRIGGER_UNLOCK_ONLY) {
            editor.putInt(KEY_TRIGGER_MODE, TRIGGER_HOME_PILL)
        }
        editor.apply()
    }

    fun intervalMinutes(c: Context) = p(c).getInt(KEY_INTERVAL_MIN, 120).coerceAtLeast(1)
    fun setIntervalMinutes(c: Context, v: Int) = p(c).edit().putInt(KEY_INTERVAL_MIN, v.coerceAtLeast(1)).apply()

    fun enabled(c: Context) = p(c).getBoolean(KEY_ENABLED, true)
    fun setEnabled(c: Context, v: Boolean) = p(c).edit().putBoolean(KEY_ENABLED, v).apply()

    fun lockToo(c: Context) = p(c).getBoolean(KEY_LOCK_TOO, false)
    fun setLockToo(c: Context, v: Boolean) = p(c).edit().putBoolean(KEY_LOCK_TOO, v).apply()

    fun iconsToo(c: Context) = p(c).getBoolean(KEY_ICONS_TOO, true)
    fun setIconsToo(c: Context, v: Boolean) = p(c).edit().putBoolean(KEY_ICONS_TOO, v).apply()

    fun hideFlash(c: Context) = p(c).getBoolean(KEY_HIDE_FLASH, true)
    fun setHideFlash(c: Context, v: Boolean) = p(c).edit().putBoolean(KEY_HIDE_FLASH, v).apply()

    fun triggerMode(c: Context): Int = when (val v = p(c).getInt(KEY_TRIGGER_MODE, TRIGGER_HOME_PILL)) {
        TRIGGER_HOME_AUTO, TRIGGER_NOTIFICATION, TRIGGER_HOME_PILL -> v
        else -> TRIGGER_HOME_PILL
    }

    fun setTriggerMode(c: Context, v: Int) {
        val valid = when (v) {
            TRIGGER_HOME_AUTO, TRIGGER_NOTIFICATION, TRIGGER_HOME_PILL -> v
            else -> TRIGGER_HOME_PILL
        }
        p(c).edit().putInt(KEY_TRIGGER_MODE, valid).apply()
    }

    fun sourceMode(c: Context): Int = p(c).getInt(KEY_SOURCE_MODE, SOURCE_LOCAL).coerceIn(0, 2)
    fun setSourceMode(c: Context, v: Int) = p(c).edit().putInt(KEY_SOURCE_MODE, v.coerceIn(0, 2)).apply()

    fun immichUrl(c: Context): String = p(c).getString(KEY_IMMICH_URL, "")?.trim() ?: ""
    fun setImmichUrl(c: Context, v: String) =
        p(c).edit().putString(KEY_IMMICH_URL, ImmichClient.normalizeBaseUrl(v)).apply()

    fun immichApiKey(c: Context): String = p(c).getString(KEY_IMMICH_API_KEY, "")?.trim() ?: ""
    fun setImmichApiKey(c: Context, v: String) =
        p(c).edit().putString(KEY_IMMICH_API_KEY, v.trim()).apply()

    fun immichConfigured(c: Context): Boolean = immichUrl(c).isNotBlank() && immichApiKey(c).isNotBlank()

    fun immichSyncedAt(c: Context): Long = p(c).getLong(KEY_IMMICH_SYNCED_AT, 0L)
    fun setImmichSyncedAt(c: Context, v: Long) = p(c).edit().putLong(KEY_IMMICH_SYNCED_AT, v).apply()

    fun albumFilter(c: Context): String? =
        p(c).getString(KEY_ALBUM_FILTER, null)?.takeIf { it.isNotBlank() }

    fun setAlbumFilter(c: Context, v: String?) =
        p(c).edit().putString(KEY_ALBUM_FILTER, v?.takeIf { it.isNotBlank() }).apply()

    fun portraitOnly(c: Context) = p(c).getBoolean(KEY_PORTRAIT_ONLY, false)
    fun setPortraitOnly(c: Context, v: Boolean) = p(c).edit().putBoolean(KEY_PORTRAIT_ONLY, v).apply()

    fun paletteIndex(c: Context) = p(c).getInt(KEY_PALETTE_INDEX, 0).coerceIn(0, 3)
    fun setPaletteIndex(c: Context, v: Int) = p(c).edit().putInt(KEY_PALETTE_INDEX, v.coerceIn(0, 3)).apply()

    fun paletteActivityClass(c: Context): String? =
        p(c).getString(KEY_PALETTE_ACTIVITY, null)?.takeIf { it.isNotBlank() }

    fun setPaletteActivityClass(c: Context, v: String?) =
        p(c).edit().putString(KEY_PALETTE_ACTIVITY, v?.takeIf { it.isNotBlank() }).apply()

    fun lastChange(c: Context) = p(c).getLong(KEY_LAST_CHANGE, 0L)
    fun lastId(c: Context) = p(c).getLong(KEY_LAST_ID, -1L)

    fun lastKey(c: Context): String? =
        p(c).getString(KEY_LAST_KEY, null)?.takeIf { it.isNotBlank() }
            ?: lastId(c).takeIf { it >= 0L }?.toString()

    fun markChanged(c: Context, key: String, recordPrevious: Boolean = true) {
        val prev = lastKey(c)
        val editor = p(c).edit()
            .putLong(KEY_LAST_CHANGE, System.currentTimeMillis())
            .putString(KEY_LAST_KEY, key)
            .putLong(KEY_LAST_ID, key.toLongOrNull() ?: -1L)
        if (recordPrevious && prev != null && prev != key) {
            val curHistory = historyKeys(c)
            if (curHistory.firstOrNull() != prev) {
                editor.putString(KEY_HISTORY, (listOf(prev) + curHistory).take(MAX_HISTORY).joinToString(","))
            }
        }
        editor.apply()
    }

    /** Upcoming photos (local numeric IDs or "immich:<uuid>"), shuffled with no repeats. */
    fun queueKeys(c: Context): List<String> =
        (p(c).getString(KEY_QUEUE, "") ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }

    fun setQueueKeys(c: Context, keys: List<String>) =
        p(c).edit().putString(KEY_QUEUE, keys.joinToString(",")).apply()

    fun queue(c: Context): List<Long> = queueKeys(c).mapNotNull { it.toLongOrNull() }
    fun setQueue(c: Context, ids: List<Long>) = setQueueKeys(c, ids.map { it.toString() })

    fun excludedKeys(c: Context): Set<String> =
        (p(c).getString(KEY_EXCLUDED, "") ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    fun excludeKey(c: Context, key: String) {
        if (key.isBlank()) return
        val nextExcluded = excludedKeys(c) + key
        val nextQueue = queueKeys(c).filter { it != key }
        val nextHistory = historyKeys(c).filter { it != key }
        p(c).edit()
            .putString(KEY_EXCLUDED, nextExcluded.joinToString(","))
            .putString(KEY_QUEUE, nextQueue.joinToString(","))
            .putString(KEY_HISTORY, nextHistory.joinToString(","))
            .apply()
    }

    fun clearExcluded(c: Context) =
        p(c).edit().putString(KEY_EXCLUDED, "").apply()

    fun historyKeys(c: Context): List<String> =
        (p(c).getString(KEY_HISTORY, "") ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }

    fun popHistoryKey(c: Context): String? {
        val cur = historyKeys(c)
        if (cur.isEmpty()) return null
        p(c).edit().putString(KEY_HISTORY, cur.drop(1).joinToString(",")).apply()
        return cur.first()
    }

    /** The wallpaper changed while the screen was off; colours still to update. */
    fun palettePending(c: Context) = p(c).getBoolean(KEY_PALETTE_PENDING, false)
    fun setPalettePending(c: Context, v: Boolean) =
        p(c).edit().putBoolean(KEY_PALETTE_PENDING, v).putInt(KEY_PALETTE_RETRIES, 0).apply()

    fun paletteRetries(c: Context) = p(c).getInt(KEY_PALETTE_RETRIES, 0)
    fun setPaletteRetries(c: Context, v: Int) =
        p(c).edit().putInt(KEY_PALETTE_RETRIES, v.coerceAtLeast(0)).apply()

    fun isDue(c: Context): Boolean =
        System.currentTimeMillis() - lastChange(c) >= intervalMinutes(c) * 60_000L
}

object Wallpapers {
    const val IMMICH_PREFIX = "immich:"

    /** Gallery albums and how many images each contains, sorted alphabetically. */
    fun albums(c: Context): List<Pair<String, Int>> {
        val counts = LinkedHashMap<String, Int>()
        val uri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        c.contentResolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cur ->
            val col = cur.getColumnIndexOrThrow(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
            while (cur.moveToNext()) {
                val name = cur.getString(col)?.trim()
                if (!name.isNullOrEmpty()) {
                    counts[name] = (counts[name] ?: 0) + 1
                }
            }
        }
        return counts.entries.map { it.key to it.value }.sortedBy { it.first.lowercase() }
    }

    /** All local Gallery favourite image IDs (ignoring album/portrait/exclusion filters). */
    fun localFavouriteIds(c: Context): List<Long> {
        val ids = mutableListOf<Long>()
        val uri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        c.contentResolver.query(
            uri,
            arrayOf(MediaStore.Images.Media._ID),
            "${MediaStore.MediaColumns.IS_FAVORITE} = 1",
            null,
            null
        )?.use { cur ->
            val idCol = cur.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            while (cur.moveToNext()) ids += cur.getLong(idCol)
        }
        return ids
    }

    private fun isPortrait(w: Int, h: Int, orientation: Int): Boolean {
        val rotated = orientation == 90 || orientation == 270
        val effW = if (rotated) h else w
        val effH = if (rotated) w else h
        return effW <= 0 || effH <= 0 || effH >= effW
    }

    /** Candidate photo keys ("<mediaStoreId>" or "immich:<uuid>") matching source, orientation, and exclusions. */
    fun candidateKeys(c: Context, allowNetwork: Boolean = false): List<String> {
        val mode = Prefs.sourceMode(c)
        val excluded = Prefs.excludedKeys(c)
        val portraitOnly = Prefs.portraitOnly(c)

        fun localCandidates(favouritesOnly: Boolean): List<String> {
            val album = if (favouritesOnly) null else Prefs.albumFilter(c)
            val selection = if (album == null) {
                "${MediaStore.MediaColumns.IS_FAVORITE} = 1"
            } else {
                "${MediaStore.MediaColumns.BUCKET_DISPLAY_NAME} = ?"
            }
            val args = if (album == null) null else arrayOf(album)
            val all = mutableListOf<String>()
            val portraits = mutableListOf<String>()
            val uri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            runCatching {
                c.contentResolver.query(
                    uri,
                    arrayOf(
                        MediaStore.Images.Media._ID,
                        MediaStore.MediaColumns.WIDTH,
                        MediaStore.MediaColumns.HEIGHT,
                        MediaStore.MediaColumns.ORIENTATION
                    ),
                    selection,
                    args,
                    null
                )?.use { cur ->
                    val idCol = cur.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                    val wCol = cur.getColumnIndexOrThrow(MediaStore.MediaColumns.WIDTH)
                    val hCol = cur.getColumnIndexOrThrow(MediaStore.MediaColumns.HEIGHT)
                    val oCol = cur.getColumnIndexOrThrow(MediaStore.MediaColumns.ORIENTATION)
                    while (cur.moveToNext()) {
                        val key = cur.getLong(idCol).toString()
                        if (key in excluded) continue
                        all += key
                        if (portraitOnly && isPortrait(cur.getInt(wCol), cur.getInt(hCol), cur.getInt(oCol))) {
                            portraits += key
                        }
                    }
                }
            }.onFailure { Log.w(TAG, "Local candidate query failed", it) }
            if (!portraitOnly) return all
            if (portraits.isNotEmpty()) return portraits
            if (all.isNotEmpty()) {
                Log.w(TAG, "No local portrait photos matched; falling back to all ${all.size} candidates")
            }
            return all
        }

        fun immichCandidates(): List<String> {
            if (!Prefs.immichConfigured(c)) return emptyList()
            val assets = if (allowNetwork) {
                ImmichClient.refreshFavouritesIfStale(c).getOrElse {
                    Log.w(TAG, "Immich refresh failed; using cached list", it)
                    ImmichClient.loadCachedFavourites(c)
                }
            } else {
                ImmichClient.loadCachedFavourites(c)
            }
            val all = mutableListOf<String>()
            val portraits = mutableListOf<String>()
            for (a in assets) {
                val key = "$IMMICH_PREFIX${a.id}"
                if (key in excluded) continue
                all += key
                if (portraitOnly && isPortrait(a.width, a.height, a.orientation)) {
                    portraits += key
                }
            }
            if (!portraitOnly) return all
            if (portraits.isNotEmpty()) return portraits
            if (all.isNotEmpty()) {
                Log.w(TAG, "No Immich portrait photos matched; falling back to all ${all.size} candidates")
            }
            return all
        }

        return when (mode) {
            Prefs.SOURCE_IMMICH_FAVS -> immichCandidates()
            Prefs.SOURCE_BOTH_FAVS -> localCandidates(favouritesOnly = true) + immichCandidates()
            else -> localCandidates(favouritesOnly = false)
        }
    }

    /** Backwards-compatible alias for local candidate IDs. */
    fun candidateIds(c: Context): List<Long> =
        candidateKeys(c, allowNetwork = false).mapNotNull { it.toLongOrNull() }

    /** Backwards-compatible alias for candidate IDs. */
    fun favouriteIds(c: Context): List<Long> = candidateIds(c)

    /** Returns (shown in current round, total candidates). */
    fun queueProgress(c: Context): Pair<Int, Int> {
        val candidates = candidateKeys(c, allowNetwork = false)
        val total = candidates.size
        if (total == 0) return 0 to 0
        val set = candidates.toSet()
        val remaining = Prefs.queueKeys(c).count { it in set }
        val shown = (total - remaining).coerceIn(0, total)
        return shown to total
    }

    /**
     * Sets the next candidate photo from a shuffled queue: every photo is shown once
     * before any repeats, and additions, removals, or exclusions are picked up.
     * Returns the key set, or null.
     */
    fun setNextFavourite(c: Context): String? {
        val keys = candidateKeys(c, allowNetwork = true)
        if (keys.isEmpty()) {
            Log.w(TAG, "No matching photos found (permission/Immich missing, or none available)")
            return null
        }
        val current = keys.toSet()
        var queue = Prefs.queueKeys(c).filter { it in current }
        if (queue.isEmpty()) {
            val last = Prefs.lastKey(c)
            queue = keys.shuffled()
            // Don't start the new round with the picture that ended the last one.
            if (queue.size > 1 && queue.first() == last) queue = queue.drop(1) + last
        }

        val maxAttempts = minOf(3, queue.size)
        for (idx in 0 until maxAttempts) {
            val candidate = queue[idx]
            if (setFromKey(c, candidate)) {
                val remaining = queue.toMutableList().also { it.removeAt(idx) }
                Prefs.setQueueKeys(c, remaining)
                Prefs.markChanged(c, candidate)
                return candidate
            }
        }
        Log.w(TAG, "Could not load any of the next $maxAttempts queued photos; keeping queue intact")
        return null
    }

    /** Restores the most recent previous wallpaper from history and puts the skipped one back in queue. */
    fun setPreviousWallpaper(c: Context): String? {
        val excluded = Prefs.excludedKeys(c)
        val currentKey = Prefs.lastKey(c)
        while (true) {
            val prevKey = Prefs.popHistoryKey(c) ?: return null
            if (prevKey in excluded) continue
            if (prevKey.startsWith(IMMICH_PREFIX)) {
                if (!Prefs.immichConfigured(c)) continue
            } else {
                val prevId = prevKey.toLongOrNull() ?: continue
                if (!existsInMediaStore(c, prevId)) continue
            }
            if (setFromKey(c, prevKey)) {
                if (currentKey != null && currentKey != prevKey && currentKey !in excluded) {
                    val q = Prefs.queueKeys(c)
                    if (q.firstOrNull() != currentKey) Prefs.setQueueKeys(c, listOf(currentKey) + q)
                }
                Prefs.markChanged(c, prevKey, recordPrevious = false)
                return prevKey
            }
        }
    }

    /** Excludes the current wallpaper locally and advances to the next photo. */
    fun excludeCurrentAndNext(c: Context): String? {
        val cur = Prefs.lastKey(c)
        if (cur != null) Prefs.excludeKey(c, cur)
        return setNextFavourite(c)
    }

    private fun existsInMediaStore(c: Context, id: Long): Boolean {
        val uri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        return c.contentResolver.query(
            uri,
            arrayOf(MediaStore.Images.Media._ID),
            "${MediaStore.Images.Media._ID} = ?",
            arrayOf(id.toString()),
            null
        )?.use { it.moveToFirst() } == true
    }

    private fun setFromKey(c: Context, key: String): Boolean {
        if (key.startsWith(IMMICH_PREFIX)) {
            val assetId = key.removePrefix(IMMICH_PREFIX)
            val file = ImmichClient.downloadImageToFile(c, assetId) ?: return false
            return setFromSource(c, ImageDecoder.createSource(file), key)
        }
        val id = key.toLongOrNull() ?: return false
        val uri = ContentUris.withAppendedId(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), id
        )
        return setFromSource(c, ImageDecoder.createSource(c.contentResolver, uri), uri.toString())
    }

    private fun setFromSource(c: Context, source: ImageDecoder.Source, label: String): Boolean = try {
        val t0 = SystemClock.elapsedRealtime()
        // Full physical screen size (including status and navigation bars), in portrait.
        val display = c.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val real = DisplayMetrics().also { @Suppress("DEPRECATION") display.getRealMetrics(it) }
        val screenW = minOf(real.widthPixels, real.heightPixels)
        val screenH = maxOf(real.widthPixels, real.heightPixels)

        // Decode at roughly screen resolution; ImageDecoder applies EXIF rotation itself.
        val decoded: Bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val sample = max(1, minOf(info.size.width / screenW, info.size.height / screenH))
            decoder.setTargetSampleSize(sample)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }

        // Zoom to fill: cut the centre to the screen's shape, then scale to the exact
        // screen size, so One UI has nothing left to fit or letterbox.
        val crop = centreCrop(decoded.width, decoded.height, screenW, screenH)
        val cropped = Bitmap.createBitmap(decoded, crop.left, crop.top, crop.width(), crop.height())
        val filled = Bitmap.createScaledBitmap(cropped, screenW, screenH, true)

        val wm = WallpaperManager.getInstance(c)
        var which = WallpaperManager.FLAG_SYSTEM
        if (Prefs.lockToo(c)) which = which or WallpaperManager.FLAG_LOCK
        wm.setBitmap(filled, null, true, which)

        // Kept (downscaled <= 1080px tall) for the overlay and in-app preview.
        runCatching {
            val previewH = minOf(filled.height, 1080)
            val previewW = max(1, (filled.width * (previewH.toFloat() / filled.height)).roundToInt())
            val previewBmp = if (previewH < filled.height) {
                Bitmap.createScaledBitmap(filled, previewW, previewH, true)
            } else {
                filled
            }
            try {
                previewFile(c).outputStream().use { previewBmp.compress(Bitmap.CompressFormat.JPEG, 82, it) }
            } finally {
                if (previewBmp !== filled) previewBmp.recycle()
            }
        }
        listOf(decoded, cropped, filled).distinct().forEach { it.recycle() }
        Log.i(TAG, "Wallpaper set from $label in ${SystemClock.elapsedRealtime() - t0} ms")
        true
    } catch (e: Exception) {
        Log.e(TAG, "Could not set wallpaper from $label", e)
        false
    }

    fun previewFile(c: Context) = java.io.File(c.cacheDir, "current_wallpaper.jpg")

    fun loadPreviewBitmap(c: Context, maxDim: Int): Bitmap? {
        val file = previewFile(c)
        if (!file.exists()) return null
        val limit = maxDim.coerceAtLeast(1)
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return null
            var sample = 1
            while (max(w, h) / sample > limit) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(file.path, opts)
        }.getOrNull()
    }

    /** The largest centred rectangle of the image that has the screen's aspect ratio. */
    private fun centreCrop(w: Int, h: Int, sw: Int, sh: Int): Rect {
        val target = sw.toFloat() / sh
        return if (w.toFloat() / h > target) {
            val cw = (h * target).toInt()
            val x = (w - cw) / 2
            Rect(x, 0, x + cw, h)
        } else {
            val ch = (w / target).toInt()
            val y = (h - ch) / 2
            Rect(0, y, w, y + ch)
        }
    }
}
