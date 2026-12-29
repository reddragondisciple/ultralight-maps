package dev.ultralightmaps.app

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Статус отдельного пункта полевой проверки. */
enum class FieldCheckStatus { PENDING, RUNNING, OK, WARN, FAIL, SKIP }

/** Один пункт полевой проверки: что проверяли, чем закончилось и подробности. */
data class FieldCheckItem(
    val id: String,
    val title: String,
    val status: FieldCheckStatus = FieldCheckStatus.PENDING,
    val summary: String = "ожидание…",
    val details: List<String> = emptyList(),
)

/** Состояние экрана/отчёта полевой проверки. */
data class FieldCheckState(
    val running: Boolean = false,
    val finished: Boolean = false,
    val cancelled: Boolean = false,
    val elapsedSec: Int = 0,
    val phase: String = "Подготовка…",
    val items: List<FieldCheckItem> = FieldCheckLogic.initialItems(),
    val summary: String = "",
    val reportText: String? = null,
    val reportFileName: String? = null,
    val reportPath: String? = null,
) {
    val counts: FieldCheckCounts get() = FieldCheckLogic.counts(items)
    val overall: FieldCheckStatus get() = FieldCheckLogic.overallStatus(items)
}

data class FieldCheckCounts(val ok: Int, val warn: Int, val fail: Int, val skip: Int)

/** Снимок проверки паузы тестовой записи (для чистой оценки сегментов). */
data class PauseCheckSnapshot(
    val pauseConfirmed: Boolean,
    val pointsBefore: Int,
    val pointsAfterHold: Int,
    val pointsFrozen: Boolean,
    val resumed: Boolean,
)

/** Итог проверки паузы и сегментов GPX. */
data class PauseSegmentsVerdict(
    val status: FieldCheckStatus,
    val summary: String,
    val details: List<String>,
)

enum class GpsFixQuality { GOOD, WEAK, NONE }

/**
 * Чистая (без Android) логика полевой проверки: список пунктов, итоги, формат отчёта.
 * Покрыта JVM-тестами (app/src/test/java/dev/ultralightmaps/app/FieldCheckLogicTest.kt).
 */
object FieldCheckLogic {
    const val ITEM_MAP = "map"
    const val ITEM_LIBRARY = "library"
    const val ITEM_PERMISSIONS = "permissions"
    const val ITEM_GPS = "gps"
    const val ITEM_RECORDING = "recording"
    const val ITEM_PAUSE = "pause"
    const val ITEM_NAVIGATION = "navigation"
    const val ITEM_RECORDED_RETURN = "recorded_return"
    const val ITEM_COMPASS = "compass"
    const val ITEM_BAROMETER = "barometer"
    const val ITEM_NETWORK = "network"
    const val ITEM_ASTRO = "astro"

    const val FIX_TIMEOUT_MS = 90_000L
    const val SETTLE_MS = 15_000L
    const val MAX_ACCURACY_M = 50f
    const val OFF_TRACK_WARN_M = 100.0

    fun initialItems(): List<FieldCheckItem> = listOf(
        FieldCheckItem(ITEM_MAP, "Офлайн-карта и трек"),
        FieldCheckItem(ITEM_LIBRARY, "Библиотека треков и слои"),
        FieldCheckItem(ITEM_PERMISSIONS, "Разрешения"),
        FieldCheckItem(ITEM_GPS, "GPS-фикс"),
        FieldCheckItem(ITEM_RECORDING, "Запись трека и GPX"),
        FieldCheckItem(ITEM_PAUSE, "Пауза записи и сегменты GPX"),
        FieldCheckItem(ITEM_NAVIGATION, "Ведение по треку"),
        FieldCheckItem(ITEM_RECORDED_RETURN, "Возврат по своей записи"),
        FieldCheckItem(ITEM_COMPASS, "Компас"),
        FieldCheckItem(ITEM_BAROMETER, "Барометр"),
        FieldCheckItem(ITEM_NETWORK, "Сеть и подложка"),
        FieldCheckItem(ITEM_ASTRO, "Фоторежим (астрономия)"),
    )

    fun initialState(): FieldCheckState = FieldCheckState()

    fun counts(items: List<FieldCheckItem>): FieldCheckCounts {
        var ok = 0
        var warn = 0
        var fail = 0
        var skip = 0
        items.forEach { item ->
            when (item.status) {
                FieldCheckStatus.OK -> ok++
                FieldCheckStatus.WARN -> warn++
                FieldCheckStatus.FAIL -> fail++
                FieldCheckStatus.SKIP -> skip++
                FieldCheckStatus.PENDING, FieldCheckStatus.RUNNING -> Unit
            }
        }
        return FieldCheckCounts(ok, warn, fail, skip)
    }

    fun overallStatus(items: List<FieldCheckItem>): FieldCheckStatus {
        val c = counts(items)
        return when {
            c.fail > 0 -> FieldCheckStatus.FAIL
            c.warn > 0 -> FieldCheckStatus.WARN
            c.ok > 0 -> FieldCheckStatus.OK
            else -> FieldCheckStatus.SKIP
        }
    }

    fun summarize(items: List<FieldCheckItem>): String {
        val c = counts(items)
        val parts = ArrayList<String>(4)
        parts.add("OK: ${c.ok}")
        parts.add("предупреждений: ${c.warn}")
        parts.add("ошибок: ${c.fail}")
        if (c.skip > 0) parts.add("пропущено: ${c.skip}")
        return parts.joinToString(" · ")
    }

    fun classifyAccuracy(bestAccuracyM: Float?): GpsFixQuality = when {
        bestAccuracyM == null || !bestAccuracyM.isFinite() -> GpsFixQuality.NONE
        bestAccuracyM <= MAX_ACCURACY_M -> GpsFixQuality.GOOD
        else -> GpsFixQuality.WEAK
    }

