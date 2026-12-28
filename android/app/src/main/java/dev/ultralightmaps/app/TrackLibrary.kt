package dev.ultralightmaps.app

import android.content.Context
import uniffi.ultralight_ffi.importGpx
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Пункт библиотеки треков: встроенный, импортированный GPX или запись.
 * id: "builtin", "imported:<имя файла>", "recording:<имя файла>".
 */
data class TrackItem(
    val id: String,
    val name: String,
    val kind: String,
    val pointCount: Int,
    val startedAtMs: Long?,
    val sizeBytes: Long,
    val isActive: Boolean,
    val file: File?,
)

/**
 * Библиотека треков: встроенный трек из assets, несколько импортированных GPX
 * (filesDir/tracks/imported/) и записи (filesDir/tracks/recordings/).
 * Активный трек хранится в SharedPreferences (ultralight_prefs / active_track_id).
 * Импорт проверяется Rust-ядром (importGpx).
 */
object TrackLibrary {
    const val BUILTIN_ID = "builtin"
    const val KIND_BUILTIN = "builtin"
    const val KIND_IMPORTED = "imported"
    const val KIND_RECORDING = "recording"
    private const val PREF_ACTIVE = "active_track_id"
    private const val BUILTIN_ASSET = "tracks/gorny_korol_180.gpx"
    private const val BUILTIN_NAME = "Горный король 180"
    private const val BUILTIN_EXPORT_NAME = "gorny-korol-180.gpx"
    private const val LEGACY_IMPORTED_NAME = "current.gpx"

    fun importedDir(context: Context): File = File(context.filesDir, "tracks/imported")

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("ultralight_prefs", Context.MODE_PRIVATE)

    fun activeTrackId(context: Context): String {
        migrateLegacy(context)
        val id = prefs(context).getString(PREF_ACTIVE, BUILTIN_ID) ?: BUILTIN_ID
        if (id == BUILTIN_ID) return id
        if (resolveFile(context, id)?.isFile == true) return id
        // Активный файл пропал — откатываемся на встроенный трек.
        prefs(context).edit().putString(PREF_ACTIVE, BUILTIN_ID).apply()
        return BUILTIN_ID
    }

    @Synchronized
    private fun migrateLegacy(context: Context) {
        val p = prefs(context)
        if (p.contains(PREF_ACTIVE)) return
        val legacy = File(File(context.filesDir, "tracks"), LEGACY_IMPORTED_NAME)
        if (legacy.isFile && legacy.length() > 0L) {
            val dir = importedDir(context).apply { mkdirs() }
            val target = File(dir, "imported-legacy-${System.currentTimeMillis()}.gpx")
            if (legacy.renameTo(target) || (legacy.copyTo(target, overwrite = true).let { legacy.delete(); true })) {
                p.edit().putString(PREF_ACTIVE, "$KIND_IMPORTED:${target.name}").apply()
                return
            }
        }
        p.edit().putString(PREF_ACTIVE, BUILTIN_ID).apply()
    }

    private fun resolveFile(context: Context, id: String): File? {
        val parts = id.split(":", limit = 2)
        if (parts.size != 2) return null
        val name = parts[1]
        if (name.isEmpty() || File(name).name != name) return null
        return when (parts[0]) {
            KIND_IMPORTED -> File(importedDir(context), name)
            KIND_RECORDING -> File(RecordingStore.recordingsDir(context), name)
            else -> null
        }
    }

    fun builtinBytes(context: Context): ByteArray =
        context.assets.open(BUILTIN_ASSET).use { it.readBytes() }

    /** Байты активного трека (для OfflineDataLoader) и признак «не встроенный». */
    fun activeGpxBytes(context: Context): Pair<ByteArray, Boolean> {
        val id = activeTrackId(context)
        val file = resolveFile(context, id)
        return if (file != null && file.isFile) {
            file.readBytes() to true
        } else {
            builtinBytes(context) to false
        }
    }

    fun setActive(context: Context, id: String) {
        prefs(context).edit().putString(PREF_ACTIVE, id).apply()
    }

