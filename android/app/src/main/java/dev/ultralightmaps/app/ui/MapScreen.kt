package dev.ultralightmaps.app.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ultralightmaps.app.DEFAULT_PACK_SOURCE_URL
import dev.ultralightmaps.app.DemDownloader
import dev.ultralightmaps.app.DevicePackExtractor
import dev.ultralightmaps.app.DownloadedPackInfo
import dev.ultralightmaps.app.GeoPoint
import dev.ultralightmaps.app.OfflineDataLoader
import dev.ultralightmaps.app.OfflineMapData
import dev.ultralightmaps.app.RecordedPoint
import dev.ultralightmaps.app.RecordingHub
import dev.ultralightmaps.app.RecordingService
import dev.ultralightmaps.app.RecordingState
import dev.ultralightmaps.app.TrackItem
import dev.ultralightmaps.app.TrackLibrary
import dev.ultralightmaps.app.cardinalRu
import dev.ultralightmaps.app.fmtSize
import dev.ultralightmaps.app.initialBearingDegrees
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import uniffi.ultralight_ffi.ExtractProgressFfi
import uniffi.ultralight_ffi.TrackProgressFfi
import uniffi.ultralight_ffi.countCorridorTiles
import uniffi.ultralight_ffi.followTrack
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAG = "UltralightMap"
private const val GPX_SOURCE_ID = "gpx-track"
private const val GPX_LAYER_ID = "gpx-track-line"
private const val VIEWPOINT_SOURCE_ID = "photo-viewpoint"
private const val VIEWPOINT_LAYER_ID = "photo-viewpoint-circle"
private const val RECORDED_SOURCE_ID = "recorded-track"
private const val RECORDED_LAYER_ID = "recorded-track-line"
private const val POSITION_SOURCE_ID = "current-position"
private const val POSITION_LAYER_ID = "current-position-circle"
private const val DRAFT_LINE_SOURCE_ID = "draft-track"
private const val DRAFT_LINE_LAYER_ID = "draft-track-line"
private const val DRAFT_POINTS_SOURCE_ID = "draft-points"
private const val DRAFT_POINTS_LAYER_ID = "draft-points-circle"
private val CORRIDOR_OPTIONS_KM = listOf(2, 5, 10)
private val MAX_ZOOM_OPTIONS = listOf(14, 15)
private const val OFF_TRACK_WARN_M = 100.0

