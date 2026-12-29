package dev.ultralightmaps.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class RecordingLogicTest {
    @Test
    fun haversineAndBearing() {
        val d = haversineMeters(0.0, 0.0, 0.0, 0.01)
        assertTrue(abs(d - 1111.95) < 0.5)
        assertEquals(0.0, initialBearingDegrees(43.0, 40.0, 44.0, 40.0), 0.1)
        assertEquals(90.0, initialBearingDegrees(0.0, 0.0, 0.0, 1.0), 0.1)
        assertEquals("С", cardinalRu(0.0))
        assertEquals("СВ", cardinalRu(45.0))
        assertEquals("З", cardinalRu(271.0))
        assertEquals("С", cardinalRu(350.0))
        assertEquals("СЗ", cardinalRu(320.0))
    }

    @Test
    fun barometerAndAngles() {
        assertEquals(0.0, barometricDeltaMeters(1000f, 1000f), 1e-6)
        val up = barometricDeltaMeters(1000f, 990f)
        assertTrue("вверх при падении давления: $up", up > 60.0 && up < 110.0)
        val down = barometricDeltaMeters(1000f, 1010f)
        assertTrue(down < -60.0 && down > -110.0)
        assertEquals(10.0, normalizeAngleDelta(370.0), 1e-9)
        assertEquals(-10.0, normalizeAngleDelta(-370.0), 1e-9)
        assertEquals(180.0, abs(normalizeAngleDelta(180.0)), 1e-9)
    }

    private fun sample(
        t: Long,
        lat: Double = 43.6,
        lon: Double = 40.5,
        acc: Float = 5f,
        speed: Float? = 1.2f,
    ) = GpsSample(
        lat = lat,
        lon = lon,
        accuracyM = acc,
        altitudeM = 1000.0,
        speedMps = speed,
        bearingDeg = 45f,
        timeUnixMs = t,
    )

    @Test
    fun firstFixAndMovingAcceptance() {
        val f = AdaptiveTrackFilter()
        val d1 = f.onSample(sample(0, speed = null))
        assertTrue(d1.accepted)
        assertEquals(2000L, d1.intervalMs)
        assertEquals(3f, d1.minDistanceM)

        // через 2 с смещение ~2.2 м (< 4 м) — отклоняем по дистанции
        val d2 = f.onSample(sample(2_000, lat = 43.60002))
        assertFalse(d2.accepted)
        assertEquals("distance", d2.rejectReason)

        // через 4 с от последней принятой точки (~4.4 м) — принимаем
        val d3 = f.onSample(sample(4_000, lat = 43.60004))
        assertTrue(d3.accepted)
        assertEquals(2, f.acceptedCount)

        // слишком частый вызов (через 1 с) — отклоняем по времени
        val d4 = f.onSample(sample(5_000, lat = 43.60008))
        assertFalse(d4.accepted)
        assertEquals("time", d4.rejectReason)
    }

    @Test
    fun badAccuracyIsRejectedAndDoesNotMoveBaseline() {
        val f = AdaptiveTrackFilter()
        assertTrue(f.onSample(sample(0)).accepted)
        val bad = f.onSample(sample(3_000, lat = 43.62, acc = 80f))
        assertFalse(bad.accepted)
        assertEquals("accuracy", bad.rejectReason)
        assertEquals(1, f.acceptedCount)
        // следующая хорошая точка рядом со старой базовой (а не с плохой) — отклонена по дистанции
        val near = f.onSample(sample(4_000, lat = 43.60001))
        assertFalse(near.accepted)
        assertEquals("distance", near.rejectReason)
    }

    @Test
    fun stationarySwitchesToSlowIntervalAndRejectsJitter() {
        val f = AdaptiveTrackFilter()
        assertTrue(f.onSample(sample(0, speed = 0f)).accepted)
        var t = 0L
        var last = f.onSample(sample(0, speed = 0f))
        // 35 секунд стоянки с джиттером 2 м каждые 5 с
        for (i in 1..7) {
            t = i * 5000L
            val jitter = if (i % 2 == 0) 0.00002 else -0.00002
            last = f.onSample(sample(t, lat = 43.6 + jitter, speed = 0f))
            assertFalse("джиттер на стоянке не должен писаться (i=$i)", last.accepted)
        }
        assertFalse(last.moving)
        assertEquals(15000L, last.intervalMs)
        assertEquals(10f, last.minDistanceM)

        // небольшой дрейф 5 м через 15 с — всё ещё отклоняется
        val drift = f.onSample(sample(t + 15_000, lat = 43.60005, speed = 0f))
        assertFalse(drift.accepted)
        assertEquals("stationary", drift.rejectReason)
        assertEquals(15000L, drift.intervalMs)
    }

    @Test
    fun movementAfterStationaryIsAccepted() {
        val f = AdaptiveTrackFilter()
        f.onSample(sample(0, speed = 0f))
        var t = 0L
        for (i in 1..7) {
            t = i * 5000L
            f.onSample(sample(t, lat = 43.6 + if (i % 2 == 0) 0.00001 else -0.00001, speed = 0f))
        }
        // пошли со скоростью 1.2 м/с: через 15 с сместились на ~18 м
        val start = f.onSample(sample(t + 15_000, lat = 43.60018, speed = 1.2f))
        assertTrue(start.accepted)
        assertTrue(start.moving)
        assertEquals(2000L, start.intervalMs)
        assertEquals(3f, start.minDistanceM)
    }

    @Test
    fun formatGpxEscapesAndFormats() {
        val pts = listOf(
            RecordedPoint(43.6123456, 40.5123456, 1234.56, 0L),
            RecordedPoint(43.6222222, 40.5222222, null, 3_600_000L),
        )
        val gpx = formatGpx("Поход & <тест> \"1\"", pts)
        assertTrue(gpx.contains("<gpx version=\"1.1\""))
        assertTrue(gpx.contains("<name>Поход &amp; &lt;тест&gt; &quot;1&quot;</name>"))
        assertTrue(gpx.contains("lat=\"43.612346\" lon=\"40.512346\""))
        assertTrue(gpx.contains("<ele>1234.6</ele>"))
        assertTrue(gpx.contains("<time>1970-01-01T00:00:00Z</time>"))
        assertTrue(gpx.contains("<time>1970-01-01T01:00:00Z</time>"))
        assertEquals(2, Regex("<trkpt").findAll(gpx).count())
        assertEquals("Поход & <тест> \"1\"", xmlUnescape("Поход &amp; &lt;тест&gt; &quot;1&quot;"))
        assertNotNull(recordingDisplayName(0L))
        val summary = parseGpxSummary(gpx, "fallback")
        assertEquals("Поход & <тест> \"1\"", summary.name)
        assertEquals(2, summary.pointCount)
        assertEquals(0L, summary.startedAtMs)
        assertEquals("fallback", parseGpxSummary("", "fallback").name)
        // имя путевой точки до <trk> не должно подменять имя трека
        val withWpt = "<gpx><wpt lat=\"1\" lon=\"2\"><name>ПП Пслух</name></wpt>" +
            "<trk><name>Горный король 180</name><trkseg><trkpt lat=\"1\" lon=\"2\"/></trkseg></trk></gpx>"
        assertEquals("Горный король 180", parseGpxSummary(withWpt, "fallback").name)
    }

    @Test
    fun formatGpxSegmentsKeepsPauseGaps() {
        val first = listOf(
            RecordedPoint(43.600000, 40.500000, 100.0, 0L),
            RecordedPoint(43.600100, 40.500100, 101.0, 2_000L),
        )
        val second = listOf(
            RecordedPoint(43.601000, 40.501000, 110.0, 600_000L),
        )
        val gpx = formatGpxSegments("Пауза", listOf(first, emptyList(), second))
        assertEquals(2, Regex("<trkseg>").findAll(gpx).count())
        assertEquals(3, Regex("<trkpt").findAll(gpx).count())
        assertEquals(2, parseGpxSegments(gpx).size)
        assertEquals(2, parseGpxSegments(gpx)[0].size)
        assertEquals(1, parseGpxSegments(gpx)[1].size)
        val summary = parseGpxSummary(gpx, "fallback")
        assertEquals("Пауза", summary.name)
        assertEquals(3, summary.pointCount)
        // без пауз — один сегмент, как раньше
        assertTrue(Regex("<trkseg>").findAll(formatGpx("Один", first)).count() == 1)
    }

    @Test
    fun parseGpxSegmentsFallbackAndProfileSampling() {
        val noSeg = "<gpx><trk><trkpt lat=\"1\" lon=\"2\"><ele>10</ele></trkpt>" +
            "<trkpt lon=\"3\" lat=\"4\"><ele>30</ele></trkpt></trk></gpx>"
        val segs = parseGpxSegments(noSeg)
        assertEquals(1, segs.size)
        assertEquals(GeoPoint(1.0, 2.0), segs[0][0])
        assertEquals(GeoPoint(4.0, 3.0), segs[0][1])
        val profile = parseGpxElevationProfile(noSeg)
        assertEquals(listOf(10.0, 30.0), profile)
        val many = (0 until 20).joinToString("") { "<trkpt lat=\"0\" lon=\"0\"><ele>$it</ele></trkpt>" }
        val sampled = parseGpxElevationProfile(many, maxSamples = 3)
        assertEquals(listOf(0.0, 9.0, 19.0), sampled)
        val json = lineSegmentsGeoJson(listOf(listOf(GeoPoint(1.0, 2.0), GeoPoint(3.0, 4.0)), listOf(GeoPoint(5.0, 6.0))))
        assertEquals(1, Regex("\"Feature\"").findAll(json).count())
        assertTrue(json.contains("[4.000000,3.000000]"))
    }

    @Test
    fun fmtDistanceFormatsMetersAndKilometers() {
        assertEquals("0 м", fmtDistance(0.0))
        assertEquals("26 м", fmtDistance(26.0))
        assertEquals("999 м", fmtDistance(999.4))
        assertEquals("1.0 км", fmtDistance(1000.0))
        assertEquals("1.5 км", fmtDistance(1500.0))
    }
}
