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
    val lengthM: Double = 0.0,
    val elevationGainM: Double = 0.0,
    val eleMinM: Double? = null,
    val eleMaxM: Double? = null,
    /** Высоты из `<ele>` GPX, прореженные для мини-профиля в списке. */
    val profile: List<Double> = emptyList(),
    /** SHA-256 содержимого GPX (для связи с офлайн-паком). */
    val sha256: String? = null,
    /** Компактное место записи: «Рязань» / «Рязань — Тула» (для записей — из места старта/финиша). */
    val place: String? = null,
    /** Полное место записи с регионами/страной (из <desc> GPX или метаданных записи). */
    val placeFull: String? = null,
    /** Трек построен тапами по карте (отдельная закладка библиотеки). */
    val isDrawn: Boolean = false,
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

    private data class TrackMetrics(
        val name: String,
        val pointCount: Int,
        val startedAtMs: Long?,
        val lengthM: Double,
        val elevationGainM: Double,
        val eleMinM: Double?,
        val eleMaxM: Double?,
        val profile: List<Double>,
        val description: String?,
        val gpxType: String?,
    )

    private val metricsCache = HashMap<String, TrackMetrics>()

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
        val hash = sha256Hex(bytes).take(6)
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
        val gpx = setGpxTrackType(formatGpx(name, rec), GPX_TRACK_TYPE_DRAWN)
        val bytes = gpx.toByteArray(Charsets.UTF_8)
        return importGpx(context, bytes)
    }

    private fun cachedMetrics(key: String, text: String, fallbackName: String): TrackMetrics =
        synchronized(metricsCache) {
            metricsCache[key]?.let { return it }
            val summary = parseGpxSummary(text, fallbackName)
            val imported = runCatching { importGpx(text) }.getOrNull()
            val metrics = TrackMetrics(
                name = summary.name,
                pointCount = summary.pointCount,
                startedAtMs = summary.startedAtMs,
                lengthM = imported?.lengthM ?: 0.0,
                elevationGainM = imported?.elevationGainSmoothedM ?: 0.0,
                eleMinM = imported?.eleMinM,
                eleMaxM = imported?.eleMaxM,
                profile = parseGpxElevationProfile(text),
                description = parseGpxTrackDescription(text),
                gpxType = parseGpxTrackType(text),
            )
            if (metricsCache.size > 200) metricsCache.clear()
            metricsCache[key] = metrics
            metrics
        }

    private fun itemForFile(file: File, kind: String, activeId: String): TrackItem {
        val bytes = runCatching { file.readBytes() }.getOrDefault(ByteArray(0))
        val text = bytes.toString(Charsets.UTF_8)
        val key = "${file.absolutePath}:${file.lastModified()}:${file.length()}"
        val metrics = cachedMetrics(key, text, file.nameWithoutExtension)
        val id = "$kind:${file.name}"
        return TrackItem(
            id = id,
            name = metrics.name,
            kind = kind,
            pointCount = metrics.pointCount,
            startedAtMs = metrics.startedAtMs ?: file.lastModified(),
            sizeBytes = file.length(),
            isActive = id == activeId,
            file = file,
            lengthM = metrics.lengthM,
            elevationGainM = metrics.elevationGainM,
            eleMinM = metrics.eleMinM,
            eleMaxM = metrics.eleMaxM,
            profile = metrics.profile,
            sha256 = if (bytes.isNotEmpty()) sha256Hex(bytes) else null,
            place = metrics.description,
            placeFull = metrics.description,
            isDrawn = kind == KIND_IMPORTED && isDrawnTrack(metrics.name, metrics.gpxType),
        )
    }

    /** Все треки: встроенный, затем импортированные и записи (новые сверху). */
    fun listTracks(context: Context): List<TrackItem> {
        val activeId = activeTrackId(context)
        val result = ArrayList<TrackItem>()
        val builtinBytes = runCatching { builtinBytes(context) }.getOrDefault(ByteArray(0))
        val builtinText = builtinBytes.toString(Charsets.UTF_8)
        val builtinMetrics = cachedMetrics("asset:$BUILTIN_ASSET", builtinText, BUILTIN_NAME)
        result.add(
            TrackItem(
                id = BUILTIN_ID,
                name = builtinMetrics.name,
                kind = KIND_BUILTIN,
                pointCount = builtinMetrics.pointCount,
                startedAtMs = builtinMetrics.startedAtMs,
                sizeBytes = builtinText.toByteArray(Charsets.UTF_8).size.toLong(),
                isActive = activeId == BUILTIN_ID,
                file = null,
                lengthM = builtinMetrics.lengthM,
                elevationGainM = builtinMetrics.elevationGainM,
                eleMinM = builtinMetrics.eleMinM,
                eleMaxM = builtinMetrics.eleMaxM,
                profile = builtinMetrics.profile,
                sha256 = if (builtinBytes.isNotEmpty()) sha256Hex(builtinBytes) else null,
                place = builtinMetrics.description,
                placeFull = builtinMetrics.description,
            )
        )
        val imported = importedDir(context).listFiles { f -> f.isFile && f.name.endsWith(".gpx", true) }
            ?.map { itemForFile(it, KIND_IMPORTED, activeId) }
            ?.sortedWith(compareByDescending<TrackItem> { it.startedAtMs ?: 0L }.thenBy { it.name })
            .orEmpty()
        result.addAll(imported)
        val places = PlaceDirectory.recordingPlacesSnapshot(context)
        val recordings = RecordingStore.listRecordings(context).map { rec ->
            val id = "$KIND_RECORDING:${rec.file.name}"
            val item = itemForFile(rec.file, KIND_RECORDING, activeId)
            val savedPlace = places[rec.file.name]
            item.copy(
                name = rec.name.ifEmpty { item.name },
                pointCount = item.pointCount,
                startedAtMs = rec.startedAtMs ?: item.startedAtMs,
                place = savedPlace?.display ?: item.place,
                placeFull = savedPlace?.fullDisplay ?: item.placeFull,
            )
        }
        result.addAll(recordings)
        val overrides = TrackNameStore.snapshot(context)
        return result.map { item ->
            val custom = overrides[item.id]
            if (custom != null) item.copy(name = custom) else item
        }
    }

    fun readBytes(context: Context, item: TrackItem): ByteArray {
        val raw = if (item.file != null && item.file.isFile) item.file.readBytes() else builtinBytes(context)
        val custom = TrackNameStore.get(context, item.id) ?: return raw
        val text = raw.toString(Charsets.UTF_8)
        val patched = setGpxTrackName(text, custom)
        return if (patched == text) raw else patched.toByteArray(Charsets.UTF_8)
    }

    /** Сегменты трека для отрисовки на карте (разрывы пауз не соединяются). */
    fun readSegments(context: Context, item: TrackItem): List<List<GeoPoint>> {
        val bytes = readBytes(context, item)
        val text = bytes.toString(Charsets.UTF_8)
        val parsed = parseGpxSegments(text)
        if (parsed.isNotEmpty()) return parsed
        val flat = runCatching { importGpx(text).pointsLatLon }.getOrNull() ?: return emptyList()
        val points = ArrayList<GeoPoint>(flat.size / 2)
        var i = 0
        while (i + 1 < flat.size) {
            points.add(GeoPoint(flat[i], flat[i + 1]))
            i += 2
        }
        return if (points.isEmpty()) emptyList() else listOf(points)
    }

    fun exportName(item: TrackItem): String =
        if (item.file != null) item.file.name else BUILTIN_EXPORT_NAME

    fun delete(context: Context, item: TrackItem) {
        if (item.kind == KIND_BUILTIN) return
        item.file?.delete()
        TrackNameStore.remove(context, item.id)
        if (item.kind == KIND_RECORDING) PlaceDirectory.forgetRecording(context, item.file?.name)
        if (activeTrackId(context) == item.id) setActive(context, BUILTIN_ID)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
