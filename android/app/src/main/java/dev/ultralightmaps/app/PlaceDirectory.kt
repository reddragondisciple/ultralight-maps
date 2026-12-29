package dev.ultralightmaps.app

import android.content.Context
import android.location.Geocoder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Определение места записи по координатам старта и финиша.
 *
 * 1) Платформенный Android [Geocoder] (локаль названия по системной локали, если сервис доступен).
 * 2) Запасной вариант — публичный Nominatim OSM (`accept-language=ru`, не чаще 1 запроса/с,
 *    User-Agent как у остальных сетевых запросов приложения).
 *
 * Результаты кэшируются по округлённым координатам (~100 м) и по имени файла записи в
 * `filesDir/track_places.json`; в GPX записи добавляется/обновляется `<trk><desc>`.
 * Без проверенной сети попытки не делаются — место уточнится позже при наличии сети.
 */
object PlaceDirectory {
    private const val META_FILE = "track_places.json"
    private const val KEY_RECORDINGS = "recordings"
    private const val KEY_CACHE = "coordinates"
    private const val FAIL_TTL_MS = 2 * 60 * 1000L
    private const val MAX_FAILURES_PER_RUN = 2
    private const val NOMINATIM_MIN_INTERVAL_MS = 1_100L
    private const val NOMINATIM_URL = "https://nominatim.openstreetmap.org/reverse"
    private const val USER_AGENT = "UltralightMaps/0.1 (Android; hiking prototype)"

    private val failedAt = HashMap<String, Long>()
    private var lastNominatimAt = 0L
    private val nominatimClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    private fun metaFile(context: Context): File = File(context.filesDir, META_FILE)

    private fun loadRoot(context: Context): JSONObject =
        runCatching { JSONObject(metaFile(context).readText()) }.getOrDefault(JSONObject())

