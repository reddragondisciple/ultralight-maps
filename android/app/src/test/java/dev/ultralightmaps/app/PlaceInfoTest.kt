package dev.ultralightmaps.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaceInfoTest {
    @Test
    fun placeLabelShortAndFullNames() {
        val city = PlaceLabel("Рязань", "Рязанская область", "Россия")
        assertEquals("Рязань", city.shortName)
        assertEquals("Рязань, Рязанская область, Россия", city.fullName)
        assertFalse(city.isEmpty)
        assertEquals("Рязанская область", PlaceLabel(null, "Рязанская область", "Россия").shortName)
        assertEquals("Россия", PlaceLabel(null, null, "Россия").shortName)
        assertTrue(PlaceLabel(" ", "", null).isEmpty)
        assertNull(PlaceLabel().fullName)
        assertEquals("Россия", PlaceLabel("Россия", null, "Россия").fullName)
    }

    @Test
    fun recordingPlaceDisplaySameAndDifferentCities() {
        val ryazan = PlaceLabel("Рязань", "Рязанская область", "Россия")
        val tula = PlaceLabel("Тула", "Тульская область", "Россия")
        val same = RecordingPlace(ryazan, ryazan.copy())
        assertEquals("Рязань", same.display)
        assertEquals("Рязань, Рязанская область, Россия", same.fullDisplay)
        assertTrue(same.isComplete)

        val different = RecordingPlace(ryazan, tula)
        assertEquals("Рязань — Тула", different.display)
        assertEquals("Рязань, Рязанская область, Россия — Тула, Тульская область, Россия", different.fullDisplay)

        val regionOnly = RecordingPlace(
            PlaceLabel(null, "Рязанская область", "Россия"),
            PlaceLabel(null, "Тульская область", "Россия"),
        )
        assertEquals("Рязанская область — Тульская область", regionOnly.display)

        // регион тот же, города нет — считаем одним местом
        val sameRegion = RecordingPlace(
            PlaceLabel(null, "Рязанская область", "Россия"),
            PlaceLabel(null, "Рязанская область", "Россия"),
        )
        assertEquals("Рязанская область", sameRegion.display)

        // город определился только на старте — показываем его
        val startOnly = RecordingPlace(ryazan, null)
        assertFalse(startOnly.isComplete)
        assertEquals("Рязань", startOnly.display)

        // финиш без старта
        val finishOnly = RecordingPlace(null, tula)
        assertEquals("Тула", finishOnly.display)
        assertNull(RecordingPlace().display)
    }

    @Test
    fun gpxDescriptionInsertReplaceAndParse() {
        val points = listOf(
            RecordedPoint(54.0, 38.0, 150.0, 0L),
            RecordedPoint(54.01, 38.01, 151.0, 1_000L),
        )
        val gpx = formatGpxSegments("Запись & тест", listOf(points))
        val desc = "Рязань, Рязанская область, Россия — Тула <Тульская>, Россия"
        val withDesc = setGpxDescription(gpx, desc)
        assertEquals(desc, parseGpxTrackDescription(withDesc))
        assertTrue(withDesc.contains("<desc>Рязань, Рязанская область, Россия — Тула &lt;Тульская&gt;, Россия</desc>"))
        assertEquals(2, parseGpxSegments(withDesc).single().size)
        // повторная установка заменяет <desc>, а не добавляет второй
        val replaced = setGpxDescription(withDesc, "Тула")
        assertEquals(1, Regex("<desc>").findAll(replaced).count())
        assertEquals("Тула", parseGpxTrackDescription(replaced))
        // старая запись без desc
        assertNull(parseGpxTrackDescription(gpx))
        // GPX без <trk> не меняется
        val other = "<gpx></gpx>"
        assertEquals(other, setGpxDescription(other, "Тула"))
    }

    @Test
    fun gpxTypeMarkerAndDrawnDetection() {
        val points = listOf(
            RecordedPoint(54.0, 38.0, null, 0L),
            RecordedPoint(54.01, 38.01, null, 1_000L),
        )
        val gpx = formatGpx("Свой трек 29.12.2026 09:44", points)
        val withType = setGpxTrackType(gpx, GPX_TRACK_TYPE_DRAWN)
        assertEquals("drawn", parseGpxTrackType(withType))
        assertEquals(1, Regex("<type>").findAll(withType).count())
        assertEquals(2, parseGpxSegments(withType).single().size)
        // desc и type уживаются вместе в любом порядке установки
        val typeThenDesc = setGpxDescription(withType, "Рязань")
        assertEquals("Рязань", parseGpxTrackDescription(typeThenDesc))
        assertEquals("drawn", parseGpxTrackType(typeThenDesc))
        val descThenType = setGpxTrackType(setGpxDescription(gpx, "Тула"), "drawn")
        assertEquals("Тула", parseGpxTrackDescription(descThenType))
        assertEquals("drawn", parseGpxTrackType(descThenType))
        val replaced = setGpxTrackType(descThenType, "other")
        assertEquals("other", parseGpxTrackType(replaced))
        assertEquals(1, Regex("<type>").findAll(replaced).count())
        assertTrue(isDrawnTrack("Свой трек 29.12.2026 09:44", null))
        assertTrue(isDrawnTrack("Любое имя", "drawn"))
        assertFalse(isDrawnTrack("Горный король 180", null))
        assertFalse(isDrawnTrack("Поход", "hiking"))
    }

    @Test
    fun gpxTrackNameReplaceKeepsOtherMetadata() {
        val points = listOf(
            RecordedPoint(54.0, 38.0, null, 0L),
            RecordedPoint(54.01, 38.01, null, 1_000L),
        )
        val gpx = formatGpx("Старое имя", points)
        val withMeta = setGpxTrackType(setGpxDescription(gpx, "Рязань"), GPX_TRACK_TYPE_DRAWN)
        val renamed = setGpxTrackName(withMeta, "Поход & <2026>")
        assertEquals("Поход & <2026>", parseGpxSummary(renamed, "fallback").name)
        assertTrue(renamed.contains("<name>Поход &amp; &lt;2026&gt;</name>"))
        assertEquals("Рязань", parseGpxTrackDescription(renamed))
        assertEquals("drawn", parseGpxTrackType(renamed))
        assertEquals(2, parseGpxSegments(renamed).single().size)
        // повторное переименование не добавляет второй <name>
        val again = setGpxTrackName(renamed, "Новое имя")
        assertEquals("Новое имя", parseGpxSummary(again, "fallback").name)
        assertEquals(1, Regex("<name>").findAll(again).count())
        // GPX без <trk> не меняется
        val other = "<gpx></gpx>"
        assertEquals(other, setGpxTrackName(other, "Имя"))
    }
}