@Composable
fun MapScreen(
    nightMode: Boolean = false,
    onNightModeChange: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val palette = LocalAppPalette.current
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val view = LocalView.current
    var data by remember { mutableStateOf<OfflineMapData?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var extracting by remember { mutableStateOf(false) }
    var extractError by remember { mutableStateOf<String?>(null) }
    var extractSummary by remember { mutableStateOf<String?>(null) }
    var corridorKm by remember { mutableStateOf(5) }
    var maxZoom by remember { mutableStateOf(15) }
    var photoMode by remember { mutableStateOf(false) }
    var photoTime by remember { mutableStateOf(System.currentTimeMillis() / 1000.0) }
    var photoViewpoint by remember { mutableStateOf<PhotoViewpoint?>(null) }
    var infoExpanded by remember { mutableStateOf(false) }
    var mapPanelExpanded by remember { mutableStateOf(false) }
    var photoCollapsed by remember { mutableStateOf(false) }
    var headingUp by remember { mutableStateOf(false) }
    var trackMessage by remember { mutableStateOf<String?>(null) }
    var tracks by remember { mutableStateOf<List<TrackItem>>(emptyList()) }
    var showTracks by remember { mutableStateOf(false) }
    var downloadedPacks by remember { mutableStateOf<List<DownloadedPackInfo>>(emptyList()) }
    var showPacks by remember { mutableStateOf(false) }
    var pendingExport by remember { mutableStateOf<TrackItem?>(null) }
    var backgroundWarning by remember { mutableStateOf<String?>(null) }
    var drawing by remember { mutableStateOf(false) }
    var draftPoints by remember { mutableStateOf<List<GeoPoint>>(emptyList()) }
    val scope = rememberCoroutineScope()
    val appContext = context.applicationContext
    val prefs = remember { appContext.getSharedPreferences("ultralight_prefs", Context.MODE_PRIVATE) }
    var onlineBasemap by remember { mutableStateOf(prefs.getBoolean("online_basemap", false)) }
    var showLightPollution by remember { mutableStateOf(prefs.getBoolean("show_light_pollution", true)) }
    val isOnline = rememberIsOnline()
    LaunchedEffect(isOnline) {
        runCatching { MapLibre.setConnected(isOnline) }
    }
    val onBasemapChange: (Boolean) -> Unit = { value ->
        onlineBasemap = value
        prefs.edit().putBoolean("online_basemap", value).apply()
    }
    val onLightPollutionChange: (Boolean) -> Unit = { value ->
        showLightPollution = value
        prefs.edit().putBoolean("show_light_pollution", value).apply()
    }
    BackHandler(enabled = photoMode) {
        photoMode = false
    }
    val photoFullscreen = photoMode && (isLandscape || !photoCollapsed)
    DisposableEffect(photoFullscreen) {
        val window = (context as? Activity)?.window
        if (window != null) {
            val controller = WindowCompat.getInsetsController(window, view)
            if (photoFullscreen) {
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose {
            if (window != null) {
                WindowCompat.getInsetsController(window, view).show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }
    val recordingState by RecordingHub.state.collectAsState()
    val recording = recordingState.active
    val recordedPoints = recordingState.points
    val currentPosition = recordingState.current

    val trackProgress by produceState<TrackProgressFfi?>(initialValue = null, data?.trackHash, currentPosition) {
        val d = data
        val pos = currentPosition
        value = if (d == null || pos == null) {
            null
        } else {
            withContext(Dispatchers.Default) {
                runCatching { followTrack(d.trackCoordinates, pos.lat, pos.lon) }.getOrNull()
            }
        }
    }

    val compassAzimuth = rememberCompassAzimuth(currentPosition)
    val baro = rememberBarometer(recordingState.startedAtMs)

    val backgroundPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            backgroundWarning = "Без разрешения «Всегда» запись может остановиться при выключенном экране"
        }
        RecordingService.start(appContext)
    }
    fun startRecordingFlow() {
        trackMessage = null
        backgroundWarning = null
        val bgGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!bgGranted) {
            backgroundPermissionLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        } else {
            RecordingService.start(appContext)
        }
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ ->
        // Отказ от уведомлений не мешает записи (FGS работает, но статус не виден в шторке).
        startRecordingFlow()
    }
    fun proceedToStart() {
        val needNotifications = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        if (needNotifications) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startRecordingFlow()
        }
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        val fine = result[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (fine) proceedToStart() else RecordingHub.setError("Нужно разрешение на точную геолокацию (GPS)")
    }
    val onToggleRecording: () -> Unit = {
        if (recordingState.active) {
            RecordingService.stop(appContext)
        } else {
            val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            if (fine) {
                proceedToStart()
            } else {
                permissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                    )
                )
            }
        }
    }
    LaunchedEffect(recordingState.savedFileName, recordingState.summary, showTracks, data?.trackHash) {
        tracks = withContext(Dispatchers.IO) { TrackLibrary.listTracks(appContext) }
    }
    LaunchedEffect(data?.trackHash, extracting, showPacks) {
        downloadedPacks = withContext(Dispatchers.IO) { OfflineDataLoader.listDownloadedPacks(appContext) }
    }
    LaunchedEffect(recordingState.active) {
        if (!recordingState.active) backgroundWarning = null
    }
    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/gpx+xml"),
    ) { uri ->
        val item = pendingExport
        pendingExport = null
        if (uri != null && item != null) {
            scope.launch {
                val res = runCatching {
                    withContext(Dispatchers.IO) {
                        val bytes = TrackLibrary.readBytes(appContext, item)
                        appContext.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(bytes)
                        } ?: throw IllegalStateException("не удалось открыть файл для записи")
                    }
                }
                res.onSuccess { trackMessage = "GPX экспортирован: ${item.name}" }
                    .onFailure { trackMessage = "Экспорт не удался: ${it.message}" }
            }
        }
    }
    val activateTrack: (TrackItem) -> Unit = { item ->
        scope.launch {
            trackMessage = null
            val res = runCatching {
                withContext(Dispatchers.IO) {
                    TrackLibrary.setActive(appContext, item.id)
                    OfflineDataLoader.load(appContext)
                }
            }
            res.onSuccess { loaded ->
                data = loaded
                showTracks = false
                trackMessage = "Активный трек: ${item.name}"
            }.onFailure { trackMessage = "Не удалось сделать трек активным: ${it.message}" }
        }
    }
    val deleteTrack: (TrackItem) -> Unit = { item ->
        scope.launch {
            val res = runCatching {
                withContext(Dispatchers.IO) {
                    val wasActive = item.isActive
                    TrackLibrary.delete(appContext, item)
                    if (wasActive) OfflineDataLoader.load(appContext) else null
                }
            }
            res.onSuccess { loaded ->
                if (loaded != null) data = loaded
                tracks = withContext(Dispatchers.IO) { TrackLibrary.listTracks(appContext) }
                trackMessage = "Трек удалён: ${item.name}"
            }.onFailure { trackMessage = "Не удалось удалить трек: ${it.message}" }
        }
    }
    val deletePack: (DownloadedPackInfo) -> Unit = { pack ->
        scope.launch {
            val res = runCatching {
                withContext(Dispatchers.IO) {
                    OfflineDataLoader.deleteDownloadedPack(appContext, pack.id)
                    OfflineDataLoader.load(appContext)
                }
            }
            res.onSuccess { loaded ->
                data = loaded
                downloadedPacks = withContext(Dispatchers.IO) { OfflineDataLoader.listDownloadedPacks(appContext) }
                trackMessage = "Пак удалён: ${pack.name}"
            }.onFailure { trackMessage = "Не удалось удалить пак: ${it.message}" }
        }
    }
    val usePack: (DownloadedPackInfo) -> Unit = { pack ->
        val d = data
        if (d != null) {
            scope.launch {
                val res = runCatching {
                    withContext(Dispatchers.IO) {
                        OfflineDataLoader.setPreferredPack(appContext, d.trackHash, pack.id)
                        OfflineDataLoader.load(appContext)
                    }
                }
                res.onSuccess { loaded ->
                    data = loaded
                    showPacks = false
                    trackMessage = "Активный пак: ${pack.name}"
                }.onFailure { trackMessage = "Не удалось выбрать пак: ${it.message}" }
            }
        }
    }
    val startDrawing: () -> Unit = {
        trackMessage = null
        draftPoints = emptyList()
        drawing = true
    }
    val cancelDrawing: () -> Unit = {
        drawing = false
        draftPoints = emptyList()
    }
    val finishDrawing: () -> Unit = {
        if (draftPoints.size >= 2) {
            val pts = draftPoints
            scope.launch {
                val res = runCatching {
                    withContext(Dispatchers.IO) {
                        val item = TrackLibrary.createDrawnTrack(appContext, pts)
                        TrackLibrary.setActive(appContext, item.id)
                        item to OfflineDataLoader.load(appContext)
                    }
                }
                res.onSuccess { (item, loaded) ->
                    data = loaded
                    drawing = false
                    draftPoints = emptyList()
                    trackMessage = "Создан трек: ${item.name} (${pts.size} точек)"
                }.onFailure {
                    drawing = false
                    draftPoints = emptyList()
                    trackMessage = "Не удалось создать трек: ${it.message}"
                }
            }
        }
    }
    val mapTapHandler: ((Double, Double) -> Unit)? = if (drawing) {
        { lat, lon -> draftPoints = draftPoints + GeoPoint(lat, lon) }
    } else {
        null
    }
    val progressFlow = remember { MutableStateFlow<ExtractProgressFfi?>(null) }
    val progress by progressFlow.collectAsState()

    // Оценка числа тайлов для выбранного коридора/зума (считает Rust-ядро).
    val tileEstimate by produceState<Int?>(initialValue = null, data?.trackHash, corridorKm, maxZoom) {
        val current = data
        value = if (current == null) {
            null
        } else {
            withContext(Dispatchers.Default) {
                runCatching {
                    countCorridorTiles(
                        trackPoints = current.trackCoordinates,
                        bufferM = corridorKm * 1000.0,
                        minZoom = 0,
                        maxZoom = maxZoom,
                    )
                }.getOrNull()
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                extractError = null
                try {
                    withContext(Dispatchers.IO) {
                        val appContext = context.applicationContext
                        val bytes = appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                            ?: throw IllegalStateException("не удалось прочитать файл")
                        OfflineDataLoader.importTrack(appContext, bytes)
                    }
                    progressFlow.value = null
                    val loaded = withContext(Dispatchers.IO) {
                        OfflineDataLoader.load(context.applicationContext)
                    }
                    data = loaded
                    extractSummary = "GPX импортирован: ${loaded.trackName}"
                } catch (t: Throwable) {
                    Log.e(TAG, "Импорт GPX не удался", t)
                    extractError = "GPX: ${t.message ?: t.toString()}"
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        try {
            data = withContext(Dispatchers.IO) { OfflineDataLoader.load(context.applicationContext) }
        } catch (t: Throwable) {
            Log.e(TAG, "Не удалось подготовить офлайн-данные", t)
            error = t.message ?: t.toString()
        }
    }

    // При смене трека сбрасываем выбранную на карте точку наблюдения.
    LaunchedEffect(data?.trackHash) {
        photoViewpoint = null
    }

    Box(modifier = Modifier.fillMaxSize().background(palette.mapBackground)) {
        when {
            data != null -> {
                val loaded = data!!
                OfflineMapView(
                    data = loaded,
                    viewpoint = photoViewpoint,
                    recordedPoints = recordedPoints,
                    currentPosition = currentPosition,
                    headingUp = headingUp,
                    compassAzimuth = compassAzimuth,
                    locationBearing = recordingState.bearingDeg,
                    onlineBasemap = onlineBasemap,
                    nightMode = nightMode,
                    showLightPollution = showLightPollution,
                    draftPoints = draftPoints,
                    onMapTap = mapTapHandler,
                    onMapLongPress = { lat, lon -> photoViewpoint = PhotoViewpoint(lat, lon) },
                    modifier = Modifier.fillMaxSize(),
                )
                if (drawing) {
                    DrawBar(
                        pointCount = draftPoints.size,
                        onUndo = { if (draftPoints.isNotEmpty()) draftPoints = draftPoints.dropLast(1) },
                        onFinish = finishDrawing,
                        onCancel = cancelDrawing,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(12.dp)
                            .fillMaxWidth(),
                    )
                } else if (photoMode) {
                    PhotoPanel(
                        data = loaded,
                        timeUnix = photoTime,
                        viewpointOverride = photoViewpoint,
                        onTimeChange = { photoTime = it },
                        onClose = { photoMode = false },
                        nightMode = nightMode,
                        onNightModeChange = onNightModeChange,
                        collapsed = photoCollapsed,
                        onCollapsedChange = { photoCollapsed = it },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .then(
                                if (isLandscape || !photoCollapsed) Modifier.fillMaxSize()
                                else Modifier.padding(12.dp).fillMaxWidth()
                            ),
                    )
                } else {
                    InfoCard(
                        data = loaded,
                        recording = recording,
                        recordSummary = recordingState.summary ?: trackMessage,
                        recordError = recordingState.error,
                        backgroundWarning = backgroundWarning,
                        onToggleRecording = onToggleRecording,
                        onOpenPhoto = {
                            photoTime = System.currentTimeMillis() / 1000.0
                            photoCollapsed = false
                            photoMode = true
                        },
                        expanded = infoExpanded,
                        onToggleExpanded = { infoExpanded = !infoExpanded },
                        modifier = Modifier.align(Alignment.TopStart).padding(12.dp),
                    )
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(12.dp)
                            .fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (recordingState.active || recordingState.current != null) {
                            NavPanel(
                                state = recordingState,
                                progress = trackProgress,
                                compassAzimuth = compassAzimuth,
                                baro = baro,
                                headingUp = headingUp,
                                onToggleHeadingUp = { headingUp = !headingUp },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        ExtractBar(
                            data = loaded,
                            corridorKm = corridorKm,
                            maxZoom = maxZoom,
                            tileEstimate = tileEstimate,
                            extracting = extracting,
                            progress = progress,
                            error = extractError,
                            summary = extractSummary,
                            tracksCount = tracks.count { it.kind != TrackLibrary.KIND_BUILTIN },
                            packsCount = downloadedPacks.size,
                            onlineBasemap = onlineBasemap,
                            isOnline = isOnline,
                            showLightPollution = showLightPollution,
                            onBasemapChange = onBasemapChange,
                            onLightPollutionChange = onLightPollutionChange,
                            compact = recording,
                            expanded = mapPanelExpanded,
                            onToggleExpanded = { mapPanelExpanded = !mapPanelExpanded },
                            modifier = Modifier.fillMaxWidth(),
                            onCorridorChange = { corridorKm = it },
                            onMaxZoomChange = { maxZoom = it },
                            onExtract = {
                                if (!extracting) {
                                    val bufferMeters = corridorKm * 1000.0
                                    val requestedMaxZoom = maxZoom
                                    val trackHash = loaded.trackHash
                                    val trackName = loaded.trackName
                                    extracting = true
                                    extractError = null
                                    extractSummary = null
                                    progressFlow.value = null
                                    scope.launch {
                                        try {
                                            val outcome = withContext(Dispatchers.IO) {
                                                DevicePackExtractor.extract(
                                                    context = context.applicationContext,
                                                    sourceUrl = DEFAULT_PACK_SOURCE_URL,
                                                    trackPoints = loaded.trackCoordinates,
                                                    trackSha256 = trackHash,
                                                    trackName = trackName,
                                                    bufferMeters = bufferMeters,
                                                    minZoom = 0,
                                                    maxZoom = requestedMaxZoom,
                                                    chunkSize = 16_384,
                                                    concurrency = 8,
                                                ) { p -> progressFlow.value = p }
                                            }
                                            val demResult = withContext(Dispatchers.IO) {
                                                DemDownloader.downloadForTrack(
                                                    context = context.applicationContext,
                                                    trackPoints = loaded.trackCoordinates,
                                                    bufferMeters = bufferMeters,
                                                    minZoom = 9,
                                                    maxZoom = 12,
                                                ) { done, total ->
                                                    progressFlow.value = ExtractProgressFfi(
                                                        phase = "dem",
                                                        done = done,
                                                        total = total,
                                                    )
                                                }
                                            }
                                            extractSummary = String.format(
                                                Locale.US,
                                                "Пак сохранён: %d тайлов, %.2f МБ (коридор %d км, z≤%d); DEM: +%d, ошибок %d",
                                                outcome.resolvedTiles,
                                                outcome.data.size / 1_048_576.0,
                                                corridorKm,
                                                requestedMaxZoom,
                                                demResult.downloaded,
                                                demResult.failed,
                                            )
                                            data = withContext(Dispatchers.IO) {
                                                OfflineDataLoader.load(context.applicationContext)
                                            }
                                            downloadedPacks = withContext(Dispatchers.IO) {
                                                OfflineDataLoader.listDownloadedPacks(context.applicationContext)
                                            }
                                        } catch (t: Throwable) {
                                            Log.e(TAG, "Извлечение пака не удалось", t)
                                            extractError = t.message ?: t.toString()
                                        } finally {
                                            extracting = false
                                            progressFlow.value = null
                                        }
                                    }
                                }
                            },
                            onImportGpx = {
                                if (!extracting) {
                                    importLauncher.launch(arrayOf("*/*"))
                                }
                            },
                            onOpenTracks = {
                                if (!extracting) showTracks = true
                            },
                            onOpenPacks = {
                                if (!extracting) showPacks = true
                            },
                            onStartDrawing = {
                                if (!extracting) startDrawing()
                            },
                        )
                    }
                }
            }

            error != null -> Text(
                text = "Ошибка загрузки: $error",
                color = palette.negative,
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
            )

            else -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
        }
        if (showTracks) {
            TracksDialog(
                tracks = tracks,
                onDismiss = { showTracks = false },
                onActivate = activateTrack,
                onExport = { item ->
                    pendingExport = item
                    exportLauncher.launch(TrackLibrary.exportName(item))
                },
                onDelete = deleteTrack,
            )
        }
        if (showPacks) {
            PacksDialog(
                packs = downloadedPacks,
                activeTrackHash = data?.trackHash,
                activePackId = data?.activePackId,
                onDismiss = { showPacks = false },
                onUse = usePack,
                onDelete = deletePack,
            )
        }
    }
}

@Composable
private fun InfoCard(
    data: OfflineMapData,
    recording: Boolean,
    recordSummary: String?,
    recordError: String?,
    backgroundWarning: String?,
    onToggleRecording: () -> Unit,
    onOpenPhoto: () -> Unit,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalAppPalette.current
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = palette.card,
        contentColor = palette.bodyText,
        tonalElevation = 2.dp,
        shadowElevation = 4.dp,
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = data.trackName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).clickable { onToggleExpanded() },
                )
                val compactButton = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                Text(
                    text = if (expanded) "▴" else "▾",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.textSecondary,
                    modifier = Modifier
                        .clickable { onToggleExpanded() }
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                )
                TextButton(onClick = onOpenPhoto, contentPadding = compactButton) { Text("Фото") }
                TextButton(onClick = onToggleRecording, contentPadding = compactButton) {
                    Text(
                        text = if (recording) "■ Стоп" else "● Запись",
                        color = if (recording) palette.recording else palette.startGreen,
                    )
                }
            }
            if (expanded) {
                Text(
                    text = "${if (data.isImportedTrack) "Импортированный GPX" else "Встроенный трек"} · ${data.trackCoordinates.size} точек",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text(
                text = statsLine(data, includeDem = expanded),
                style = MaterialTheme.typography.bodySmall,
                maxLines = if (expanded) 4 else 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (expanded) {
                if (!recording && data.demProfile.size >= 2) {
                    Spacer(Modifier.height(4.dp))
                    ElevationProfile(
                        values = data.demProfile,
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                    )
                }
                Text(
                    text = "© OpenStreetMap contributors (ODbL)",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                )
            }
            if (recording && backgroundWarning != null) {
                Text(
                    text = backgroundWarning,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.warning,
                )
            }
            if (recordSummary != null) {
                Text(
                    text = recordSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.positive,
                )
            }
            if (recordError != null) {
                Text(
                    text = recordError,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.negative,
                )
            }
        }
    }
}

private fun fmtDistance(meters: Double): String =
    if (meters >= 1000.0) String.format(Locale.US, "%.1f км", meters / 1000.0)
    else String.format(Locale.US, "%.0f м", meters)

private fun fmtKm(meters: Double): String = String.format(Locale.US, "%.1f км", meters / 1000.0)

@Composable
private fun NavPanel(
    state: RecordingState,
    progress: TrackProgressFfi?,
    compassAzimuth: Float?,
    baro: BaroReading?,
    headingUp: Boolean,
    onToggleHeadingUp: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalAppPalette.current
    var expanded by remember { mutableStateOf(true) }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = palette.card,
        contentColor = palette.bodyText,
        tonalElevation = 2.dp,
        shadowElevation = 4.dp,
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (state.active) "● Навигация · идёт запись" else "Навигация",
                    style = MaterialTheme.typography.titleSmall,
                    color = if (state.active) palette.recording else palette.positive,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = { expanded = !expanded },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                ) {
                    Text(if (expanded) "▴" else "▾")
                }
                TextButton(
                    onClick = onToggleHeadingUp,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                ) {
                    Text(if (headingUp) "По курсу ✓" else "По курсу")
                }
            }
            val pos = state.current
            val offTrack = progress != null && pos != null && progress.distanceToTrackM > OFF_TRACK_WARN_M
            if (!expanded) {
                val summary = if (progress != null) {
                    "До трека ${fmtDistance(progress.distanceToTrackM)} · осталось ${fmtKm(progress.remainingM)}" +
                        if (state.active) " · точек: ${state.points.size}" else ""
                } else if (state.active) {
                    "Точек: ${state.points.size}"
                } else {
                    "нет данных трека"
                }
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (offTrack) palette.recording else palette.bodyText,
                )
            }
            if (progress != null && pos != null && progress.distanceToTrackM > OFF_TRACK_WARN_M) {
                val bearing = initialBearingDegrees(pos.lat, pos.lon, progress.nearestLat, progress.nearestLon)
                Surface(
                    color = palette.offTrackBg,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                ) {
                    Text(
                        text = "⚠ Вы ушли с трека на ${fmtDistance(progress.distanceToTrackM)} · " +
                            "к треку: ${String.format(Locale.US, "%.0f", bearing)}° (${cardinalRu(bearing)})",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.negative,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                    )
                }
            }
            if (expanded) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    NavMetric("До трека", progress?.let { fmtDistance(it.distanceToTrackM) } ?: "—", warn = offTrack)
                    NavMetric("Пройдено", progress?.let { fmtKm(it.alongTrackM) } ?: "—")
                    NavMetric("Осталось", progress?.let { fmtKm(it.remainingM) } ?: "—")
                }
                val details = ArrayList<String>(4)
                compassAzimuth?.let {
                    details.add("курс ${String.format(Locale.US, "%.0f", it)}° (${cardinalRu(it.toDouble())})")
                }
                state.speedMps?.takeIf { it.isFinite() && it >= 0f }?.let {
                    details.add("скорость ${String.format(Locale.US, "%.1f", it)} м/с")
                }
                state.altitudeM?.let { details.add("высота ${String.format(Locale.US, "%.0f", it)} м") }
                baro?.let {
                    details.add(
                        String.format(Locale.US, "барометр %+.1f м (%.0f гПа)", it.deltaM, it.pressureHpa)
                    )
                }
                if (details.isNotEmpty()) {
                    Text(
                        text = details.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.bodyText,
                    )
                }
                if (state.active) {
                    val acc = state.accuracyM?.let { " · точность ${String.format(Locale.US, "%.0f", it)} м" } ?: ""
                    Text(
                        text = "● Точек: ${state.points.size}$acc",
                        style = MaterialTheme.typography.bodySmall,
                        color = if ((state.accuracyM ?: 0f) <= 50f) palette.recording else palette.warning,
                    )
                    state.gpsStatus?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.warning,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NavMetric(label: String, value: String, warn: Boolean = false) {
    val palette = LocalAppPalette.current
    Column {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = if (warn) palette.recording else palette.textSecondary,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            color = if (warn) palette.recording else palette.bodyText,
        )
    }
}