    private fun writeTextAtomically(file: File, text: String) {
        runCatching {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun saveRoot(context: Context, root: JSONObject) {
        runCatching {
            val file = metaFile(context)
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(root.toString())
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun cleanField(o: JSONObject, key: String): String? =
        o.optString(key).trim().takeIf { it.isNotEmpty() && it != "null" }

    private fun labelToJson(label: PlaceLabel): JSONObject = JSONObject().apply {
        label.locality?.let { put("locality", it) }
        label.region?.let { put("region", it) }
        label.country?.let { put("country", it) }
    }

    private fun labelFromJson(o: JSONObject?): PlaceLabel? {
        if (o == null) return null
        val label = PlaceLabel(
            locality = cleanField(o, "locality"),
            region = cleanField(o, "region"),
            country = cleanField(o, "country"),
        )
        return if (label.isEmpty) null else label
    }

    private fun placeToJson(place: RecordingPlace): JSONObject = JSONObject().apply {
        place.start?.let { put("start", labelToJson(it)) }
        place.finish?.let { put("finish", labelToJson(it)) }
    }

    private fun placeFromJson(o: JSONObject?): RecordingPlace? {
        if (o == null) return null
        val place = RecordingPlace(
            start = labelFromJson(o.optJSONObject("start")),
            finish = labelFromJson(o.optJSONObject("finish")),
        )
        return if (place.start == null && place.finish == null) null else place
    }

    /** Текущие сохранённые места записей: имя файла -> место. */
    @Synchronized
    fun recordingPlacesSnapshot(context: Context): Map<String, RecordingPlace> {
        val recordings = loadRoot(context).optJSONObject(KEY_RECORDINGS) ?: return emptyMap()
        val result = HashMap<String, RecordingPlace>()
        val keys = recordings.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            placeFromJson(recordings.optJSONObject(key))?.let { result[key] = it }
        }
        return result
    }

    @Synchronized
    fun forgetRecording(context: Context, fileName: String?) {
        if (fileName.isNullOrBlank()) return
        val root = loadRoot(context)
        val recordings = root.optJSONObject(KEY_RECORDINGS) ?: return
        if (!recordings.has(fileName)) return
        recordings.remove(fileName)
        saveRoot(context, root)
    }

    private fun hasValidatedNetwork(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun coordKey(lat: Double, lon: Double): String =
        String.format(Locale.US, "%.3f,%.3f", lat, lon)

    private data class Lookup(val label: PlaceLabel?, val cacheUpdated: Boolean)

    private fun lookupCached(context: Context, lat: Double, lon: Double, cache: JSONObject): Lookup {
        val key = coordKey(lat, lon)
        labelFromJson(cache.optJSONObject(key))?.let { return Lookup(it, false) }
        val failed = failedAt[key]
        if (failed != null && System.currentTimeMillis() - failed < FAIL_TTL_MS) {
            return Lookup(null, false)
        }
        val label = resolveLabel(context, lat, lon)
        if (label != null) {
            cache.put(key, labelToJson(label))
            failedAt.remove(key)
            return Lookup(label, true)
        }
        failedAt[key] = System.currentTimeMillis()
        return Lookup(null, false)
    }

    /**
     * Дозаполняет места для записей из `filesDir/tracks/recordings/` (файлы .gpx):
     * координаты старта/финиша берутся из первой и последней точки GPX, результаты
     * сохраняются в JSON и в `<desc>` GPX. Блокирующая сетевая операция — вызывать в IO.
     * Возвращает число записей, у которых место обновилось.
     */
    @Synchronized
    fun resolveMissingRecordings(context: Context): Int {
        val app = context.applicationContext
        if (!hasValidatedNetwork(app)) return 0
        val dir = RecordingStore.recordingsDir(app)
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".gpx", true) }
            ?.sortedBy { it.name } ?: return 0
        if (files.isEmpty()) return 0
        val root = loadRoot(app)
        val recordings = root.optJSONObject(KEY_RECORDINGS) ?: JSONObject().also {
            root.put(KEY_RECORDINGS, it)
        }
        val cache = root.optJSONObject(KEY_CACHE) ?: JSONObject().also {
            root.put(KEY_CACHE, it)
        }
        var changed = 0
        var dirty = false
        var failures = 0
        for (file in files) {
            val existing = placeFromJson(recordings.optJSONObject(file.name)) ?: RecordingPlace()
            if (existing.isComplete) continue
            if (failures >= MAX_FAILURES_PER_RUN) break
            val text = runCatching { file.readText() }.getOrNull() ?: continue
            val segments = parseGpxSegments(text)
            val first = segments.firstOrNull()?.firstOrNull() ?: continue
            val last = segments.lastOrNull()?.lastOrNull() ?: first
            var start = existing.start
            var finish = existing.finish
            if (start == null) {
                val res = lookupCached(app, first.lat, first.lon, cache)
                if (res.cacheUpdated) dirty = true
                if (res.label != null) start = res.label else failures++
            }
            if (finish == null && failures < MAX_FAILURES_PER_RUN) {
                if (start != null && coordKey(first.lat, first.lon) == coordKey(last.lat, last.lon)) {
                    finish = start
                } else {
                    val res = lookupCached(app, last.lat, last.lon, cache)
                    if (res.cacheUpdated) dirty = true
                    if (res.label != null) finish = res.label else failures++
                }
            }
            if (start != existing.start || finish != existing.finish) {
                val updated = RecordingPlace(start, finish)
                if (updated.start != null || updated.finish != null) {
                    recordings.put(file.name, placeToJson(updated))
                    dirty = true
                    changed++
                    val desc = gpxPlaceDescription(updated)
                    if (desc != null) {
                        val newText = setGpxDescription(text, desc)
                        if (newText != text) writeTextAtomically(file, newText)
                    }
                }
            }
        }
        if (dirty) saveRoot(app, root)
        return changed
    }

    private fun resolveLabel(context: Context, lat: Double, lon: Double): PlaceLabel? {
        fromAndroidGeocoder(context, lat, lon)?.let { return it }
        return fromNominatim(lat, lon)
    }

    @Suppress("DEPRECATION")
    private fun fromAndroidGeocoder(context: Context, lat: Double, lon: Double): PlaceLabel? {
        if (!Geocoder.isPresent()) return null
        return runCatching {
            // Интерфейс приложения русскоязычный — запрашиваем названия на русском.
            val geocoder = Geocoder(context, Locale.forLanguageTag("ru-RU"))
            val address = geocoder.getFromLocation(lat, lon, 1)?.firstOrNull() ?: return@runCatching null
            fun clean(v: String?): String? = v?.trim()?.takeIf { it.isNotEmpty() }
            val locality = clean(address.locality) ?: clean(address.subLocality)
            val region = clean(address.adminArea) ?: clean(address.subAdminArea)
            val country = clean(address.countryName)
            val label = PlaceLabel(locality = locality, region = region, country = country)
            if (label.isEmpty) null else label
        }.getOrNull()
    }

    private fun fromNominatim(lat: Double, lon: Double): PlaceLabel? {
        synchronized(this) {
            val wait = NOMINATIM_MIN_INTERVAL_MS - (System.currentTimeMillis() - lastNominatimAt)
            if (wait > 0) runCatching { Thread.sleep(wait) }
            lastNominatimAt = System.currentTimeMillis()
        }
        val url = "$NOMINATIM_URL?format=jsonv2&lat=$lat&lon=$lon&zoom=10&addressdetails=1&accept-language=ru"
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept-Language", "ru")
            .get()
            .build()
        return runCatching {
            nominatimClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body?.string() ?: return@use null
                val address = JSONObject(body).optJSONObject("address") ?: return@use null
                fun field(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
                    address.optString(key).trim().takeIf { it.isNotEmpty() && it != "null" }
                }
                val locality = field("city", "town", "village", "hamlet", "municipality")
                val region = field("state", "region", "province", "state_district", "county")
                val country = field("country")
                val label = PlaceLabel(locality = locality, region = region, country = country)
                if (label.isEmpty) null else label
            }
        }.getOrNull()
    }
}
