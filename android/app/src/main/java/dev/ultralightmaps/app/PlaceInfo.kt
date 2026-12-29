package dev.ultralightmaps.app

/**
 * Чистая логика места записи трека: подпись места (населённый пункт / регион / страна),
 * компактное и полное отображение старта и финиша, запись/чтение `<desc>` в GPX.
 * Не зависит от Android и покрыта JVM-тестами (`PlaceInfoTest`).
 */

data class PlaceLabel(
    val locality: String? = null,
    val region: String? = null,
    val country: String? = null,
) {
    private fun clean(value: String?): String? = value?.trim()?.takeIf { it.isNotEmpty() }

    /** Короткая подпись: город/село, иначе регион, иначе страна. */
    val shortName: String?
        get() = listOf(clean(locality), clean(region), clean(country)).firstOrNull { it != null }

    /** Полная подпись: «Город, Регион, Страна» без повторов. */
    val fullName: String?
        get() = listOf(clean(locality), clean(region), clean(country))
            .filterNotNull()
            .distinctBy { it.lowercase() }
            .joinToString(", ")
            .takeIf { it.isNotEmpty() }

    val isEmpty: Boolean get() = shortName == null
}

/** Считаем два места одним населённым пунктом (или одним регионом, если города нет). */
fun sameRecordedPlace(a: PlaceLabel, b: PlaceLabel): Boolean {
    val la = a.locality?.trim()?.takeIf { it.isNotEmpty() }
    val lb = b.locality?.trim()?.takeIf { it.isNotEmpty() }
    if (la != null && lb != null) return la.equals(lb, ignoreCase = true)
    // Если у одной точки город известен, а у другой нет — считаем места разными,
    // чтобы показать оба (например, «Краснодарский край — Сочи»).
    if (la != null || lb != null) return false
    val ra = a.region?.trim()?.takeIf { it.isNotEmpty() }
    val rb = b.region?.trim()?.takeIf { it.isNotEmpty() }
    if (ra != null && rb != null) return ra.equals(rb, ignoreCase = true)
    return (a.fullName ?: "").equals(b.fullName ?: "", ignoreCase = true)
}

data class RecordingPlace(
    val start: PlaceLabel? = null,
    val finish: PlaceLabel? = null,
) {
    val isComplete: Boolean get() = start != null && finish != null

    /** Компактная строка для карточки трека: «Рязань» или «Рязань — Тула». */
    val display: String?
        get() {
            val s = start
            val f = finish
            if (s != null && f != null && !sameRecordedPlace(s, f)) {
                val ss = s.shortName
                val fs = f.shortName
                if (ss != null && fs != null) return "$ss — $fs"
            }
            return s?.shortName ?: f?.shortName
        }

    /** Полная строка для `<desc>` и подробностей: с регионами и странами. */
    val fullDisplay: String?
        get() {
            val s = start
            val f = finish
            if (s != null && f != null && !sameRecordedPlace(s, f)) {
                val ss = s.fullName
                val fs = f.fullName
                if (ss != null && fs != null) return "$ss — $fs"
            }
            return s?.fullName ?: f?.fullName
        }
}

/** Описание места для `<trk><desc>` (без префикса). */
fun gpxPlaceDescription(place: RecordingPlace): String? = place.fullDisplay

const val GPX_TRACK_TYPE_DRAWN = "drawn"

private val TRK_HEADER_REGEX = Regex(
    "(<trk\\b[^>]*>)(.*?)(?=<trkseg\\b|</trk>)",
    setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
)
private val TRK_NAME_REGEX = Regex("<name\\b[^>]*>.*?</name>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
private val TRK_DESC_REGEX = Regex("<desc\\b[^>]*>.*?</desc>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
private val TRK_TYPE_REGEX = Regex("<type\\b[^>]*>.*?</type>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

private fun editTrkHeader(gpx: String, edit: (String) -> String): String {
    val match = TRK_HEADER_REGEX.find(gpx) ?: return gpx
    val open = match.groupValues[1]
    val header = match.groupValues[2]
    return gpx.substring(0, match.range.first) + open + edit(header) + gpx.substring(match.range.last + 1)
}

private fun insertAfter(header: String, anchor: MatchResult?, element: String): String {
    val position = (anchor?.range?.last ?: -1) + 1
    return if (position <= 0) {
        "\n$element$header"
    } else {
        header.substring(0, position) + "\n$element" + header.substring(position)
    }
}

/** Заменяет (или вставляет) `<name>` в заголовке первого `<trk>`. */
fun setGpxTrackName(gpx: String, name: String): String =
    editTrkHeader(gpx) { header ->
        val element = "<name>${xmlEscape(name)}</name>"
        val existing = TRK_NAME_REGEX.find(header)
        if (existing != null) {
            header.replaceRange(existing.range, element)
        } else {
            "\n$element$header"
        }
    }

/** Вставляет или заменяет `<desc>` в заголовке первого `<trk>` (после `<name>`). */
fun setGpxDescription(gpx: String, description: String): String =
    editTrkHeader(gpx) { header ->
        val element = "<desc>${xmlEscape(description)}</desc>"
        val existing = TRK_DESC_REGEX.find(header)
        if (existing != null) {
            header.replaceRange(existing.range, element)
        } else {
            insertAfter(header, TRK_NAME_REGEX.find(header), element)
        }
    }

/** Вставляет или заменяет `<type>` в заголовке первого `<trk>` (после `<desc>`/`<name>`). */
fun setGpxTrackType(gpx: String, type: String): String =
    editTrkHeader(gpx) { header ->
        val element = "<type>${xmlEscape(type)}</type>"
        val existing = TRK_TYPE_REGEX.find(header)
        if (existing != null) {
            header.replaceRange(existing.range, element)
        } else {
            val anchor = TRK_DESC_REGEX.find(header) ?: TRK_NAME_REGEX.find(header)
            insertAfter(header, anchor, element)
        }
    }

/** Читает `<desc>` первого `<trk>` из GPX (если есть). */
fun parseGpxTrackDescription(text: String): String? {
    val trk = Regex("<trk\\b[^>]*>(.*?)</trk>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        .find(text)?.groupValues?.get(1) ?: return null
    val desc = TRK_DESC_REGEX.find(trk)?.value ?: return null
    val body = desc.removePrefix(desc.substringBefore('>') + ">").removeSuffix("</desc>")
    return xmlUnescape(body).trim().takeIf { it.isNotEmpty() }
}

/** Читает `<type>` первого `<trk>` из GPX (если есть). */
fun parseGpxTrackType(text: String): String? {
    val trk = Regex("<trk\\b[^>]*>(.*?)</trk>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        .find(text)?.groupValues?.get(1) ?: return null
    val type = TRK_TYPE_REGEX.find(trk)?.value ?: return null
    val body = type.removePrefix(type.substringBefore('>') + ">").removeSuffix("</type>")
    return xmlUnescape(body).trim().takeIf { it.isNotEmpty() }
}

/** Признак построенного в приложении трека: маркер `<type>drawn</type>` или старое имя. */
fun isDrawnTrack(name: String, gpxType: String?): Boolean =
    gpxType?.trim()?.equals(GPX_TRACK_TYPE_DRAWN, ignoreCase = true) == true ||
        name.trim().startsWith("Свой трек ")