@Composable
private fun TracksDialog(
    tracks: List<TrackItem>,
    onDismiss: () -> Unit,
    onActivate: (TrackItem) -> Unit,
    onExport: (TrackItem) -> Unit,
    onDelete: (TrackItem) -> Unit,
) {
    val palette = LocalAppPalette.current
    val dateFormat = remember { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Треки и записи") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                tracks.forEach { item ->
                    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        val kindLabel = when (item.kind) {
                            TrackLibrary.KIND_BUILTIN -> "встроенный"
                            TrackLibrary.KIND_IMPORTED -> "импортированный GPX"
                            else -> "запись"
                        }
                        Text(
                            text = item.name + if (item.isActive) "  ✓ активный" else "",
                            style = MaterialTheme.typography.titleSmall,
                            color = if (item.isActive) palette.positive else MaterialTheme.colorScheme.onSurface,
                        )
                        val date = item.startedAtMs?.let { dateFormat.format(Date(it)) } ?: "—"
                        Text(
                            text = "$kindLabel · $date · ${item.pointCount} точек · ${fmtSize(item.sizeBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val compact = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                            if (!item.isActive) {
                                TextButton(onClick = { onActivate(item) }, contentPadding = compact) { Text("Активным") }
                            }
                            TextButton(onClick = { onExport(item) }, contentPadding = compact) { Text("Экспорт") }
                            if (item.kind != TrackLibrary.KIND_BUILTIN) {
                                TextButton(onClick = { onDelete(item) }, contentPadding = compact) {
                                    Text("Удалить", color = palette.negative)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Закрыть") } },
    )
}

@Composable
private fun PacksDialog(
    packs: List<DownloadedPackInfo>,
    activeTrackHash: String?,
    activePackId: String?,
    onDismiss: () -> Unit,
    onUse: (DownloadedPackInfo) -> Unit,
    onDelete: (DownloadedPackInfo) -> Unit,
) {
    val palette = LocalAppPalette.current
    val dateFormat = remember { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Скачанные паки (${packs.size})") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                if (packs.isEmpty()) {
                    Text(
                        text = "Скачанных паков пока нет. Нажмите «Скачать офлайн-пак» — пак сохранится для текущего трека; для других треков можно скачать свои паки, они будут храниться здесь.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                packs.forEach { pack ->
                    val matches = activeTrackHash != null && pack.trackSha256 == activeTrackHash
                    val inUse = pack.id == activePackId
                    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Text(
                            text = pack.name + if (inUse) "  ✓ используется" else "",
                            style = MaterialTheme.typography.titleSmall,
                            color = if (inUse) palette.positive else MaterialTheme.colorScheme.onSurface,
                        )
                        val date = dateFormat.format(Date(pack.createdAtMs))
                        Text(
                            text = "$date · ${fmtSize(pack.outputBytes)} · ${pack.resolvedTiles} тайлов · " +
                                (if (matches) "для активного трека" else "для другого трека"),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val compact = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                            if (matches && !inUse) {
                                TextButton(onClick = { onUse(pack) }, contentPadding = compact) { Text("Использовать") }
                            }
                            TextButton(onClick = { onDelete(pack) }, contentPadding = compact) {
                                Text("Удалить", color = palette.negative)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Закрыть") } },
    )
}

@Composable
private fun DrawBar(
    pointCount: Int,
    onUndo: () -> Unit,
    onFinish: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalAppPalette.current
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = palette.card,
        contentColor = palette.bodyText,
        tonalElevation = 2.dp,
        shadowElevation = 4.dp,
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text("Построение трека (без авто-роутинга)", style = MaterialTheme.typography.titleSmall)
            Text(
                text = "Тапайте по карте — точки соединяются прямыми. Точек: $pointCount" +
                    if (pointCount < 2) " (нужно минимум 2)" else "",
                style = MaterialTheme.typography.bodySmall,
                color = palette.textSecondary,
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                val compact = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                TextButton(
                    onClick = onUndo,
                    enabled = pointCount > 0,
                    contentPadding = compact,
                    modifier = Modifier.weight(1.2f),
                ) {
                    Text("Убрать")
                }
                TextButton(
                    onClick = onFinish,
                    enabled = pointCount >= 2,
                    contentPadding = compact,
                    modifier = Modifier.weight(1.2f),
                ) {
                    Text("Готово ($pointCount)")
                }
                TextButton(
                    onClick = onCancel,
                    contentPadding = compact,
                    modifier = Modifier.weight(0.8f),
                ) {
                    Text("Отмена")
                }
            }
        }
    }
}

private fun statsLine(data: OfflineMapData, includeDem: Boolean = true): String {
    val distance = if (data.trackLengthM >= 1000.0) {
        String.format(Locale.US, "%.1f км", data.trackLengthM / 1000.0)
    } else {
        String.format(Locale.US, "%.0f м", data.trackLengthM)
    }
    val gain = String.format(Locale.US, "%,.0f", data.elevationGainM).replace(',', ' ')
    val range = if (data.eleMinM != null && data.eleMaxM != null) {
        String.format(Locale.US, "%.0f–%.0f м", data.eleMinM, data.eleMaxM)
    } else {
        "высоты нет"
    }
    val dem = if (includeDem && data.demProfile.isNotEmpty()) " · профиль DEM z12" else ""
    return "$distance · набор $gain м · $range$dem"
}

@Composable
private fun ElevationProfile(values: List<Double>, modifier: Modifier = Modifier) {
    val lineColor = MaterialTheme.colorScheme.primary
    Canvas(modifier = modifier) {
        // Прореживаем до ~400 точек, чтобы не рисовать тысячи сегментов.
        val step = (values.size / 400).coerceAtLeast(1)
        val sampled = values.filterIndexed { index, _ -> index % step == 0 || index == values.lastIndex }
        if (sampled.size < 2) return@Canvas
        val minV = sampled.min()
        val maxV = sampled.max()
        val span = (maxV - minV).takeIf { it > 1e-6 } ?: 1.0
        val w = size.width
        val h = size.height
        val path = Path()
        val fill = Path()
        sampled.forEachIndexed { index, value ->
            val x = w * index / (sampled.size - 1).toFloat()
            val norm = ((value - minV) / span).toFloat().coerceIn(0f, 1f)
            val y = h - 2f - norm * (h - 4f)
            if (index == 0) {
                path.moveTo(x, y)
                fill.moveTo(x, h)
                fill.lineTo(x, y)
            } else {
                path.lineTo(x, y)
                fill.lineTo(x, y)
            }
        }
        fill.lineTo(w, h)
        fill.close()
        drawPath(fill, color = lineColor.copy(alpha = 0.18f))
        drawPath(
            path,
            color = lineColor,
            style = Stroke(width = 2.dp.toPx(), join = StrokeJoin.Round, cap = StrokeCap.Round),
        )
    }
}

@Composable
private fun CompactToggleChip(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val palette = LocalAppPalette.current
    val shape = RoundedCornerShape(18.dp)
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
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 7.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else palette.bodyText,
        )
    }
}

@Composable
private fun ExtractBar(
    data: OfflineMapData,
    corridorKm: Int,
    maxZoom: Int,
    tileEstimate: Int?,
    extracting: Boolean,
    progress: ExtractProgressFfi?,
    error: String?,
    summary: String?,
    onCorridorChange: (Int) -> Unit,
    onMaxZoomChange: (Int) -> Unit,
    onExtract: () -> Unit,
    onImportGpx: () -> Unit,
    onOpenTracks: () -> Unit,
    onOpenPacks: () -> Unit,
    onStartDrawing: () -> Unit,
    tracksCount: Int = 0,
    packsCount: Int = 0,
    onlineBasemap: Boolean,
    isOnline: Boolean,
    showLightPollution: Boolean,
    onBasemapChange: (Boolean) -> Unit,
    onLightPollutionChange: (Boolean) -> Unit,
    compact: Boolean = false,
    expanded: Boolean = false,
    onToggleExpanded: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val palette = LocalAppPalette.current
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = palette.card,
        contentColor = palette.bodyText,
        tonalElevation = 2.dp,
        shadowElevation = 4.dp,
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                CompactToggleChip("Офлайн", selected = !onlineBasemap, enabled = !extracting) {
                    onBasemapChange(false)
                }
                CompactToggleChip("CyclOSM", selected = onlineBasemap, enabled = !extracting) {
                    onBasemapChange(true)
                }
                CompactToggleChip("Засветка", selected = showLightPollution, enabled = !extracting) {
                    onLightPollutionChange(!showLightPollution)
                }
                if (!compact) {
                    Spacer(Modifier.weight(1f))
                    TextButton(
                        onClick = onToggleExpanded,
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    ) {
                        Text(if (expanded) "▴" else "Ещё ▾")
                    }
                }
            }
            val packText = if (data.usingExtractedPack) "скачанный офлайн-пак" else "встроенный офлайн-пак"
            val statusText = when {
                onlineBasemap && isOnline -> "CyclOSM (онлайн, кэш тайлов + тропы из пака)"
                onlineBasemap && !isOnline -> "CyclOSM: нет сети — только сохранённые в кэше тайлы"
                else -> "Карта: $packText"
            }
            Text(
                text = (if (isOnline) "● сеть · " else "○ офлайн · ") + statusText,
                style = MaterialTheme.typography.bodySmall,
                color = if (!isOnline) palette.warning else palette.textSecondary,
            )
            if (!compact && expanded) {
                Spacer(Modifier.height(4.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "Коридор",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                    )
                    CORRIDOR_OPTIONS_KM.forEach { km ->
                        FilterChip(
                            selected = corridorKm == km,
                            onClick = { onCorridorChange(km) },
                            enabled = !extracting,
                            label = { Text("$km км") },
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "Макс. зум",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                    )
                    MAX_ZOOM_OPTIONS.forEach { z ->
                        FilterChip(
                            selected = maxZoom == z,
                            onClick = { onMaxZoomChange(z) },
                            enabled = !extracting,
                            label = { Text("z$z") },
                        )
                    }
                }
            }
            if (extracting) {
                Spacer(Modifier.height(4.dp))
                val label = when (progress?.phase) {
                    "leaves" -> "Чтение директорий: ${progress.done}/${progress.total}"
                    "tiles" -> "Загрузка тайлов: ${progress.done}/${progress.total}"
                    "building" -> "Сборка пака…"
                    "dem" -> "DEM-тайлы: ${progress.done}/${progress.total}"
                    else -> "Подключение к архиву…"
                }
                Text(label, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(6.dp))
                val fraction = if (progress != null && progress.total > 0) {
                    (progress.done.toFloat() / progress.total).coerceIn(0f, 1f)
                } else {
                    0f
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .background(palette.progressTrack, RoundedCornerShape(2.dp)),
                ) {
                    if (fraction > 0f) {
                        Box(
                            Modifier
                                .fillMaxWidth(fraction)
                                .height(4.dp)
                                .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(2.dp)),
                        )
                    }
                }
            } else if (!compact && expanded) {
                Spacer(Modifier.height(4.dp))
                val estimate = tileEstimate?.let { " (≈$it тайлов)" } ?: ""
                Button(onClick = onExtract, modifier = Modifier.fillMaxWidth()) {
                    Text(if (data.usingExtractedPack) "Скачать ещё пак$estimate" else "Скачать офлайн-пак$estimate")
                }
            }
            if (summary != null) {
                Spacer(Modifier.height(4.dp))
                Text(summary, style = MaterialTheme.typography.bodySmall)
            }
            if (error != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Ошибка: $error",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.negative,
                )
            }
            if (!compact && expanded) {
                Row(modifier = Modifier.fillMaxWidth()) {
                    TextButton(
                        onClick = onImportGpx,
                        enabled = !extracting,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Импортировать GPX")
                    }
                    TextButton(
                        onClick = onOpenTracks,
                        enabled = !extracting,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (tracksCount > 0) "Треки ($tracksCount)" else "Треки")
                    }
                }
                Row(modifier = Modifier.fillMaxWidth()) {
                    TextButton(
                        onClick = onStartDrawing,
                        enabled = !extracting,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Построить трек")
                    }
                    TextButton(
                        onClick = onOpenPacks,
                        enabled = !extracting,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (packsCount > 0) "Паки ($packsCount)" else "Паки")
                    }
                }
            }
        }
    }
}

