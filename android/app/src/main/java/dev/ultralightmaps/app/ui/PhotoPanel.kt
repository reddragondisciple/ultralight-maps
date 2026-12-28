package dev.ultralightmaps.app.ui

import android.content.res.Configuration
import android.graphics.Paint
import android.graphics.Typeface
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.ultralightmaps.app.AssetDemTileFetcher
import dev.ultralightmaps.app.dsoMatchesQuery
import dev.ultralightmaps.app.LightPollutionInfo
import dev.ultralightmaps.app.LightPollutionRepository
import dev.ultralightmaps.app.OfflineMapData
import dev.ultralightmaps.app.WeatherForecast
import dev.ultralightmaps.app.WeatherRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.ultralight_ffi.BrightStarFfi
import uniffi.ultralight_ffi.ConstellationLineFfi
import uniffi.ultralight_ffi.DsoPositionFfi
import uniffi.ultralight_ffi.PlanetFfi
import uniffi.ultralight_ffi.SkyEventsFfi
import uniffi.ultralight_ffi.SkyStateFfi
import uniffi.ultralight_ffi.TrackCoordinate
import uniffi.ultralight_ffi.computeDemProfile
import uniffi.ultralight_ffi.computeHorizon
import uniffi.ultralight_ffi.brightestStarsAt
import uniffi.ultralight_ffi.constellationLinesAt
import uniffi.ultralight_ffi.dsoPositionsAt
import uniffi.ultralight_ffi.planetsAt
import uniffi.ultralight_ffi.skyEventsBetween
import uniffi.ultralight_ffi.skyStateAt
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.ceil

private const val PHOTO_TAG = "UltralightPhoto"
private const val HORIZON_AZIMUTHS = 72
private const val HORIZON_MAX_DISTANCE_M = 20_000.0
private const val OBSERVER_HEIGHT_M = 1.7
private const val HOUR_SECONDS = 3600.0
private const val DAY_SECONDS = 86400.0

/** Точка наблюдения, выбранная пользователем долгим нажатием на карте. */
data class PhotoViewpoint(val lat: Double, val lon: Double, val elevationM: Double? = null)

private data class Viewpoint(
    val lat: Double,
    val lon: Double,
    val elevationM: Double?,
    val label: String,
)

private fun defaultViewpoint(data: OfflineMapData): Viewpoint {
    val coords = data.trackCoordinates
    if (data.demProfile.size == coords.size && coords.isNotEmpty()) {
        val idx = data.demProfile.indices.maxByOrNull { data.demProfile[it] } ?: 0
        return Viewpoint(coords[idx].lat, coords[idx].lon, data.demProfile[idx], "высшая точка трека по DEM")
    }
    val mid = coords[coords.size / 2]
    return Viewpoint(mid.lat, mid.lon, data.eleMaxM, "середина трека")
}

private fun dsoVisibility(d: DsoPositionFfi, horizon: List<Double>): String {
    if (d.altitudeDeg < 0.0) return "под горизонтом"
    val h = horizonAt(d.azimuthDeg, horizon)
    return when {
        h == null -> "над горизонтом (нет данных рельефа)"
        d.altitudeDeg < h + 2.0 -> "скрыто рельефом"
        d.altitudeDeg < 5.0 -> "низко над рельефом"
        else -> "видно над рельефом"
    }
}

private fun dsoCategory(kind: String): String = when (kind) {
    "G", "GGroup", "GPair", "IG" -> "galaxy"
    "OCl", "GCl", "*Ass", "Cl+N" -> "cluster"
    else -> "nebula"
}

private fun localDayRange(unixSeconds: Double): Pair<Double, Double> {
    val cal = Calendar.getInstance()
    cal.timeInMillis = (unixSeconds * 1000.0).toLong()
    cal.set(Calendar.HOUR_OF_DAY, 0)
    cal.set(Calendar.MINUTE, 0)
    cal.set(Calendar.SECOND, 0)
    cal.set(Calendar.MILLISECOND, 0)
    val start = cal.timeInMillis / 1000.0
    cal.add(Calendar.DAY_OF_YEAR, 1)
    return start to cal.timeInMillis / 1000.0
}

private val RU_LOCALE = Locale.forLanguageTag("ru-RU")

private fun formatDateTime(unixSeconds: Double): String =
    SimpleDateFormat("EEE, dd MMM yyyy · HH:mm", RU_LOCALE).format(Date((unixSeconds * 1000.0).toLong()))

private fun formatClock(unixSeconds: Double?): String {
    if (unixSeconds == null) return "—"
    return SimpleDateFormat("HH:mm", RU_LOCALE).format(Date((unixSeconds * 1000.0).toLong()))
}

private fun f1(value: Double): String = String.format(Locale.US, "%.1f", value)

private fun f0(value: Double): String = String.format(Locale.US, "%.0f", value)

private fun pctStr(value: Int?): String = if (value == null) "—" else "$value%"

private fun tempStr(value: Double?): String =
    if (value == null) "—" else String.format(Locale.US, "%.1f °C", value)

private fun windStr(value: Double?): String =
    if (value == null) "—" else String.format(Locale.US, "%.1f м/с", value)

private fun horizonAt(azimuthDeg: Double, horizon: List<Double>): Double? {
    if (horizon.isEmpty()) return null
    val n = horizon.size
    val idx = (((azimuthDeg / 360.0) * n).toInt() % n + n) % n
    val value = horizon[idx]
    return if (value.isFinite()) value else null
}

private fun visibilityText(altitudeDeg: Double, azimuthDeg: Double, horizon: List<Double>): Pair<String, Boolean> {
    if (altitudeDeg < 0.0) return "под горизонтом" to false
    val h = horizonAt(azimuthDeg, horizon)
    return if (h == null) {
        "выше горизонта (нет данных рельефа по азимуту)" to true
    } else if (altitudeDeg < h) {
        "скрыто рельефом (горизонт ${f1(h)}°)" to false
    } else {
        "видно над рельефом (горизонт ${f1(h)}°)" to true
    }
}

private fun dsoKindRu(kind: String): String = when (kind) {
    "G" -> "галактика"
    "GGroup" -> "группа галактик"
    "GPair" -> "пара галактик"
    "OCl" -> "рассеянное скопление"
    "GCl" -> "шаровое скопление"
    "PN" -> "планетарная туманность"
    "HII" -> "область HII"
    "Neb" -> "туманность"
    "SNR" -> "остаток сверхновой"
    "RfN" -> "отражательная туманность"
    "Cl+N" -> "скопление с туманностью"
    "DrkN" -> "тёмная туманность"
    "*Ass" -> "звёздная ассоциация"
    "IG" -> "взаимодействующие галактики"
    "EmN" -> "эмиссионная туманность"
    else -> "объект"
}

private fun skyDarkness(sunAlt: Double): String = when {
    sunAlt > 0.0 -> "день"
    sunAlt > -6.0 -> "гражданские сумерки"
    sunAlt > -12.0 -> "навигационные сумерки"
    sunAlt > -18.0 -> "астрономические сумерки"
    else -> "астрономическая ночь (тёмное небо)"
}