    /** Проверяет и сохраняет импортированный GPX как новый файл библиотеки. */
    fun importGpx(context: Context, bytes: ByteArray): TrackItem {
        val text = bytes.toString(Charsets.UTF_8)
        importGpx(text) // бросит исключение, если GPX некорректен
        val dir = importedDir(context).apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }.take(6)
        var file = File(dir, "import-$stamp-$hash.gpx")
        var n = 2
        while (file.exists()) {
            file = File(dir, "import-$stamp-$hash-$n.gpx")
            n++
        }
        val tmp = File(dir, file.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
        return itemForFile(file, KIND_IMPORTED, prefs(context).getString(PREF_ACTIVE, BUILTIN_ID) ?: BUILTIN_ID)
    }

    /** Создаёт трек по точкам, поставленным тапами на карте (GPX 1.1, без высот). */
    fun createDrawnTrack(context: Context, points: List<GeoPoint>): TrackItem {
        require(points.size >= 2) { "нужно минимум 2 точки" }
        val now = System.currentTimeMillis()
        val name = "Свой трек " + SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(now))
        val rec = points.mapIndexed { i, p -> RecordedPoint(p.lat, p.lon, null, now + i * 1000L) }
        val bytes = formatGpx(name, rec).toByteArray(Charsets.UTF_8)
        return importGpx(context, bytes)
    }

    private fun itemForFile(file: File, kind: String, activeId: String): TrackItem {
        val text = runCatching { file.readText() }.getOrDefault("")
        val summary = parseGpxSummary(text, file.nameWithoutExtension)
        val id = "$kind:${file.name}"
        return TrackItem(
            id = id,
            name = summary.name,
            kind = kind,
            pointCount = summary.pointCount,
            startedAtMs = summary.startedAtMs ?: file.lastModified(),
            sizeBytes = file.length(),
            isActive = id == activeId,
            file = file,
        )
    }

    /** Все треки: встроенный, затем импортированные и записи (новые сверху). */
    fun listTracks(context: Context): List<TrackItem> {
        val activeId = activeTrackId(context)
        val result = ArrayList<TrackItem>()
        val builtinText = runCatching {
            context.assets.open(BUILTIN_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrDefault("")
        val builtinSummary = parseGpxSummary(builtinText, BUILTIN_NAME)
        result.add(
            TrackItem(
                id = BUILTIN_ID,
                name = builtinSummary.name,
                kind = KIND_BUILTIN,
                pointCount = builtinSummary.pointCount,
                startedAtMs = builtinSummary.startedAtMs,
                sizeBytes = builtinText.toByteArray(Charsets.UTF_8).size.toLong(),
                isActive = activeId == BUILTIN_ID,
                file = null,
            )
        )
        val imported = importedDir(context).listFiles { f -> f.isFile && f.name.endsWith(".gpx", true) }
            ?.map { itemForFile(it, KIND_IMPORTED, activeId) }
            ?.sortedWith(compareByDescending<TrackItem> { it.startedAtMs ?: 0L }.thenBy { it.name })
            .orEmpty()
        result.addAll(imported)
        val recordings = RecordingStore.listRecordings(context).map { rec ->
            val id = "$KIND_RECORDING:${rec.file.name}"
            TrackItem(
                id = id,
                name = rec.name,
                kind = KIND_RECORDING,
                pointCount = rec.pointCount,
                startedAtMs = rec.startedAtMs,
                sizeBytes = rec.sizeBytes,
                isActive = id == activeId,
                file = rec.file,
            )
        }
        result.addAll(recordings)
        return result
    }

    fun readBytes(context: Context, item: TrackItem): ByteArray =
        if (item.file != null && item.file.isFile) item.file.readBytes() else builtinBytes(context)

    fun exportName(item: TrackItem): String =
        if (item.file != null) item.file.name else BUILTIN_EXPORT_NAME

    fun delete(context: Context, item: TrackItem) {
        if (item.kind == KIND_BUILTIN) return
        item.file?.delete()
        if (activeTrackId(context) == item.id) setActive(context, BUILTIN_ID)
    }
}
