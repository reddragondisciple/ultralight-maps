package dev.ultralightmaps.app

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Чистая (не зависящая от Android) логика записи трека: модели, адаптивный фильтр GPS,
 * формулы расстояния/азимута/барометра и формирование GPX. Покрыта JVM-тестами
 * (app/src/test/java/dev/ultralightmaps/app/RecordingLogicTest.kt).
 */

/** Точка на карте (для текущей позиции и записи). */
data class GeoPoint(val lat: Double, val lon: Double)

/** Записанная точка трека с временем и высотой (для GPX). */
data class RecordedPoint(
    val lat: Double,
    val lon: Double,
    val eleM: Double?,
    val timeUnixMs: Long,
)

/** Сырое измерение GPS, приведённое к простым типам. */
data class GpsSample(
    val lat: Double,
    val lon: Double,
    val accuracyM: Float,
    val altitudeM: Double?,
    val speedMps: Float?,
    val bearingDeg: Float?,
    val timeUnixMs: Long,
)

/** Решение фильтра по одному измерению и параметры следующих обновлений GPS. */
data class GpsDecision(
    val accepted: Boolean,
    val intervalMs: Long,
    val minDistanceM: Float,
    val moving: Boolean,
    val rejectReason: String? = null,
)

/** Расстояние по поверхности Земли (гаверсинус), метры. */
fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val r = 6_371_000.0
    val phi1 = Math.toRadians(lat1)
    val phi2 = Math.toRadians(lat2)
    val dPhi = Math.toRadians(lat2 - lat1)
    val dLambda = Math.toRadians(lon2 - lon1)
    val a = sin(dPhi / 2) * sin(dPhi / 2) + cos(phi1) * cos(phi2) * sin(dLambda / 2) * sin(dLambda / 2)
    return 2 * r * asin(min(1.0, sqrt(a)))
}

/** Начальный азимут из точки 1 в точку 2, градусы 0..360 (0 — север). */
fun initialBearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val phi1 = Math.toRadians(lat1)
    val phi2 = Math.toRadians(lat2)
    val dLambda = Math.toRadians(lon2 - lon1)
    val y = sin(dLambda) * cos(phi2)
    val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLambda)
    return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
}

/** Русское обозначение направления (8 румбов) по азимуту в градусах. */
fun cardinalRu(degrees: Double): String {
    val names = arrayOf("С", "СВ", "В", "ЮВ", "Ю", "ЮЗ", "З", "СЗ")
    val normalized = ((degrees % 360.0) + 360.0) % 360.0
    return names[(((normalized + 22.5) / 45.0).toInt()) % 8]
}

/** Изменение высоты по барометру относительно опорного давления, метры (вверх > 0). */
fun barometricDeltaMeters(baseHpa: Float, currentHpa: Float): Double {
    if (baseHpa <= 0f || currentHpa <= 0f) return 0.0
    return 44330.0 * (1.0 - (currentHpa / baseHpa).toDouble().pow(1.0 / 5.255))
}

/** Нормализация угла в диапазон (-180, 180]. */
fun normalizeAngleDelta(delta: Double): Double {
    var d = (delta + 180.0) % 360.0
    if (d < 0) d += 360.0
    return d - 180.0
}

/**
 * Адаптивный фильтр GPS для пешего трека:
 *
 * - отбрасывает измерения с точностью хуже [maxAccuracyM] (и не считает их движением);
 * - определяет движение по скорости из Location (>= [moveSpeedMps]) или по смещению
 *   между последовательными сырыми измерениями; без движения дольше [stationaryTimeoutMs]
 *   переходит в режим стоянки;
 * - меняет запрашиваемые параметры GPS: первый фикс — [initialIntervalMs]/0 м, движение —
 *   [movingIntervalMs]/[movingMinDistanceM], стоянка — [stationaryIntervalMs]/[stationaryMinDistanceM];
 * - записывает точку в движении не чаще [minAcceptIntervalMs] и не ближе [acceptMovingMeters],
 *   на стоянке — только при заметном уходе (>= [acceptStationaryMeters]), чтобы дрейф нулевой
 *   скорости не засорял трек.
 */