@Composable
fun PhotoPanel(
    data: OfflineMapData,
    timeUnix: Double,
    viewpointOverride: PhotoViewpoint?,
    onTimeChange: (Double) -> Unit,
    onClose: () -> Unit,
    nightMode: Boolean,
    onNightModeChange: (Boolean) -> Unit,
    collapsed: Boolean,
    onCollapsedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val palette = LocalAppPalette.current
    val lpScope = rememberCoroutineScope()
    var lpRefresh by remember { mutableStateOf(0) }
    var lpImportMessage by remember { mutableStateOf<String?>(null) }
    val lpImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            lpScope.launch {
                lpImportMessage = null
                val result = runCatching {
                    withContext(Dispatchers.IO) {
                        val app = context.applicationContext
                        val stream = app.contentResolver.openInputStream(uri)
                            ?: throw IllegalStateException("не удалось открыть файл")
                        stream.use { LightPollutionRepository.importPackZip(app, it) }
                    }
                }
                result.onSuccess { title ->
                    lpImportMessage = "Пак засветки импортирован: $title"
                    lpRefresh++
                }.onFailure { lpImportMessage = "Импорт не удался: ${it.message}" }
            }
        }
    }
    val viewpoint by produceState<Viewpoint>(
        initialValue = viewpointOverride?.let { Viewpoint(it.lat, it.lon, it.elevationM, "выбрана на карте") }
            ?: defaultViewpoint(data),
        data.trackHash,
        viewpointOverride,
    ) {
        val override = viewpointOverride
        value = if (override == null) {
            defaultViewpoint(data)
        } else {
            val elevation = override.elevationM ?: withContext(Dispatchers.IO) {
                runCatching {
                    computeDemProfile(
                        AssetDemTileFetcher(context.applicationContext),
                        listOf(TrackCoordinate(override.lat, override.lon)),
                        12,
                    ).firstOrNull()
                }.getOrNull()
            }
            Viewpoint(override.lat, override.lon, elevation, "выбрана на карте")
        }
    }

    val horizon by produceState<List<Double>>(initialValue = emptyList(), data.trackHash, viewpoint.lat, viewpoint.lon) {
        value = withContext(Dispatchers.IO) {
            try {
                computeHorizon(
                    fetcher = AssetDemTileFetcher(context.applicationContext),
                    lat = viewpoint.lat,
                    lon = viewpoint.lon,
                    observerHeightM = OBSERVER_HEIGHT_M,
                    maxDistanceM = HORIZON_MAX_DISTANCE_M,
                    azimuthCount = HORIZON_AZIMUTHS,
                    zoom = 10,
                )
            } catch (t: Throwable) {
                Log.w(PHOTO_TAG, "computeHorizon failed: ${t.message}")
                emptyList()
            }
        }
    }

    val sky by produceState<SkyStateFfi?>(initialValue = null, viewpoint.lat, viewpoint.lon, timeUnix) {
        value = withContext(Dispatchers.Default) {
            runCatching { skyStateAt(timeUnix, viewpoint.lat, viewpoint.lon) }.getOrNull()
        }
    }

    val lightPollution by produceState<LightPollutionInfo?>(initialValue = null, viewpoint.lat, viewpoint.lon, lpRefresh) {
        value = withContext(Dispatchers.IO) {
            LightPollutionRepository.estimate(context.applicationContext, viewpoint.lat, viewpoint.lon)
        }
    }

    val dsoList by produceState<List<DsoPositionFfi>>(initialValue = emptyList(), viewpoint.lat, viewpoint.lon, timeUnix) {
        value = withContext(Dispatchers.Default) {
            runCatching { dsoPositionsAt(timeUnix, viewpoint.lat, viewpoint.lon) }.getOrDefault(emptyList())
        }
    }

    var showConstellations by remember { mutableStateOf(false) }

    val planets by produceState<List<PlanetFfi>>(emptyList(), viewpoint.lat, viewpoint.lon, timeUnix) {
        value = withContext(Dispatchers.Default) {
            runCatching { planetsAt(timeUnix, viewpoint.lat, viewpoint.lon) }.getOrDefault(emptyList())
        }
    }

    val constellationLines by produceState<List<ConstellationLineFfi>>(
        initialValue = emptyList(), viewpoint.lat, viewpoint.lon, timeUnix, showConstellations,
    ) {
        value = if (!showConstellations) emptyList() else withContext(Dispatchers.Default) {
            runCatching { constellationLinesAt(timeUnix, viewpoint.lat, viewpoint.lon) }.getOrDefault(emptyList())
        }
    }

    val brightStars by produceState<List<BrightStarFfi>>(
        initialValue = emptyList(), viewpoint.lat, viewpoint.lon, timeUnix, showConstellations,
    ) {
        value = if (!showConstellations) emptyList() else withContext(Dispatchers.Default) {
            runCatching { brightestStarsAt(timeUnix, viewpoint.lat, viewpoint.lon) }.getOrDefault(emptyList())
        }
    }

    val dayStart = remember(timeUnix) { localDayRange(timeUnix).first }
    val events by produceState<SkyEventsFfi?>(initialValue = null, viewpoint.lat, viewpoint.lon, dayStart) {
        value = withContext(Dispatchers.Default) {
            runCatching {
                val (start, end) = localDayRange(timeUnix)
                skyEventsBetween(viewpoint.lat, viewpoint.lon, start, end)
            }.getOrNull()
        }
    }

    var forecast by remember { mutableStateOf<WeatherForecast?>(null) }
    var weatherRefreshing by remember { mutableStateOf(false) }
    var weatherError by remember { mutableStateOf<String?>(null) }
    var dsoFilter by remember { mutableStateOf("all") }
    var dsoQuery by remember { mutableStateOf("") }
    var showSun by remember { mutableStateOf(true) }
    var showMoon by remember { mutableStateOf(true) }
    var showMw by remember { mutableStateOf(true) }
    var pinnedDso by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showDsoPicker by remember { mutableStateOf(false) }
    var showPlanets by remember { mutableStateOf(true) }
    var focalText by remember { mutableStateOf("50") }
    var profileZoom by remember { mutableStateOf(1f) }
    var frameAz by remember { mutableStateOf(180.0) }
    var frameAlt by remember { mutableStateOf(0.0) }
    var zoomCenterAz by remember { mutableStateOf(180.0) }
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val focalParsed = focalText.trim().replace(',', '.').toDoubleOrNull()
    val focalValid = focalParsed != null && focalParsed in 4.0..2000.0
    val focalMm = focalParsed?.takeIf { it in 4.0..2000.0 } ?: 50.0
    val horizontalFov = 2.0 * Math.toDegrees(atan(36.0 / (2.0 * focalMm)))
    val verticalFov = 2.0 * Math.toDegrees(atan(24.0 / (2.0 * focalMm)))
    val focalLabel = (if (focalMm % 1.0 == 0.0) focalMm.toInt().toString() else f1(focalMm)) +
        " мм · ${f1(horizontalFov)}°×${f1(verticalFov)}°"
    val scope = rememberCoroutineScope()
    LaunchedEffect(viewpoint.lat, viewpoint.lon) {
        weatherError = null
        forecast = withContext(Dispatchers.IO) {
            WeatherRepository.loadCache(context.applicationContext, viewpoint.lat, viewpoint.lon)
        }
    }

    val fullscreen = isLandscape || !collapsed
    Surface(
        modifier = modifier,
        shape = if (fullscreen) RoundedCornerShape(0.dp) else RoundedCornerShape(14.dp),
        color = if (fullscreen) palette.card.copy(alpha = 1f) else palette.card,
        contentColor = palette.bodyText,
        tonalElevation = 2.dp,
        shadowElevation = 4.dp,
    ) {
        if (isLandscape) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.displayCutout)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = formatDateTime(timeUnix),
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                    val compact = PaddingValues(horizontal = 5.dp, vertical = 2.dp)
                    TextButton(onClick = { onTimeChange(timeUnix - DAY_SECONDS) }, contentPadding = compact) { Text("−1д") }
                    TextButton(onClick = { onTimeChange(timeUnix - HOUR_SECONDS) }, contentPadding = compact) { Text("−1ч") }
                    TextButton(onClick = { onTimeChange(System.currentTimeMillis() / 1000.0) }, contentPadding = compact) { Text("Сейчас") }
                    TextButton(onClick = { onTimeChange(timeUnix + HOUR_SECONDS) }, contentPadding = compact) { Text("+1ч") }
                    TextButton(onClick = { onTimeChange(timeUnix + DAY_SECONDS) }, contentPadding = compact) { Text("+1д") }
                    TextButton(onClick = onClose, contentPadding = compact) { Text("✕") }
                }
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    HorizonChart(
                        horizon = horizon,
                        sky = sky,
                        showSun = showSun,
                        showMoon = showMoon,
                        showMw = showMw,
                        showPlanets = showPlanets,
                        dsoMarkers = dsoList.filter { it.id in pinnedDso },
                        planets = planets,
                        constellationLines = constellationLines,
                        brightestStars = brightStars,
                        profileZoom = profileZoom,
                        zoomCenterAz = zoomCenterAz,
                        focalMm = focalMm,
                        frameAz = frameAz,
                        frameAlt = frameAlt,
                        onFrameChange = { az, alt -> frameAz = az; frameAlt = alt },
                        frameLabel = focalLabel,
                        symbolSizeSp = 16f,
                        modifier = Modifier.fillMaxSize(),
                    )
                    Column(
                        modifier = Modifier.align(Alignment.TopEnd).padding(4.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        PhotoChip("＋", selected = false, compact = true) {
                            if (profileZoom <= 1.001f) zoomCenterAz = frameAz
                            profileZoom = (profileZoom * 1.25f).coerceAtMost(8f)
                        }
                        PhotoChip("−", selected = false, compact = true) {
                            profileZoom = (profileZoom / 1.25f).coerceAtLeast(1f)
                        }
                        if (profileZoom > 1.001f) {
                            Text(
                                text = "${profileZoom.let { f1(it.toDouble()) }}×",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.textSecondary,
                                modifier = Modifier.padding(horizontal = 4.dp),
                            )
                            PhotoChip("1×", selected = false, compact = true) {
                                profileZoom = 1f
                                zoomCenterAz = 180.0
                            }
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                ObjectChipsFlow(
                    showSun = showSun,
                    showMoon = showMoon,
                    showMw = showMw,
                    showPlanets = showPlanets,
                    showConstellations = showConstellations,
                    pinnedDso = pinnedDso,
                    onToggleSun = { showSun = !showSun },
                    onToggleMoon = { showMoon = !showMoon },
                    onToggleMw = { showMw = !showMw },
                    onTogglePlanets = { showPlanets = !showPlanets },
                    onToggleConstellations = { showConstellations = !showConstellations },
                    onOpenDsoPicker = { showDsoPicker = true },
                    onRemoveDso = { id -> pinnedDso = pinnedDso - id },
                    compact = true,
                )
            }
        } else {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Фоторежим",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = { onCollapsedChange(!collapsed) },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                ) {
                    Text(if (collapsed) "▴" else "▾")
                }
                TextButton(
                    onClick = { onNightModeChange(!nightMode) },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                ) {
                    Text(if (nightMode) "День" else "Ночь")
                }
                TextButton(
                    onClick = onClose,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                ) {
                    Text("К карте")
                }
            }
            if (collapsed) {
                val skyLine = sky?.let { skyDarkness(it.sunAltitudeDeg) } ?: "расчёт неба…"
                val lpLine = lightPollution?.let { " · засветка: ${it.zone}" } ?: ""
                Text(
                    text = "${formatDateTime(timeUnix)} · $skyLine$lpLine",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                )
                Text(
                    text = String.format(
                        Locale.US,
                        "%.4f, %.4f · %s",
                        viewpoint.lat,
                        viewpoint.lon,
                        viewpoint.elevationM?.let { "${f0(it)} м" } ?: "высота неизвестна",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                )
            } else {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            val elevationText = viewpoint.elevationM?.let { "${f0(it)} м" } ?: "высота по DEM неизвестна"
            Text(
                text = String.format(
                    Locale.US,
                    "Точка: %.4f, %.4f · %s · %s · долгое нажатие на карте — выбрать",
                    viewpoint.lat,
                    viewpoint.lon,
                    viewpoint.label,
                    elevationText,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = palette.textSecondary,
            )
            Spacer(Modifier.height(4.dp))
            Text(formatDateTime(timeUnix), style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                val compact = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                TextButton(onClick = { onTimeChange(timeUnix - DAY_SECONDS) }, contentPadding = compact) { Text("−1д") }
                TextButton(onClick = { onTimeChange(timeUnix - HOUR_SECONDS) }, contentPadding = compact) { Text("−1ч") }
                TextButton(onClick = { onTimeChange(System.currentTimeMillis() / 1000.0) }, contentPadding = compact) { Text("Сейчас") }
                TextButton(onClick = { onTimeChange(timeUnix + HOUR_SECONDS) }, contentPadding = compact) { Text("+1ч") }
                TextButton(onClick = { onTimeChange(timeUnix + DAY_SECONDS) }, contentPadding = compact) { Text("+1д") }
            }

            Spacer(Modifier.height(6.dp))
            Text(
                text = "Объекты на профиле горизонта:",
                style = MaterialTheme.typography.bodySmall,
                color = palette.textSecondary,
            )
            ObjectChipsFlow(
                showSun = showSun,
                showMoon = showMoon,
                showMw = showMw,
                showPlanets = showPlanets,
                showConstellations = showConstellations,
                pinnedDso = pinnedDso,
                onToggleSun = { showSun = !showSun },
                onToggleMoon = { showMoon = !showMoon },
                onToggleMw = { showMw = !showMw },
                onTogglePlanets = { showPlanets = !showPlanets },
                onToggleConstellations = { showConstellations = !showConstellations },
                onOpenDsoPicker = { showDsoPicker = true },
                onRemoveDso = { id -> pinnedDso = pinnedDso - id },
            )
            val chartDso = dsoList.filter { it.id in pinnedDso }
            HorizonChart(
                horizon = horizon,
                sky = sky,
                showSun = showSun,
                showMoon = showMoon,
                showMw = showMw,
                showPlanets = showPlanets,
                dsoMarkers = chartDso,
                planets = planets,
                constellationLines = constellationLines,
                brightestStars = brightStars,
                profileZoom = 1f,
                zoomCenterAz = 180.0,
                focalMm = focalMm,
                frameAz = frameAz,
                frameAlt = frameAlt,
                onFrameChange = { az, alt -> frameAz = az; frameAlt = alt },
                frameLabel = null,
                symbolSizeSp = 13f,
                modifier = Modifier.fillMaxWidth().height(140.dp),
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            ) {
                OutlinedTextField(
                    value = focalText,
                    onValueChange = { value ->
                        val cleaned = value.filter { it.isDigit() || it == '.' || it == ',' }.take(6)
                        focalText = cleaned
                    },
                    label = { Text("Фокус, мм", style = MaterialTheme.typography.bodySmall) },
                    singleLine = true,
                    isError = !focalValid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.width(132.dp),
                )
                Column {
                    Text(
                        text = if (focalValid) {
                            "Рамка кадра: ${f1(horizontalFov)}° × ${f1(verticalFov)}°"
                        } else {
                            "Фокус 4–2000 мм; сейчас как 50 мм: ${f1(horizontalFov)}° × ${f1(verticalFov)}°"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = "Полный кадр 36×24 мм, камера горизонтально. Рамку тяните долгим нажатием по профилю.",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                    )
                }
            }
            Text(
                text = "Горизонт по азимутам (0–360°, DEM z10, до 20 км) · шкала N E S W · " +
                    "Млечный Путь — линией и точкой центра" +
                    (if (showPlanets) " · планеты и светила — астрономическими символами" else "") +
                    (if (showConstellations) " · созвездия: линии + ярчайшие звёзды" else "") +
                    (if (chartDso.isNotEmpty()) " · DSO: ${chartDso.joinToString { it.id }}" else ""),
                style = MaterialTheme.typography.bodySmall,
                color = palette.textSecondary,
            )

            Spacer(Modifier.height(8.dp))

            val s = sky
            if (s == null) {
                Text("Расчёт положения светил…", style = MaterialTheme.typography.bodySmall)
            } else {
                Text(
                    text = "Небо: ${skyDarkness(s.sunAltitudeDeg)}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                val lp = lightPollution
                if (lp == null) {
                    val coverage = LightPollutionRepository.coverageLabel(context.applicationContext)
                    Text(
                        text = "Засветка: точка вне области слоя ($coverage)",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                    )
                } else {
                    Row(verticalAlignment = Alignment.Top) {
                        Box(
                            modifier = Modifier
                                .padding(top = 3.dp, end = 6.dp)
                                .size(10.dp)
                                .background(androidx.compose.ui.graphics.Color(lp.colorRgb))
                        )
                        Column {
                            Text(
                                text = "Засветка (VIIRS ${lp.year}, слой «${lp.title}»): зона ${lp.zone} · " +
                                    "LPI ${lp.lpiRange} · яркость зенита ${lp.brightnessMagRange} mag/arcsec²",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.link,
                            )
                            Text(
                                text = String.format(
                                    Locale.US,
                                    "Индекс свечения %.3f · радиантность %.2f нВт/(см²·ср) · " +
                                        "VIIRS VNL © EOG, Colorado School of Mines (CC-BY 4.0)",
                                    lp.glowIndex,
                                    lp.radiance,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.textSecondary,
                            )
                        }
                    }
                }
                Column {
                    TextButton(
                        onClick = { lpImportLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    ) {
                        Text("Импорт пака засветки (.zip)")
                    }
                    lpImportMessage?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.positive,
                        )
                    }
                }
                val sunStatus = visibilityText(s.sunAltitudeDeg, s.sunAzimuthDeg, horizon)
                ObjectRow(
                    title = "☉\uFE0E Солнце",
                    titleColor = palette.sunColor,
                    info = "высота ${f1(s.sunAltitudeDeg)}° · азимут ${f0(s.sunAzimuthDeg)}°",
                    status = sunStatus.first,
                    visible = sunStatus.second,
                )
                val moonStatus = visibilityText(s.moonAltitudeDeg, s.moonAzimuthDeg, horizon)
                ObjectRow(
                    title = "☽\uFE0E Луна",
                    titleColor = palette.moonColor,
                    info = "высота ${f1(s.moonAltitudeDeg)}° · азимут ${f0(s.moonAzimuthDeg)}° · освещённость ${f0(s.moonIllumination * 100.0)}%",
                    status = moonStatus.first,
                    visible = moonStatus.second,
                )
                if (showPlanets && planets.isNotEmpty()) {
                    planets.forEach { p ->
                        val planetStatus = visibilityText(p.altitudeDeg, p.azimuthDeg, horizon)
                        ObjectRow(
                            title = "${p.symbol}\uFE0E ${p.nameRu}",
                            titleColor = planetColor(p.id, palette.night),
                            info = "высота ${f1(p.altitudeDeg)}° · азимут ${f0(p.azimuthDeg)}°",
                            status = planetStatus.first,
                            visible = planetStatus.second,
                        )
                    }
                }
                val mwStatus = visibilityText(s.milkyWayAltitudeDeg, s.milkyWayAzimuthDeg, horizon)
                val mwDark = s.sunAltitudeDeg < -12.0
                ObjectRow(
                    title = "Млечный Путь (центр Галактики)",
                    info = "высота ${f1(s.milkyWayAltitudeDeg)}° · азимут ${f0(s.milkyWayAzimuthDeg)}°",
                    status = when {
                        !mwStatus.second -> mwStatus.first
                        mwDark -> mwStatus.first
                        else -> "над рельефом, но небо светлое (Солнце ${f1(s.sunAltitudeDeg)}°)"
                    },
                    visible = mwStatus.second && mwDark,
                )

                if (dsoList.isNotEmpty()) {
                    val aboveHorizon = dsoList.filter { d ->
                        d.altitudeDeg > 5.0 &&
                            d.altitudeDeg > ((horizonAt(d.azimuthDeg, horizon) ?: -90.0) + 2.0)
                    }
                    val query = dsoQuery.trim().lowercase(Locale.ROOT)
                    val inCategory = { d: DsoPositionFfi -> dsoFilter == "all" || dsoCategory(d.kind) == dsoFilter }
                    val visibleDsos = aboveHorizon.filter(inCategory).sortedBy { it.magnitude }
                    val searchResults = if (query.isEmpty()) {
                        emptyList()
                    } else {
                        dsoList.filter { d ->
                            inCategory(d) && dsoMatchesQuery(
                                d.id, d.commonName, d.constellation, d.constellationRu, query,
                            )
                        }.sortedWith(compareByDescending<DsoPositionFfi> { it.altitudeDeg > 5.0 }.thenBy { it.magnitude })
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = if (query.isEmpty()) {
                            "Объекты глубокого космоса над рельефом: ${visibleDsos.size}" +
                                (if (dsoFilter == "all") "" else " (фильтр; всего ${aboveHorizon.size})") +
                                (if (s.sunAltitudeDeg > -12.0) " · небо светлое" else "")
                        } else {
                            "Поиск DSO «${dsoQuery.trim()}»: найдено ${searchResults.size}" +
                                (if (s.sunAltitudeDeg > -12.0) " · небо светлое" else "")
                        },
                        style = MaterialTheme.typography.titleSmall,
                    )
                    OutlinedTextField(
                        value = dsoQuery,
                        onValueChange = { dsoQuery = it },
                        label = { Text("Поиск: M31, Andromeda, Андромеда, And") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            "all" to "Все",
                            "galaxy" to "Галактики",
                            "cluster" to "Скопления",
                            "nebula" to "Туманности",
                        ).forEach { (key, label) ->
                            FilterChip(
                                selected = dsoFilter == key,
                                onClick = { dsoFilter = key },
                                label = { Text(label) },
                            )
                        }
                    }
                    Text(
                        text = "Тап по объекту — добавить/убрать его на профиле горизонта",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                    )
                    if (query.isEmpty()) {
                        if (visibleDsos.isEmpty()) {
                            Text(
                                text = "Нет объектов выбранной категории выше 5° и рельефа",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.textSecondary,
                            )
                        } else {
                            visibleDsos.take(12).forEach { d ->
                                val common = if (d.commonName.isNotBlank()) " (${d.commonName})" else ""
                                val const = if (d.constellation.isNotBlank()) {
                                    if (d.constellationRu.isNotBlank()) " · ${d.constellation} (${d.constellationRu})"
                                    else " · ${d.constellation}"
                                } else ""
                                val pinned = d.id in pinnedDso
                                Text(
                                    text = "${if (pinned) "★ " else ""}${d.id}$common$const · ${dsoKindRu(d.kind)} · ${f1(d.magnitude)}ᵐ · высота ${f0(d.altitudeDeg)}°, азимут ${f0(d.azimuthDeg)}°",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            pinnedDso = if (pinned) pinnedDso - d.id else pinnedDso + d.id
                                        }
                                        .padding(vertical = 2.dp),
                                )
                            }
                        }
                    } else if (searchResults.isEmpty()) {
                        Text(
                            text = "Ничего не найдено (обозначение, английское/русское название или созвездие)",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary,
                        )
                    } else {
                        searchResults.take(20).forEach { d ->
                            val common = if (d.commonName.isNotBlank()) " (${d.commonName})" else ""
                            val const = if (d.constellation.isNotBlank()) {
                                if (d.constellationRu.isNotBlank()) " · ${d.constellation} (${d.constellationRu})"
                                else " · ${d.constellation}"
                            } else ""
                            val pinned = d.id in pinnedDso
                            Text(
                                text = "${if (pinned) "★ " else ""}${d.id}$common$const · ${dsoKindRu(d.kind)} · ${f1(d.magnitude)}ᵐ · " +
                                    "высота ${f0(d.altitudeDeg)}°, азимут ${f0(d.azimuthDeg)}° · ${dsoVisibility(d, horizon)}",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        pinnedDso = if (pinned) pinnedDso - d.id else pinnedDso + d.id
                                    }
                                    .padding(vertical = 2.dp),
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
            val ev = events
            if (ev == null) {
                Text("Расчёт событий суток…", style = MaterialTheme.typography.bodySmall)
            } else {
                Text("События на локальные сутки", style = MaterialTheme.typography.titleSmall)
                EventRow("Восход / закат Солнца", ev.sunrise, ev.sunset)
                RangeRow("Золотой час, утро", ev.goldenMorningStart, ev.goldenMorningEnd)
                RangeRow("Золотой час, вечер", ev.goldenEveningStart, ev.goldenEveningEnd)
                RangeRow("Синий час, утро", ev.blueMorningStart, ev.blueMorningEnd)
                RangeRow("Синий час, вечер", ev.blueEveningStart, ev.blueEveningEnd)
                EventRow("Гражданские сумерки", ev.civilDawn, ev.civilDusk)
                EventRow("Навигационные сумерки", ev.nauticalDawn, ev.nauticalDusk)
                EventRow("Астрономические сумерки", ev.astronomicalDawn, ev.astronomicalDusk)
                EventRow("Солнечный полдень", ev.solarNoon, null)
                EventRow("Восход / заход Луны", ev.moonrise, ev.moonset)
            }

            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Погода (Open-Meteo, почасовой)",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        if (!weatherRefreshing) {
                            weatherRefreshing = true
                            weatherError = null
                            scope.launch {
                                try {
                                    forecast = withContext(Dispatchers.IO) {
                                        WeatherRepository.fetchAndSave(
                                            context.applicationContext,
                                            viewpoint.lat,
                                            viewpoint.lon,
                                        )
                                    }
                                } catch (t: Throwable) {
                                    Log.w(PHOTO_TAG, "weather fetch failed: ${t.message}")
                                    weatherError = t.message ?: t.toString()
                                } finally {
                                    weatherRefreshing = false
                                }
                            }
                        }
                    },
                    enabled = !weatherRefreshing,
                ) {
                    Text(if (weatherRefreshing) "Загрузка…" else "Обновить")
                }
            }
            if (weatherError != null) {
                Text(
                    text = "Ошибка прогноза: $weatherError",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.negative,
                )
            }
            val weather = forecast
            if (weather == null) {
                Text(
                    text = "Прогноз не загружен. Нажмите «Обновить» при наличии сети — он сохранится для офлайна.",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                )
            } else {
                val hour = WeatherRepository.hourAt(weather, timeUnix)
                if (hour == null) {
                    Text(
                        text = "На выбранное время нет данных (почасовой прогноз доступен на 7 суток от даты получения).",
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    Text(
                        text = "На ${formatClock(hour.timeUnix / 1000.0)}: облачность ${pctStr(hour.cloudCover)} " +
                            "(низкая ${pctStr(hour.cloudLow)}, средняя ${pctStr(hour.cloudMid)}, высокая ${pctStr(hour.cloudHigh)})",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = "Температура ${tempStr(hour.temperatureC)} · ветер ${windStr(hour.windSpeedMs)} · " +
                            "осадки ${pctStr(hour.precipitationProbability)}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(
                    text = "Прогноз получен: ${formatDateTime(weather.fetchedAtUnix.toDouble())}",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                )
            }
            Spacer(Modifier.height(6.dp))
            }
            }
            if (showDsoPicker) {
                DsoPickerDialog(
                    dsoList = dsoList,
                    pinned = pinnedDso,
                    onToggle = { id ->
                        pinnedDso = if (id in pinnedDso) pinnedDso - id else pinnedDso + id
                    },
                    onDismiss = { showDsoPicker = false },
                )
            }
        }
        }
        if (showDsoPicker && isLandscape) {
            DsoPickerDialog(
                dsoList = dsoList,
                pinned = pinnedDso,
                onToggle = { id ->
                    pinnedDso = if (id in pinnedDso) pinnedDso - id else pinnedDso + id
                },
                onDismiss = { showDsoPicker = false },
            )
        }
    }
}

