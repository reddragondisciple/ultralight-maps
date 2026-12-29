package dev.ultralightmaps.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

class FieldCheckLogicTest {
    @Test
    fun initialItemsCoverFieldCheck() {
        val items = FieldCheckLogic.initialItems()
        assertEquals(12, items.size)
        assertEquals(12, items.map { it.id }.toSet().size)
        assertTrue(items.all { it.status == FieldCheckStatus.PENDING })
        assertEquals(
            listOf(
                FieldCheckLogic.ITEM_MAP,
                FieldCheckLogic.ITEM_LIBRARY,
                FieldCheckLogic.ITEM_PERMISSIONS,
                FieldCheckLogic.ITEM_GPS,
                FieldCheckLogic.ITEM_RECORDING,
                FieldCheckLogic.ITEM_PAUSE,
                FieldCheckLogic.ITEM_NAVIGATION,
                FieldCheckLogic.ITEM_RECORDED_RETURN,
                FieldCheckLogic.ITEM_COMPASS,
                FieldCheckLogic.ITEM_BAROMETER,
                FieldCheckLogic.ITEM_NETWORK,
                FieldCheckLogic.ITEM_ASTRO,
            ),
            items.map { it.id },
        )
    }

    @Test
    fun pauseAndSegmentsEvaluation() {
        val goodPause = PauseCheckSnapshot(
            pauseConfirmed = true,
            pointsBefore = 3,
            pointsAfterHold = 3,
            pointsFrozen = true,
            resumed = true,
        )
        val ok = FieldCheckLogic.evaluatePauseAndSegments(
            pause = goodPause,
            pointsAfterResume = 2,
            stateSegmentSizes = listOf(3, 2),
            gpxSegmentSizes = listOf(3, 2),
        )
        assertEquals(FieldCheckStatus.OK, ok.status)
        assertTrue(ok.summary.contains("2 сегм"))
        assertTrue(ok.details.any { it.contains("до паузы: 3") && it.contains("+0") && it.contains("+2") })
        assertTrue(ok.details.any { it.contains("3+2") })

        // точки во время паузы не должны писаться
        val grew = FieldCheckLogic.evaluatePauseAndSegments(
            pause = goodPause.copy(pointsAfterHold = 4, pointsFrozen = false),
            pointsAfterResume = 2,
            stateSegmentSizes = listOf(3, 2),
            gpxSegmentSizes = listOf(3, 2),
        )
        assertEquals(FieldCheckStatus.FAIL, grew.status)

        // пауза не подтвердилась
        val notConfirmed = FieldCheckLogic.evaluatePauseAndSegments(
            pause = goodPause.copy(pauseConfirmed = false),
            pointsAfterResume = 2,
            stateSegmentSizes = listOf(3, 2),
            gpxSegmentSizes = listOf(3, 2),
        )
        assertEquals(FieldCheckStatus.FAIL, notConfirmed.status)

        // не возобновилась
        val notResumed = FieldCheckLogic.evaluatePauseAndSegments(
            pause = goodPause.copy(resumed = false),
            pointsAfterResume = 0,
            stateSegmentSizes = listOf(3),
            gpxSegmentSizes = listOf(3),
        )
        assertEquals(FieldCheckStatus.FAIL, notResumed.status)

        // сегменты GPX не совпадают с состоянием
        val mismatch = FieldCheckLogic.evaluatePauseAndSegments(
            pause = goodPause,
            pointsAfterResume = 2,
            stateSegmentSizes = listOf(3, 2),
            gpxSegmentSizes = listOf(5),
        )
        assertEquals(FieldCheckStatus.FAIL, mismatch.status)
        assertTrue(mismatch.details.any { it.contains("3+2") && it.contains("5") })

        // после паузы не было новых точек
        val noAfter = FieldCheckLogic.evaluatePauseAndSegments(
            pause = goodPause,
            pointsAfterResume = 0,
            stateSegmentSizes = listOf(3),
            gpxSegmentSizes = listOf(3),
        )
        assertEquals(FieldCheckStatus.WARN, noAfter.status)

        // до паузы не было точек
        val noBefore = FieldCheckLogic.evaluatePauseAndSegments(
            pause = goodPause.copy(pointsBefore = 0, pointsAfterHold = 0),
            pointsAfterResume = 3,
            stateSegmentSizes = listOf(3),
            gpxSegmentSizes = listOf(3),
        )
        assertEquals(FieldCheckStatus.WARN, noBefore.status)

        // GPX не сохранён
        val noGpx = FieldCheckLogic.evaluatePauseAndSegments(
            pause = goodPause,
            pointsAfterResume = 2,
            stateSegmentSizes = listOf(3, 2),
            gpxSegmentSizes = null,
        )
        assertEquals(FieldCheckStatus.WARN, noGpx.status)

        // после паузы не начат новый сегмент
        val oneSegment = FieldCheckLogic.evaluatePauseAndSegments(
            pause = goodPause,
            pointsAfterResume = 2,
            stateSegmentSizes = listOf(5),
            gpxSegmentSizes = listOf(5),
        )
        assertEquals(FieldCheckStatus.FAIL, oneSegment.status)

        // пауза не проверялась
        val skipped = FieldCheckLogic.evaluatePauseAndSegments(
            pause = null,
            pointsAfterResume = 0,
            stateSegmentSizes = emptyList(),
            gpxSegmentSizes = null,
        )
        assertEquals(FieldCheckStatus.SKIP, skipped.status)
    }

