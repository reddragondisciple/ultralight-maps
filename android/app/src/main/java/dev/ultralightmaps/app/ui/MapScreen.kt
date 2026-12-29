package dev.ultralightmaps.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
import dev.ultralightmaps.app.PlaceDirectory
import dev.ultralightmaps.app.RecordedPoint
import dev.ultralightmaps.app.RecordingHub
import dev.ultralightmaps.app.RecordingService
import dev.ultralightmaps.app.RecordingState
import dev.ultralightmaps.app.StorageManager
import dev.ultralightmaps.app.StorageSnapshot
import dev.ultralightmaps.app.ThemeMode
import dev.ultralightmaps.app.ThemeSchedule
import dev.ultralightmaps.app.TrackItem
import dev.ultralightmaps.app.TrackLibrary
import dev.ultralightmaps.app.TrackNameStore
import dev.ultralightmaps.app.cardinalRu
import dev.ultralightmaps.app.followTrackOverSegments
import dev.ultralightmaps.app.fmtSize
import dev.ultralightmaps.app.initialBearingDegrees
import dev.ultralightmaps.app.lineSegmentsGeoJson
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
private const val OVERLAY_SOURCE_PREFIX = "overlay-track-"
private const val OVERLAY_LAYER_PREFIX = "overlay-track-line-"
private const val PREVIEW_SOURCE_ID = "preview-track"
private const val PREVIEW_LAYER_ID = "preview-track-line"
private const val MAX_OVERLAY_TRACKS = 8
private const val PREVIEW_TRACK_COLOR = "#2F80ED"
private val OVERLAY_COLORS = listOf(
    "#7B4FD6",
    "#0E8F8F",
    "#B7791F",
    "#C2185B",
    "#3B82F6",
    "#6B7280",
    "#8E44AD",
    "#2D6A4F",
)
private val CORRIDOR_OPTIONS_KM = listOf(2, 5, 10)
private val MAX_ZOOM_OPTIONS = listOf(14, 15)
private const val OFF_TRACK_WARN_M = 100.0
private val MENU_DOT_COLOR = Color(0xFFFF8A00)

/** Трек-оверлей на карте (не активный): сегменты и цвет линии. */
private data class MapTrackOverlay(
    val id: String,
    val segments: List<List<GeoPoint>>,
    val colorHex: String,
)

/** Цель навигации: активный загруженный трек или возврат по собственной записи. */
private enum class NavTarget { TRACK, RECORDING_BACK }