@Composable
private fun PhotoChip(label: String, selected: Boolean, compact: Boolean = false, onClick: () -> Unit) {
    val palette = LocalAppPalette.current
    val shape = RoundedCornerShape(16.dp)
    val borderColor = if (selected) MaterialTheme.colorScheme.primary else palette.textSecondary.copy(alpha = 0.5f)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(
                if (selected) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                shape,
            )
            .border(1.dp, borderColor, shape)
            .clickable(onClick = onClick)
            .padding(
                horizontal = if (compact) 6.dp else 8.dp,
                vertical = if (compact) 3.dp else 6.dp,
            ),
    ) {
        Text(
            text = label,
            style = if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium,
            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else palette.bodyText,
        )
    }
}

@Composable
private fun ObjectChipsFlow(
    showSun: Boolean,
    showMoon: Boolean,
    showMw: Boolean,
    showPlanets: Boolean,
    showConstellations: Boolean,
    pinnedDso: Set<String>,
    onToggleSun: () -> Unit,
    onToggleMoon: () -> Unit,
    onToggleMw: () -> Unit,
    onTogglePlanets: () -> Unit,
    onToggleConstellations: () -> Unit,
    onOpenDsoPicker: () -> Unit,
    onRemoveDso: (String) -> Unit,
    compact: Boolean = false,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(if (compact) 3.dp else 4.dp),
        verticalArrangement = Arrangement.spacedBy(if (compact) 3.dp else 4.dp),
    ) {
        PhotoChip("☉\uFE0E Солнце", selected = showSun, compact = compact, onClick = onToggleSun)
        PhotoChip("☽\uFE0E Луна", selected = showMoon, compact = compact, onClick = onToggleMoon)
        PhotoChip("Планеты", selected = showPlanets, compact = compact, onClick = onTogglePlanets)
        PhotoChip("Млечный Путь", selected = showMw, compact = compact, onClick = onToggleMw)
        PhotoChip("Созвездия", selected = showConstellations, compact = compact, onClick = onToggleConstellations)
        PhotoChip("＋ DSO", selected = false, compact = compact, onClick = onOpenDsoPicker)
        pinnedDso.sorted().forEach { id ->
            PhotoChip("$id ✕", selected = true, compact = compact) { onRemoveDso(id) }
        }
    }
}

