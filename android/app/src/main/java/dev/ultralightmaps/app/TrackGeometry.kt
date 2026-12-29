package dev.ultralightmaps.app

import uniffi.ultralight_ffi.TrackCoordinate
import uniffi.ultralight_ffi.TrackProgressFfi
import uniffi.ultralight_ffi.followTrack
import java.util.Locale

/**
 * Геометрия GPX-треков без Android-зависимостей: разбор сегментов `<trkseg>` (разрывы
 * после паузы записи не должны соединяться прямой линией), профиль высот для превью и
 * расчёт следования по многoсегментному треку поверх Rust `followTrack`.
 */

private val TRKSEG_REGEX = Regex(
    "<trkseg\\b[^>]*>(.*?)</trkseg>",
    setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
)
private val TRKPT_TAG_REGEX = Regex("<trkpt\\b[^>]*>", RegexOption.IGNORE_CASE)
private val LAT_ATTR_REGEX = Regex("\\blat\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
private val LON_ATTR_REGEX = Regex("\\blon\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
private val ELE_TAG_REGEX = Regex("<ele>\\s*([-+0-9.eE]+)\\s*</ele>", RegexOption.IGNORE_CASE)

private fun parseTrkpts(fragment: String): List<GeoPoint> {
    val result = ArrayList<GeoPoint>()
    for (m in TRKPT_TAG_REGEX.findAll(fragment)) {
        val tag = m.value
        val lat = LAT_ATTR_REGEX.find(tag)?.groupValues?.get(1)?.toDoubleOrNull() ?: continue
        val lon = LON_ATTR_REGEX.find(tag)?.groupValues?.get(1)?.toDoubleOrNull() ?: continue
        if (lat.isFinite() && lon.isFinite()) result.add(GeoPoint(lat, lon))
    }
    return result
}

/**
 * Разбирает GPX на сегменты по `<trkseg>`. Если тегов `<trkseg>` нет, все `<trkpt>`
 * собираются в один сегмент; пустые сегменты отбрасываются.
 */
fun parseGpxSegments(text: String): List<List<GeoPoint>> {
    val matches = TRKSEG_REGEX.findAll(text).map { it.groupValues[1] }.toList()
    val segments = if (matches.isEmpty()) {
        listOf(parseTrkpts(text))
    } else {
        matches.map { parseTrkpts(it) }
    }
    return segments.filter { it.isNotEmpty() }
}

/** Высоты `<ele>` из GPX, прореженные до [maxSamples] точек (первая и последняя сохраняются). */
fun parseGpxElevationProfile(text: String, maxSamples: Int = 80): List<Double> {
    val values = ELE_TAG_REGEX.findAll(text).mapNotNull { it.groupValues[1].toDoubleOrNull() }.toList()
    if (values.isEmpty() || maxSamples <= 0) return emptyList()
    if (values.size <= maxSamples || maxSamples == 1) return if (maxSamples == 1) listOf(values.first()) else values
    val last = values.lastIndex
    return (0 until maxSamples).map { i ->
        values[(i.toLong() * last / (maxSamples - 1)).toInt()]
    }
}

/**
 * Следование по многoсегментному треку: `followTrack` из ядра вызывается отдельно для
 * каждого сегмента, затем результаты объединяются (ближайший сегмент, суммарные
 * пройденный/оставшийся путь). При [reverse] порядок сегментов и точек обращается —
 * это режим «вернуться по своей записи».
 */
fun followTrackOverSegments(
    segments: List<List<GeoPoint>>,
    lat: Double,
    lon: Double,
    reverse: Boolean = false,
): TrackProgressFfi? {
    val ordered = if (reverse) segments.asReversed().map { it.asReversed() } else segments
    data class Part(val progress: TrackProgressFfi, val offset: Double)
    val parts = ArrayList<Part>()
    var total = 0.0
    for (segment in ordered) {
        if (segment.isEmpty()) continue
        val coords = segment.map { TrackCoordinate(lat = it.lat, lon = it.lon) }
        val progress = runCatching { followTrack(coords, lat, lon) }.getOrNull() ?: continue
        parts.add(Part(progress, total))
        total += progress.totalLengthM
    }
    val best = parts.minByOrNull { it.progress.distanceToTrackM } ?: return null
    val along = (best.offset + best.progress.alongTrackM).coerceIn(0.0, total)
    return TrackProgressFfi(
        distanceToTrackM = best.progress.distanceToTrackM,
        alongTrackM = along,
        totalLengthM = total,
        remainingM = (total - along).coerceAtLeast(0.0),
        nearestLat = best.progress.nearestLat,
        nearestLon = best.progress.nearestLon,
    )
}

/** GeoJSON FeatureCollection: по одному LineString на каждый сегмент (сегменты из 1 точки пропускаются). */
fun lineSegmentsGeoJson(segments: List<List<GeoPoint>>): String {
    val lines = segments.filter { it.size >= 2 }
    if (lines.isEmpty()) return """{"type":"FeatureCollection","features":[]}"""
    val sb = StringBuilder(lines.sumOf { it.size } * 24 + lines.size * 96 + 32)
    sb.append("""{"type":"FeatureCollection","features":[""")
    lines.forEachIndexed { lineIndex, segment ->
        if (lineIndex > 0) sb.append(',')
        sb.append("""{"type":"Feature","properties":{},"geometry":{"type":"LineString","coordinates":[""")
        segment.forEachIndexed { index, p ->
            if (index > 0) sb.append(',')
            sb.append(String.format(Locale.US, "[%.6f,%.6f]", p.lon, p.lat))
        }
        sb.append("]}}")
    }
    sb.append("]}")
    return sb.toString()
}
