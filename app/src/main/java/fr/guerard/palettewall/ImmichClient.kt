package fr.guerard.palettewall

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

data class ImmichAsset(
    val id: String,
    val checksum: String?,
    val width: Int,
    val height: Int,
    val orientation: Int,
)

data class SyncResult(
    val totalLocal: Int,
    val alreadyFavourite: Int,
    val synced: Int,
    val notOnServer: Int,
    val error: String? = null,
)

/**
 * Minimal pure-SDK REST client for Immich favourites and local-to-Immich
 * favourite syncing by SHA-1 content checksum.
 */
object ImmichClient {
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 25_000
    private const val MAX_PAGES = 30
    private const val PAGE_SIZE = 500
    private const val CACHE_TTL_MS = 15 * 60_000L
    private const val MAX_CACHED_IMAGES = 5
    private const val FAVS_FILE = "immich_favs.json"
    private const val CACHE_DIR = "immich_cache"

    fun normalizeBaseUrl(raw: String): String {
        var u = raw.trim()
        if (u.isEmpty()) return ""
        if (!u.startsWith("http://", ignoreCase = true) && !u.startsWith("https://", ignoreCase = true)) {
            u = "https://$u"
        }
        while (u.endsWith("/")) u = u.dropLast(1)
        if (u.endsWith("/api", ignoreCase = true)) {
            u = u.dropLast(4)
            while (u.endsWith("/")) u = u.dropLast(1)
        }
        return u
    }