@Composable
fun MapScreen(
    nightMode: Boolean = false,
    themeMode: ThemeMode = ThemeMode.DAY,
    onThemeModeChange: (ThemeMode) -> Unit = {},
    onLocationPlaceSaved: () -> Unit = {},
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
    var trackPanelOpen by remember { mutableStateOf(false) }
    var basemapPanelOpen by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showStorage by remember { mutableStateOf(false) }
    var showFieldCheck by remember { mutableStateOf(false) }
    var storageRefresh by remember { mutableStateOf(0) }
    var storageMessage by remember { mutableStateOf<String?>(null) }
    var ambientClearing by remember { mutableStateOf(false) }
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
    // Чистый вид по умолчанию — один раз при первом запуске/обновлении:
    // кнопки скрыты, подложка CyclOSM, слой засветки выключен. Дальше запоминаем выбор.
    remember {
        if (!prefs.getBoolean("defaults_clean_view_v1", false)) {
            prefs.edit()
                .putBoolean("defaults_clean_view_v1", true)
                .putBoolean("online_basemap", true)
                .putBoolean("show_light_pollution", false)
                .putBoolean("rail_visible", false)
                .apply()
        }
    }
    var onlineBasemap by remember { mutableStateOf(prefs.getBoolean("online_basemap", true)) }
    var showLightPollution by remember { mutableStateOf(prefs.getBoolean("show_light_pollution", false)) }
    var lockNorth by remember { mutableStateOf(prefs.getBoolean("lock_north", false)) }
    var railVisible by remember { mutableStateOf(prefs.getBoolean("rail_visible", false)) }
    var visibleTrackIds by remember {
        mutableStateOf(prefs.getStringSet("visible_track_ids", emptySet())?.toSet() ?: emptySet())
    }
    var overlayTracks by remember { mutableStateOf<List<MapTrackOverlay>>(emptyList()) }
    var previewTrackId by remember { mutableStateOf<String?>(null) }
    var previewTrack by remember { mutableStateOf<MapTrackOverlay?>(null) }
    var navTarget by remember { mutableStateOf(NavTarget.TRACK) }
    var placeResolving by remember { mutableStateOf(false) }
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
    val onLockNorthChange: (Boolean) -> Unit = { value ->
        lockNorth = value
        if (value) headingUp = false
        prefs.edit().putBoolean("lock_north", value).apply()
    }
    val onRailVisibleChange: (Boolean) -> Unit = { value ->
        railVisible = value
        if (!value) {
            trackPanelOpen = false
            basemapPanelOpen = false
        }
        prefs.edit().putBoolean("rail_visible", value).apply()
    }

    // Отдельное слежение за геолокацией по кнопке центрирования (не зависит от записи трека).
    var locationTracking by remember { mutableStateOf(false) }
    var locationPosition by remember { mutableStateOf<GeoPoint?>(null) }
    var locationPendingCenter by remember { mutableStateOf(false) }
    var locationWaitingSettings by remember { mutableStateOf(false) }
    var locationCenterTick by remember { mutableStateOf(0) }
    var locationSavePlaceOnFix by remember { mutableStateOf(false) }
    val latestOnLocationPlaceSaved by rememberUpdatedState(onLocationPlaceSaved)
    val locationManager = remember {
        appContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    }
    fun enabledLocationProviders(): List<String> =
        listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).filter { provider ->
            runCatching { locationManager.isProviderEnabled(provider) }.getOrDefault(false)
        }
    fun saveLocationPlace(lat: Double, lon: Double) {
        ThemeSchedule.saveLastLocation(prefs, lat, lon)
        latestOnLocationPlaceSaved()
    }
    val locationListener = remember {
        object : LocationListener {
            override fun onLocationChanged(location: Location) {
                locationPosition = GeoPoint(location.latitude, location.longitude)
                if (locationSavePlaceOnFix) {
                    locationSavePlaceOnFix = false
                    saveLocationPlace(location.latitude, location.longitude)
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

            override fun onProviderEnabled(provider: String) {}

            override fun onProviderDisabled(provider: String) {
                if (enabledLocationProviders().isEmpty()) {
                    runCatching { locationManager.removeUpdates(this) }
                    locationTracking = false
                    locationPosition = null
                    locationPendingCenter = false
                    locationSavePlaceOnFix = false
                }
            }
        }
    }
    LaunchedEffect(locationPosition, locationPendingCenter) {
        if (locationPendingCenter && locationPosition != null) {
            locationPendingCenter = false
            locationCenterTick++
        }
    }
    @SuppressLint("MissingPermission")
    fun attachLocationUpdates() {
        var requested = false
        enabledLocationProviders().forEach { provider ->
            val intervalMs = if (provider == LocationManager.GPS_PROVIDER) 1000L else 5000L
            runCatching {
                locationManager.requestLocationUpdates(
                    provider,
                    intervalMs,
                    0f,
                    locationListener,
                    Looper.getMainLooper(),
                )
            }.onSuccess { requested = true }
        }
        if (!requested) {
            locationTracking = false
            locationPendingCenter = false
            Toast.makeText(context, "Не удалось включить геолокацию", Toast.LENGTH_SHORT).show()
        }
    }
    @SuppressLint("MissingPermission")
    fun startLocationTracking() {
        if (locationTracking) return
        val providers = enabledLocationProviders()
        if (providers.isEmpty()) {
            locationWaitingSettings = true
            Toast.makeText(context, "Включите геолокацию (GPS)", Toast.LENGTH_SHORT).show()
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            return
        }
        val last = providers
            .mapNotNull { provider ->
                runCatching { locationManager.getLastKnownLocation(provider) }.getOrNull()
            }
            .maxByOrNull { it.time }
        if (last != null) {
            locationPosition = GeoPoint(last.latitude, last.longitude)
            saveLocationPlace(last.latitude, last.longitude)
        }
        locationSavePlaceOnFix = true
        locationTracking = true
        locationPendingCenter = true
        attachLocationUpdates()
    }
    fun stopLocationTracking() {
        runCatching { locationManager.removeUpdates(locationListener) }
        locationTracking = false
        locationPosition = null
        locationPendingCenter = false
        locationWaitingSettings = false
        locationSavePlaceOnFix = false
    }
    val locationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        val fine = result[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (fine) {
            startLocationTracking()
        } else {
            Toast.makeText(context, "Нужно разрешение на геолокацию", Toast.LENGTH_SHORT).show()
        }
    }
    val locationLifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(locationLifecycleOwner, locationManager, locationListener) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> runCatching { locationManager.removeUpdates(locationListener) }
                Lifecycle.Event.ON_RESUME -> when {
                    locationWaitingSettings -> {
                        locationWaitingSettings = false
                        if (enabledLocationProviders().isNotEmpty()) startLocationTracking()
                    }
                    locationTracking -> attachLocationUpdates()
                }
                else -> Unit
            }
        }
        locationLifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            locationLifecycleOwner.lifecycle.removeObserver(observer)
            runCatching { locationManager.removeUpdates(locationListener) }
        }
    }
    val onLocationClick: () -> Unit = {
        if (locationTracking) {
            if (locationPosition != null) locationCenterTick++ else locationPendingCenter = true
        } else {
            val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            if (fine) {
                startLocationTracking()
            } else {
                locationPermissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                    )
                )
            }
        }
    }
    val onLocationLongClick: () -> Unit = { stopLocationTracking() }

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
    val recordedSegments = recordingState.segments.ifEmpty {
        if (recordedPoints.isEmpty()) emptyList() else listOf(recordedPoints)
    }
    val canBacktrack = recordedPoints.size >= 2
    val currentPosition = recordingState.current

    LaunchedEffect(recordingState.startedAtMs) {
        if (recordingState.startedAtMs != 0L) navTarget = NavTarget.TRACK
    }
    LaunchedEffect(recording) {
        if (!recording) navTarget = NavTarget.TRACK
    }

    val trackProgress by produceState<TrackProgressFfi?>(
        initialValue = null,
        data?.trackHash,
        data?.trackSegments,
        currentPosition,
        navTarget,
        recordedSegments,
    ) {
        val d = data
        val pos = currentPosition
        value = if (d == null || pos == null) {
            null
        } else {
            withContext(Dispatchers.Default) {
                runCatching {
                    if (navTarget == NavTarget.RECORDING_BACK) {
                        if (!canBacktrack) return@runCatching null
                        val segments = recordedSegments.map { seg -> seg.map { GeoPoint(it.lat, it.lon) } }
                        followTrackOverSegments(segments, pos.lat, pos.lon, reverse = true)
                    } else {
                        val segments = d.trackSegments.ifEmpty {
                            listOf(d.trackCoordinates.map { GeoPoint(it.lat, it.lon) })
                        }
                        followTrackOverSegments(segments, pos.lat, pos.lon)
                    }
                }.getOrNull()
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
    LaunchedEffect(recordingState.savedFileName, recordingState.summary, showTracks, data?.trackHash, isOnline) {
        tracks = withContext(Dispatchers.IO) { TrackLibrary.listTracks(appContext) }
        // Место записи (старт/финиш) уточняем по сети: сразу после остановки записи,
        // при открытии библиотеки и для активного записанного трека.
        val activeIsRecording = data?.activeTrackId?.startsWith("${TrackLibrary.KIND_RECORDING}:") == true
        val shouldResolvePlaces = isOnline &&
            (showTracks || recordingState.savedFileName != null || activeIsRecording)
        if (shouldResolvePlaces) {
            placeResolving = true
            val changed = withContext(Dispatchers.IO) {
                runCatching { PlaceDirectory.resolveMissingRecordings(appContext) }.getOrDefault(0)
            }
            placeResolving = false
            if (changed > 0) {
                tracks = withContext(Dispatchers.IO) { TrackLibrary.listTracks(appContext) }
            }
        } else {
            placeResolving = false
        }
    }
    LaunchedEffect(data?.trackHash, extracting, showPacks) {
        downloadedPacks = withContext(Dispatchers.IO) { OfflineDataLoader.listDownloadedPacks(appContext) }
    }
    LaunchedEffect(recordingState.active) {
        if (!recordingState.active) backgroundWarning = null
    }
    // Дополнительные треки на карте: чистим исчезнувшие/ставшие активными id и грузим сегменты.
    LaunchedEffect(tracks, visibleTrackIds, data?.activeTrackId) {
        if (tracks.isEmpty()) return@LaunchedEffect
        val activeId = data?.activeTrackId
        val known = tracks.map { it.id }.toSet()
        val cleaned = visibleTrackIds.filter { it != activeId && it in known }.toSet()
        if (cleaned != visibleTrackIds) {
            visibleTrackIds = cleaned
            prefs.edit().putStringSet("visible_track_ids", cleaned).apply()
            return@LaunchedEffect
        }
        val overlays = withContext(Dispatchers.IO) {
            val items = tracks.filter { it.id in visibleTrackIds }.take(MAX_OVERLAY_TRACKS)
            items.map { item ->
                val colorIndex = tracks.indexOfFirst { it.id == item.id }.coerceAtLeast(0) % OVERLAY_COLORS.size
                MapTrackOverlay(
                    id = item.id,
                    segments = TrackLibrary.readSegments(appContext, item),
                    colorHex = OVERLAY_COLORS[colorIndex],
                )
            }
        }
        overlayTracks = overlays
    }
    val closeTrackLibrary: () -> Unit = {
        showTracks = false
        previewTrackId = null
        previewTrack = null
    }
    val toggleVisibleTrack: (TrackItem) -> Unit = { item ->
        if (!item.isActive) {
            val next = if (item.id in visibleTrackIds) {
                visibleTrackIds - item.id
            } else if (visibleTrackIds.size >= MAX_OVERLAY_TRACKS) {
                visibleTrackIds
            } else {
                visibleTrackIds + item.id
            }
            if (next != visibleTrackIds) {
                visibleTrackIds = next
                prefs.edit().putStringSet("visible_track_ids", next).apply()
            }
        }
    }
    val selectPreviewTrack: (TrackItem?) -> Unit = { item ->
        if (item == null) {
            previewTrackId = null
            previewTrack = null
        } else if (item.isActive) {
            // Активный трек уже на карте — раскрываем его карточку без синего предпросмотра.
            previewTrackId = item.id
            previewTrack = null
        } else {
            previewTrackId = item.id
            scope.launch {
                val segments = withContext(Dispatchers.IO) { TrackLibrary.readSegments(appContext, item) }
                if (previewTrackId == item.id) {
                    previewTrack = MapTrackOverlay(item.id, segments, PREVIEW_TRACK_COLOR)
                }
            }
        }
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
                closeTrackLibrary()
                trackMessage = "Активный трек: ${item.name}"
            }.onFailure { trackMessage = "Не удалось сделать трек активным: ${it.message}" }
        }
    }
    val renameTrack: (TrackItem, String) -> Unit = { item, newName ->
        val name = newName.trim()
        if (name.isNotEmpty()) {
            TrackNameStore.set(appContext, item.id, name)
            tracks = tracks.map { if (it.id == item.id) it.copy(name = name) else it }
            data = data?.let { d ->
                if (d.activeTrackId == item.id) d.copy(trackName = name) else d
            }
            trackMessage = "Трек переименован: $name"
        }
    }
    val deleteTrack: (TrackItem) -> Unit = { item ->
        if (previewTrackId == item.id) {
            previewTrackId = null
            previewTrack = null
        }
        if (item.id in visibleTrackIds) {
            val next = visibleTrackIds - item.id
            visibleTrackIds = next
            prefs.edit().putStringSet("visible_track_ids", next).apply()
        }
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
                storageMessage = "Трек удалён: ${item.name}"
                storageRefresh++
            }.onFailure {
                trackMessage = "Не удалось удалить трек: ${it.message}"
                storageMessage = "Не удалось удалить трек: ${it.message}"
            }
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
                storageMessage = "Пак удалён: ${pack.name}"
                storageRefresh++
            }.onFailure {
                trackMessage = "Не удалось удалить пак: ${it.message}"
                storageMessage = "Не удалось удалить пак: ${it.message}"
            }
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
    val storageSnapshot by produceState<StorageSnapshot?>(initialValue = null, showStorage, storageRefresh) {
        value = if (showStorage) {
            withContext(Dispatchers.IO) {
                runCatching { StorageManager.snapshot(appContext) }.getOrNull()
            }
        } else {
            null
        }
    }
    val clearAmbientCacheAction: () -> Unit = {
        if (!ambientClearing) {
            ambientClearing = true
            storageMessage = null
            StorageManager.clearAmbientCache(appContext) { error ->
                ambientClearing = false
                storageMessage = if (error == null) {
                    "Кэш онлайн-карт очищен"
                } else {
                    "Не удалось очистить кэш: $error"
                }
                storageRefresh++
            }
        }
    }
    val clearDemAction: () -> Unit = {
        scope.launch {
            storageMessage = null
            val res = runCatching {
                withContext(Dispatchers.IO) {
                    StorageManager.clearDemTiles(appContext)
                    OfflineDataLoader.load(appContext)
                }
            }
            res.onSuccess { loaded ->
                data = loaded
                storageMessage = "DEM-тайлы очищены (встроенные восстановлены)"
                storageRefresh++
            }.onFailure { storageMessage = "Не удалось очистить DEM: ${it.message}" }
        }
    }
    val clearLightPollutionAction: () -> Unit = {
        scope.launch {
            storageMessage = null
            val res = runCatching {
                withContext(Dispatchers.IO) { StorageManager.clearLightPollutionPacks(appContext) }
            }
            res.onSuccess {
                storageMessage = "Внешние паки засветки удалены"
                storageRefresh++
            }.onFailure { storageMessage = "Не удалось удалить паки засветки: ${it.message}" }
        }
    }
    val clearWeatherAction: () -> Unit = {
        scope.launch {
            storageMessage = null
            val res = runCatching {
                withContext(Dispatchers.IO) { StorageManager.clearWeatherCache(appContext) }
            }
            res.onSuccess {
                storageMessage = "Кэш погоды очищен"
                storageRefresh++
            }.onFailure { storageMessage = "Не удалось очистить кэш погоды: ${it.message}" }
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
                    recordedSegments = recordedSegments,
                    overlayTracks = overlayTracks,
                    previewTrack = previewTrack,
                    previewSheetFraction = if (isLandscape) 0.9f else 0.7f,
                    currentPosition = locationPosition ?: currentPosition,
                    locationCenterTick = locationCenterTick,
                    locationCenterPosition = locationPosition,
                    headingUp = headingUp,
                    lockNorth = lockNorth,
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
                            .windowInsetsPadding(
                                WindowInsets.safeDrawing.only(
                                    WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal
                                )
                            )
                            .padding(12.dp)
                            .fillMaxWidth(),
                    )
                } else {
                    if (photoMode) {
                        PhotoPanel(
                            data = loaded,
                            timeUnix = photoTime,
                            viewpointOverride = photoViewpoint,
                            onTimeChange = { photoTime = it },
                            onClose = { photoMode = false },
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
                        if (trackPanelOpen) {
                            InfoCard(
                                data = loaded,
                                recording = recording,
                                recordSummary = recordingState.summary ?: trackMessage,
                                recordError = recordingState.error,
                                backgroundWarning = backgroundWarning,
                                expanded = infoExpanded,
                                overlayCount = overlayTracks.size,
                                place = tracks.firstOrNull { it.id == loaded.activeTrackId }
                                    ?.let { it.placeFull ?: it.place },
                                onToggleExpanded = { infoExpanded = !infoExpanded },
                                onOpenTracks = { showTracks = true },
                                onCollapse = { trackPanelOpen = false },
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .windowInsetsPadding(
                                        WindowInsets.safeDrawing.only(
                                            WindowInsetsSides.Top + WindowInsetsSides.Horizontal
                                        )
                                    )
                                    .padding(start = 68.dp, top = 12.dp, end = 12.dp)
                                    .fillMaxWidth(),
                            )
                        }
                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .windowInsetsPadding(
                                    WindowInsets.safeDrawing.only(
                                        WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal
                                    )
                                )
                                .padding(start = 68.dp, end = 12.dp, bottom = 12.dp)
                                .fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (recordingState.active || recordingState.current != null) {
                                NavPanel(
                                    state = recordingState,
                                    progress = trackProgress,
                                    navTarget = navTarget,
                                    canBacktrack = canBacktrack,
                                    compassAzimuth = compassAzimuth,
                                    baro = baro,
                                    headingUp = headingUp,
                                    lockNorth = lockNorth,
                                    onNavTargetChange = { navTarget = it },
                                    onTogglePause = {
                                        if (recordingState.paused) {
                                            RecordingService.resume(appContext)
                                        } else {
                                            RecordingService.pause(appContext)
                                        }
                                    },
                                    onToggleHeadingUp = { if (!lockNorth) headingUp = !headingUp },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            if (basemapPanelOpen) {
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
                                    onCollapse = { basemapPanelOpen = false },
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
                                    onOpenTracks = {
                                        if (!extracting) showTracks = true
                                    },
                                    onOpenPacks = {
                                        if (!extracting) showPacks = true
                                    },
                                )
                            }
                        }
                    }
                    if (!photoFullscreen) {
                        if (railVisible) {
                            LeftRail(
                                settingsOpen = showSettings,
                                trackPanelOpen = trackPanelOpen,
                                basemapPanelOpen = basemapPanelOpen,
                                photoMode = photoMode,
                                recording = recording,
                                extracting = extracting,
                                locationActive = locationTracking,
                                onMenu = { showSettings = true },
                                onToggleTrack = {
                                    if (photoMode) photoMode = false
                                    trackPanelOpen = !trackPanelOpen
                                },
                                onToggleBasemap = {
                                    if (photoMode) photoMode = false
                                    basemapPanelOpen = !basemapPanelOpen
                                },
                                onPhoto = {
                                    if (photoMode) {
                                        photoCollapsed = false
                                    } else {
                                        photoTime = System.currentTimeMillis() / 1000.0
                                        photoCollapsed = false
                                        photoMode = true
                                    }
                                },
                                onToggleRecording = onToggleRecording,
                                onLocationClick = onLocationClick,
                                onLocationLongClick = onLocationLongClick,
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .windowInsetsPadding(
                                        WindowInsets.safeDrawing.only(
                                            WindowInsetsSides.Top + WindowInsetsSides.Start
                                        )
                                    )
                                    .padding(10.dp),
                            )
                        } else {
                            Column(
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .windowInsetsPadding(
                                        WindowInsets.safeDrawing.only(
                                            WindowInsetsSides.Top + WindowInsetsSides.Start
                                        )
                                    )
                                    .padding(start = 4.dp, top = 10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                MenuDotButton(onClick = { showSettings = true })
                                LocationButton(
                                    active = locationTracking,
                                    onClick = onLocationClick,
                                    onLongClick = onLocationLongClick,
                                )
                            }
                        }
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
            BackHandler { closeTrackLibrary() }
            val activeTrackItem = tracks.firstOrNull { it.id == data?.activeTrackId }
            val initialLibraryTab = when {
                activeTrackItem?.kind == TrackLibrary.KIND_RECORDING -> TrackLibraryTab.RECORDED
                activeTrackItem?.isDrawn == true -> TrackLibraryTab.DRAWN
                else -> TrackLibraryTab.LOADED
            }
            TrackLibrarySheet(
                tracks = tracks,
                packHashes = downloadedPacks.map { it.trackSha256 }.toSet(),
                visibleTrackIds = visibleTrackIds,
                previewTrackId = previewTrackId,
                initialTab = initialLibraryTab,
                isOnline = isOnline,
                placeResolving = placeResolving,
                actionsEnabled = !extracting,
                onPreview = { selectPreviewTrack(it) },
                onActivate = { item -> activateTrack(item) },
                onToggleVisible = { toggleVisibleTrack(it) },
                onExport = { item ->
                    pendingExport = item
                    exportLauncher.launch(TrackLibrary.exportName(item))
                },
                onDelete = { deleteTrack(it) },
                onRename = { item, name -> renameTrack(item, name) },
                onImport = {
                    if (!extracting) {
                        selectPreviewTrack(null)
                        importLauncher.launch(arrayOf("*/*"))
                    }
                },
                onStartDrawing = {
                    if (!extracting) {
                        closeTrackLibrary()
                        startDrawing()
                    }
                },
                onDismiss = closeTrackLibrary,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .fillMaxHeight(if (isLandscape) 0.9f else 0.7f),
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
        if (showSettings) {
            SettingsDialog(
                lockNorth = lockNorth,
                onLockNorthChange = onLockNorthChange,
                themeMode = themeMode,
                onThemeModeChange = onThemeModeChange,
                railVisible = railVisible,
                onToggleRail = { onRailVisibleChange(!railVisible) },
                onOpenTracks = {
                    showSettings = false
                    showTracks = true
                },
                onOpenStorage = {
                    showSettings = false
                    storageMessage = null
                    showStorage = true
                },
                onOpenFieldCheck = {
                    showSettings = false
                    showFieldCheck = true
                },
                onDismiss = { showSettings = false },
            )
        }
        if (showFieldCheck) {
            FieldCheckDialog(
                data = data,
                isOnline = isOnline,
                onlineBasemap = onlineBasemap,
                onDismiss = { showFieldCheck = false },
            )
        }
        if (showStorage) {
            StorageDialog(
                snapshot = storageSnapshot,
                ambientClearing = ambientClearing,
                message = storageMessage,
                onDismiss = {
                    showStorage = false
                    storageMessage = null
                },
                onDeletePack = deletePack,
                onDeleteTrack = deleteTrack,
                onClearAmbientCache = clearAmbientCacheAction,
                onClearDem = clearDemAction,
                onClearLightPollution = clearLightPollutionAction,
                onClearWeather = clearWeatherAction,
            )
        }
    }
}

@Composable
private fun LeftRail(
    settingsOpen: Boolean,
    trackPanelOpen: Boolean,
    basemapPanelOpen: Boolean,
    photoMode: Boolean,
    recording: Boolean,
    extracting: Boolean,
    locationActive: Boolean,
    onMenu: () -> Unit,
    onToggleTrack: () -> Unit,
    onToggleBasemap: () -> Unit,
    onPhoto: () -> Unit,
    onToggleRecording: () -> Unit,
    onLocationClick: () -> Unit,
    onLocationLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalAppPalette.current
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RailButton(
            description = "Меню и настройки",
            active = settingsOpen,
            onClick = onMenu,
        ) { color -> MenuGlyph(color) }
        LocationButton(
            active = locationActive,
            onClick = onLocationClick,
            onLongClick = onLocationLongClick,
        )
        Spacer(Modifier.height(2.dp))
        RailButton(
            description = "Окно трека",
            active = trackPanelOpen,
            onClick = onToggleTrack,
        ) { color -> TrackGlyph(color) }
        RailButton(
            description = "Подложка и офлайн-пак",
            active = basemapPanelOpen,
            onClick = onToggleBasemap,
            showBadge = extracting,
        ) { color -> LayersGlyph(color) }
        RailButton(
            description = "Фоторежим",
            active = photoMode,
            onClick = onPhoto,
        ) { color -> CameraGlyph(color) }
        RailButton(
            description = if (recording) "Остановить запись" else "Начать запись",
            active = recording,
            onClick = onToggleRecording,
            iconColor = if (recording) palette.recording else palette.startGreen,
        ) { color -> RecordGlyph(color, recording) }
    }
}

@Composable
private fun RailButton(
    description: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    iconColor: Color? = null,
    showBadge: Boolean = false,
    glyph: @Composable (Color) -> Unit,
) {
    val palette = LocalAppPalette.current
    val shape = RoundedCornerShape(12.dp)
    val background = if (active) MaterialTheme.colorScheme.primaryContainer else palette.card
    val color = iconColor ?: if (active) MaterialTheme.colorScheme.onPrimaryContainer else palette.bodyText
    val borderColor = if (active) MaterialTheme.colorScheme.primary else palette.textSecondary.copy(alpha = 0.25f)
    Surface(
        modifier = modifier.size(46.dp),
        shape = shape,
        color = background,
        contentColor = palette.bodyText,
        tonalElevation = 2.dp,
        shadowElevation = 3.dp,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .semantics { contentDescription = description }
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            glyph(color)
            if (showBadge) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp)
                        .size(8.dp)
                        .background(palette.warning, RoundedCornerShape(50)),
                )
            }
        }
    }
}