class AdaptiveTrackFilter(
    private val maxAccuracyM: Float = 50f,
    private val initialIntervalMs: Long = 1000L,
    private val movingIntervalMs: Long = 2000L,
    private val movingMinDistanceM: Float = 3f,
    private val stationaryIntervalMs: Long = 15000L,
    private val stationaryMinDistanceM: Float = 10f,
    private val moveSpeedMps: Float = 0.7f,
    private val stationaryTimeoutMs: Long = 30_000L,
    private val acceptMovingMeters: Double = 4.0,
    private val acceptStationaryMeters: Double = 20.0,
    private val minAcceptIntervalMs: Long = 1500L,
    private val minStationaryAcceptIntervalMs: Long = 5000L,
) {
    private var lastRaw: GpsSample? = null
    private var lastAccepted: GpsSample? = null
    private var lastMotionMs: Long = 0L
    private var motionAnchor: GpsSample? = null

    var moving: Boolean = true
        private set

    val acceptedCount: Int
        get() = acceptedCountInternal
    private var acceptedCountInternal = 0

    fun reset() {
        lastRaw = null
        lastAccepted = null
        lastMotionMs = 0L
        motionAnchor = null
        moving = true
        acceptedCountInternal = 0
    }

    fun onSample(sample: GpsSample): GpsDecision {
        if (!sample.lat.isFinite() || !sample.lon.isFinite() || !sample.accuracyM.isFinite()) {
            return GpsDecision(false, requestIntervalMs(), requestMinDistanceM(), moving, "bad")
        }
        if (sample.accuracyM > maxAccuracyM) {
            return GpsDecision(false, requestIntervalMs(), requestMinDistanceM(), moving, "accuracy")
        }

        // --- определение движения ---
        val t = sample.timeUnixMs
        val prevRaw = lastRaw
        if (prevRaw == null) {
            // Первые 30 секунд после первого измерения считаем, что человек может идти:
            // так быстрее набираются точки при старте и ловится начало движения.
            lastMotionMs = t
            motionAnchor = sample
            moving = true
        } else {
            var motionNow = false
            val speed = sample.speedMps
            if (speed != null && speed.isFinite()) {
                // Если GPS отдаёт скорость — доверяем ей (джиттер координат на стоянке не мешает).
                if (speed >= moveSpeedMps) motionNow = true
            } else {
                // Без скорости — по смещению за окно >= 5 с, чтобы не реагировать на джиттер.
                var anchor = motionAnchor
                if (anchor == null || t - anchor.timeUnixMs > 15_000L) {
                    anchor = prevRaw
                    motionAnchor = prevRaw
                }
                val dt = (t - anchor.timeUnixMs) / 1000.0
                if (dt >= 5.0) {
                    val d = haversineMeters(anchor.lat, anchor.lon, sample.lat, sample.lon)
                    if (d >= 6.0 && d / dt >= moveSpeedMps) motionNow = true
                }
            }
            if (motionNow) {
                lastMotionMs = t
                motionAnchor = sample
            }
            moving = (t - lastMotionMs) <= stationaryTimeoutMs
        }
        lastRaw = sample

        // --- приём точки ---
        val last = lastAccepted
        if (last == null) {
            lastAccepted = sample
            acceptedCountInternal++
            return GpsDecision(true, requestIntervalMs(), requestMinDistanceM(), moving, null)
        }
        val dist = haversineMeters(last.lat, last.lon, sample.lat, sample.lon)
        val dtMs = t - last.timeUnixMs
        val accepted = if (moving) {
            dtMs >= minAcceptIntervalMs && dist >= acceptMovingMeters
        } else {
            dtMs >= minStationaryAcceptIntervalMs && dist >= acceptStationaryMeters
        }
        if (accepted) {
            lastAccepted = sample
            acceptedCountInternal++
            return GpsDecision(true, requestIntervalMs(), requestMinDistanceM(), moving, null)
        }
        val reason = when {
            moving && dtMs < minAcceptIntervalMs -> "time"
            moving -> "distance"
            else -> "stationary"
        }
        return GpsDecision(false, requestIntervalMs(), requestMinDistanceM(), moving, reason)
    }

    private fun requestIntervalMs(): Long = when {
        lastAccepted == null -> initialIntervalMs
        moving -> movingIntervalMs
        else -> stationaryIntervalMs
    }

    private fun requestMinDistanceM(): Float = when {
        lastAccepted == null -> 0f
        moving -> movingMinDistanceM
        else -> stationaryMinDistanceM
    }
}