@Composable
private fun DsoPickerDialog(
    dsoList: List<DsoPositionFfi>,
    pinned: Set<String>,
    onToggle: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = LocalAppPalette.current
    var query by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("DSO на профиле горизонта") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Поиск: M31, Андромеда, Ori") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = if (dsoList.isEmpty()) "Каталог ещё загружается…" else "Выбрано: ${pinned.size} · тап по строке добавляет/убирает объект",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                )
                val filtered = dsoList.filter {
                    dsoMatchesQuery(it.id, it.commonName, it.constellation, it.constellationRu, query)
                }.sortedWith(
                    compareByDescending<DsoPositionFfi> { it.id in pinned }
                        .thenByDescending { it.altitudeDeg > 5.0 }
                        .thenBy { it.magnitude }
                )
                if (filtered.isEmpty() && dsoList.isNotEmpty()) {
                    Text("Ничего не найдено", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                }
                filtered.take(60).forEach { d ->
                    val isPinned = d.id in pinned
                    val common = if (d.commonName.isNotBlank()) " (${d.commonName})" else ""
                    val const = d.constellationRu.ifBlank { d.constellation }
                    Text(
                        text = "${if (isPinned) "★" else "☆"} ${d.id}$common · $const · высота ${f0(d.altitudeDeg)}°",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isPinned) palette.positive else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onToggle(d.id) }
                            .padding(vertical = 5.dp),
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Готово") } },
    )
}