private fun viewpointGeoJson(vp: PhotoViewpoint?): String =
    if (vp == null) {
        """{"type":"FeatureCollection","features":[]}"""
    } else {
        String.format(
            Locale.US,
            """{"type":"FeatureCollection","features":[{"type":"Feature","properties":{},"geometry":{"type":"Point","coordinates":[%.6f,%.6f]}}]}""",
            vp.lon,
            vp.lat,
        )
    }

private fun recordedGeoJson(points: List<RecordedPoint>): String {
    if (points.size < 2) return """{"type":"FeatureCollection","features":[]}"""
    val sb = StringBuilder(points.size * 24 + 128)
    sb.append("""{"type":"FeatureCollection","features":[{"type":"Feature","properties":{},"geometry":{"type":"LineString","coordinates":[""")
    points.forEachIndexed { index, p ->
        if (index > 0) sb.append(',')
        sb.append(String.format(Locale.US, "[%.6f,%.6f]", p.lon, p.lat))
    }
    sb.append("]}}]}")
    return sb.toString()
}

private fun positionGeoJson(p: GeoPoint?): String =
    if (p == null) {
        """{"type":"FeatureCollection","features":[]}"""
    } else {
        String.format(
            Locale.US,
            """{"type":"FeatureCollection","features":[{"type":"Feature","properties":{},"geometry":{"type":"Point","coordinates":[%.6f,%.6f]}}]}""",
            p.lon,
            p.lat,
        )
    }

