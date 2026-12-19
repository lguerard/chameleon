package fr.guerard.palettewall

import android.app.WallpaperManager
import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.net.Uri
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

    private const val FILE = "settings"
    private const val KEY_PREFS_VERSION = "prefs_version"
    private const val PREFS_VERSION = 2
    private const val KEY_INTERVAL_MIN = "interval_min"
    private const val KEY_LAST_CHANGE = "last_change"
    private const val KEY_LAST_ID = "last_id"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_LOCK_TOO = "lock_too"
    private const val KEY_ICONS_TOO = "icons_too"
    private const val KEY_QUEUE = "queue"
    private const val KEY_HIDE_FLASH = "hide_flash"
    private const val KEY_PALETTE_PENDING = "palette_pending"
    private const val KEY_PALETTE_RETRIES = "palette_retries"
    private const val KEY_TRIGGER_MODE = "trigger_mode"
    private const val KEY_ALBUM_FILTER = "album_filter"
    private const val KEY_PORTRAIT_ONLY = "portrait_only"
    private const val KEY_PALETTE_INDEX = "palette_index"
    private const val KEY_EXCLUDED = "excluded_ids"
    private const val KEY_HISTORY = "history_ids"
    private const val KEY_PALETTE_ACTIVITY = "palette_activity_class"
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

    fun markChanged(c: Context, id: Long, recordPrevious: Boolean = true) {
        val prev = lastId(c)
        val editor = p(c).edit()
            .putLong(KEY_LAST_CHANGE, System.currentTimeMillis())
            .putLong(KEY_LAST_ID, id)
        if (recordPrevious && prev >= 0L && prev != id) {
            val curHistory = history(c)
            if (curHistory.firstOrNull() != prev) {
                editor.putString(KEY_HISTORY, (listOf(prev) + curHistory).take(MAX_HISTORY).joinToString(","))
            }
        }
        editor.apply()
    }

    /** Upcoming photos, shuffled; every one is shown before any repeats. */
    fun queue(c: Context): List<Long> =
        p(c).getString(KEY_QUEUE, "")!!.split(',').mapNotNull { it.toLongOrNull() }
    fun setQueue(c: Context, ids: List<Long>) =
        p(c).edit().putString(KEY_QUEUE, ids.joinToString(",")).apply()

    fun excludedIds(c: Context): Set<Long> =
        p(c).getString(KEY_EXCLUDED, "")!!.split(',').mapNotNull { it.toLongOrNull() }.toSet()

    fun excludeId(c: Context, id: Long) {
        if (id < 0L) return
        val nextExcluded = excludedIds(c) + id
        val nextQueue = queue(c).filter { it != id }
        val nextHistory = history(c).filter { it != id }
        p(c).edit()
            .putString(KEY_EXCLUDED, nextExcluded.joinToString(","))
            .putString(KEY_QUEUE, nextQueue.joinToString(","))
            .putString(KEY_HISTORY, nextHistory.joinToString(","))
            .apply()
    }

    fun clearExcluded(c: Context) =
        p(c).edit().putString(KEY_EXCLUDED, "").apply()

    fun history(c: Context): List<Long> =
        p(c).getString(KEY_HISTORY, "")!!.split(',').mapNotNull { it.toLongOrNull() }

    fun pushHistory(c: Context, id: Long) {
        if (id < 0L) return
        val cur = history(c)
        if (cur.firstOrNull() == id) return
        p(c).edit().putString(KEY_HISTORY, (listOf(id) + cur).take(MAX_HISTORY).joinToString(",")).apply()
    }

    fun popHistory(c: Context): Long? {
        val cur = history(c)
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

    /** IDs of candidate photos matching the configured source, orientation, and exclusion list. */
    fun candidateIds(c: Context): List<Long> {
        val album = Prefs.albumFilter(c)
        val selection = if (album == null) {
            "${MediaStore.MediaColumns.IS_FAVORITE} = 1"
        } else {
            "${MediaStore.MediaColumns.BUCKET_DISPLAY_NAME} = ?"
        }
        val args = if (album == null) null else arrayOf(album)
        val excluded = Prefs.excludedIds(c)
        val portraitOnly = Prefs.portraitOnly(c)

        val allIds = mutableListOf<Long>()
        val portraitIds = mutableListOf<Long>()
        val uri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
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
                val id = cur.getLong(idCol)
                if (id in excluded) continue
                allIds += id
                if (portraitOnly) {
                    val w = cur.getInt(wCol)
                    val h = cur.getInt(hCol)
                    val orientation = cur.getInt(oCol)
                    val rotated = orientation == 90 || orientation == 270
                    val effW = if (rotated) h else w
                    val effH = if (rotated) w else h
                    if (effW <= 0 || effH <= 0 || effH >= effW) {
                        portraitIds += id
                    }
                }
            }
        }

        if (!portraitOnly) return allIds
        if (portraitIds.isNotEmpty()) return portraitIds
        if (allIds.isNotEmpty()) {
            Log.w(TAG, "No portrait photos matched; falling back to all ${allIds.size} candidates")
        }
        return allIds
    }

    /** Backwards-compatible alias for candidate IDs. */
    fun favouriteIds(c: Context): List<Long> = candidateIds(c)

    /** Returns (shown in current round, total candidates). */
    fun queueProgress(c: Context): Pair<Int, Int> {
        val candidates = candidateIds(c)
        val total = candidates.size
        if (total == 0) return 0 to 0
        val set = candidates.toSet()
        val remaining = Prefs.queue(c).count { it in set }
        val shown = (total - remaining).coerceIn(0, total)
        return shown to total
    }

    /**
     * Sets the next candidate photo from a shuffled queue: every photo is shown once
     * before any repeats, and additions, removals, or exclusions are picked up.
     * Returns the ID set, or null.
     */
    fun setNextFavourite(c: Context): Long? {
        val ids = candidateIds(c)
        if (ids.isEmpty()) {
            Log.w(TAG, "No matching photos found (permission missing, or none available)")
            return null
        }
        val current = ids.toSet()
        var queue = Prefs.queue(c).filter { it in current }
        if (queue.isEmpty()) {
            val last = Prefs.lastId(c)
            queue = ids.shuffled()
            // Don't start the new round with the picture that ended the last one.
            if (queue.size > 1 && queue.first() == last) queue = queue.drop(1) + last
        }
        val id = queue.first()
        Prefs.setQueue(c, queue.drop(1))
        val uri = ContentUris.withAppendedId(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), id
        )
        return if (setFromUri(c, uri)) {
            Prefs.markChanged(c, id)
            id
        } else null
    }

    /** Restores the most recent previous wallpaper from history and puts the skipped one back in queue. */
    fun setPreviousWallpaper(c: Context): Long? {
        val candidates = candidateIds(c).toSet()
        val excluded = Prefs.excludedIds(c)
        val currentId = Prefs.lastId(c)
        while (true) {
            val prevId = Prefs.popHistory(c) ?: return null
            if (prevId in excluded) continue
            if (prevId !in candidates && !existsInMediaStore(c, prevId)) continue
            val uri = ContentUris.withAppendedId(
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), prevId
            )
            if (setFromUri(c, uri)) {
                if (currentId >= 0L && currentId != prevId && currentId !in excluded) {
                    val q = Prefs.queue(c)
                    if (q.firstOrNull() != currentId) Prefs.setQueue(c, listOf(currentId) + q)
                }
                Prefs.markChanged(c, prevId, recordPrevious = false)
                return prevId
            }
        }
    }

    /** Excludes the current wallpaper locally and advances to the next photo. */
    fun excludeCurrentAndNext(c: Context): Long? {
        val cur = Prefs.lastId(c)
        if (cur >= 0L) Prefs.excludeId(c, cur)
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

    private fun setFromUri(c: Context, uri: Uri): Boolean = try {
        val t0 = SystemClock.elapsedRealtime()
        // Full physical screen size (including status and navigation bars), in portrait.
        val display = c.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val real = DisplayMetrics().also { @Suppress("DEPRECATION") display.getRealMetrics(it) }
        val screenW = minOf(real.widthPixels, real.heightPixels)
        val screenH = maxOf(real.widthPixels, real.heightPixels)

        // Decode at roughly screen resolution; ImageDecoder applies EXIF rotation itself.
        val decoded: Bitmap = ImageDecoder.decodeBitmap(
            ImageDecoder.createSource(c.contentResolver, uri)
        ) { decoder, info, _ ->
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
        Log.i(TAG, "Wallpaper set from $uri in ${SystemClock.elapsedRealtime() - t0} ms")
        true
    } catch (e: Exception) {
        Log.e(TAG, "Could not set wallpaper from $uri", e)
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