/** Экранирование XML-спецсимволов. */
fun xmlEscape(value: String): String = value
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")

/** Обратное преобразование основных XML-сущностей (для имён из GPX). */
fun xmlUnescape(value: String): String = value
    .replace("&lt;", "<")
    .replace("&gt;", ">")
    .replace("&quot;", "\"")
    .replace("&apos;", "'")
    .replace("&amp;", "&")

/**
 * GPX 1.1 с одним треком; каждый непустой сегмент пишется отдельным `<trkseg>`.
 * Разрыв сегмента (например, пауза записи) исключён из длины/набора и не соединяется линией.
 */
fun formatGpxSegments(name: String, segments: List<List<RecordedPoint>>): String {
    val nonEmpty = segments.filter { it.isNotEmpty() }
    require(nonEmpty.isNotEmpty()) { "нет записанных точек" }
    val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    val totalPoints = nonEmpty.sumOf { it.size }
    val sb = StringBuilder(totalPoints * 90 + nonEmpty.size * 32 + 256)
    sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
    sb.append("<gpx version=\"1.1\" creator=\"Ultralight Maps\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
    sb.append("<trk><name>").append(xmlEscape(name)).append("</name>\n")
    for (segment in nonEmpty) {
        sb.append("<trkseg>\n")
        for (p in segment) {
            sb.append("<trkpt lat=\"").append(String.format(Locale.US, "%.6f", p.lat))
                .append("\" lon=\"").append(String.format(Locale.US, "%.6f", p.lon)).append("\">")
            p.eleM?.let { sb.append("<ele>").append(String.format(Locale.US, "%.1f", it)).append("</ele>") }
            sb.append("<time>").append(iso.format(Date(p.timeUnixMs))).append("</time></trkpt>\n")
        }
        sb.append("</trkseg>\n")
    }
    sb.append("</trk></gpx>\n")
    return sb.toString()
}

/** GPX 1.1 с одним треком и одним сегментом; время в UTC. */
fun formatGpx(name: String, points: List<RecordedPoint>): String {
    require(points.isNotEmpty()) { "нет записанных точек" }
    return formatGpxSegments(name, listOf(points))
}

/** Имя записи по времени старта: «Запись 28.12.2026 18:40». */
fun recordingDisplayName(startedAtMs: Long): String =
    "Запись " + SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(startedAtMs))

/** Форматирование расстояния (метры/километры). */
fun fmtDistance(meters: Double): String =
    if (meters >= 1000.0) String.format(Locale.US, "%.1f км", meters / 1000.0)
    else String.format(Locale.US, "%.0f м", meters)

fun fmtKm(meters: Double): String = String.format(Locale.US, "%.1f км", meters / 1000.0)

fun fmtSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f МБ", bytes / 1048576.0)
    bytes >= 1024 -> String.format(Locale.US, "%.1f КБ", bytes / 1024.0)
    else -> "$bytes Б"
}

/** Проверка близости двух углов (для тестов/сенсоров). */
@Suppress("unused")
fun angleDistance(a: Float, b: Float): Float = abs(normalizeAngleDelta((a - b).toDouble())).toFloat()

/** Краткие сведения о GPX-файле (имя трека, число точек, время первой точки). */
data class GpxSummary(
    val name: String,
    val pointCount: Int,
    val startedAtMs: Long?,
)

fun parseGpxSummary(text: String, fallbackName: String): GpxSummary {
    // Имя трека — из <trk><name>, а не из имён путевых точек (<wpt><name>) в начале файла.
    val trkName = Regex("<trk\\b[^>]*>.*?<name>(.*?)</name>", RegexOption.DOT_MATCHES_ALL)
        .find(text)?.groupValues?.get(1)
    val anyName = Regex("<name>(.*?)</name>", RegexOption.DOT_MATCHES_ALL)
        .find(text)?.groupValues?.get(1)
    val name = (trkName ?: anyName)
        ?.let { xmlUnescape(it).trim() }
        ?.takeIf { it.isNotEmpty() } ?: fallbackName
    val pointCount = Regex("<trkpt").findAll(text).count()
    val timeText = Regex("<time>(.*?)</time>").find(text)?.groupValues?.get(1)
    val started = timeText?.let {
        runCatching {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.parse(it)?.time
        }.getOrNull()
    }
    return GpxSummary(name, pointCount, started)
}
