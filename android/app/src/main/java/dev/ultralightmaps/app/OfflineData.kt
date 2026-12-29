package dev.ultralightmaps.app

import android.content.Context
import org.json.JSONObject
import uniffi.ultralight_ffi.TrackCoordinate
import uniffi.ultralight_ffi.computeDemProfile
import uniffi.ultralight_ffi.importGpx
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class TrackBounds(
    val minLat: Double,
    val minLon: Double,
    val maxLat: Double,
    val maxLon: Double,
)

/** Скачанный на устройстве офлайн-пак (файл + манифест). */
data class DownloadedPackInfo(
    val id: String,
    val name: String,
    val trackName: String,
    val trackSha256: String,
    val createdAtMs: Long,
    val resolvedTiles: Int,
    val outputBytes: Long,
    val bufferM: Double,
    val maxZoom: Int,
    val file: File,
    val manifestFile: File,
)

data class OfflineMapData(
    val packFile: File,
    val usingExtractedPack: Boolean,
    val hasDownloadedPack: Boolean,
    val activePackId: String?,
    val styleJson: String,
    val styleJsonDark: String,
    val styleJsonOnline: String,
    val trackGeoJson: String,
    val bounds: TrackBounds,
    val trackName: String,
    val trackCoordinates: List<TrackCoordinate>,
    /** Сегменты активного трека (<trkseg>): паузы записей не соединяются линией. */
    val trackSegments: List<List<GeoPoint>>,
    val trackHash: String,
    val activeTrackId: String,
    val isImportedTrack: Boolean,
    val trackLengthM: Double,
    val elevationGainM: Double,
    val eleMinM: Double?,
    val eleMaxM: Double?,
    /** Высоты DEM (Terrarium z12) в точках трека; пусто, если DEM-тайлов нет. */
    val demProfile: List<Double>,
)

/**
 * Загрузка офлайн-пака и активного трека.
 *
 * Треки — [TrackLibrary]: встроенный из assets, несколько импортированных GPX и записей;
 * активный трек выбирается пользователем (SharedPreferences). GPX разбирается Rust-ядром.
 * Паки — встроенный (копируется в filesDir/packs/) и скачанные на устройстве
 * (filesDir/packs/dl-*.pmtiles + dl-*.json). Скачанный пак используется для активного
 * трека, если его track_sha256 совпадает с SHA-256 GPX; при нескольких — выбранный
 * пользователем (preferred_pack_<sha>) или самый новый.
 * Шрифты и спрайты MapLibre читает из assets через asset://...
 */
object OfflineDataLoader {
    private const val PACK_ASSET = "packs/caucasus-gorny-korol-180-corridor-5km.pmtiles"
    private const val PACK_FILE_NAME = "caucasus-gorny-korol-180-corridor-5km.pmtiles"
    private const val PACKS_DIR = "packs"
    private const val DOWNLOADED_PREFIX = "dl-"
    private const val STYLE_ASSET = "styles/offline_hiking.json"
    private const val STYLE_DARK_ASSET = "styles/offline_hiking_dark.json"
    private const val STYLE_ONLINE_ASSET = "styles/online_hiking.json"
    private const val PACK_URL_PLACEHOLDER = "__PACK_URL__"
    private const val GLYPHS_URL_PLACEHOLDER = "__GLYPHS_URL__"
    private const val SPRITE_URL_PLACEHOLDER = "__SPRITE_URL__"
    private const val DEM_URL_PLACEHOLDER = "__DEM_URL__"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("ultralight_prefs", Context.MODE_PRIVATE)

    fun packsDir(context: Context): File = File(context.filesDir, PACKS_DIR)

    fun downloadedPackFile(context: Context, id: String): File =
        File(packsDir(context), "$id.pmtiles")

    fun downloadedPackManifest(context: Context, id: String): File =
        File(packsDir(context), "$id.json")