private fun draftLineGeoJson(points: List<GeoPoint>): String {
    if (points.size < 2) return """{"type":"FeatureCollection","features":[]}"""
    val sb = StringBuilder(points.size * 24 + 128)
    sb.append("""{"type":"FeatureCollection","features":[{"type":"Feature","properties":{},"geometry":{"type":"LineString","coordinates":[""")
    points.forEachIndexed { index, p ->
        if (index > 0) sb.append(',')
        sb.append(String.format(Locale.US, "[%.6f,%.6f]", p.lon, p.lat))
    }
    sb.append("]}}]}")
    return sb.toString()
}

private fun draftPointsGeoJson(points: List<GeoPoint>): String {
    if (points.isEmpty()) return """{"type":"FeatureCollection","features":[]}"""
    val sb = StringBuilder(points.size * 80 + 64)
    sb.append("""{"type":"FeatureCollection","features":[""")
    points.forEachIndexed { index, p ->
        if (index > 0) sb.append(',')
        sb.append(
            String.format(
                Locale.US,
                """{"type":"Feature","properties":{},"geometry":{"type":"Point","coordinates":[%.6f,%.6f]}}""",
                p.lon, p.lat,
            )
        )
    }
    sb.append("]}")
    return sb.toString()
}

@Composable
private fun OfflineMapView(
    data: OfflineMapData,
    viewpoint: PhotoViewpoint?,
    recordedPoints: List<RecordedPoint>,
    currentPosition: GeoPoint?,
    headingUp: Boolean,
    compassAzimuth: Float?,
    locationBearing: Float?,
    onlineBasemap: Boolean,
    nightMode: Boolean,
    showLightPollution: Boolean,
    draftPoints: List<GeoPoint>,
    onMapTap: ((Double, Double) -> Unit)?,
    onMapLongPress: (Double, Double) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestOnLongPress by rememberUpdatedState(onMapLongPress)
    val latestOnMapTap by rememberUpdatedState(onMapTap)
    val latestViewpoint by rememberUpdatedState(viewpoint)
    val latestRecorded by rememberUpdatedState(recordedPoints)
    val latestPosition by rememberUpdatedState(currentPosition)
    val latestDraft by rememberUpdatedState(draftPoints)
    var mapStyle by remember { mutableStateOf<Style?>(null) }
    var mapRef by remember { mutableStateOf<MapLibreMap?>(null) }

    val mapView = remember {
        MapView(context).apply { onCreate(null) }
    }

    LaunchedEffect(mapView) {
        mapView.getMapAsync { map ->
            mapRef = map
            map.addOnMapLongClickListener { latLng ->
                // В режиме построения трека долгое нажатие не выбирает точку фоторежима.
                if (latestOnMapTap == null) {
                    latestOnLongPress(latLng.latitude, latLng.longitude)
                }
                true
            }
            map.addOnMapClickListener { latLng ->
                val handler = latestOnMapTap
                if (handler != null) {
                    handler(latLng.latitude, latLng.longitude)
                    true
                } else {
                    false
                }
            }
        }
    }

    // Режим «по курсу»: центрируем камеру на текущей позиции и поворачиваем по азимуту
    // компаса (или по GPS-курсу, если компаса нет).
    val navBearing = compassAzimuth ?: locationBearing
    LaunchedEffect(mapRef, headingUp, currentPosition, navBearing) {
        val map = mapRef ?: return@LaunchedEffect
        val pos = currentPosition ?: return@LaunchedEffect
        if (!headingUp) return@LaunchedEffect
        val cp = map.cameraPosition
        val zoom = cp.zoom.coerceAtLeast(13.0).coerceAtMost(17.0)
        val bearing = (((navBearing ?: 0f).toDouble() % 360.0) + 360.0) % 360.0
        val cam = CameraPosition.Builder()
            .target(LatLng(pos.lat, pos.lon))
            .zoom(zoom)
            .tilt(0.0)
            .bearing(bearing)
            .build()
        map.animateCamera(CameraUpdateFactory.newCameraPosition(cam), 250)
    }
    LaunchedEffect(mapRef, headingUp) {
        val map = mapRef ?: return@LaunchedEffect
        if (!headingUp) {
            val cp = map.cameraPosition
            if (cp.bearing != 0.0) {
                val target = cp.target ?: return@LaunchedEffect
                val cam = CameraPosition.Builder()
                    .target(target)
                    .zoom(cp.zoom)
                    .tilt(cp.tilt)
                    .bearing(0.0)
                    .build()
                map.animateCamera(CameraUpdateFactory.newCameraPosition(cam), 250)
            }
        }
    }

    LaunchedEffect(mapStyle, viewpoint) {
        val style = mapStyle ?: return@LaunchedEffect
        style.getSourceAs<GeoJsonSource>(VIEWPOINT_SOURCE_ID)?.setGeoJson(viewpointGeoJson(viewpoint))
    }

    LaunchedEffect(mapStyle, recordedPoints, currentPosition) {
        val style = mapStyle ?: return@LaunchedEffect
        style.getSourceAs<GeoJsonSource>(RECORDED_SOURCE_ID)?.setGeoJson(recordedGeoJson(recordedPoints))
        style.getSourceAs<GeoJsonSource>(POSITION_SOURCE_ID)?.setGeoJson(positionGeoJson(currentPosition))
    }

    LaunchedEffect(mapStyle, draftPoints) {
        val style = mapStyle ?: return@LaunchedEffect
        style.getSourceAs<GeoJsonSource>(DRAFT_LINE_SOURCE_ID)?.setGeoJson(draftLineGeoJson(draftPoints))
        style.getSourceAs<GeoJsonSource>(DRAFT_POINTS_SOURCE_ID)?.setGeoJson(draftPointsGeoJson(draftPoints))
    }

    LaunchedEffect(mapStyle, showLightPollution) {
        val style = mapStyle ?: return@LaunchedEffect
        val visibility = if (showLightPollution) Property.VISIBLE else Property.NONE
        style.getLayer("light_pollution_global")?.setProperties(PropertyFactory.visibility(visibility))
        style.getLayer("light_pollution")?.setProperties(PropertyFactory.visibility(visibility))
    }

    DisposableEffect(lifecycleOwner, mapView) {
        var destroyed = false
        fun destroyOnce() {
            if (destroyed) return
            destroyed = true
            runCatching { mapView.onPause() }
            runCatching { mapView.onStop() }
            runCatching { mapView.onDestroy() }
        }

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                Lifecycle.Event.ON_DESTROY -> destroyOnce()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            destroyOnce()
        }
    }

    var lastCameraTrackHash by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(mapView, data, onlineBasemap, nightMode) {
        mapView.getMapAsync { map ->
            mapRef = map
            val bounds = LatLngBounds.Builder()
                .include(LatLng(data.bounds.minLat, data.bounds.minLon))
                .include(LatLng(data.bounds.maxLat, data.bounds.maxLon))
                .build()
            val styleJson = when {
                onlineBasemap -> data.styleJsonOnline
                nightMode -> data.styleJsonDark
                else -> data.styleJson
            }
            val styleName = when {
                onlineBasemap -> "CyclOSM"
                nightMode -> "офлайн-пак (ночь)"
                else -> "офлайн-пак"
            }

            map.setStyle(Style.Builder().fromJson(styleJson)) { style ->
                Log.i(TAG, "Стиль загружен ($styleName), добавляю GPX-трек (пак: ${data.packFile.name})")
                style.addSource(GeoJsonSource(GPX_SOURCE_ID, data.trackGeoJson))
                val line = LineLayer(GPX_LAYER_ID, GPX_SOURCE_ID).withProperties(
                    PropertyFactory.lineColor("#E8590C"),
                    PropertyFactory.lineWidth(3.2f),
                    PropertyFactory.lineOpacity(0.95f),
                    PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                    PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                )
                style.addLayer(line)
                style.addSource(GeoJsonSource(VIEWPOINT_SOURCE_ID, viewpointGeoJson(latestViewpoint)))
                val viewpointMarker = CircleLayer(VIEWPOINT_LAYER_ID, VIEWPOINT_SOURCE_ID).withProperties(
                    PropertyFactory.circleColor("#8E44AD"),
                    PropertyFactory.circleRadius(7f),
                    PropertyFactory.circleStrokeColor("#FFFFFF"),
                    PropertyFactory.circleStrokeWidth(2f),
                    PropertyFactory.circleOpacity(0.95f),
                )
                style.addLayer(viewpointMarker)

                style.addSource(GeoJsonSource(RECORDED_SOURCE_ID, recordedGeoJson(latestRecorded)))
                style.addLayer(
                    LineLayer(RECORDED_LAYER_ID, RECORDED_SOURCE_ID).withProperties(
                        PropertyFactory.lineColor("#1B8A3A"),
                        PropertyFactory.lineWidth(3.6f),
                        PropertyFactory.lineOpacity(0.95f),
                        PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                    )
                )
                style.addSource(GeoJsonSource(POSITION_SOURCE_ID, positionGeoJson(latestPosition)))
                style.addLayer(
                    CircleLayer(POSITION_LAYER_ID, POSITION_SOURCE_ID).withProperties(
                        PropertyFactory.circleColor("#1E88E5"),
                        PropertyFactory.circleRadius(7f),
                        PropertyFactory.circleStrokeColor("#FFFFFF"),
                        PropertyFactory.circleStrokeWidth(2f),
                        PropertyFactory.circleOpacity(0.95f),
                    )
                )
                style.addSource(GeoJsonSource(DRAFT_LINE_SOURCE_ID, draftLineGeoJson(latestDraft)))
                style.addLayer(
                    LineLayer(DRAFT_LINE_LAYER_ID, DRAFT_LINE_SOURCE_ID).withProperties(
                        PropertyFactory.lineColor("#2F80ED"),
                        PropertyFactory.lineWidth(3.2f),
                        PropertyFactory.lineOpacity(0.95f),
                        PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                    )
                )
                style.addSource(GeoJsonSource(DRAFT_POINTS_SOURCE_ID, draftPointsGeoJson(latestDraft)))
                style.addLayer(
                    CircleLayer(DRAFT_POINTS_LAYER_ID, DRAFT_POINTS_SOURCE_ID).withProperties(
                        PropertyFactory.circleColor("#2F80ED"),
                        PropertyFactory.circleRadius(5f),
                        PropertyFactory.circleStrokeColor("#FFFFFF"),
                        PropertyFactory.circleStrokeWidth(2f),
                        PropertyFactory.circleOpacity(0.95f),
                    )
                )
                mapStyle = style
                if (lastCameraTrackHash != data.trackHash) {
                    lastCameraTrackHash = data.trackHash
                    map.moveCamera(CameraUpdateFactory.newLatLngBounds(bounds, 56))
                }
            }
        }
    }

    AndroidView(factory = { mapView }, modifier = modifier)
}