    fun formatElapsed(totalSec: Int): String {
        val safe = totalSec.coerceAtLeast(0)
        return String.format(Locale.US, "%02d:%02d", safe / 60, safe % 60)
    }

    /**
     * Чистая оценка проверки паузы записи и сегментов GPX:
     * пауза подтверждена, точки во время паузы не писались, запись возобновилась,
     * а сохранённый GPX содержит те же непустые сегменты (`<trkseg>`), что и состояние записи.
     */
    fun evaluatePauseAndSegments(
        pause: PauseCheckSnapshot?,
        pointsAfterResume: Int,
        stateSegmentSizes: List<Int>,
        gpxSegmentSizes: List<Int>?,
    ): PauseSegmentsVerdict {
        val before = pause?.pointsBefore ?: 0
        val afterHold = pause?.pointsAfterHold ?: before
        val during = (afterHold - before).coerceAtLeast(0)
        val after = pointsAfterResume.coerceAtLeast(0)
        val details = ArrayList<String>(4)
        details.add("Точек до паузы: $before · во время паузы: +$during · после возобновления: +$after")
        if (stateSegmentSizes.isNotEmpty() || gpxSegmentSizes != null) {
            details.add(
                "Сегменты: в состоянии ${stateSegmentSizes.joinToString("+").ifEmpty { "—" }} · " +
                    "в GPX ${gpxSegmentSizes?.joinToString("+") ?: "—"}"
            )
        }
        fun verdict(status: FieldCheckStatus, summary: String, vararg extra: String) =
            PauseSegmentsVerdict(status, summary, details + extra.toList())

        if (pause == null) return verdict(FieldCheckStatus.SKIP, "Пауза не проверялась")
        if (!pause.pauseConfirmed) {
            return verdict(
                FieldCheckStatus.FAIL,
                "Пауза записи не подтвердилась",
                "Проверьте кнопку «Пауза» в навигационной панели/уведомлении",
            )
        }
        if (!pause.pointsFrozen) {
            return verdict(FieldCheckStatus.FAIL, "Во время паузы продолжали записываться точки")
        }
        if (!pause.resumed) {
            return verdict(FieldCheckStatus.FAIL, "Запись не возобновилась после паузы")
        }
        if (gpxSegmentSizes == null) {
            return verdict(
                FieldCheckStatus.WARN,
                "Пауза работает, но GPX не сохранён — сегменты не проверены",
            )
        }
        if (stateSegmentSizes != gpxSegmentSizes || stateSegmentSizes.any { it <= 0 }) {
            return verdict(
                FieldCheckStatus.FAIL,
                "Сегменты GPX не совпадают с записью",
                "Ожидались размеры сегментов ${stateSegmentSizes.joinToString("+")}, " +
                    "в GPX ${gpxSegmentSizes.joinToString("+")}",
            )
        }
        if (before == 0) {
            return verdict(
                FieldCheckStatus.WARN,
                "Пауза работает, но до паузы не было точек",
                "Пройдитесь 20–30 м до паузы и после неё, чтобы проверить оба сегмента",
            )
        }
        if (after == 0) {
            return verdict(
                FieldCheckStatus.WARN,
                "Пауза работает, но после неё не было новых точек",
                "Пройдитесь 20–30 м после возобновления записи",
            )
        }
        if (stateSegmentSizes.size < 2) {
            return verdict(
                FieldCheckStatus.FAIL,
                "После паузы не начат новый сегмент трека",
                "Ожидались минимум 2 сегмента, получен ${stateSegmentSizes.size}",
            )
        }
        details.add("Участок паузы исключён из трека: разрыв <trkseg> без соединительной линии")
        return PauseSegmentsVerdict(
            FieldCheckStatus.OK,
            "Пауза и сегменты GPX работают: ${gpxSegmentSizes.size} сегм.",
            details,
        )
    }

    private fun marker(status: FieldCheckStatus): String = when (status) {
        FieldCheckStatus.OK -> "[OK]"
        FieldCheckStatus.WARN -> "[WARN]"
        FieldCheckStatus.FAIL -> "[FAIL]"
        FieldCheckStatus.SKIP -> "[SKIP]"
        FieldCheckStatus.RUNNING -> "[RUN]"
        FieldCheckStatus.PENDING -> "[...]"
    }

    fun formatReport(
        items: List<FieldCheckItem>,
        deviceLines: List<String>,
        elapsedSec: Int,
        generatedAtMs: Long,
        cancelled: Boolean = false,
        timeZone: TimeZone = TimeZone.getDefault(),
        locale: Locale = Locale.getDefault(),
    ): String {
        val dateFormat = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", locale).apply {
            this.timeZone = timeZone
        }
        val sb = StringBuilder()
        sb.appendLine("Ultralight Maps — полевая проверка")
        sb.appendLine("Дата: ${dateFormat.format(Date(generatedAtMs))}")
        deviceLines.forEach { line ->
            if (line.isNotBlank()) sb.appendLine(line)
        }
        sb.appendLine("Итог: ${summarize(items)}")
        sb.appendLine(
            "Время проверки: ${elapsedSec.coerceAtLeast(0)} с" +
                if (cancelled) " (остановлена пользователем)" else ""
        )
        sb.appendLine()
        items.forEach { item ->
            val summary = if (item.summary.isNotBlank()) " — ${item.summary}" else ""
            sb.appendLine("${marker(item.status)} ${item.title}$summary")
            item.details.forEach { detail ->
                if (detail.isNotBlank()) sb.appendLine("    - $detail")
            }
            sb.appendLine()
        }
        return sb.toString().trimEnd() + "\n"
    }
}