@Composable
private fun MenuGlyph(color: Color) {
    Canvas(Modifier.size(22.dp)) {
        val stroke = 2.dp.toPx()
        listOf(0.27f, 0.5f, 0.73f).forEach { fraction ->
            val y = size.height * fraction
            drawLine(
                color = color,
                start = Offset(size.width * 0.16f, y),
                end = Offset(size.width * 0.84f, y),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
private fun TrackGlyph(color: Color) {
    Canvas(Modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        val stroke = 2.dp.toPx()
        val points = listOf(
            Offset(w * 0.18f, h * 0.78f),
            Offset(w * 0.42f, h * 0.32f),
            Offset(w * 0.82f, h * 0.56f),
        )
        val path = Path().apply {
            moveTo(points[0].x, points[0].y)
            lineTo(points[1].x, points[1].y)
            lineTo(points[2].x, points[2].y)
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = stroke, join = StrokeJoin.Round, cap = StrokeCap.Round),
        )
        points.forEachIndexed { index, point ->
            val radius = if (index == 0) 2.8.dp.toPx() else 2.3.dp.toPx()
            drawCircle(color = color, radius = radius, center = point)
        }
    }
}

@Composable
private fun LayersGlyph(color: Color) {
    Canvas(Modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        val stroke = 2.dp.toPx()
        val top = Path().apply {
            moveTo(w * 0.5f, h * 0.14f)
            lineTo(w * 0.86f, h * 0.36f)
            lineTo(w * 0.5f, h * 0.58f)
            lineTo(w * 0.14f, h * 0.36f)
            close()
        }
        drawPath(
            path = top,
            color = color,
            style = Stroke(width = stroke, join = StrokeJoin.Round),
        )
        listOf(0.5f, 0.7f).forEach { offset ->
            val chevron = Path().apply {
                moveTo(w * 0.14f, h * offset)
                lineTo(w * 0.5f, h * (offset + 0.2f))
                lineTo(w * 0.86f, h * offset)
            }
            drawPath(
                path = chevron,
                color = color,
                style = Stroke(width = stroke, join = StrokeJoin.Round, cap = StrokeCap.Round),
            )
        }
    }
}

@Composable
private fun CameraGlyph(color: Color) {
    Canvas(Modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        val stroke = 2.dp.toPx()
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.1f, h * 0.32f),
            size = Size(w * 0.8f, h * 0.54f),
            cornerRadius = CornerRadius(3.dp.toPx()),
            style = Stroke(width = stroke),
        )
        val bump = Path().apply {
            moveTo(w * 0.32f, h * 0.32f)
            lineTo(w * 0.4f, h * 0.2f)
            lineTo(w * 0.6f, h * 0.2f)
            lineTo(w * 0.68f, h * 0.32f)
        }
        drawPath(
            path = bump,
            color = color,
            style = Stroke(width = stroke, join = StrokeJoin.Round),
        )
        drawCircle(
            color = color,
            radius = w * 0.16f,
            center = Offset(w * 0.5f, h * 0.59f),
            style = Stroke(width = stroke),
        )
    }
}

@Composable
private fun RecordGlyph(color: Color, recording: Boolean) {
    Canvas(Modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        if (recording) {
            drawRoundRect(
                color = color,
                topLeft = Offset(w * 0.24f, h * 0.24f),
                size = Size(w * 0.52f, h * 0.52f),
                cornerRadius = CornerRadius(2.5.dp.toPx()),
            )
        } else {
            drawCircle(
                color = color,
                radius = w * 0.27f,
                center = Offset(w * 0.5f, h * 0.5f),
            )
        }
    }
}

@Composable
private fun MenuDotButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(46.dp)
            .semantics { contentDescription = "Меню и настройки" }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(16.dp)) {
            val stroke = 2.dp.toPx()
            drawCircle(
                color = MENU_DOT_COLOR,
                radius = (size.minDimension - stroke) / 2f,
                style = Stroke(width = stroke),
            )
        }
    }
}