@Composable
private fun ObjectRow(
    title: String,
    info: String,
    status: String,
    visible: Boolean,
    titleColor: Color? = null,
) {
    val palette = LocalAppPalette.current
    Column(modifier = Modifier.padding(vertical = 2.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            color = titleColor ?: palette.bodyText,
        )
        Text(
            text = "$info · $status",
            style = MaterialTheme.typography.bodySmall,
            color = if (visible) palette.positive else palette.warning,
        )
    }
}

@Composable
private fun EventRow(title: String, first: Double?, second: Double?) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = if (second == null) formatClock(first) else "${formatClock(first)} / ${formatClock(second)}",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun RangeRow(title: String, start: Double?, end: Double?) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = if (start == null || end == null) "—" else "${formatClock(start)}–${formatClock(end)}",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/** Цвет планеты: в ночной палитре ярче, в дневной — темнее, чтобы читалось на светлом фоне. */
private fun planetColor(id: String, night: Boolean): Color = when (id) {
    "mercury" -> if (night) Color(0xFFCFC6BC) else Color(0xFF857B70)
    "venus" -> if (night) Color(0xFFF4E6B4) else Color(0xFFB89F45)
    "mars" -> if (night) Color(0xFFFF8C6C) else Color(0xFFC0502C)
    "jupiter" -> if (night) Color(0xFFEAC090) else Color(0xFFAD7738)
    "saturn" -> if (night) Color(0xFFEBD07E) else Color(0xFFA4862C)
    "uranus" -> if (night) Color(0xFF8FE2E2) else Color(0xFF2B9797)
    "neptune" -> if (night) Color(0xFF93ACFF) else Color(0xFF3F5FC0)
    else -> if (night) Color(0xFFE8B8A8) else Color(0xFF4A4A4A)
}

private fun normalizeAz(azDeg: Double): Double = ((azDeg % 360.0) + 360.0) % 360.0

/** Азимут, приведённый в полуинтервал [viewStart, viewStart + 360). */
private fun azInView(azDeg: Double, viewStart: Double): Double =
    ((azDeg - viewStart) % 360.0 + 360.0) % 360.0 + viewStart