    fun fetchFavourites(rawUrl: String, apiKey: String): Result<List<ImmichAsset>> {
        val base = normalizeBaseUrl(rawUrl)
        val key = apiKey.trim()
        if (base.isEmpty() || key.isEmpty()) {
            return Result.failure(IllegalArgumentException("Server URL and API key are required"))
        }
        return runCatching {
            val results = ArrayList<ImmichAsset>()
            val seenIds = HashSet<String>()
            var page = 1
            var cursor: String? = null

            for (i in 0 until MAX_PAGES) {
                val body = JSONObject().apply {
                    put("isFavorite", true)
                    put("type", "IMAGE")
                    put("withExif", true)
                    put("size", PAGE_SIZE)
                    if (cursor != null) {
                        put("cursor", cursor)
                    } else {
                        put("page", page)
                    }
                }
                val (code, text) = postJson("$base/api/search/metadata", key, body)
                if (code == 401 || code == 403) {
                    throw IllegalStateException("Invalid API key or missing asset.read permission")
                }
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code")
                }
                val root = JSONObject(text)
                val assetsObj = root.optJSONObject("assets") ?: break
                val items = assetsObj.optJSONArray("items") ?: break
                if (items.length() == 0) break

                for (j in 0 until items.length()) {
                    val item = items.optJSONObject(j) ?: continue
                    if (item.optBoolean("isTrashed", false) || item.optBoolean("isOffline", false)) continue
                    if (item.optString("type", "IMAGE") != "IMAGE") continue
                    val id = item.optString("id", "").trim()
                    if (id.isEmpty() || !seenIds.add(id)) continue

                    val checksum = item.optString("checksum", "").trim().takeIf { it.isNotEmpty() && it != "null" }
                    val exif = item.optJSONObject("exifInfo")
                    val w = exif?.optInt("exifImageWidth", 0)?.takeIf { it > 0 } ?: item.optInt("width", 0)
                    val h = exif?.optInt("exifImageHeight", 0)?.takeIf { it > 0 } ?: item.optInt("height", 0)
                    val orientStr = exif?.optString("orientation", "")?.trim() ?: ""
                    val orientation = if (orientStr in ROTATED_ORIENTATIONS) 90 else 0
                    results += ImmichAsset(id, checksum, w, h, orientation)
                }

                val nextCursor = assetsObj.optString("nextCursor", "").trim()
                    .takeIf { it.isNotEmpty() && it != "null" }
                val nextPageStr = assetsObj.optString("nextPage", "").trim()
                    .takeIf { it.isNotEmpty() && it != "null" }
                when {
                    nextCursor != null -> cursor = nextCursor
                    nextPageStr != null -> {
                        val parsed = nextPageStr.toIntOrNull() ?: break
                        if (parsed <= page) break
                        page = parsed
                    }
                    else -> break
                }
            }
            results
        }
    }

    private fun favsFile(c: Context) = File(c.cacheDir, FAVS_FILE)
    private fun imageCacheDir(c: Context) = File(c.cacheDir, CACHE_DIR)

    fun loadCachedFavourites(c: Context): List<ImmichAsset> = runCatching {
        val f = favsFile(c)
        if (!f.exists()) return emptyList()
        val arr = JSONArray(f.readText())
        buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "").trim()
                if (id.isEmpty()) continue
                val checksum = o.optString("c", "").takeIf { it.isNotEmpty() }
                add(ImmichAsset(id, checksum, o.optInt("w", 0), o.optInt("h", 0), o.optInt("o", 0)))
            }
        }
    }.getOrDefault(emptyList())

    fun saveCachedFavourites(c: Context, items: List<ImmichAsset>) {
        runCatching {
            val arr = JSONArray()
            for (a in items) {
                arr.put(JSONObject().apply {
                    put("id", a.id)
                    if (!a.checksum.isNullOrEmpty()) put("c", a.checksum)
                    put("w", a.width)
                    put("h", a.height)
                    put("o", a.orientation)
                })
            }
            val target = favsFile(c)
            val tmp = File(c.cacheDir, "$FAVS_FILE.tmp")
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(target)) {
                target.writeText(arr.toString())
                tmp.delete()
            }
            Prefs.setImmichSyncedAt(c, System.currentTimeMillis())
        }.onFailure { Log.w(TAG, "Could not save Immich favourites cache", it) }
    }

    fun clearCache(c: Context) {
        runCatching { favsFile(c).delete() }
        runCatching { imageCacheDir(c).deleteRecursively() }
        Prefs.setImmichSyncedAt(c, 0L)
    }

    fun refreshFavouritesIfStale(c: Context, force: Boolean = false): Result<List<ImmichAsset>> {
        val cached = loadCachedFavourites(c)
        val age = System.currentTimeMillis() - Prefs.immichSyncedAt(c)
        if (!force && cached.isNotEmpty() && age in 0 until CACHE_TTL_MS) {
            return Result.success(cached)
        }
        val res = fetchFavourites(Prefs.immichUrl(c), Prefs.immichApiKey(c))
        res.onSuccess { saveCachedFavourites(c, it) }
        return res
    }

    fun downloadImageToFile(c: Context, assetId: String): File? {
        val base = normalizeBaseUrl(Prefs.immichUrl(c))
        val key = Prefs.immichApiKey(c).trim()
        if (base.isEmpty() || key.isEmpty()) return null

        val dir = imageCacheDir(c).apply { if (!exists()) mkdirs() }
        val safeName = assetId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val target = File(dir, "$safeName.img")
        if (target.exists() && target.length() > 0L) {
            target.setLastModified(System.currentTimeMillis())
            return target
        }

        val encoded = URLEncoder.encode(assetId, "UTF-8")
        val urls = listOf(
            "$base/api/assets/$encoded/thumbnail?size=preview&edited=true",
            "$base/api/assets/$encoded/original"
        )
        for (url in urls) {
            val tmp = File(dir, "$safeName.tmp")
            val ok = downloadUrl(url, key, tmp)
            if (ok && tmp.length() > 0L) {
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                pruneImageCache(dir)
                return target
            }
            tmp.delete()
        }
        return null
    }

    private fun pruneImageCache(dir: File) {
        runCatching {
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".img") } ?: return
            if (files.size <= MAX_CACHED_IMAGES) return
            files.sortedByDescending { it.lastModified() }.drop(MAX_CACHED_IMAGES).forEach { it.delete() }
        }
    }

    fun findAssetByChecksum(
        base: String,
        apiKey: String,
        sha1Base64: String,
        sha1Hex: String,
    ): Pair<String, Boolean>? {
        for (candidate in listOf(sha1Base64, sha1Hex)) {
            val body = JSONObject().apply {
                put("checksum", candidate)
                put("size", 1)
            }
            val (code, text) = runCatching { postJson("$base/api/search/metadata", apiKey, body) }
                .getOrNull() ?: continue
            if (code !in 200..299) continue
            val items = runCatching { JSONObject(text).optJSONObject("assets")?.optJSONArray("items") }.getOrNull()
                ?: continue
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                if (item.optBoolean("isTrashed", false)) continue
                val id = item.optString("id", "").trim()
                if (id.isNotEmpty()) {
                    return id to item.optBoolean("isFavorite", false)
                }
            }
        }
        return null
    }

    fun markFavourites(base: String, apiKey: String, assetIds: List<String>): Result<Int> = runCatching {
        var updated = 0
        for (chunk in assetIds.chunked(100)) {
            val body = JSONObject().apply {
                put("ids", JSONArray(chunk))
                put("isFavorite", true)
            }
            val code = putJson("$base/api/assets", apiKey, body)
            if (code == 403) {
                throw IllegalStateException("API key needs asset.update permission")
            }
            if (code == 401) {
                throw IllegalStateException("Invalid API key")
            }
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code while updating favourites")
            }
            updated += chunk.size
        }
        updated
    }

    fun syncLocalFavouritesToImmich(c: Context): SyncResult {
        if (!Prefs.immichConfigured(c)) {
            return SyncResult(0, 0, 0, 0, error = "Configure Immich first")
        }
        val base = normalizeBaseUrl(Prefs.immichUrl(c))
        val key = Prefs.immichApiKey(c).trim()

        val favs = fetchFavourites(base, key).getOrElse { e ->
            return SyncResult(0, 0, 0, 0, error = e.message ?: e.javaClass.simpleName)
        }
        saveCachedFavourites(c, favs)
        val favChecksums = favs.mapNotNull { it.checksum }.toHashSet()

        val localIds = runCatching { Wallpapers.localFavouriteIds(c) }.getOrElse { e ->
            return SyncResult(0, 0, 0, 0, error = e.message ?: "Cannot read local favourites")
        }

        var alreadyFav = 0
        var notOnServer = 0
        val toMark = ArrayList<String>()
        val contentUri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val buf = ByteArray(8 * 1024)

        // The untouched file, GPS included, as Immich hashed it; plain reads have the
        // location blanked out unless the app holds ACCESS_MEDIA_LOCATION.
        val original = c.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!original) Log.w(TAG, "Sync without photo location access: geotagged photos won't match")

        for (id in localIds) {
            val plain = ContentUris.withAppendedId(contentUri, id)
            val uri = if (original) runCatching { MediaStore.setRequireOriginal(plain) }.getOrDefault(plain) else plain
            val digest = runCatching {
                val md = MessageDigest.getInstance("SHA-1")
                c.contentResolver.openInputStream(uri)?.use { stream ->
                    while (true) {
                        val n = stream.read(buf)
                        if (n <= 0) break
                        md.update(buf, 0, n)
                    }
                    md.digest()
                }
            }.getOrNull()
            if (digest == null) {
                notOnServer++
                continue
            }
            val b64 = Base64.encodeToString(digest, Base64.NO_WRAP)
            val hex = digest.joinToString("") { "%02x".format(it) }
            if (b64 in favChecksums || hex in favChecksums) {
                alreadyFav++
                continue
            }
            val match = findAssetByChecksum(base, key, b64, hex)
            when {
                match == null -> notOnServer++
                match.second -> alreadyFav++
                else -> toMark += match.first
            }
        }

        if (toMark.isNotEmpty()) {
            val distinctToMark = toMark.distinct()
            markFavourites(base, key, distinctToMark).getOrElse { e ->
                return SyncResult(
                    localIds.size, alreadyFav, 0, notOnServer,
                    error = e.message ?: e.javaClass.simpleName
                )
            }
            fetchFavourites(base, key).onSuccess { saveCachedFavourites(c, it) }
            return SyncResult(localIds.size, alreadyFav, distinctToMark.size, notOnServer, null)
        }
        return SyncResult(localIds.size, alreadyFav, 0, notOnServer, null)
    }

    private fun postJson(url: String, apiKey: String, body: JSONObject): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("x-api-key", apiKey)
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
        }
        return try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            code to text
        } finally {
            conn.disconnect()
        }
    }

    private fun putJson(url: String, apiKey: String, body: JSONObject): Int {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("x-api-key", apiKey)
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
        }
        return try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            conn.responseCode
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadUrl(url: String, apiKey: String, dest: File): Boolean = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("x-api-key", apiKey)
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "Immich download HTTP $code")
                return false
            }
            conn.inputStream.use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            true
        } finally {
            conn.disconnect()
        }
    }.onFailure { Log.w(TAG, "Immich download failed", it) }.getOrDefault(false)

    private val ROTATED_ORIENTATIONS = setOf("5", "6", "7", "8", "90", "270")
}
