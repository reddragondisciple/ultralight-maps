package dev.ultralightmaps.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import dev.ultralightmaps.app.ui.CompassTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import uniffi.ultralight_ffi.planetsAt
import uniffi.ultralight_ffi.skyStateAt
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Автоматическая полевая проверка приложения: окружение и разрешения, офлайн-карта и трек,
 * GPS-фикс, реальная тестовая запись через [RecordingService] с проверкой сохранённого GPX,
 * ведение по треку, компас/барометр, сеть/CyclOSM и астрономические расчёты.
 *
 * Состояние складывается в [state]; отчёт сохраняется в filesDir/field-check/.
 * Запускать только после выдачи разрешений (диалог сам запрашивает их перед стартом).
 */
class FieldCheckRunner(
    context: Context,
    private val dataProvider: () -> OfflineMapData?,
    private val isOnlineProvider: () -> Boolean,
    private val onlineBasemapProvider: () -> Boolean,
) {
    companion object {
        private const val TAG = "UltralightCheck"
        private const val RECORDING_STOP_TIMEOUT_MS = 12_000L
        private const val PAUSE_HOLD_MS = 2_500L
        private const val POST_PAUSE_COLLECT_MS = 4_000L
        private const val PAUSE_TRIGGER_POINTS = 2
        private const val PAUSE_TRIGGER_LATEST_MS = 6_000L
        private const val PAUSE_STATE_TIMEOUT_MS = 3_000L
    }

    private data class GpsCheckOutcome(
        val quality: GpsFixQuality,
        val sample: GpsSample?,
    )

    private data class NetProbe(
        val ok: Boolean,
        val code: Int?,
        val elapsedMs: Long,
        val error: String,
    )

    private data class GpxCheck(
        val exists: Boolean,
        val pointCount: Int,
        val hasGpxRoot: Boolean,
        val hasTrkpt: Boolean,
        val segmentSizes: List<Int> = emptyList(),
    )

    private data class LibraryCheckResult(
        val trackCount: Int,
        val activeName: String?,
        val visibleCount: Int,
        val errors: List<String>,
        val warnings: List<String>,
        val details: List<String>,
    )

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("ultralight_prefs", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private val _state = MutableStateFlow(FieldCheckLogic.initialState())
    val state: StateFlow<FieldCheckState> = _state

    @Volatile
    private var stopRequested = false

    private val sensorManager = app.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val locationManager = app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    // Датчики (все колбэки приходят на главный поток).
    private var compassTracker: CompassTracker? = null
    private var compassSensorLabel: String? = null
    private var compassListenerRegistered = false
    private var hasCompassSensor = false
    private var compassSamples = 0
    private var compassAzimuth: Float? = null
    private var pressureListener: SensorEventListener? = null
    private var pressureSensorRegistered = false
    private var hasPressureSensor = false
    private var pressureSamples = 0
    private var pressureHpa: Float? = null
    private var pressureBaselineHpa: Float? = null

    // GPS (свой приёмник, параллельно с записью).
    private var gpsListener: LocationListener? = null
    private var locationListenerRegistered = false
    private var gpsSamples = 0
    private var latestSample: GpsSample? = null
    private var firstGoodFix: GpsSample? = null
    private var latestGoodFix: GpsSample? = null
    private var firstGoodFixAtRealtime = 0L
    private var gpsWaitStartRealtime = 0L
    private var bestAccuracyM: Float? = null

    // Запись.
    private var ownsTestRecording = false
    private var preExistingRecording = false
    private var pauseAttempted = false
    private var pauseCheck: PauseCheckSnapshot? = null

    private var runStartedAtRealtime = 0L

    fun start() {
        stopRequested = false
        val previous = job
        job = scope.launch {
            previous?.cancelAndJoin()
            try {
                runCheck()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.e(TAG, "Ошибка полевой проверки", t)
                val summary = "Ошибка проверки: ${t.message ?: t.javaClass.simpleName}"
                _state.update {
                    it.copy(running = false, finished = true, phase = "Ошибка", summary = summary)
                }
            }
        }
    }

    /** Мягкая остановка: текущие результаты будут оформлены как отчёт. */
    fun stop() {
        if (job?.isActive == true) {
            stopRequested = true
            _state.update { if (it.running) it.copy(phase = "Остановка…") else it }
        }
    }

    /** Закрытие экрана: жёсткая отмена с остановкой тестовой записи. */
    fun dispose() {
        stopRequested = true
        job?.cancel()
        scope.cancel()
    }

    private fun resetRunState() {
        compassTracker = null
        compassSensorLabel = null
        compassListenerRegistered = false
        hasCompassSensor = false
        compassSamples = 0
        compassAzimuth = null
        pressureListener = null
        pressureSensorRegistered = false
        hasPressureSensor = false
        pressureSamples = 0
        pressureHpa = null
        pressureBaselineHpa = null
        gpsListener = null
        locationListenerRegistered = false
        gpsSamples = 0
        latestSample = null
        firstGoodFix = null
        latestGoodFix = null
        firstGoodFixAtRealtime = 0L
        gpsWaitStartRealtime = 0L
        bestAccuracyM = null
        ownsTestRecording = false
        preExistingRecording = false
        pauseAttempted = false
        pauseCheck = null
        runStartedAtRealtime = SystemClock.elapsedRealtime()
    }

    private suspend fun runCheck() = coroutineScope {
        resetRunState()
        _state.value = FieldCheckLogic.initialState().copy(
            running = true,
            phase = "Проверка окружения…",
            elapsedSec = 0,
        )
        checkMap()
        safeStep(FieldCheckLogic.ITEM_LIBRARY) { checkLibrary() }
        checkPermissions()
        setupSensors()
        val networkDeferred = async { runCatching { checkNetwork() } }
        val ticker = launch { tickerLoop() }
        var unexpectedError: Throwable? = null
        try {
            val fine = hasFineLocation()
            val gpsOn = isGpsProviderEnabled()
            if (!fine || !gpsOn) {
                val reason = when {
                    !fine -> "Нет разрешения на точную геолокацию"
                    else -> "Геолокация (GPS) выключена в системе"
                }
                val hints = ArrayList<String>(2)
                if (!fine) hints.add("Выдайте разрешение «При использовании» и нажмите «Повторить»")
                if (!gpsOn) hints.add("Включите геолокацию (GPS) и нажмите «Повторить»")
                updateItem(FieldCheckLogic.ITEM_GPS, FieldCheckStatus.FAIL, reason, hints)
                updateItem(FieldCheckLogic.ITEM_NAVIGATION, FieldCheckStatus.SKIP, "Пропущено: нет координат")
                updateItem(
                    FieldCheckLogic.ITEM_PAUSE,
                    FieldCheckStatus.SKIP,
                    "Пропущено: геолокация недоступна",
                    listOf("Для проверки паузы и сегментов нужен GPS-фикс"),
                )
                updateItem(
                    FieldCheckLogic.ITEM_RECORDED_RETURN,
                    FieldCheckStatus.SKIP,
                    "Пропущено: нет координат",
                )
                if (RecordingHub.state.value.active) {
                    updateItem(
                        FieldCheckLogic.ITEM_RECORDING,
                        FieldCheckStatus.WARN,
                        "Запись уже идёт, но GPS недоступен",
                        listOf("Точек в записи: ${RecordingHub.state.value.points.size}"),
                    )
                } else {
                    updateItem(
                        FieldCheckLogic.ITEM_RECORDING,
                        FieldCheckStatus.SKIP,
                        "Пропущено: геолокация недоступна",
                        listOf("Без GPS-фикса тестовая запись не наберёт точек"),
                    )
                }
                delay(2_500L)
                safeStep(FieldCheckLogic.ITEM_ASTRO) { checkAstro(null) }
            } else {
                val outcome = runGpsAndRecording()
                safeStep(FieldCheckLogic.ITEM_NAVIGATION) { evaluateNavigation(outcome) }
                safeStep(FieldCheckLogic.ITEM_RECORDED_RETURN) { evaluateRecordedReturn(outcome) }
                safeStep(FieldCheckLogic.ITEM_ASTRO) { checkAstro(outcome) }
            }
            safeStep(null) { finalizeSensors() }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.e(TAG, "Ошибка полевой проверки", t)
            unexpectedError = t
        } finally {
            withContext(NonCancellable) {
                ticker.cancel()
                stopLocationUpdates()
                teardownSensors()
                if (ownsTestRecording) {
                    stopRecordingBestEffort()
                }
            }
        }
        networkDeferred.await().onFailure { t ->
            Log.e(TAG, "Ошибка проверки сети", t)
            updateItem(
                FieldCheckLogic.ITEM_NETWORK,
                FieldCheckStatus.FAIL,
                "Ошибка проверки сети: ${t.message ?: t.javaClass.simpleName}",
            )
        }
        unexpectedError?.let { err ->
            val message = err.message ?: err.javaClass.simpleName
            _state.update { s ->
                s.copy(
                    items = s.items.map { item ->
                        if (item.status == FieldCheckStatus.PENDING || item.status == FieldCheckStatus.RUNNING) {
                            item.copy(
                                status = FieldCheckStatus.FAIL,
                                summary = "Ошибка проверки: $message",
                                details = listOf(err.javaClass.simpleName),
                            )
                        } else {
                            item
                        }
                    }
                )
            }
        }
        finalizeReport()
    }

    private suspend fun safeStep(itemId: String?, block: suspend () -> Unit) {
        try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.e(TAG, "Ошибка этапа полевой проверки", t)
            if (itemId != null) {
                updateItem(
                    itemId,
                    FieldCheckStatus.FAIL,
                    "Ошибка: ${t.message ?: t.javaClass.simpleName}",
                    listOf(t.javaClass.simpleName),
                )
            }
        }
    }

    // ---------- Статические проверки ----------

    private fun checkMap() {
        val d = dataProvider()
        if (d == null) {
            updateItem(
                FieldCheckLogic.ITEM_MAP,
                FieldCheckStatus.FAIL,
                "Офлайн-данные не загружены",
                listOf("Карта или активный трек ещё не готовы"),
            )
            return
        }
        val packOk = d.packFile.isFile && d.packFile.length() > 0L
        val styleOk = d.styleJson.isNotBlank() && d.styleJsonDark.isNotBlank() && d.styleJsonOnline.isNotBlank()
        val trackOk = d.trackCoordinates.size >= 2 && d.trackLengthM > 0.0
        val demOk = d.demProfile.size >= 2
        val details = ArrayList<String>(3)
        details.add("Трек: ${d.trackName} · ${d.trackCoordinates.size} точек · ${fmtDistance(d.trackLengthM)}")
        details.add(
            "Пак: ${d.packFile.name} · ${fmtSize(d.packFile.length())} " +
                "(${if (d.usingExtractedPack) "скачанный" else "встроенный"})"
        )
        details.add(
            "DEM-профиль: ${d.demProfile.size} точек" +
                if (!demOk) " (нет — профиль высот недоступен)" else ""
        )
        when {
            !packOk || !styleOk || !trackOk -> {
                val problems = ArrayList<String>(3)
                if (!packOk) problems.add("файл пака не найден или пуст")
                if (!styleOk) problems.add("стиль не загружен")
                if (!trackOk) problems.add("трек пуст")
                updateItem(
                    FieldCheckLogic.ITEM_MAP,
                    FieldCheckStatus.FAIL,
                    "Проблема с офлайн-данными: ${problems.joinToString(", ")}",
                    details,
                )
            }
            !demOk -> updateItem(
                FieldCheckLogic.ITEM_MAP,
                FieldCheckStatus.WARN,
                "Карта и трек готовы, DEM-профиль недоступен",
                details,
            )
            else -> updateItem(
                FieldCheckLogic.ITEM_MAP,
                FieldCheckStatus.OK,
                "Офлайн-карта, трек и DEM готовы",
                details,
            )
        }
    }

    /**
     * Библиотека треков и слои: метаданные/сегменты активного трека, встроенный трек с
     * профилем высот, корректность сохранённых дополнительных слоёв visible_track_ids.
     */
    private suspend fun checkLibrary() {
        updateItem(FieldCheckLogic.ITEM_LIBRARY, FieldCheckStatus.RUNNING, "Проверка библиотеки треков…")
        val result = withContext(Dispatchers.IO) {
            val tracks = TrackLibrary.listTracks(app)
            val activeId = TrackLibrary.activeTrackId(app)
            val active = tracks.firstOrNull { it.id == activeId }
            val d = dataProvider()
            val errors = ArrayList<String>()
            val warnings = ArrayList<String>()
            val details = ArrayList<String>(6)
            if (tracks.isEmpty()) errors.add("Список треков пуст")
            if (active == null) {
                errors.add("Активный трек не найден в библиотеке (id=$activeId)")
            } else {
                val activeSegments = runCatching { TrackLibrary.readSegments(app, active) }
                    .getOrNull().orEmpty()
                val flatCount = activeSegments.sumOf { it.size }
                if (activeSegments.isEmpty()) {
                    errors.add("Не удалось прочитать сегменты активного трека")
                }
                if (active.pointCount != flatCount) {
                    errors.add("Точек в метаданных ${active.pointCount} ≠ в сегментах $flatCount")
                }
                if (active.lengthM <= 0.0 && flatCount >= 2) {
                    errors.add("Длина активного трека не посчитана")
                }
                if (active.sha256 == null) {
                    errors.add("Не посчитан SHA-256 активного трека")
                }
                if (d != null) {
                    if (d.trackCoordinates.size != flatCount) {
                        errors.add("Точек в карте ${d.trackCoordinates.size} ≠ в библиотеке $flatCount")
                    }
                    if (d.trackSegments.size != activeSegments.size) {
                        warnings.add(
                            "Сегментов в карте ${d.trackSegments.size} ≠ в библиотеке ${activeSegments.size}"
                        )
                    }
                    if (d.trackName != active.name) {
                        warnings.add("Имя в карте «${d.trackName}» ≠ в библиотеке «${active.name}»")
                    }
                }
                details.add(
                    "Активный: ${active.name} · ${active.pointCount} точек · " +
                        "${fmtDistance(active.lengthM)} · ${activeSegments.size} сегм."
                )
                details.add(
                    "Метаданные: набор ${fmt(active.elevationGainM, 0)} м · профиль ${active.profile.size} точек · " +
                        "SHA-256 ${if (active.sha256 != null) "есть" else "нет"}"
                )
            }
            val builtin = tracks.firstOrNull { it.kind == TrackLibrary.KIND_BUILTIN }
            if (builtin == null) {
                errors.add("Встроенный трек отсутствует в библиотеке")
            } else {
                if (builtin.profile.size < 2) {
                    errors.add("У встроенного трека нет профиля высот из <ele>")
                }
                if (builtin.lengthM <= 0.0) {
                    errors.add("У встроенного трека не посчитана длина")
                }
                details.add(
                    "Встроенный: ${builtin.pointCount} точек · ${fmtDistance(builtin.lengthM)} · " +
                        "набор ${fmt(builtin.elevationGainM, 0)} м · профиль ${builtin.profile.size} точек"
                )
            }
            val known = tracks.associateBy { it.id }
            val storedVisible = prefs.getStringSet("visible_track_ids", emptySet()).orEmpty()
            if (activeId in storedVisible) {
                warnings.add("Активный трек указан в visible_track_ids (должен быть только основным слоем)")
            }
            val stale = storedVisible.filter { it != activeId && it !in known }
            if (stale.isNotEmpty()) {
                warnings.add("В visible_track_ids есть устаревшие id: ${stale.joinToString()}")
            }
            val visibleItems = storedVisible.filter { it != activeId }.mapNotNull { known[it] }
            visibleItems.forEach { item ->
                val segments = runCatching { TrackLibrary.readSegments(app, item) }.getOrNull().orEmpty()
                if (segments.sumOf { it.size } < 2) {
                    errors.add("Трек-слой «${item.name}» не читается (меньше 2 точек)")
                }
            }
            details.add(
                "Дополнительные слои на карте: ${visibleItems.size}" +
                    if (visibleItems.isNotEmpty()) " (${visibleItems.joinToString { it.name }})" else ""
            )
            errors.forEach { details.add("Ошибка: $it") }
            warnings.forEach { details.add("Предупреждение: $it") }
            LibraryCheckResult(tracks.size, active?.name, visibleItems.size, errors, warnings, details)
        }
        val summary = when {
            result.errors.isNotEmpty() -> "Проблемы библиотеки: ${result.errors.first()}"
            result.warnings.isNotEmpty() -> "Библиотека работает с замечанием: ${result.warnings.first()}"
            else -> "Библиотека: ${result.trackCount} треков, активный «${result.activeName ?: "—"}»" +
                if (result.visibleCount > 0) " · ещё на карте: ${result.visibleCount}" else ""
        }
        val status = when {
            result.errors.isNotEmpty() -> FieldCheckStatus.FAIL
            result.warnings.isNotEmpty() -> FieldCheckStatus.WARN
            else -> FieldCheckStatus.OK
        }
        updateItem(FieldCheckLogic.ITEM_LIBRARY, status, summary, result.details)
    }

    private fun checkPermissions() {
        val fine = hasFineLocation()
        val bgGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            hasPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        val notifGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        val details = ArrayList<String>(3)
        details.add("Точная геолокация: ${if (fine) "есть" else "НЕТ"}")
        details.add(
            "Фоновая геолокация («Всегда»): " +
                if (bgGranted) "есть" else "нет — при выключенном экране запись может остановиться"
        )
        details.add(
            "Уведомления: " +
                if (notifGranted) "есть" else "нет — статус записи не будет виден в шторке"
        )
        val status = when {
            !fine -> FieldCheckStatus.FAIL
            !bgGranted || !notifGranted -> FieldCheckStatus.WARN
            else -> FieldCheckStatus.OK
        }
        val summary = when (status) {
            FieldCheckStatus.FAIL -> "Нет разрешения на точную геолокацию"
            FieldCheckStatus.WARN -> {
                val missing = ArrayList<String>(2)
                if (!bgGranted) missing.add("нет фоновой геолокации")
                if (!notifGranted) missing.add("нет уведомлений")
                missing.joinToString(" · ")
            }
            else -> "Все нужные разрешения выданы"
        }
        updateItem(FieldCheckLogic.ITEM_PERMISSIONS, status, summary, details)
    }

    private fun setupSensors() {
        val sm = sensorManager
        val main = Handler(Looper.getMainLooper())
        val rotation = sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val magnet = sm?.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
        if (sm != null && (rotation != null || (accel != null && magnet != null))) {
            hasCompassSensor = true
            compassSensorLabel = if (rotation != null) "rotation vector" else "акселерометр + магнитометр"
            val tracker = CompassTracker { azimuth ->
                compassAzimuth = azimuth
                compassSamples++
            }
            compassTracker = tracker
            ThemeSchedule.lastLocation(prefs)?.let { (lat, lon) ->
                tracker.useLocation(GeoPoint(lat, lon))
            }
            runCatching {
                if (rotation != null) {
                    sm.registerListener(tracker, rotation, SensorManager.SENSOR_DELAY_UI, main)
                } else {
                    sm.registerListener(tracker, accel, SensorManager.SENSOR_DELAY_UI, main)
                    sm.registerListener(tracker, magnet, SensorManager.SENSOR_DELAY_UI, main)
                }
                compassListenerRegistered = true
            }.onFailure { Log.w(TAG, "Не удалось подключить компас", it) }
            updateItem(
                FieldCheckLogic.ITEM_COMPASS,
                FieldCheckStatus.RUNNING,
                "Ожидание показаний компаса…",
                listOf("Датчик: $compassSensorLabel"),
            )
        } else {
            hasCompassSensor = false
            updateItem(
                FieldCheckLogic.ITEM_COMPASS,
                FieldCheckStatus.SKIP,
                "Компас не найден — курс определяется по GPS",
                listOf("Датчик поворота / магнитометр отсутствует"),
            )
        }

        val pressure = sm?.getDefaultSensor(Sensor.TYPE_PRESSURE)
        if (sm != null && pressure != null) {
            hasPressureSensor = true
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val p = event.values.firstOrNull() ?: return
                    if (!p.isFinite() || p <= 0f) return
                    if (pressureBaselineHpa == null) pressureBaselineHpa = p
                    pressureHpa = p
                    pressureSamples++
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }
            pressureListener = listener
            runCatching {
                sm.registerListener(listener, pressure, SensorManager.SENSOR_DELAY_UI, main)
                pressureSensorRegistered = true
            }.onFailure { Log.w(TAG, "Не удалось подключить барометр", it) }
            updateItem(
                FieldCheckLogic.ITEM_BAROMETER,
                FieldCheckStatus.RUNNING,
                "Ожидание показаний барометра…",
            )
        } else {
            hasPressureSensor = false
            updateItem(
                FieldCheckLogic.ITEM_BAROMETER,
                FieldCheckStatus.SKIP,
                "Датчика давления нет — не ошибка",
                listOf("На части телефонов барометра нет; строка барометра просто не показывается"),
            )
        }
    }

    private fun teardownSensors() {
        val sm = sensorManager ?: return
        if (compassListenerRegistered) {
            compassTracker?.let { runCatching { sm.unregisterListener(it) } }
            compassListenerRegistered = false
        }
        if (pressureSensorRegistered) {
            pressureListener?.let { runCatching { sm.unregisterListener(it) } }
            pressureSensorRegistered = false
        }
    }

    private fun finalizeSensors() {
        if (hasCompassSensor) {
            val az = compassAzimuth
            when {
                az != null && compassSamples > 0 -> updateItem(
                    FieldCheckLogic.ITEM_COMPASS,
                    FieldCheckStatus.OK,
                    "Азимут ${fmt(az.toDouble(), 0)}° (${cardinalRu(az.toDouble())})",
                    listOf(
                        "Датчик: ${compassSensorLabel ?: "—"}",
                        "Отсчётов: $compassSamples" + if (compassListenerRegistered) "" else " (регистрация не удалась)",
                    ),
                )
                compassListenerRegistered -> updateItem(
                    FieldCheckLogic.ITEM_COMPASS,
                    FieldCheckStatus.FAIL,
                    "Датчик есть, но показания не пришли",
                    listOf("Датчик: ${compassSensorLabel ?: "—"} · отсчётов: $compassSamples"),
                )
                else -> updateItem(
                    FieldCheckLogic.ITEM_COMPASS,
                    FieldCheckStatus.FAIL,
                    "Не удалось подключить датчик компаса",
                )
            }
        } else {
            updateItem(
                FieldCheckLogic.ITEM_COMPASS,
                FieldCheckStatus.SKIP,
                "Компас не найден — курс определяется по GPS",
                listOf("Датчик поворота / магнитометр отсутствует"),
            )
        }

        if (hasPressureSensor) {
            val p = pressureHpa
            if (p != null && pressureSamples > 0) {
                val base = pressureBaselineHpa ?: p
                val delta = barometricDeltaMeters(base, p)
                updateItem(
                    FieldCheckLogic.ITEM_BAROMETER,
                    FieldCheckStatus.OK,
                    String.format(Locale.US, "%.1f гПа · %+.1f м", p, delta),
                    listOf("Датчик давления есть · отсчётов: $pressureSamples"),
                )
            } else {
                updateItem(
                    FieldCheckLogic.ITEM_BAROMETER,
                    FieldCheckStatus.FAIL,
                    "Датчик давления есть, но показания не пришли",
                )
            }
        } else {
            updateItem(
                FieldCheckLogic.ITEM_BAROMETER,
                FieldCheckStatus.SKIP,
                "Датчика давления нет — не ошибка",
                listOf("На части телефонов барометра нет; строка барометра просто не показывается"),
            )
        }
    }

    // ---------- GPS и запись ----------

    private suspend fun runGpsAndRecording(): GpsCheckOutcome {
        _state.update { it.copy(phase = "Ожидание GPS-фикса…") }
        preExistingRecording = RecordingHub.state.value.active
        if (preExistingRecording) {
            updateItem(
                FieldCheckLogic.ITEM_RECORDING,
                FieldCheckStatus.RUNNING,
                "Запись уже идёт — проверяю поступление точек",
                listOf("Запись была запущена до проверки и не будет остановлена"),
            )
            updateItem(
                FieldCheckLogic.ITEM_PAUSE,
                FieldCheckStatus.SKIP,
                "Запись уже шла — пауза не проверялась",
                listOf("Проверка не вмешивается в текущую запись пользователя"),
            )
        } else {
            startTestRecording()
            if (!ownsTestRecording) {
                updateItem(
                    FieldCheckLogic.ITEM_PAUSE,
                    FieldCheckStatus.SKIP,
                    "Пропущено: тестовая запись не запущена",
                )
            }
        }

        gpsWaitStartRealtime = SystemClock.elapsedRealtime()
        updateItem(
            FieldCheckLogic.ITEM_GPS,
            FieldCheckStatus.RUNNING,
            "Поиск GPS-фикса…",
            listOf("Ищу спутники…"),
        )
        startLocationUpdates()

        while (!stopRequested && firstGoodFix == null &&
            SystemClock.elapsedRealtime() - gpsWaitStartRealtime < FieldCheckLogic.FIX_TIMEOUT_MS
        ) {
            delay(200L)
            pollRecordingHubFix()
            updateGpsLiveSearching()
        }

        val outcome: GpsCheckOutcome
        if (firstGoodFix == null) {
            stopLocationUpdates()
            val best = bestAccuracyM
            val quality = FieldCheckLogic.classifyAccuracy(best)
            val details = ArrayList<String>(3)
            if (latestSample != null) {
                details.add(
                    "Последнее измерение: координаты ${fmtCoord(latestSample!!.lat)}, " +
                        "${fmtCoord(latestSample!!.lon)}, точность ${fmtAcc(latestSample!!.accuracyM)} м"
                )
            }
            if (best != null) details.add("Лучшая точность: ${fmtAcc(best)} м (нужно ≤ ${FieldCheckLogic.MAX_ACCURACY_M.toInt()} м)")
            if (stopRequested) {
                details.add("Проверка остановлена до получения устойчивого фикса")
            } else {
                details.add("Выйдите на открытое место, подождите 1–3 мин и нажмите «Повторить»")
            }
            val status: FieldCheckStatus
            val summary: String
            when {
                stopRequested -> {
                    status = FieldCheckStatus.WARN
                    summary = "Остановлено до получения фикса"
                }
                quality == GpsFixQuality.WEAK -> {
                    status = FieldCheckStatus.WARN
                    summary = "Слабый сигнал GPS: лучшая точность ${fmtAcc(best ?: 0f)} м"
                }
                else -> {
                    status = FieldCheckStatus.FAIL
                    summary = "Нет GPS-фикса за ${FieldCheckLogic.FIX_TIMEOUT_MS / 1000} с"
                }
            }
            updateItem(FieldCheckLogic.ITEM_GPS, status, summary, details)
            if (!preExistingRecording) {
                updateItem(
                    FieldCheckLogic.ITEM_PAUSE,
                    FieldCheckStatus.SKIP,
                    if (stopRequested) "Остановлено до паузы" else "Пропущено: нет GPS-фикса",
                    listOf("Пауза записи проверяется после появления устойчивого GPS-фикса"),
                )
            }
            outcome = GpsCheckOutcome(quality = quality, sample = latestSample)
        } else {
            _state.update { it.copy(phase = "Сбор данных (можно пройтись 20–30 м)…") }
            val settleStart = SystemClock.elapsedRealtime()
            var pauseDone = false
            var resumedAtRealtime = settleStart
            while (!stopRequested) {
                val now = SystemClock.elapsedRealtime()
                val elapsed = now - settleStart
                if (ownsTestRecording && !pauseDone &&
                    (RecordingHub.state.value.points.size >= PAUSE_TRIGGER_POINTS ||
                        elapsed >= PAUSE_TRIGGER_LATEST_MS)
                ) {
                    _state.update { it.copy(phase = "Проверка паузы записи…") }
                    exercisePauseResume()
                    pauseDone = true
                    resumedAtRealtime = SystemClock.elapsedRealtime()
                    _state.update { it.copy(phase = "Сбор данных (можно пройтись 20–30 м)…") }
                    continue
                }
                val afterResumeMs = SystemClock.elapsedRealtime() - resumedAtRealtime
                val settled = elapsed >= FieldCheckLogic.SETTLE_MS &&
                    (!ownsTestRecording || (pauseDone && afterResumeMs >= POST_PAUSE_COLLECT_MS))
                if (settled) break
                delay(200L)
                pollRecordingHubFix()
                updateGpsLiveSettling(settleStart)
            }
            stopLocationUpdates()
            val first = firstGoodFix!!
            val good = latestGoodFix ?: first
            val timeToFixSec =
                ((firstGoodFixAtRealtime - gpsWaitStartRealtime).coerceAtLeast(0L) / 1000L).toInt()
            val displacement = haversineMeters(first.lat, first.lon, good.lat, good.lon)
            val details = ArrayList<String>(5)
            details.add(
                "Координаты: ${fmtCoord(good.lat)}, ${fmtCoord(good.lon)}" +
                    (good.altitudeM?.let { " · высота ${fmt(it, 0)} м" } ?: "")
            )
            details.add(
                "Точность: ${fmtAcc(good.accuracyM)} м (лучшая ${fmtAcc(bestAccuracyM ?: good.accuracyM)} м) · " +
                    "измерений GPS: $gpsSamples"
            )
            val speed = good.speedMps
            if (speed != null && speed.isFinite()) {
                val bearing = good.bearingDeg?.takeIf { it.isFinite() }?.let { "${fmt(it.toDouble(), 0)}°" } ?: "—"
                details.add("Скорость: ${fmt(speed.toDouble(), 1)} м/с · курс GPS: $bearing")
            }
            details.add(
                "Перемещение за проверку: ${fmt(displacement, 0)} м" +
                    if (displacement < 15.0 && !stopRequested) {
                        " (для проверки точек можно пройтись 20–30 м)"
                    } else ""
            )
            if (stopRequested) details.add("Проверка остановлена пользователем")
            updateItem(
                FieldCheckLogic.ITEM_GPS,
                FieldCheckStatus.OK,
                "Фикс за $timeToFixSec с · точность ${fmtAcc(first.accuracyM)} м",
                details,
            )
            outcome = GpsCheckOutcome(quality = GpsFixQuality.GOOD, sample = good)
            compassTracker?.useLocation(GeoPoint(good.lat, good.lon))
        }

        if (ownsTestRecording) {
            finishTestRecording(outcome)
        } else if (preExistingRecording) {
            finalizePreExistingRecording(outcome)
        }
        return outcome
    }

    /**
     * Короткая проверка паузы: ставим запись на паузу, ждём подтверждения состояния,
     * убеждаемся, что точки не добавляются, и возобновляем запись (новый сегмент).
     */
    private suspend fun exercisePauseResume() {
        pauseAttempted = true
        updateItem(FieldCheckLogic.ITEM_PAUSE, FieldCheckStatus.RUNNING, "Проверка паузы записи…")
        RecordingService.pause(app)
        val confirmed = withTimeoutOrNull(PAUSE_STATE_TIMEOUT_MS) {
            while (!(RecordingHub.state.value.active && RecordingHub.state.value.paused)) delay(50L)
            true
        } ?: false
        val before = RecordingHub.state.value.points.size
        var afterHold = before
        if (confirmed) {
            updateItem(
                FieldCheckLogic.ITEM_PAUSE,
                FieldCheckStatus.RUNNING,
                "Пауза подтверждена — жду ${PAUSE_HOLD_MS / 1000} с без точек",
            )
            delay(PAUSE_HOLD_MS)
            afterHold = RecordingHub.state.value.points.size
        }
        RecordingService.resume(app)
        val resumed = withTimeoutOrNull(PAUSE_STATE_TIMEOUT_MS) {
            while (RecordingHub.state.value.active && RecordingHub.state.value.paused) delay(50L)
            RecordingHub.state.value.active && !RecordingHub.state.value.paused
        } ?: false
        pauseCheck = PauseCheckSnapshot(
            pauseConfirmed = confirmed,
            pointsBefore = before,
            pointsAfterHold = afterHold,
            pointsFrozen = confirmed && afterHold == before,
            resumed = resumed,
        )
    }

    private fun finalizePauseItem(state: RecordingState, gpxSegmentSizes: List<Int>?) {
        if (!pauseAttempted) {
            // Сохраняем уже выставленную причину пропуска (нет фикса, остановлено, запись уже шла).
            val current = _state.value.items.firstOrNull { it.id == FieldCheckLogic.ITEM_PAUSE }
            if (current != null &&
                current.status != FieldCheckStatus.PENDING && current.status != FieldCheckStatus.RUNNING
            ) {
                return
            }
            val summary = when {
                preExistingRecording -> "Запись уже шла — пауза не проверялась"
                state.active -> "Пауза не проверялась"
                else -> "Пропущено: тестовая запись не запускалась"
            }
            updateItem(FieldCheckLogic.ITEM_PAUSE, FieldCheckStatus.SKIP, summary)
            return
        }
        val stateSizes = state.segments.filter { it.isNotEmpty() }.map { it.size }.ifEmpty {
            if (state.points.isEmpty()) emptyList() else listOf(state.points.size)
        }
        val baseline = pauseCheck?.pointsAfterHold ?: 0
        val afterResume = (state.points.size - baseline).coerceAtLeast(0)
        val verdict = FieldCheckLogic.evaluatePauseAndSegments(
            pause = pauseCheck,
            pointsAfterResume = afterResume,
            stateSegmentSizes = stateSizes,
            gpxSegmentSizes = gpxSegmentSizes,
        )
        updateItem(FieldCheckLogic.ITEM_PAUSE, verdict.status, verdict.summary, verdict.details)
    }

    private suspend fun startTestRecording() {
        val ok = try {
            RecordingService.start(app)
            ownsTestRecording = true
            val becameActive = withTimeoutOrNull(4_000L) {
                var active = false
                var attempts = 0
                while (!active && attempts < 40) {
                    if (RecordingHub.state.value.active) {
                        active = true
                    } else {
                        delay(100L)
                        attempts++
                    }
                }
                active
            } ?: false
            if (becameActive) {
                updateItem(
                    FieldCheckLogic.ITEM_RECORDING,
                    FieldCheckStatus.RUNNING,
                    "Тестовая запись запущена — жду GPS-фикс",
                    listOf("Служба записи и уведомление активны; после теста запись остановится"),
                )
            } else {
                runCatching { RecordingService.stop(app) }
                ownsTestRecording = false
                val error = RecordingHub.state.value.error
                updateItem(
                    FieldCheckLogic.ITEM_RECORDING,
                    FieldCheckStatus.FAIL,
                    "Служба записи не запустилась",
                    listOfNotNull(error ?: "Запись не стала активной за 4 с"),
                )
            }
            becameActive
        } catch (t: Throwable) {
            Log.e(TAG, "Не удалось запустить тестовую запись", t)
            ownsTestRecording = false
            updateItem(
                FieldCheckLogic.ITEM_RECORDING,
                FieldCheckStatus.FAIL,
                "Не удалось запустить тестовую запись",
                listOf(t.message ?: t.javaClass.simpleName),
            )
            false
        }
        if (!ok) {
            // Запись не наша — при повторной попытке не пытаемся её останавливать в finally.
            ownsTestRecording = false
        }
    }

    private suspend fun finishTestRecording(outcome: GpsCheckOutcome) {
        _state.update { it.copy(phase = "Остановка тестовой записи…") }
        RecordingService.stop(app)
        val stopped = withTimeoutOrNull(RECORDING_STOP_TIMEOUT_MS) {
            var done = false
            var attempts = 0
            while (!done && attempts < RECORDING_STOP_TIMEOUT_MS.toInt() / 100) {
                val s = RecordingHub.state.value
                val finished = !s.active &&
                    (s.savedFileName != null || s.summary != null || s.error != null)
                if (finished) {
                    done = true
                } else {
                    delay(100L)
                    attempts++
                }
            }
            done
        } ?: false
        if (!stopped) {
            updateItem(
                FieldCheckLogic.ITEM_RECORDING,
                FieldCheckStatus.FAIL,
                "Служба записи не остановилась за ${RECORDING_STOP_TIMEOUT_MS / 1000} с",
                listOf("Проверьте уведомление «Запись трека» и остановите её вручную"),
            )
            updateItem(
                FieldCheckLogic.ITEM_PAUSE,
                FieldCheckStatus.SKIP,
                "Не проверено: служба записи не остановилась",
            )
            return
        }
        ownsTestRecording = false
        val s = RecordingHub.state.value
        val points = s.points.size
        val name = s.savedFileName
        if (name == null) {
            val status = when {
                points == 0 && outcome.quality == GpsFixQuality.GOOD -> FieldCheckStatus.FAIL
                points == 0 -> FieldCheckStatus.WARN
                else -> FieldCheckStatus.FAIL
            }
            val summary = s.error ?: s.summary ?: "Файл GPX не создан"
            val details = ArrayList<String>(2)
            details.add("Записано точек: $points")
            if (outcome.quality != GpsFixQuality.GOOD) {
                details.add("Без устойчивого GPS-фикса точки не записываются — это ожидаемо")
            }
            updateItem(FieldCheckLogic.ITEM_RECORDING, status, summary, details)
            finalizePauseItem(s, null)
            return
        }
        val expectedSegmentSizes = s.segments.filter { it.isNotEmpty() }.map { it.size }.ifEmpty {
            if (s.points.isEmpty()) emptyList() else listOf(s.points.size)
        }
        val file = File(RecordingStore.recordingsDir(app), name)
        val checkResult = withContext(Dispatchers.IO) {
            runCatching {
                if (!file.isFile || file.length() <= 0L) {
                    GpxCheck(false, 0, false, false)
                } else {
                    val text = file.readText()
                    val parsed = parseGpxSummary(text, name)
                    val segments = parseGpxSegments(text)
                    GpxCheck(
                        exists = true,
                        pointCount = parsed.pointCount,
                        hasGpxRoot = text.contains("<gpx"),
                        hasTrkpt = text.contains("<trkpt"),
                        segmentSizes = segments.map { it.size },
                    )
                }
            }
        }
        checkResult.onSuccess { check ->
            val fileSize = file.length()
            val baseValid = check.exists && check.hasGpxRoot && check.hasTrkpt &&
                check.pointCount == points && points > 0
            val segmentsValid = check.segmentSizes == expectedSegmentSizes
            if (baseValid && segmentsValid) {
                updateItem(
                    FieldCheckLogic.ITEM_RECORDING,
                    FieldCheckStatus.OK,
                    "GPX сохранён и проверен: $points точек, ${check.segmentSizes.size} сегм.",
                    listOf(
                        "Файл: $name (${fmtSize(fileSize)})",
                        "Точек в GPX: ${check.pointCount} — совпадает с записанными",
                        "Сегменты GPX: ${check.segmentSizes.joinToString("+")} — совпадают с записью",
                        "Тестовая запись осталась в «Треках» — её можно удалить",
                    ),
                )
            } else {
                val details = ArrayList<String>(3)
                details.add(
                    "Файл: $name · точек в GPX: ${check.pointCount} (записано $points)" +
                        if (!check.exists) " · файл не найден" else ""
                )
                if (baseValid && !segmentsValid) {
                    details.add(
                        "Сегменты в GPX: ${check.segmentSizes.joinToString("+").ifEmpty { "—" }} · " +
                            "в записи: ${expectedSegmentSizes.joinToString("+").ifEmpty { "—" }}"
                    )
                }
                updateItem(
                    FieldCheckLogic.ITEM_RECORDING,
                    FieldCheckStatus.FAIL,
                    if (baseValid) "GPX сохранён, но сегменты не совпадают" else "GPX сохранён, но проверка не прошла",
                    details,
                )
            }
            finalizePauseItem(s, if (check.exists) check.segmentSizes else null)
        }.onFailure { err ->
            updateItem(
                FieldCheckLogic.ITEM_RECORDING,
                FieldCheckStatus.FAIL,
                "Ошибка проверки GPX: ${err.message ?: err.javaClass.simpleName}",
                listOf("Ожидался файл: $name"),
            )
            finalizePauseItem(s, null)
        }
    }

    private suspend fun stopRecordingBestEffort() {
        val activeBefore = RecordingHub.state.value.active
        runCatching { RecordingService.stop(app) }
        if (activeBefore) {
            withTimeoutOrNull(8_000L) {
                while (RecordingHub.state.value.active) delay(100L)
                true
            }
        }
        ownsTestRecording = false
    }

    private fun finalizePreExistingRecording(outcome: GpsCheckOutcome) {
        val s = RecordingHub.state.value
        val points = s.points.size
        val status = when {
            !s.active -> FieldCheckStatus.WARN
            points > 0 -> FieldCheckStatus.OK
            outcome.quality == GpsFixQuality.GOOD -> FieldCheckStatus.FAIL
            else -> FieldCheckStatus.WARN
        }
        val summary = if (points > 0) {
            "Запись уже шла — точки поступают ($points)"
        } else {
            "Запись уже шла — новых точек пока нет"
        }
        val details = ArrayList<String>(2)
        details.add("Запись не останавливалась и не изменялась проверкой")
        details.add(
            "Точек в текущей записи: $points" +
                (s.accuracyM?.let { " · точность ${fmtAcc(it)} м" } ?: "")
        )
        updateItem(FieldCheckLogic.ITEM_RECORDING, status, summary, details)
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        val lm = locationManager ?: return
        if (!hasFineLocation()) return
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                val now = System.currentTimeMillis()
                val timeMs = if (location.time > 0L && abs(now - location.time) < 30L * 24 * 3600 * 1000L) {
                    location.time
                } else {
                    now
                }
                val sample = GpsSample(
                    lat = location.latitude,
                    lon = location.longitude,
                    accuracyM = if (location.hasAccuracy()) location.accuracy else 999f,
                    altitudeM = if (location.hasAltitude()) location.altitude else null,
                    speedMps = if (location.hasSpeed()) location.speed else null,
                    bearingDeg = if (location.hasBearing()) location.bearing else null,
                    timeUnixMs = timeMs,
                )
                handleLocationSample(sample)
            }

            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

            override fun onProviderEnabled(provider: String) {}

            override fun onProviderDisabled(provider: String) {}
        }
        gpsListener = listener
        runCatching {
            lm.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                1_000L,
                0f,
                listener,
                Looper.getMainLooper(),
            )
            locationListenerRegistered = true
        }.onFailure { err ->
            Log.w(TAG, "Не удалось запросить GPS-обновления", err)
            updateItem(
                FieldCheckLogic.ITEM_GPS,
                FieldCheckStatus.FAIL,
                "Не удалось запросить GPS: ${err.message ?: err.javaClass.simpleName}",
            )
        }
    }

    private fun stopLocationUpdates() {
        if (!locationListenerRegistered) return
        val lm = locationManager ?: return
        gpsListener?.let { runCatching { lm.removeUpdates(it) } }
        locationListenerRegistered = false
    }

    private fun handleLocationSample(sample: GpsSample) {
        gpsSamples++
        latestSample = sample
        if (sample.accuracyM.isFinite() && sample.accuracyM > 0f) {
            bestAccuracyM = minOf(bestAccuracyM ?: Float.MAX_VALUE, sample.accuracyM)
        }
        if (sample.accuracyM <= FieldCheckLogic.MAX_ACCURACY_M) {
            if (firstGoodFix == null) {
                firstGoodFix = sample
                firstGoodFixAtRealtime = SystemClock.elapsedRealtime()
            }
            latestGoodFix = sample
            compassTracker?.useLocation(GeoPoint(sample.lat, sample.lon))
        }
    }

    /** Если свой слушатель GPS не зарегистрировался, но служба записи получает фикс — берём данные из неё. */
    private fun pollRecordingHubFix() {
        if (locationListenerRegistered) return
        val s = RecordingHub.state.value
        val pos = s.current ?: return
        val acc = s.accuracyM ?: return
        if (acc > FieldCheckLogic.MAX_ACCURACY_M) return
        handleLocationSample(
            GpsSample(
                lat = pos.lat,
                lon = pos.lon,
                accuracyM = acc,
                altitudeM = s.altitudeM,
                speedMps = s.speedMps,
                bearingDeg = s.bearingDeg,
                timeUnixMs = System.currentTimeMillis(),
            )
        )
    }

    private fun updateGpsLiveSearching() {
        val elapsedMs = SystemClock.elapsedRealtime() - gpsWaitStartRealtime
        val remainSec = ((FieldCheckLogic.FIX_TIMEOUT_MS - elapsedMs) / 1000L).toInt().coerceAtLeast(0)
        val details = ArrayList<String>(2)
        val s = latestSample
        if (s != null) {
            details.add(
                "Точность: ${fmtAcc(s.accuracyM)} м" +
                    if (s.accuracyM > FieldCheckLogic.MAX_ACCURACY_M) " (слабый сигнал, нужно ≤ 50 м)" else ""
            )
        } else {
            details.add("Ищу спутники…")
        }
        details.add("Измерений GPS: $gpsSamples")
        updateItemIfRunning(
            FieldCheckLogic.ITEM_GPS,
            "Поиск GPS-фикса… осталось $remainSec с",
            details,
        )
    }

    private fun updateGpsLiveSettling(settleStartRealtime: Long) {
        val now = SystemClock.elapsedRealtime()
        val remainSec = ((FieldCheckLogic.SETTLE_MS - (now - settleStartRealtime)) / 1000L)
            .toInt().coerceAtLeast(0)
        val s = latestGoodFix ?: firstGoodFix
        val details = ArrayList<String>(3)
        if (s != null) {
            details.add(
                "Координаты: ${fmtCoord(s.lat)}, ${fmtCoord(s.lon)} · высота: " +
                    (s.altitudeM?.let { "${fmt(it, 0)} м" } ?: "—")
            )
        }
        details.add("Можно пройтись 20–30 м — проверю запись точек")
        details.add("Точек в тестовой записи: ${RecordingHub.state.value.points.size}")
        updateItemIfRunning(
            FieldCheckLogic.ITEM_GPS,
            "Фикс есть · точность ${s?.accuracyM?.let { fmtAcc(it) } ?: "—"} м · сбор данных: $remainSec с",
            details,
        )
    }

    // ---------- Навигация, сеть, астрономия ----------

    private suspend fun evaluateNavigation(outcome: GpsCheckOutcome) {
        val d = dataProvider()
        if (d == null) {
            updateItem(FieldCheckLogic.ITEM_NAVIGATION, FieldCheckStatus.SKIP, "Нет активного трека")
            return
        }
        val sample = outcome.sample
        if (sample == null) {
            updateItem(FieldCheckLogic.ITEM_NAVIGATION, FieldCheckStatus.SKIP, "Нет координат для расчёта")
            return
        }
        updateItem(FieldCheckLogic.ITEM_NAVIGATION, FieldCheckStatus.RUNNING, "Расчёт ведения по треку…")
        val res = withContext(Dispatchers.Default) {
            runCatching {
                val segments = d.trackSegments.ifEmpty {
                    listOf(d.trackCoordinates.map { GeoPoint(it.lat, it.lon) })
                }
                followTrackOverSegments(segments, sample.lat, sample.lon)
            }.mapCatching { it ?: error("не удалось спроецировать точку на трек") }
        }
        res.onSuccess { p ->
            val details = ArrayList<String>(5)
            details.add("Активный трек: ${d.trackName}")
            details.add(
                "Сегментов активного трека: ${d.trackSegments.size.coerceAtLeast(1)} · " +
                    "точек: ${d.trackCoordinates.size}"
            )
            details.add(
                "До трека: ${fmtDistance(p.distanceToTrackM)} · пройдено: ${fmtKm(p.alongTrackM)} · " +
                    "осталось: ${fmtKm(p.remainingM)}"
            )
            details.add(
                "Ближайшая точка трека: ${fmtCoord(p.nearestLat)}, ${fmtCoord(p.nearestLon)}"
            )
            if (p.distanceToTrackM > FieldCheckLogic.OFF_TRACK_WARN_M) {
                val bearing = initialBearingDegrees(sample.lat, sample.lon, p.nearestLat, p.nearestLon)
                details.add(
                    "Азимут на трек: ${fmt(bearing, 0)}° (${cardinalRu(bearing)}) — встаньте на трек " +
                        "или активируйте свой GPX, чтобы проверить предупреждение об уходе"
                )
                updateItem(
                    FieldCheckLogic.ITEM_NAVIGATION,
                    FieldCheckStatus.WARN,
                    "Расчёт работает, но до трека ${fmtDistance(p.distanceToTrackM)}",
                    details,
                )
            } else {
                updateItem(
                    FieldCheckLogic.ITEM_NAVIGATION,
                    FieldCheckStatus.OK,
                    "До трека ${fmtDistance(p.distanceToTrackM)} · осталось ${fmtKm(p.remainingM)}",
                    details,
                )
            }
        }.onFailure { err ->
            updateItem(
                FieldCheckLogic.ITEM_NAVIGATION,
                FieldCheckStatus.FAIL,
                "Ошибка расчёта навигации",
                listOf(err.message ?: err.javaClass.simpleName),
            )
        }
    }

    /**
     * Возврат по собственной записи: проекция текущей позиции на обращённые сегменты
     * записи. Проверяем инварианты: длина трека не меняется при развороте, «до старта»
     * в обратном режиме равно «пройдено» в прямом, а along + remaining = total.
     */
    private suspend fun evaluateRecordedReturn(outcome: GpsCheckOutcome) {
        val sample = outcome.sample
        if (sample == null) {
            updateItem(FieldCheckLogic.ITEM_RECORDED_RETURN, FieldCheckStatus.SKIP, "Пропущено: нет координат")
            return
        }
        val s = RecordingHub.state.value
        val rawSegments = s.segments.filter { it.isNotEmpty() }.ifEmpty {
            if (s.points.isEmpty()) emptyList() else listOf(s.points)
        }
        val pointCount = rawSegments.sumOf { it.size }
        if (pointCount < 2) {
            updateItem(
                FieldCheckLogic.ITEM_RECORDED_RETURN,
                FieldCheckStatus.SKIP,
                "В записи меньше 2 точек — возврат не проверить",
                listOf("Нужно пройтись 20–30 м во время тестовой записи"),
            )
            return
        }
        updateItem(FieldCheckLogic.ITEM_RECORDED_RETURN, FieldCheckStatus.RUNNING, "Расчёт возврата по записи…")
        val segments = rawSegments.map { seg -> seg.map { GeoPoint(it.lat, it.lon) } }
        val res = withContext(Dispatchers.Default) {
            runCatching {
                val forward = followTrackOverSegments(segments, sample.lat, sample.lon, reverse = false)
                val reverse = followTrackOverSegments(segments, sample.lat, sample.lon, reverse = true)
                Pair(forward, reverse)
            }
        }
        res.onSuccess { (forward, reverse) ->
            if (forward == null || reverse == null) {
                updateItem(
                    FieldCheckLogic.ITEM_RECORDED_RETURN,
                    FieldCheckStatus.FAIL,
                    "Не удалось спроецировать точку на запись",
                    listOf("Точек в записи: $pointCount · сегментов: ${segments.size}"),
                )
                return@onSuccess
            }
            val total = forward.totalLengthM
            val totalDiff = abs(forward.totalLengthM - reverse.totalLengthM)
            val startDiff = abs(reverse.remainingM - forward.alongTrackM)
            val alongDiff = abs(reverse.alongTrackM - (total - forward.alongTrackM))
            val remainder = abs(reverse.alongTrackM + reverse.remainingM - total)
            val finite = listOf(
                forward.distanceToTrackM, forward.alongTrackM, forward.remainingM, forward.totalLengthM,
                reverse.distanceToTrackM, reverse.alongTrackM, reverse.remainingM, reverse.totalLengthM,
                reverse.nearestLat, reverse.nearestLon,
            ).all { it.isFinite() }
            val details = ArrayList<String>(5)
            details.add(
                "Точек в записи: $pointCount · сегментов: ${segments.size} · длина: ${fmtDistance(total)}"
            )
            details.add(
                "Прямо: пройдено ${fmtKm(forward.alongTrackM)} · осталось ${fmtKm(forward.remainingM)} · " +
                    "до линии ${fmtDistance(forward.distanceToTrackM)}"
            )
            details.add(
                "Обратно: до старта ${fmtDistance(reverse.remainingM)} · назад пройдено " +
                    "${fmtKm(reverse.alongTrackM)} · до линии ${fmtDistance(reverse.distanceToTrackM)}"
            )
            details.add(
                String.format(
                    Locale.US,
                    "Инварианты: Δдлины %.2f м · Δ«до старта/пройдено» %.2f м · " +
                        "Δ«назад» %.2f м · along+remaining−total %.2f м",
                    totalDiff, startDiff, alongDiff, remainder,
                )
            )
            details.add("Ближайшая точка записи: ${fmtCoord(reverse.nearestLat)}, ${fmtCoord(reverse.nearestLon)}")
            val ok = finite && total > 0.0 && totalDiff < 1.0 && startDiff < 1.5 &&
                alongDiff < 1.5 && remainder < 1.0
            when {
                ok -> updateItem(
                    FieldCheckLogic.ITEM_RECORDED_RETURN,
                    FieldCheckStatus.OK,
                    "Возврат по записи: до старта ${fmtDistance(reverse.remainingM)} · " +
                        "до линии ${fmtDistance(reverse.distanceToTrackM)}",
                    details,
                )
                total <= 0.0 -> updateItem(
                    FieldCheckLogic.ITEM_RECORDED_RETURN,
                    FieldCheckStatus.WARN,
                    "Длина записи 0 м — возврат не проверить",
                    details,
                )
                else -> updateItem(
                    FieldCheckLogic.ITEM_RECORDED_RETURN,
                    FieldCheckStatus.FAIL,
                    "Ошибка расчёта возврата по записи",
                    details,
                )
            }
        }.onFailure { err ->
            updateItem(
                FieldCheckLogic.ITEM_RECORDED_RETURN,
                FieldCheckStatus.FAIL,
                "Ошибка расчёта возврата по записи",
                listOf(err.message ?: err.javaClass.simpleName),
            )
        }
    }

    private suspend fun checkNetwork() {
        updateItem(FieldCheckLogic.ITEM_NETWORK, FieldCheckStatus.RUNNING, "Проверка сети и подложки…")
        val online = isOnlineProvider()
        val onlineBasemap = onlineBasemapProvider()
        val cacheFile = File(app.filesDir, "mbgl-offline.db")
        val cacheBytes = if (cacheFile.isFile) cacheFile.length() else 0L
        val details = ArrayList<String>(4)
        details.add("Подложка: ${if (onlineBasemap) "CyclOSM (онлайн)" else "офлайн-пак"}")
        details.add("Кэш онлайн-карт: ${fmtSize(cacheBytes)}")
        if (!online) {
            details.add("Сеть недоступна — это нормально для похода")
            if (onlineBasemap) {
                details.add("Для CyclOSM доступны только сохранённые в кэше тайлы; офлайн-пак работает всегда")
            }
            updateItem(FieldCheckLogic.ITEM_NETWORK, FieldCheckStatus.OK, "Офлайн-режим", details)
            return
        }
        val probe = withContext(Dispatchers.IO) { probeCyclosmTile() }
        if (probe.ok) {
            details.add("Тайл CyclOSM получен за ${probe.elapsedMs} мс (HTTP ${probe.code})")
            updateItem(
                FieldCheckLogic.ITEM_NETWORK,
                FieldCheckStatus.OK,
                "Сеть есть, тайлы CyclOSM доступны",
                details,
            )
        } else {
            details.add("Запрос тайла CyclOSM: ${probe.error}")
            updateItem(
                FieldCheckLogic.ITEM_NETWORK,
                FieldCheckStatus.WARN,
                "Сеть есть, но тайлы CyclOSM недоступны",
                details,
            )
        }
    }

    private fun probeCyclosmTile(): NetProbe {
        val started = SystemClock.elapsedRealtime()
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
        return try {
            val request = Request.Builder()
                .url("https://a.tile-cyclosm.openstreetmap.fr/cyclosm/0/0/0.png")
                .header("User-Agent", "UltralightMaps/0.1 (Android; hiking prototype)")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                val ok = response.isSuccessful
                NetProbe(
                    ok = ok,
                    code = response.code,
                    elapsedMs = SystemClock.elapsedRealtime() - started,
                    error = if (ok) "" else "HTTP ${response.code}",
                )
            }
        } catch (t: Throwable) {
            NetProbe(
                ok = false,
                code = null,
                elapsedMs = SystemClock.elapsedRealtime() - started,
                error = t.message ?: t.javaClass.simpleName,
            )
        } finally {
            runCatching { client.dispatcher.executorService.shutdown() }
            runCatching { client.connectionPool.evictAll() }
        }
    }

    private suspend fun checkAstro(outcome: GpsCheckOutcome?) {
        updateItem(
            FieldCheckLogic.ITEM_ASTRO,
            FieldCheckStatus.RUNNING,
            "Проверка астрономии и фоторежима…",
        )
        val fix = outcome?.sample
        val saved = ThemeSchedule.lastLocation(prefs)
        val lat = fix?.lat ?: saved?.first
        val lon = fix?.lon ?: saved?.second
        if (lat == null || lon == null) {
            updateItem(
                FieldCheckLogic.ITEM_ASTRO,
                FieldCheckStatus.SKIP,
                "Нет координат для астрономических расчётов",
                listOf("Получите GPS-фикс или включите геолокацию и нажмите «Повторить»"),
            )
            return
        }
        val nowSec = System.currentTimeMillis() / 1000.0
        val res = withContext(Dispatchers.Default) {
            runCatching {
                val sky = skyStateAt(nowSec, lat, lon)
                val planets = planetsAt(nowSec, lat, lon)
                val finite = sky.sunAltitudeDeg.isFinite() && sky.sunAzimuthDeg.isFinite() &&
                    sky.moonAltitudeDeg.isFinite() && sky.moonIllumination.isFinite()
                Triple(sky, planets, finite)
            }
        }
        res.onSuccess { (sky, planets, finite) ->
            val ok = finite && planets.size == 7
            val source = if (fix != null) "по текущим координатам" else "по последней сохранённой точке"
            val details = ArrayList<String>(4)
            details.add("Точка $source: ${fmtCoord(lat)}, ${fmtCoord(lon)}")
            details.add(
                "Солнце: высота ${fmt(sky.sunAltitudeDeg, 1)}°, азимут ${fmt(sky.sunAzimuthDeg, 0)}°"
            )
            details.add(
                "Луна: высота ${fmt(sky.moonAltitudeDeg, 1)}° · освещённость ${fmt(sky.moonIllumination * 100.0, 0)}%"
            )
            details.add(
                "Планеты: ${planets.size} из 7 · линия Млечного Пути: ${sky.milkyWayBand.size} точек"
            )
            if (ok) {
                updateItem(
                    FieldCheckLogic.ITEM_ASTRO,
                    FieldCheckStatus.OK,
                    "Расчёты Солнца, Луны и планет работают",
                    details,
                )
            } else {
                updateItem(
                    FieldCheckLogic.ITEM_ASTRO,
                    FieldCheckStatus.FAIL,
                    "Астрономические расчёты вернули неполные данные",
                    details,
                )
            }
        }.onFailure { err ->
            updateItem(
                FieldCheckLogic.ITEM_ASTRO,
                FieldCheckStatus.FAIL,
                "Ошибка астрономических расчётов",
                listOf(err.message ?: err.javaClass.simpleName),
            )
        }
    }

    // ---------- Тикер, отчёт, служебное ----------

    private suspend fun tickerLoop() {
        while (true) {
            delay(500L)
            val elapsed = ((SystemClock.elapsedRealtime() - runStartedAtRealtime) / 1000L)
                .toInt().coerceAtLeast(0)
            _state.update { s -> if (s.running) s.copy(elapsedSec = elapsed) else s }

            if (hasCompassSensor && compassSamples > 0) {
                compassAzimuth?.let { az ->
                    updateItemIfRunning(
                        FieldCheckLogic.ITEM_COMPASS,
                        "Азимут ${fmt(az.toDouble(), 0)}° (${cardinalRu(az.toDouble())})",
                        listOf(
                            "Датчик: ${compassSensorLabel ?: "—"} · отсчётов: $compassSamples",
                        ),
                    )
                }
            }
            if (hasPressureSensor && pressureSamples > 0) {
                pressureHpa?.let { p ->
                    val base = pressureBaselineHpa ?: p
                    val delta = barometricDeltaMeters(base, p)
                    updateItemIfRunning(
                        FieldCheckLogic.ITEM_BAROMETER,
                        String.format(Locale.US, "%.1f гПа · %+.1f м", p, delta),
                        listOf("Отсчётов: $pressureSamples"),
                    )
                }
            }
            if (ownsTestRecording) {
                val s = RecordingHub.state.value
                if (s.active) {
                    val liveSummary = when {
                        s.paused -> "Тестовая запись: пауза · точек ${s.points.size}"
                        s.points.isNotEmpty() -> "Тестовая запись: точек ${s.points.size}" +
                            (s.accuracyM?.let { " · точность ${fmtAcc(it)} м" } ?: "")
                        s.gpsStatus != null -> "Тестовая запись: ${s.gpsStatus}"
                        else -> "Тестовая запись: ожидание GPS…"
                    }
                    updateItemIfRunning(FieldCheckLogic.ITEM_RECORDING, liveSummary)
                }
            }
        }
    }

    private suspend fun finalizeReport() {
        _state.update { it.copy(phase = "Формирование отчёта…") }
        val elapsed = ((SystemClock.elapsedRealtime() - runStartedAtRealtime) / 1000L)
            .toInt().coerceAtLeast(0)
        val rawItems = _state.value.items
        val cancelled = stopRequested
        val items = rawItems.map { item ->
            if (item.status == FieldCheckStatus.PENDING || item.status == FieldCheckStatus.RUNNING) {
                item.copy(
                    status = FieldCheckStatus.SKIP,
                    summary = if (cancelled) "Остановлено пользователем" else "Не проверено",
                )
            } else {
                item
            }
        }
        val summary = FieldCheckLogic.summarize(items)
        val nowMs = System.currentTimeMillis()
        val report = FieldCheckLogic.formatReport(
            items = items,
            deviceLines = deviceInfoLines(),
            elapsedSec = elapsed,
            generatedAtMs = nowMs,
            cancelled = cancelled,
        )
        val saved = withContext(Dispatchers.IO) { saveReportFile(report, nowMs) }
        _state.update {
            it.copy(
                running = false,
                finished = true,
                cancelled = cancelled,
                elapsedSec = elapsed,
                phase = if (cancelled) "Проверка остановлена" else "Проверка завершена",
                items = items,
                summary = summary,
                reportText = report,
                reportFileName = saved?.name,
                reportPath = saved?.absolutePath,
            )
        }
        Log.i(TAG, "Полевая проверка завершена: $summary")
    }

    private fun deviceInfoLines(): List<String> {
        val version = runCatching {
            val info = app.packageManager.getPackageInfo(app.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            "${info.versionName} ($code)"
        }.getOrDefault("—")
        return listOf(
            "Устройство: ${Build.MANUFACTURER} ${Build.MODEL}",
            "Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
            "Приложение: $version",
            "Сеть: ${if (isOnlineProvider()) "онлайн" else "офлайн"} · " +
                "подложка: ${if (onlineBasemapProvider()) "CyclOSM" else "офлайн-пак"}",
        )
    }

    private fun saveReportFile(report: String, nowMs: Long): File? = runCatching {
        val dir = File(app.filesDir, "field-check").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }.format(Date(nowMs))
        var file = File(dir, "field-check-$stamp.txt")
        var n = 2
        while (file.exists()) {
            file = File(dir, "field-check-$stamp-$n.txt")
            n++
        }
        file.writeText(report)
        file
    }.onFailure {
        Log.w(TAG, "Не удалось сохранить отчёт полевой проверки", it)
    }.getOrNull()

    private fun updateItem(
        id: String,
        status: FieldCheckStatus,
        summary: String,
        details: List<String> = emptyList(),
    ) {
        _state.update { s ->
            s.copy(
                items = s.items.map { item ->
                    if (item.id == id) {
                        item.copy(status = status, summary = summary, details = details)
                    } else {
                        item
                    }
                }
            )
        }
    }

    private fun updateItemIfRunning(
        id: String,
        summary: String,
        details: List<String>? = null,
    ) {
        _state.update { s ->
            s.copy(
                items = s.items.map { item ->
                    if (item.id == id && item.status == FieldCheckStatus.RUNNING) {
                        item.copy(summary = summary, details = details ?: item.details)
                    } else {
                        item
                    }
                }
            )
        }
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(app, permission) == PackageManager.PERMISSION_GRANTED

    private fun hasFineLocation(): Boolean =
        hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun isGpsProviderEnabled(): Boolean =
        runCatching { locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true }
            .getOrDefault(false)

    private fun fmt(value: Double, decimals: Int): String =
        String.format(Locale.US, "%.${decimals}f", value)

    private fun fmtAcc(value: Float): String = String.format(Locale.US, "%.0f", value)

    private fun fmtCoord(value: Double): String = String.format(Locale.US, "%.6f", value)
}