/** Ближайший к ref эквивалент угла deg (с точностью до 360°). */
private fun nearestAz(deg: Double, ref: Double): Double =
    deg + 360.0 * Math.round((ref - deg) / 360.0)

/** Линейная интерполяция профиля горизонта (кольцевой массив по азимуту). */
private fun horizonSample(horizon: List<Double>, azDeg: Double): Double {
    if (horizon.isEmpty()) return Double.NaN
    val n = horizon.size
    val pos = normalizeAz(azDeg) / 360.0 * n
    val i0 = pos.toInt() % n
    val i1 = (i0 + 1) % n
    val t = pos - pos.toInt()
    val a = horizon[i0]
    val b = horizon[i1]
    return when {
        a.isFinite() && b.isFinite() -> a + (b - a) * t
        a.isFinite() -> a
        b.isFinite() -> b
        else -> Double.NaN
    }
}

/** Маркер на профиле: светило рисуется символом, DSO — точкой с подписью, центр Галактики — точкой. */
private data class ChartMarker(
    val symbol: String?,
    val label: String?,
    val azDeg: Double,
    val altDeg: Double,
    val color: Color,
)

private data class ChartGeom(
    val width: Float,
    val height: Float,
    val plotH: Float,
    val altMin: Double,
    val altMax: Double,
    val viewCenter: Double,
    val viewSpan: Double,
    val viewStart: Double,
    val viewEnd: Double,
)

private fun xForAz(azDeg: Double, g: ChartGeom): Float =
    ((azInView(azDeg, g.viewStart) - g.viewStart) / g.viewSpan * g.width).toFloat()

private fun yForAlt(altDeg: Double, g: ChartGeom): Float {
    val span = (g.altMax - g.altMin).coerceAtLeast(1.0)
    return (g.plotH - ((altDeg - g.altMin) / span).toFloat() * g.plotH).coerceIn(2f, g.plotH - 2f)
}