    /** Уникальный id нового скачанного пака: dl-ГГГГММДД-ЧЧММСС-<8 симв. хэша трека>. */
    @Synchronized
    fun newUniquePackId(context: Context, trackSha256: String): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val base = "$DOWNLOADED_PREFIX$stamp-${trackSha256.take(8)}"
        var id = base
        var n = 2
        while (downloadedPackFile(context, id).exists() || downloadedPackManifest(context, id).exists()) {
            id = "$base-$n"
            n++
        }
        return id
    }

    /**
     * Переносит старый единственный пак `extracted-corridor.pmtiles` (+ .json) из первых
     * версий в формат dl-*.pmtiles/.json, чтобы он не потерялся после обновления.
     */
    @Synchronized
    private fun migrateLegacyPack(context: Context) {
        val dir = packsDir(context)
        val legacyFile = File(dir, "extracted-corridor.pmtiles")
        if (!legacyFile.isFile) return
        val legacyManifest = File(dir, "extracted-corridor.pmtiles.json")
        val old = if (legacyManifest.isFile) {
            runCatching { JSONObject(legacyManifest.readText()) }.getOrNull()
        } else {
            null
        }
        val trackSha = old?.optString("track_sha256").orEmpty()
        val id = newUniquePackId(context, trackSha)
        val target = downloadedPackFile(context, id)
        if (!legacyFile.renameTo(target)) {
            legacyFile.copyTo(target, overwrite = true)
            legacyFile.delete()
        }
        val json = JSONObject()
            .put("id", id)
            .put("name", "Пак (перенесён из старой версии)")
            .put("track_name", "Трек")
            .put("created_at", System.currentTimeMillis())
            .put("source_url", old?.optString("source_url").orEmpty())
            .put("track_sha256", trackSha)
            .put("buffer_m", old?.optDouble("buffer_m", 5000.0) ?: 5000.0)
            .put("min_zoom", old?.optInt("min_zoom", 0) ?: 0)
            .put("max_zoom", old?.optInt("max_zoom", 15) ?: 15)
            .put("requested_tiles", old?.optInt("requested_tiles", 0) ?: 0)
            .put("resolved_tiles", old?.optInt("resolved_tiles", 0) ?: 0)
            .put("missing_tiles", old?.optInt("missing_tiles", 0) ?: 0)
            .put("source_leaf_dirs", old?.optInt("source_leaf_dirs", 0) ?: 0)
            .put("output_bytes", target.length())
        downloadedPackManifest(context, id).writeText(json.toString())
        legacyManifest.delete()
    }

    /** Все скачанные паки (новые сверху). */
    @Synchronized
    fun listDownloadedPacks(context: Context): List<DownloadedPackInfo> {
        migrateLegacyPack(context)
        val dir = packsDir(context)
        val manifests = dir.listFiles { f ->
            f.isFile && f.name.startsWith(DOWNLOADED_PREFIX) && f.name.endsWith(".json")
        } ?: return emptyList()
        val result = ArrayList<DownloadedPackInfo>()
        for (manifest in manifests) {
            val id = manifest.name.removeSuffix(".json")
            val pm = downloadedPackFile(context, id)
            if (!pm.isFile) continue
            val o = runCatching { JSONObject(manifest.readText()) }.getOrNull() ?: continue
            val trackName = o.optString("track_name", "Трек")
            val name = o.optString("name").ifEmpty {
                val z = o.optInt("max_zoom", 15)
                val km = o.optDouble("buffer_m", 5000.0) / 1000.0
                "$trackName · z≤$z, ${if (km == km.toLong().toDouble()) km.toLong().toString() else String.format(Locale.US, "%.1f", km)} км"
            }
            result.add(
                DownloadedPackInfo(
                    id = id,
                    name = name,
                    trackName = trackName,
                    trackSha256 = o.optString("track_sha256", ""),
                    createdAtMs = o.optLong("created_at", manifest.lastModified()),
                    resolvedTiles = o.optInt("resolved_tiles", 0),
                    outputBytes = o.optLong("output_bytes", pm.length()),
                    bufferM = o.optDouble("buffer_m", 5000.0),
                    maxZoom = o.optInt("max_zoom", 15),
                    file = pm,
                    manifestFile = manifest,
                )
            )
        }
        return result.sortedByDescending { it.createdAtMs }
    }

    /** Пак для трека: выбранный пользователем (preferred_pack_<sha>) или самый новый. */
    fun activePackForTrack(context: Context, trackSha256: String): DownloadedPackInfo? {
        val candidates = listDownloadedPacks(context).filter { it.trackSha256 == trackSha256 }
        if (candidates.isEmpty()) return null
        val preferred = prefs(context).getString("preferred_pack_$trackSha256", null)
        return candidates.firstOrNull { it.id == preferred } ?: candidates.maxByOrNull { it.createdAtMs }
    }

    fun setPreferredPack(context: Context, trackSha256: String, packId: String) {
        prefs(context).edit().putString("preferred_pack_$trackSha256", packId).apply()
    }

    fun deleteDownloadedPack(context: Context, packId: String) {
        downloadedPackFile(context, packId).delete()
        downloadedPackManifest(context, packId).delete()
    }

    /**
     * Проверяет GPX через Rust-ядро, сохраняет в библиотеку импортированных треков
     * и делает активным. Возвращает id нового трека.
     */
    fun importTrack(context: Context, bytes: ByteArray): String {
        bytes.toString(Charsets.UTF_8).let { importGpx(it) } // проверка до записи
        val item = TrackLibrary.importGpx(context, bytes)
        TrackLibrary.setActive(context, item.id)
        return item.id
    }

    fun load(context: Context): OfflineMapData {
        val activeTrackId = TrackLibrary.activeTrackId(context)
        val isImportedTrack = activeTrackId != TrackLibrary.BUILTIN_ID
        val gpxBytes = TrackLibrary.activeGpxBytes(context).first
        val gpxText = gpxBytes.toString(Charsets.UTF_8)
        val gpx = importGpx(gpxText)
        val flat = gpx.pointsLatLon
        require(flat.size >= 2) { "В GPX нет точек трека" }
        val coordinates = ArrayList<TrackCoordinate>(flat.size / 2)
        var i = 0
        while (i + 1 < flat.size) {
            coordinates.add(TrackCoordinate(lat = flat[i], lon = flat[i + 1]))
            i += 2
        }
        val parsedSegments = parseGpxSegments(gpxText)
        val trackSegments = if (parsedSegments.isNotEmpty() && parsedSegments.sumOf { it.size } == coordinates.size) {
            parsedSegments
        } else {
            listOf(coordinates.map { GeoPoint(it.lat, it.lon) })
        }
        val bounds = TrackBounds(
            minLat = gpx.minLat,
            minLon = gpx.minLon,
            maxLat = gpx.maxLat,
            maxLon = gpx.maxLon,
        )
        val trackHash = sha256Hex(gpxBytes)

        ensureBundledDemInstalled(context)

        // Профиль высот по DEM (Rust: terrain-core, тайлы Terrarium из filesDir/assets).
        val demProfile: List<Double> = try {
            computeDemProfile(AssetDemTileFetcher(context.applicationContext), coordinates, 12)
        } catch (_: Throwable) {
            emptyList()
        }

        val bundledPack = ensureBundledPackInstalled(context)
        val activePack = activePackForTrack(context, trackHash)
        val packFile = activePack?.file ?: bundledPack

        val packUrl = "pmtiles://file://${packFile.absolutePath}"
        val glyphsUrl = "asset://glyphs/{fontstack}/{range}.pbf"
        val spriteUrl = "asset://sprites/light"
        val demUrl = "file://${File(context.filesDir, "dem").absolutePath}/{z}/{x}/{y}.png"
        fun applyPlaceholders(template: String): String = template
            .replace(PACK_URL_PLACEHOLDER, packUrl)
            .replace(GLYPHS_URL_PLACEHOLDER, glyphsUrl)
            .replace(SPRITE_URL_PLACEHOLDER, spriteUrl)
            .replace(DEM_URL_PLACEHOLDER, demUrl)

        val styleJson = applyPlaceholders(
            context.assets.open(STYLE_ASSET).bufferedReader().use { it.readText() }
        )
        val styleJsonDark = applyPlaceholders(
            context.assets.open(STYLE_DARK_ASSET).bufferedReader().use { it.readText() }
        )
        val styleJsonOnline = applyPlaceholders(
            context.assets.open(STYLE_ONLINE_ASSET).bufferedReader().use { it.readText() }
        )

        return OfflineMapData(
            packFile = packFile,
            usingExtractedPack = activePack != null,
            hasDownloadedPack = activePack != null,
            activePackId = activePack?.id,
            styleJson = styleJson,
            styleJsonDark = styleJsonDark,
            styleJsonOnline = styleJsonOnline,
            trackGeoJson = buildGeoJson(trackSegments),
            bounds = bounds,
            trackName = TrackNameStore.get(context, activeTrackId) ?: gpx.trackName ?: "Трек",
            trackCoordinates = coordinates,
            trackSegments = trackSegments,
            trackHash = trackHash,
            activeTrackId = activeTrackId,
            isImportedTrack = isImportedTrack,
            trackLengthM = gpx.lengthM,
            elevationGainM = gpx.elevationGainSmoothedM,
            eleMinM = gpx.eleMinM,
            eleMaxM = gpx.eleMaxM,
            demProfile = demProfile,
        )
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun buildGeoJson(segments: List<List<GeoPoint>>): String =
        lineSegmentsGeoJson(segments)

    /** Копирует встроенные DEM-тайлы (z9–12 для коридора тестового трека) в filesDir/dem. */
    private fun ensureBundledDemInstalled(context: Context) {
        val root = File(context.filesDir, "dem")
        val marker = File(root, ".assets_v1")
        if (marker.exists()) return
        copyAssetTree(context, "dem", root)
        marker.writeText("ok")
    }

    private fun copyAssetTree(context: Context, assetPath: String, target: File) {
        val children = context.assets.list(assetPath).orEmpty()
        if (children.isEmpty()) {
            target.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            return
        }
        target.mkdirs()
        for (child in children) {
            copyAssetTree(context, "$assetPath/$child", File(target, child))
        }
    }

    private fun ensureBundledPackInstalled(context: Context): File {
        val dir = packsDir(context).apply { mkdirs() }
        val target = File(dir, PACK_FILE_NAME)
        if (target.exists() && target.length() > 0L) return target

        val tmp = File(dir, "$PACK_FILE_NAME.tmp")
        context.assets.open(PACK_ASSET).use { input ->
            tmp.outputStream().use { output -> input.copyTo(output) }
        }
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        return target
    }
}