@Composable
private fun LocationButton(
    active: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .size(46.dp)
            .semantics {
                contentDescription = if (active) {
                    "Геолокация включена: центрировать, долгое нажатие — выключить"
                } else {
                    "Включить геолокацию и центрировать"
                }
            }
            .combinedClickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val ink = Color.Black
            val lineWidth = 2.dp.toPx()
            val c = center
            val innerRadius = 7.dp.toPx()
            drawCircle(
                color = ink,
                radius = innerRadius,
                center = c,
                style = Stroke(width = lineWidth),
            )
            val tickStart = innerRadius + 3.dp.toPx()
            val tickEnd = innerRadius + 6.dp.toPx()
            drawLine(ink, Offset(c.x, c.y - tickStart), Offset(c.x, c.y - tickEnd), lineWidth, StrokeCap.Round)
            drawLine(ink, Offset(c.x, c.y + tickStart), Offset(c.x, c.y + tickEnd), lineWidth, StrokeCap.Round)
            drawLine(ink, Offset(c.x - tickStart, c.y), Offset(c.x - tickEnd, c.y), lineWidth, StrokeCap.Round)
            drawLine(ink, Offset(c.x + tickStart, c.y), Offset(c.x + tickEnd, c.y), lineWidth, StrokeCap.Round)
            if (active) {
                drawCircle(color = ink, radius = 2.2.dp.toPx(), center = c)
            }
        }
    }
}