    @Test
    fun countsAndOverallStatus() {
        val items = listOf(
            FieldCheckItem("a", "A", FieldCheckStatus.OK),
            FieldCheckItem("b", "B", FieldCheckStatus.OK),
            FieldCheckItem("c", "C", FieldCheckStatus.SKIP),
        )
        assertEquals(FieldCheckCounts(ok = 2, warn = 0, fail = 0, skip = 1), FieldCheckLogic.counts(items))
        assertEquals(FieldCheckStatus.OK, FieldCheckLogic.overallStatus(items))
        assertEquals("OK: 2 · предупреждений: 0 · ошибок: 0 · пропущено: 1", FieldCheckLogic.summarize(items))

        val warn = items + FieldCheckItem("d", "D", FieldCheckStatus.WARN)
        assertEquals(FieldCheckStatus.WARN, FieldCheckLogic.overallStatus(warn))

        val fail = warn + FieldCheckItem("e", "E", FieldCheckStatus.FAIL)
        assertEquals(FieldCheckStatus.FAIL, FieldCheckLogic.overallStatus(fail))
        assertEquals("OK: 2 · предупреждений: 1 · ошибок: 1 · пропущено: 1", FieldCheckLogic.summarize(fail))

        // Pending/running не считаются итоговыми пунктами.
        assertEquals(FieldCheckStatus.SKIP, FieldCheckLogic.overallStatus(FieldCheckLogic.initialItems()))
    }

    @Test
    fun gpsAccuracyClassificationAndElapsedFormat() {
        assertEquals(GpsFixQuality.NONE, FieldCheckLogic.classifyAccuracy(null))
        assertEquals(GpsFixQuality.NONE, FieldCheckLogic.classifyAccuracy(Float.NaN))
        assertEquals(GpsFixQuality.GOOD, FieldCheckLogic.classifyAccuracy(5f))
        assertEquals(GpsFixQuality.GOOD, FieldCheckLogic.classifyAccuracy(50f))
        assertEquals(GpsFixQuality.WEAK, FieldCheckLogic.classifyAccuracy(50.1f))

        assertEquals("00:00", FieldCheckLogic.formatElapsed(0))
        assertEquals("00:00", FieldCheckLogic.formatElapsed(-5))
        assertEquals("01:15", FieldCheckLogic.formatElapsed(75))
    }

    @Test
    fun reportContainsDeviceResultsAndDetails() {
        val items = listOf(
            FieldCheckItem(
                id = FieldCheckLogic.ITEM_MAP,
                title = "Офлайн-карта и трек",
                status = FieldCheckStatus.OK,
                summary = "Офлайн-карта, трек и DEM готовы",
                details = listOf("Трек: Горный король 180", "DEM-профиль: 3851 точек"),
            ),
            FieldCheckItem(
                id = FieldCheckLogic.ITEM_GPS,
                title = "GPS-фикс",
                status = FieldCheckStatus.FAIL,
                summary = "Нет GPS-фикса за 90 с",
                details = listOf("Выйдите на открытое место"),
            ),
            FieldCheckItem(
                id = FieldCheckLogic.ITEM_COMPASS,
                title = "Компас",
                status = FieldCheckStatus.WARN,
                summary = "Нет данных",
            ),
        )
        val report = FieldCheckLogic.formatReport(
            items = items,
            deviceLines = listOf(
                "Устройство: OnePlus CPH2581",
                "Android: 16 (SDK 36)",
            ),
            elapsedSec = 42,
            generatedAtMs = 1_800_000_000_000L,
            cancelled = false,
            timeZone = TimeZone.getTimeZone("UTC"),
            locale = Locale.US,
        )
        assertTrue(report.startsWith("Ultralight Maps — полевая проверка"))
        assertTrue(report.contains("Дата: "))
        assertTrue(report.contains("Устройство: OnePlus CPH2581"))
        assertTrue(report.contains("Android: 16 (SDK 36)"))
        assertTrue(report.contains("Итог: OK: 1 · предупреждений: 1 · ошибок: 1"))
        assertTrue(report.contains("Время проверки: 42 с"))
        assertTrue(report.contains("[OK] Офлайн-карта и трек — Офлайн-карта, трек и DEM готовы"))
        assertTrue(report.contains("    - Трек: Горный король 180"))
        assertTrue(report.contains("[FAIL] GPS-фикс — Нет GPS-фикса за 90 с"))
        assertTrue(report.contains("[WARN] Компас — Нет данных"))
        assertTrue(!report.contains("остановлена пользователем"))

        val cancelled = FieldCheckLogic.formatReport(
            items = items,
            deviceLines = emptyList(),
            elapsedSec = 10,
            generatedAtMs = 1_800_000_000_000L,
            cancelled = true,
            timeZone = TimeZone.getTimeZone("UTC"),
            locale = Locale.US,
        )
        assertTrue(cancelled.contains("(остановлена пользователем)"))
        assertTrue(cancelled.contains("[SKIP]") || cancelled.contains("[WARN]"))
    }
}