@Composable
private fun HorizonChart(
    horizon: List<Double>,
    sky: SkyStateFfi?,
    showSun: Boolean,
    showMoon: Boolean,
    showMw: Boolean,
    showPlanets: Boolean,
    dsoMarkers: List<DsoPositionFfi>,
    planets: List<PlanetFfi>,
    constellationLines: List<ConstellationLineFfi>,
    brightestStars: List<BrightStarFfi>,
    profileZoom: Float,
    zoomCenterAz: Double,
    focalMm: Double,
    frameAz: Double,
    frameAlt: Double,
    onFrameChange: (Double, Double) -> Unit,
    frameLabel: String?,
    modifier: Modifier = Modifier,
    symbolSizeSp: Float = 15f,
) {
    val palette = LocalAppPalette.current
    val density = LocalDensity.current
    var chartSize by remember { mutableStateOf(IntSize.Zero) }

    val zoom = profileZoom.coerceIn(1f, 8f).toDouble()
    val viewSpan = 360.0 / zoom
    val viewCenter = if (zoom > 1.0001) zoomCenterAz else 180.0
    val viewStart = viewCenter - viewSpan / 2.0
    val viewEnd = viewCenter + viewSpan / 2.0

    // Светила: Солнце, Луна и планеты — астрономическими символами в своих цветах.
    val symbolMarkers = ArrayList<ChartMarker>()
    if (sky != null) {
        if (showSun) {
            symbolMarkers.add(
                ChartMarker("\u2609\uFE0E", null, sky.sunAzimuthDeg, sky.sunAltitudeDeg, palette.sunColor)
            )
        }
        if (showMoon) {
            symbolMarkers.add(
                ChartMarker("\u263D\uFE0E", null, sky.moonAzimuthDeg, sky.moonAltitudeDeg, palette.moonColor)
            )
        }
    }
    if (showPlanets) {
        planets.forEach { p ->
            symbolMarkers.add(
                ChartMarker("${p.symbol}\uFE0E", null, p.azimuthDeg, p.altitudeDeg, planetColor(p.id, palette.night))
            )
        }
    }
    val dotMarkers = ArrayList<ChartMarker>()
    if (showMw && sky != null) {
        // Центр Галактики — точкой без подписи.
        dotMarkers.add(ChartMarker(null, null, sky.milkyWayAzimuthDeg, sky.milkyWayAltitudeDeg, palette.mwColor))
    }
    val dsoColor = Color(0xFF2AA198)
    dsoMarkers.forEach { dotMarkers.add(ChartMarker(null, it.id, it.azimuthDeg, it.altitudeDeg, dsoColor)) }
    val mwBand = if (showMw && sky != null) sky.milkyWayBand else emptyList()
    val starsSorted = brightestStars.sortedBy { it.magnitude }

    fun azVisible(azDeg: Double): Boolean {
        val a = azInView(azDeg, viewStart)
        return a >= viewStart - 1e-6 && a <= viewEnd + 1e-6
    }

    // Вертикальный диапазон: рельеф в видимой части + маркеры в кадре.
    var hMax = -90.0
    var hMin = 90.0
    var hSeen = false
    for (i in 0 until 144) {
        val az = viewStart + viewSpan * i / 143.0
        val v = horizonSample(horizon, az)
        if (v.isFinite()) {
            if (v > hMax) hMax = v
            if (v < hMin) hMin = v
            hSeen = true
        }
    }
    val maxH = if (hSeen) hMax.coerceAtLeast(5.0) else 5.0
    val minH = if (hSeen) hMin.coerceAtMost(-5.0) else -5.0
    val allMarkers = symbolMarkers + dotMarkers
    val markerMax = allMarkers.filter { azVisible(it.azDeg) }.maxOfOrNull { it.altDeg } ?: 0.0
    val markerMin = allMarkers.filter { azVisible(it.azDeg) }.minOfOrNull { it.altDeg } ?: 0.0
    val bandMax = mwBand
        .filter { it.altitudeDeg >= 0.0 && azVisible(it.azimuthDeg) }
        .maxOfOrNull { it.altitudeDeg } ?: 0.0
    val altMax = maxOf(maxH + 2.0, markerMax, bandMax, 10.0)
    val altMin = minOf(minH - 2.0, markerMin, -10.0)

    val axisHPx = with(density) { 15.dp.toPx() }
    val plotHPx = (chartSize.height - axisHPx).coerceAtLeast(10f)
    val geom = ChartGeom(
        width = chartSize.width.toFloat(),
        height = chartSize.height.toFloat(),
        plotH = plotHPx,
        altMin = altMin,
        altMax = altMax,
        viewCenter = viewCenter,
        viewSpan = viewSpan,
        viewStart = viewStart,
        viewEnd = viewEnd,
    )
    val geomState = rememberUpdatedState(geom)
    val frameAzState = rememberUpdatedState(frameAz)
    val frameAltState = rememberUpdatedState(frameAlt)
    val focalState = rememberUpdatedState(focalMm)
    val onFrameChangeState = rememberUpdatedState(onFrameChange)

    val horizontalFov = 2.0 * Math.toDegrees(atan(36.0 / (2.0 * focalMm)))
    val verticalFov = 2.0 * Math.toDegrees(atan(24.0 / (2.0 * focalMm)))

    Box(modifier = modifier.onSizeChanged { chartSize = it }) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    var grabAz = 0.0
                    var grabAlt = 0.0
                    detectDragGesturesAfterLongPress(
                        onDragStart = { offset ->
                            val g = geomState.value
                            if (g.width > 0f && g.plotH > 0f &&
                                offset.x >= 0f && offset.x <= g.width &&
                                offset.y >= 0f && offset.y <= g.plotH
                            ) {
                                val pressAz = normalizeAz(
                                    g.viewStart + (offset.x / g.width).toDouble() * g.viewSpan
                                )
                                val pressAlt = g.altMin +
                                    (1.0 - (offset.y / g.plotH).toDouble()) * (g.altMax - g.altMin)
                                val curAz = frameAzState.value
                                val curAlt = frameAltState.value
                                val f = focalState.value
                                val hFov = 2.0 * Math.toDegrees(atan(36.0 / (2.0 * f)))
                                val vFov = 2.0 * Math.toDegrees(atan(24.0 / (2.0 * f)))
                                val altSpan = (g.altMax - g.altMin).coerceAtLeast(1.0)
                                val period = g.width * (360.0 / g.viewSpan)
                                val baseX = (azInView(curAz, g.viewStart) - g.viewStart) / g.viewSpan * g.width
                                val centerY = g.plotH - (curAlt - g.altMin) / altSpan * g.plotH
                                val halfW = hFov / g.viewSpan * g.width / 2.0
                                val halfH = vFov / altSpan * g.plotH / 2.0
                                var inside = false
                                for (k in -2..2) {
                                    val cx = baseX + k * period
                                    if (offset.x >= cx - halfW && offset.x <= cx + halfW &&
                                        offset.y >= centerY - halfH && offset.y <= centerY + halfH
                                    ) {
                                        inside = true
                                    }
                                }
                                if (inside) {
                                    grabAz = ((curAz - pressAz + 540.0) % 360.0) - 180.0
                                    grabAlt = curAlt - pressAlt
                                } else {
                                    // Долгое нажатие вне рамки переносит её центр в точку нажатия.
                                    grabAz = 0.0
                                    grabAlt = 0.0
                                    onFrameChangeState.value(pressAz, pressAlt.coerceIn(g.altMin, g.altMax))
                                }
                            }
                        },
                        onDrag = { change, _ ->
                            val g = geomState.value
                            if (g.width > 0f && g.plotH > 0f) {
                                change.consume()
                                val px = change.position.x.coerceIn(0f, g.width)
                                val py = change.position.y.coerceIn(0f, g.plotH)
                                val pAz = g.viewStart + (px / g.width).toDouble() * g.viewSpan
                                val pAlt = g.altMin +
                                    (1.0 - (py / g.plotH).toDouble()) * (g.altMax - g.altMin)
                                val newAz = normalizeAz(pAz + grabAz)
                                val newAlt = (pAlt + grabAlt).coerceIn(g.altMin, g.altMax)
                                onFrameChangeState.value(newAz, newAlt)
                            }
                        },
                        onDragEnd = {},
                        onDragCancel = {},
                    )
                },
        ) {
            val g = geom
            val w = g.width
            val h = g.height
            val plotH = g.plotH
            if (w <= 0f || h <= 0f) return@Canvas
            fun inViewAz(az: Double): Boolean {
                val a = azInView(az, g.viewStart)
                return a >= g.viewStart - 1e-6 && a <= g.viewEnd + 1e-6
            }
            fun xOf(az: Double): Float = xForAz(az, g)
            fun yOf(alt: Double): Float = yForAlt(alt, g)

            // Линия математического горизонта (0°).
            val y0 = yOf(0.0)
            drawLine(
                palette.horizonGrid,
                start = Offset(0f, y0),
                end = Offset(w, y0),
                strokeWidth = 1f,
            )

            // Профиль рельефа в видимом окне азимутов: заливка + линия (разрывы на NaN).
            if (horizon.isNotEmpty()) {
                val samples = 181
                val pts = ArrayList<Offset>()
                fun flushSegment() {
                    if (pts.size >= 2) {
                        val linePath = Path()
                        val fillPath = Path()
                        linePath.moveTo(pts[0].x, pts[0].y)
                        fillPath.moveTo(pts[0].x, plotH)
                        fillPath.lineTo(pts[0].x, pts[0].y)
                        for (k in 1 until pts.size) {
                            linePath.lineTo(pts[k].x, pts[k].y)
                            fillPath.lineTo(pts[k].x, pts[k].y)
                        }
                        fillPath.lineTo(pts.last().x, plotH)
                        fillPath.close()
                        drawPath(fillPath, color = palette.horizon.copy(alpha = 0.18f))
                        drawPath(
                            linePath,
                            color = palette.horizon,
                            style = Stroke(width = 1.6.dp.toPx(), join = StrokeJoin.Round, cap = StrokeCap.Round),
                        )
                    }
                    pts.clear()
                }
                for (i in 0 until samples) {
                    val az = g.viewStart + g.viewSpan * i / (samples - 1.0)
                    val v = horizonSample(horizon, az)
                    if (v.isFinite()) {
                        pts.add(Offset(w * i / (samples - 1).toFloat(), yOf(v)))
                    } else {
                        flushSegment()
                    }
                }
                flushSegment()
            }

            // Минимальные созвездия и ярчайшие звёзды (только над горизонтом и в видимом окне).
            if (constellationLines.isNotEmpty() || starsSorted.isNotEmpty()) {
                clipRect(left = 0f, top = 0f, right = w, bottom = plotH) {
                    val constellationColor = palette.link.copy(alpha = 0.45f)
                    for (seg in constellationLines) {
                        if (seg.aAltitudeDeg < 0.0 || seg.bAltitudeDeg < 0.0) continue
                        val a1 = azInView(seg.aAzimuthDeg, g.viewStart)
                        var a2 = azInView(seg.bAzimuthDeg, g.viewStart)
                        val d = a2 - a1
                        if (d > 180.0) a2 -= 360.0
                        if (d < -180.0) a2 += 360.0
                        if (maxOf(a1, a2) < g.viewStart || minOf(a1, a2) > g.viewEnd) continue
                        val x1 = ((a1 - g.viewStart) / g.viewSpan * w).toFloat()
                        val x2 = ((a2 - g.viewStart) / g.viewSpan * w).toFloat()
                        if (maxOf(x1, x2) < 0f || minOf(x1, x2) > w) continue
                        drawLine(
                            color = constellationColor,
                            start = Offset(x1, yOf(seg.aAltitudeDeg)),
                            end = Offset(x2, yOf(seg.bAltitudeDeg)),
                            strokeWidth = 1.0.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                    }
                    val starDotColor = palette.bodyText.copy(alpha = 0.85f)
                    val starLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = palette.bodyText.toArgb()
                        textSize = 8.sp.toPx()
                    }
                    val occupied = ArrayList<FloatArray>()
                    for (star in starsSorted) {
                        if (star.altitudeDeg < 0.0 || star.altitudeDeg > g.altMax) continue
                        if (!inViewAz(star.azimuthDeg)) continue
                        val x = xOf(star.azimuthDeg)
                        val y = yOf(star.altitudeDeg)
                        drawCircle(color = starDotColor, radius = 1.7.dp.toPx(), center = Offset(x, y))
                        if (star.magnitude > 2.5) continue
                        val tw = starLabelPaint.measureText(star.name)
                        val th = starLabelPaint.textSize
                        val lx = (x - tw / 2f).coerceIn(0f, (w - tw).coerceAtLeast(0f))
                        val ly = if (y > th + 4.dp.toPx()) y - 4.dp.toPx() else y + th + 3.dp.toPx()
                        if (ly > plotH - 1.dp.toPx()) continue
                        val rect = floatArrayOf(lx - 1.dp.toPx(), ly - th, lx + tw + 1.dp.toPx(), ly + 1.dp.toPx())
                        val overlaps = occupied.any { r ->
                            rect[0] < r[2] && rect[2] > r[0] && rect[1] < r[3] && rect[3] > r[1]
                        }
                        if (overlaps) continue
                        occupied.add(rect)
                        drawContext.canvas.nativeCanvas.drawText(star.name, lx, ly, starLabelPaint)
                    }
                }
            }

            // Линия Млечного Пути: дуга галактического экватора над горизонтом.
            if (mwBand.size >= 2) {
                clipRect(left = 0f, top = 0f, right = w, bottom = plotH) {
                    var prevDeg: Double? = null
                    var prevY = 0f
                    for (p in mwBand) {
                        if (p.altitudeDeg < 0.0) {
                            prevDeg = null
                            continue
                        }
                        val raw = azInView(p.azimuthDeg, g.viewStart)
                        val prev = prevDeg
                        val deg = if (prev == null) raw else nearestAz(raw, prev)
                        val y = yOf(p.altitudeDeg)
                        if (prev != null && abs(deg - prev) <= 90.0) {
                            val x1 = ((prev - g.viewStart) / g.viewSpan * w).toFloat()
                            val x2 = ((deg - g.viewStart) / g.viewSpan * w).toFloat()
                            if (maxOf(x1, x2) >= 0f && minOf(x1, x2) <= w) {
                                drawLine(
                                    color = palette.mwColor.copy(alpha = 0.85f),
                                    start = Offset(x1, prevY),
                                    end = Offset(x2, y),
                                    strokeWidth = 2.6.dp.toPx(),
                                    cap = StrokeCap.Round,
                                )
                            }
                        }
                        prevDeg = deg
                        prevY = y
                    }
                }
            }

            // Рамка кадра объектива (полный кадр 36×24 мм, камера горизонтально).
            clipRect(left = 0f, top = 0f, right = w, bottom = plotH) {
                val halfH = horizontalFov / 2.0
                val halfV = verticalFov / 2.0
                val topAlt = (frameAlt + halfV).coerceAtMost(g.altMax + 20.0)
                val bottomAlt = (frameAlt - halfV).coerceAtLeast(g.altMin - 20.0)
                val frameTop = (plotH - ((topAlt - g.altMin) / (g.altMax - g.altMin)).toFloat() * plotH)
                    .coerceIn(0f, plotH)
                val frameBottom = (plotH - ((bottomAlt - g.altMin) / (g.altMax - g.altMin)).toFloat() * plotH)
                    .coerceIn(0f, plotH)
                val period = w.toDouble() * (360.0 / g.viewSpan)
                val baseCenterDeg = azInView(frameAz, g.viewStart)
                val baseCenterX = (baseCenterDeg - g.viewStart) / g.viewSpan * w.toDouble()
                val halfWpx = (halfH / g.viewSpan * w.toDouble()).toFloat()
                val frameColor = palette.link
                var labelPlaced = false
                for (shift in doubleArrayOf(0.0, -period, period)) {
                    val centerXd = baseCenterX + shift
                    if (centerXd + halfWpx < 0.0 || centerXd - halfWpx > w) continue
                    val centerX = centerXd.toFloat()
                    val x1 = (centerX - halfWpx).coerceAtMost(w)
                    val x2 = (centerX + halfWpx).coerceAtLeast(0f)
                    if (x2 - x1 < 1f) continue
                    if (frameBottom - frameTop < 1f) continue
                    drawRect(
                        color = frameColor.copy(alpha = 0.10f),
                        topLeft = Offset(x1, frameTop),
                        size = Size(x2 - x1, frameBottom - frameTop),
                    )
                    drawRect(
                        color = frameColor.copy(alpha = 0.85f),
                        topLeft = Offset(x1, frameTop),
                        size = Size(x2 - x1, frameBottom - frameTop),
                        style = Stroke(width = 1.5.dp.toPx()),
                    )
                    val cx = centerX
                    if (cx in 0f..w) {
                        val cy = (frameTop + frameBottom) / 2f
                        val cross = 4.dp.toPx()
                        drawLine(frameColor, Offset(cx - cross, cy), Offset(cx + cross, cy), strokeWidth = 1.dp.toPx())
                        drawLine(frameColor, Offset(cx, cy - cross), Offset(cx, cy + cross), strokeWidth = 1.dp.toPx())
                    }
                    if (!labelPlaced && !frameLabel.isNullOrEmpty()) {
                        val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            color = frameColor.toArgb()
                            textSize = 7.sp.toPx()
                        }
                        val tw = labelPaint.measureText(frameLabel)
                        val lx = (x1 + 3.dp.toPx()).coerceAtMost((w - tw - 2.dp.toPx()).coerceAtLeast(0f))
                        var ly = frameTop + 10.dp.toPx()
                        if (ly > frameBottom - 2.dp.toPx()) ly = frameTop - 3.dp.toPx()
                        ly = ly.coerceIn(9.dp.toPx(), plotH - 2.dp.toPx())
                        drawContext.canvas.nativeCanvas.drawText(frameLabel, lx, ly, labelPaint)
                        labelPlaced = true
                    }
                }
            }

            // DSO — точка с подписью; центр Галактики — точка без подписи.
            clipRect(left = 0f, top = 0f, right = w, bottom = plotH) {
                for (m in dotMarkers) {
                    if (!inViewAz(m.azDeg)) continue
                    val x = xOf(m.azDeg)
                    val y = yOf(m.altDeg)
                    val r = if (m.label == null) 3.5.dp.toPx() else 3.2.dp.toPx()
                    drawCircle(color = m.color, radius = r, center = Offset(x, y))
                    drawCircle(
                        color = Color.White.copy(alpha = 0.85f),
                        radius = r,
                        center = Offset(x, y),
                        style = Stroke(width = 1.dp.toPx()),
                    )
                    if (m.label != null) {
                        val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            color = m.color.toArgb()
                            textSize = 9.sp.toPx()
                        }
                        val tw = labelPaint.measureText(m.label)
                        val lx = (x - tw / 2f).coerceIn(0f, (w - tw).coerceAtLeast(0f))
                        val ly = if (y > 13.dp.toPx()) y - 6.dp.toPx() else y + 12.dp.toPx()
                        drawContext.canvas.nativeCanvas.drawText(
                            m.label,
                            lx,
                            ly.coerceAtMost(plotH - 2.dp.toPx()),
                            labelPaint,
                        )
                    }
                }
            }

            // Солнце, Луна и планеты — астрономические символы в цвете объекта, с контуром-гало.
            clipRect(left = 0f, top = 0f, right = w, bottom = plotH) {
                val symbolPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    textAlign = Paint.Align.CENTER
                    textSize = symbolSizeSp.sp.toPx()
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                }
                val haloColor = palette.card.copy(alpha = 0.92f).toArgb()
                for (m in symbolMarkers) {
                    if (!inViewAz(m.azDeg)) continue
                    val symbol = m.symbol ?: continue
                    val x = xOf(m.azDeg)
                    val y = yOf(m.altDeg)
                    val fm = symbolPaint.fontMetrics
                    val baseline = y - (fm.ascent + fm.descent) / 2f
                    symbolPaint.style = Paint.Style.STROKE
                    symbolPaint.strokeWidth = 2.4.dp.toPx()
                    symbolPaint.strokeJoin = Paint.Join.ROUND
                    symbolPaint.color = haloColor
                    drawContext.canvas.nativeCanvas.drawText(symbol, x, baseline, symbolPaint)
                    symbolPaint.style = Paint.Style.FILL
                    symbolPaint.color = m.color.toArgb()
                    drawContext.canvas.nativeCanvas.drawText(symbol, x, baseline, symbolPaint)
                }
            }

            // Шкала азимутов: N E S W и деления; при зуме подписи в градусах.
            val axisY = plotH
            drawLine(
                palette.horizonGrid,
                start = Offset(0f, axisY),
                end = Offset(w, axisY),
                strokeWidth = 1f,
            )
            val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = palette.textSecondary.toArgb()
                textSize = 10.sp.toPx()
            }
            val step = if (zoom <= 1.0001) {
                45.0
            } else {
                listOf(90.0, 45.0, 30.0, 15.0, 10.0, 5.0, 2.0, 1.0)
                    .firstOrNull { g.viewSpan / it <= 7.0 } ?: 0.5
            }
            var deg = ceil(g.viewStart / step - 1e-9) * step
            while (deg <= g.viewEnd + 1e-9) {
                val az = normalizeAz(deg)
                val azInt = Math.round(az).toInt() % 360
                val cardinal = azInt == 0 || azInt == 90 || azInt == 180 || azInt == 270
                val duplicateZero = zoom <= 1.0001 && azInt == 0 && deg > 180.0
                if (!duplicateZero) {
                    val x = ((deg - g.viewStart) / g.viewSpan * w).toFloat()
                    val major = if (zoom <= 1.0001) cardinal else true
                    val tick = if (major) 5.dp.toPx() else 3.dp.toPx()
                    drawLine(
                        palette.horizonGrid,
                        start = Offset(x, axisY),
                        end = Offset(x, axisY + tick),
                        strokeWidth = 1f,
                    )
                    val label = when (azInt) {
                        0 -> "N"
                        90 -> "E"
                        180 -> "S"
                        270 -> "W"
                        else -> if (zoom > 1.0001) "${azInt}°" else null
                    }
                    if (label != null) {
                        val tw = axisPaint.measureText(label)
                        val tx = if (azInt == 0 && x < tw) {
                            1.dp.toPx()
                        } else {
                            (x - tw / 2f).coerceIn(0f, (w - tw).coerceAtLeast(0f))
                        }
                        drawContext.canvas.nativeCanvas.drawText(label, tx, h - 1.dp.toPx(), axisPaint)
                    }
                }
                deg += step
            }
        }
    }
}