@Composable
private fun SettingsDialog(
    lockNorth: Boolean,
    onLockNorthChange: (Boolean) -> Unit,
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    railVisible: Boolean,
    onToggleRail: () -> Unit,
    onOpenTracks: () -> Unit,
    onOpenStorage: () -> Unit,
    onOpenFieldCheck: () -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = LocalAppPalette.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Настройки") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onOpenTracks() }
                        .padding(vertical = 8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(18.dp)
                            .border(2.dp, MaterialTheme.colorScheme.primary, CircleShape),
                    )
                    Spacer(Modifier.size(12.dp))
                    Column {
                        Text(
                            text = "Треки и записи",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = "Библиотека: активный трек, предпросмотр, несколько треков на карте",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary,
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onOpenFieldCheck() }
                        .padding(vertical = 8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(18.dp)
                            .background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "✓",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    Spacer(Modifier.size(12.dp))
                    Column {
                        Text(
                            text = "Полевая проверка",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = "Выйти на улицу и нажать: GPS, датчики, запись, карта, сеть и отчёт",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary,
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onLockNorthChange(!lockNorth) }
                        .padding(vertical = 4.dp),
                ) {
                    Checkbox(
                        checked = lockNorth,
                        onCheckedChange = { onLockNorthChange(it) },
                    )
                    Spacer(Modifier.size(8.dp))
                    Column {
                        Text(
                            text = "Не вращать карту",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = "Карта всегда ориентирована на север",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "День / ночь",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ThemeMode.entries.forEach { mode ->
                        CompactToggleChip(
                            label = mode.label,
                            selected = themeMode == mode,
                            onClick = { onThemeModeChange(mode) },
                        )
                    }
                }
                Text(
                    text = "«Авто» переключает день и ночь по восходу и заходу Солнца " +
                        "в месте последнего включения локации",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                    modifier = Modifier.padding(top = 4.dp),
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onOpenStorage() }
                        .padding(vertical = 8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(12.dp)
                            .border(2.dp, MaterialTheme.colorScheme.primary, CircleShape),
                    )
                    Spacer(Modifier.size(12.dp))
                    Column {
                        Text(
                            text = "Память и кэш",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = "Скачанные карты, кэш тайлов, треки и другое",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary,
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            onToggleRail()
                            onDismiss()
                        }
                        .padding(vertical = 8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(12.dp)
                            .background(MENU_DOT_COLOR, CircleShape),
                    )
                    Spacer(Modifier.size(12.dp))
                    Column {
                        Text(
                            text = if (railVisible) "Убрать все" else "Показать кнопки",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = if (railVisible) {
                                "Скрыть кнопки, оставить оранжевую окружность меню"
                            } else {
                                "Вернуть иконки на левую панель"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary,
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Закрыть") } },
    )
}

@Composable
private fun InfoCard(
    data: OfflineMapData,
    recording: Boolean,
    recordSummary: String?,
    recordError: String?,
    backgroundWarning: String?,
    expanded: Boolean,
    overlayCount: Int,
    place: String?,
    onToggleExpanded: () -> Unit,
    onOpenTracks: () -> Unit,
    onCollapse: () -> Unit,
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
                Text(
                    text = "Треки",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.link,
                    modifier = Modifier
                        .semantics { contentDescription = "Открыть библиотеку треков" }
                        .clickable { onOpenTracks() }
                        .padding(horizontal = 6.dp, vertical = 8.dp),
                )
                Text(
                    text = if (expanded) "▴" else "▾",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.textSecondary,
                    modifier = Modifier
                        .clickable { onToggleExpanded() }
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                )
                Text(
                    text = "✕",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.textSecondary,
                    modifier = Modifier
                        .semantics { contentDescription = "Свернуть окно трека в иконку" }
                        .clickable { onCollapse() }
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                )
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
            if (!place.isNullOrBlank()) {
                Text(
                    text = "Место: $place",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                    maxLines = if (expanded) 3 else 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (overlayCount > 0) {
                Text(
                    text = "На карте ещё треков: $overlayCount · настроить",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.link,
                    modifier = Modifier.clickable { onOpenTracks() },
                )
            }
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
    navTarget: NavTarget,
    canBacktrack: Boolean,
    compassAzimuth: Float?,
    baro: BaroReading?,
    headingUp: Boolean,
    lockNorth: Boolean,
    onNavTargetChange: (NavTarget) -> Unit,
    onTogglePause: () -> Unit,
    onToggleHeadingUp: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalAppPalette.current
    var expanded by remember { mutableStateOf(true) }
    val reverse = navTarget == NavTarget.RECORDING_BACK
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
                    text = if (state.active) "● Навигация" else "Навигация",
                    style = MaterialTheme.typography.titleSmall,
                    color = if (state.active) {
                        if (state.paused) palette.warning else palette.recording
                    } else {
                        palette.positive
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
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
                    enabled = !lockNorth,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                ) {
                    Text(if (headingUp) "По курсу ✓" else "По курсу")
                }
            }
            if (state.active || canBacktrack) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (state.active) {
                        CompactToggleChip(
                            label = if (state.paused) "▶ Продолжить" else "Пауза",
                            selected = state.paused,
                            onClick = onTogglePause,
                        )
                    }
                    if (canBacktrack) {
                        CompactToggleChip(
                            label = "По треку",
                            selected = !reverse,
                            onClick = { onNavTargetChange(NavTarget.TRACK) },
                        )
                        CompactToggleChip(
                            label = "Назад по записи",
                            selected = reverse,
                            onClick = { onNavTargetChange(NavTarget.RECORDING_BACK) },
                        )
                    }
                }
            }
            if (state.active && state.paused) {
                Text(
                    text = "Запись на паузе: точки не пишутся, участок не войдёт в трек",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.warning,
                )
            }
            val pos = state.current
            val offPath = progress != null && pos != null && progress.distanceToTrackM > OFF_TRACK_WARN_M
            if (!expanded) {
                val summary = when {
                    reverse && progress != null ->
                        "До старта ${fmtDistance(progress.remainingM)} · до линии ${fmtDistance(progress.distanceToTrackM)}" +
                            if (state.active) " · точек: ${state.points.size}" else ""
                    reverse && state.active -> "Назад по записи · точек: ${state.points.size}"
                    reverse -> "нет данных записи"
                    progress != null ->
                        "До трека ${fmtDistance(progress.distanceToTrackM)} · осталось ${fmtKm(progress.remainingM)}" +
                            if (state.active) " · точек: ${state.points.size}" else ""
                    state.active -> "Точек: ${state.points.size}"
                    else -> "нет данных трека"
                }
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (offPath) palette.recording else palette.bodyText,
                )
            }
            if (progress != null && pos != null && progress.distanceToTrackM > OFF_TRACK_WARN_M) {
                val bearing = initialBearingDegrees(pos.lat, pos.lon, progress.nearestLat, progress.nearestLon)
                val warning = if (reverse) {
                    "⚠ Отошли от записи на ${fmtDistance(progress.distanceToTrackM)} · " +
                        "к линии: ${String.format(Locale.US, "%.0f", bearing)}° (${cardinalRu(bearing)})"
                } else {
                    "⚠ Вы ушли с трека на ${fmtDistance(progress.distanceToTrackM)} · " +
                        "к треку: ${String.format(Locale.US, "%.0f", bearing)}° (${cardinalRu(bearing)})"
                }
                Surface(
                    color = palette.offTrackBg,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                ) {
                    Text(
                        text = warning,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.negative,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                    )
                }
            }
            if (expanded) {
                if (reverse) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        NavMetric("До старта", progress?.let { fmtDistance(it.remainingM) } ?: "—", warn = offPath)
                        NavMetric("Назад", progress?.let { fmtKm(it.alongTrackM) } ?: "—")
                        NavMetric("До линии", progress?.let { fmtDistance(it.distanceToTrackM) } ?: "—", warn = offPath)
                    }
                } else {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        NavMetric("До трека", progress?.let { fmtDistance(it.distanceToTrackM) } ?: "—", warn = offPath)
                        NavMetric("Пройдено", progress?.let { fmtKm(it.alongTrackM) } ?: "—")
                        NavMetric("Осталось", progress?.let { fmtKm(it.remainingM) } ?: "—")
                    }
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
                        text = (if (state.paused) "Пауза · точек: " else "● Точек: ") + "${state.points.size}$acc",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state.paused) palette.warning
                        else if ((state.accuracyM ?: 0f) <= 50f) palette.recording else palette.warning,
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
internal fun ElevationProfile(values: List<Double>, modifier: Modifier = Modifier) {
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
internal fun CompactToggleChip(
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
    onOpenTracks: () -> Unit,
    onOpenPacks: () -> Unit,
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
    onCollapse: () -> Unit = {},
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
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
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
                    CompactToggleChip(
                        label = if (expanded) "Свернуть ▴" else "Ещё ▾",
                        selected = expanded,
                        onClick = onToggleExpanded,
                    )
                }
                CompactToggleChip(label = "✕", selected = false, onClick = onCollapse)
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
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = "Коридор",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                    )
                    CORRIDOR_OPTIONS_KM.forEach { km ->
                        CompactToggleChip(
                            label = "$km км",
                            selected = corridorKm == km,
                            enabled = !extracting,
                        ) { onCorridorChange(km) }
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = "Макс. зум",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                    )
                    MAX_ZOOM_OPTIONS.forEach { z ->
                        CompactToggleChip(
                            label = "z$z",
                            selected = maxZoom == z,
                            enabled = !extracting,
                        ) { onMaxZoomChange(z) }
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
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    CompactToggleChip(
                        label = if (tracksCount > 0) "Треки ($tracksCount)" else "Треки",
                        selected = false,
                        enabled = !extracting,
                        onClick = onOpenTracks,
                    )
                    CompactToggleChip(
                        label = if (packsCount > 0) "Паки ($packsCount)" else "Паки",
                        selected = false,
                        enabled = !extracting,
                        onClick = onOpenPacks,
                    )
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

private fun recordedGeoJson(segments: List<List<RecordedPoint>>): String =
    lineSegmentsGeoJson(
        segments.map { segment -> segment.map { GeoPoint(it.lat, it.lon) } }
    )

private fun overlayGeoJson(overlay: MapTrackOverlay?): String =
    lineSegmentsGeoJson(overlay?.segments ?: emptyList())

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
    recordedSegments: List<List<RecordedPoint>>,
    overlayTracks: List<MapTrackOverlay>,
    previewTrack: MapTrackOverlay?,
    previewSheetFraction: Float,
    currentPosition: GeoPoint?,
    locationCenterTick: Int,
    locationCenterPosition: GeoPoint?,
    headingUp: Boolean,
    lockNorth: Boolean,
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
    val latestRecorded by rememberUpdatedState(recordedSegments)
    val latestOverlays by rememberUpdatedState(overlayTracks)
    val latestPreview by rememberUpdatedState(previewTrack)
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

    // Настройка «Не вращать карту»: блокируем жест поворота (север всегда сверху).
    LaunchedEffect(mapRef, lockNorth) {
        val map = mapRef ?: return@LaunchedEffect
        map.uiSettings.isRotateGesturesEnabled = !lockNorth
    }

    // Центрирование по кнопке геолокации: по одному разу на каждое нажатие.
    var lastHandledLocationCenterTick by remember { mutableStateOf(0) }
    LaunchedEffect(mapRef, locationCenterTick, locationCenterPosition) {
        val map = mapRef ?: return@LaunchedEffect
        if (locationCenterTick == lastHandledLocationCenterTick) return@LaunchedEffect
        val pos = locationCenterPosition ?: return@LaunchedEffect
        lastHandledLocationCenterTick = locationCenterTick
        val cp = map.cameraPosition
        val cam = CameraPosition.Builder()
            .target(LatLng(pos.lat, pos.lon))
            .zoom(cp.zoom.coerceAtLeast(15.0).coerceAtMost(17.0))
            .tilt(cp.tilt)
            .bearing(if (lockNorth) 0.0 else cp.bearing)
            .build()
        map.animateCamera(CameraUpdateFactory.newCameraPosition(cam), 300)
    }

    // Режим «по курсу»: центрируем камеру на текущей позиции и поворачиваем по азимуту
    // компаса (или по GPS-курсу, если компаса нет).
    val navBearing = compassAzimuth ?: locationBearing
    LaunchedEffect(mapRef, headingUp, lockNorth, currentPosition, navBearing) {
        val map = mapRef ?: return@LaunchedEffect
        val pos = currentPosition ?: return@LaunchedEffect
        if (!headingUp || lockNorth) return@LaunchedEffect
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
    LaunchedEffect(mapRef, headingUp, lockNorth) {
        val map = mapRef ?: return@LaunchedEffect
        if (!headingUp || lockNorth) {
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

    LaunchedEffect(mapStyle, recordedSegments, currentPosition) {
        val style = mapStyle ?: return@LaunchedEffect
        style.getSourceAs<GeoJsonSource>(RECORDED_SOURCE_ID)?.setGeoJson(recordedGeoJson(recordedSegments))
        style.getSourceAs<GeoJsonSource>(POSITION_SOURCE_ID)?.setGeoJson(positionGeoJson(currentPosition))
    }

    LaunchedEffect(mapStyle, overlayTracks) {
        val style = mapStyle ?: return@LaunchedEffect
        for (index in 0 until MAX_OVERLAY_TRACKS) {
            val source = style.getSourceAs<GeoJsonSource>("$OVERLAY_SOURCE_PREFIX$index") ?: continue
            val layer = style.getLayer("$OVERLAY_LAYER_PREFIX$index") ?: continue
            val overlay = overlayTracks.getOrNull(index)
            if (overlay == null) {
                source.setGeoJson(overlayGeoJson(null))
                layer.setProperties(PropertyFactory.visibility(Property.NONE))
            } else {
                source.setGeoJson(overlayGeoJson(overlay))
                layer.setProperties(
                    PropertyFactory.visibility(Property.VISIBLE),
                    PropertyFactory.lineColor(overlay.colorHex),
                    PropertyFactory.lineWidth(2.6f),
                    PropertyFactory.lineOpacity(0.9f),
                )
            }
        }
    }

    LaunchedEffect(mapStyle, previewTrack) {
        val style = mapStyle ?: return@LaunchedEffect
        val source = style.getSourceAs<GeoJsonSource>(PREVIEW_SOURCE_ID) ?: return@LaunchedEffect
        val layer = style.getLayer(PREVIEW_LAYER_ID) ?: return@LaunchedEffect
        if (previewTrack == null) {
            source.setGeoJson(overlayGeoJson(null))
            layer.setProperties(PropertyFactory.visibility(Property.NONE))
        } else {
            source.setGeoJson(overlayGeoJson(previewTrack))
            layer.setProperties(
                PropertyFactory.visibility(Property.VISIBLE),
                PropertyFactory.lineColor(previewTrack.colorHex),
                PropertyFactory.lineWidth(3.4f),
                PropertyFactory.lineOpacity(0.95f),
            )
        }
    }

    // После закрытия предпросмотра возвращаем камеру к активному треку.
    var previewWasVisible by remember { mutableStateOf(false) }
    LaunchedEffect(mapRef, previewTrack) {
        val map = mapRef ?: return@LaunchedEffect
        if (previewTrack != null) {
            previewWasVisible = true
            return@LaunchedEffect
        }
        if (!previewWasVisible) return@LaunchedEffect
        previewWasVisible = false
        val b = data.bounds
        val activeBounds = LatLngBounds.Builder()
            .include(LatLng(b.minLat, b.minLon))
            .include(LatLng(b.maxLat, b.maxLon))
            .build()
        map.animateCamera(CameraUpdateFactory.newLatLngBounds(activeBounds, 56), 300)
    }

    // Предпросмотр трека из библиотеки: показываем весь трек в видимой части карты
    // над выдвижной панелью библиотеки.
    LaunchedEffect(mapRef, previewTrack?.id, previewSheetFraction) {
        val map = mapRef ?: return@LaunchedEffect
        val overlay = previewTrack ?: return@LaunchedEffect
        val points = overlay.segments.flatten()
        if (points.size < 2) return@LaunchedEffect
        val minLat = points.minOf { it.lat }
        val maxLat = points.maxOf { it.lat }
        val minLon = points.minOf { it.lon }
        val maxLon = points.maxOf { it.lon }
        if (maxLat - minLat <= 1e-9 && maxLon - minLon <= 1e-9) return@LaunchedEffect
        val bounds = LatLngBounds.Builder()
            .include(LatLng(minLat, minLon))
            .include(LatLng(maxLat, maxLon))
            .build()
        val height = if (mapView.height > 0) mapView.height else context.resources.displayMetrics.heightPixels
        val side = 32
        val top = 32
        val bottom = (height * previewSheetFraction).toInt().coerceAtMost((height - top - side).coerceAtLeast(0))
        map.animateCamera(CameraUpdateFactory.newLatLngBounds(bounds, side, top, side, bottom), 300)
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
                for (index in 0 until MAX_OVERLAY_TRACKS) {
                    val overlay = latestOverlays.getOrNull(index)
                    val sourceId = "$OVERLAY_SOURCE_PREFIX$index"
                    val layerId = "$OVERLAY_LAYER_PREFIX$index"
                    style.addSource(GeoJsonSource(sourceId, overlayGeoJson(overlay)))
                    style.addLayer(
                        LineLayer(layerId, sourceId).withProperties(
                            PropertyFactory.lineColor(overlay?.colorHex ?: OVERLAY_COLORS[index % OVERLAY_COLORS.size]),
                            PropertyFactory.lineWidth(2.6f),
                            PropertyFactory.lineOpacity(0.9f),
                            PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                            PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                            PropertyFactory.visibility(if (overlay == null) Property.NONE else Property.VISIBLE),
                        )
                    )
                }
                style.addSource(GeoJsonSource(GPX_SOURCE_ID, data.trackGeoJson))
                val line = LineLayer(GPX_LAYER_ID, GPX_SOURCE_ID).withProperties(
                    PropertyFactory.lineColor("#E8590C"),
                    PropertyFactory.lineWidth(3.2f),
                    PropertyFactory.lineOpacity(0.95f),
                    PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                    PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                )
                style.addLayer(line)
                style.addSource(GeoJsonSource(PREVIEW_SOURCE_ID, overlayGeoJson(latestPreview)))
                style.addLayer(
                    LineLayer(PREVIEW_LAYER_ID, PREVIEW_SOURCE_ID).withProperties(
                        PropertyFactory.lineColor(latestPreview?.colorHex ?: PREVIEW_TRACK_COLOR),
                        PropertyFactory.lineWidth(3.4f),
                        PropertyFactory.lineOpacity(0.95f),
                        PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                        PropertyFactory.visibility(if (latestPreview == null) Property.NONE else Property.VISIBLE),
                    )
                )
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
