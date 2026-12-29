package dev.ultralightmaps.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Состояние записи трека, общее для службы [RecordingService] и UI (один процесс).
 * Пока приложение/служба живы, экран и уведомление видят одни и те же данные.
 */
data class RecordingState(
    val active: Boolean = false,
    val paused: Boolean = false,
    val points: List<RecordedPoint> = emptyList(),
    /** Сегменты записи: новая пауза начинает новый сегмент, разрыв исключается из трека. */
    val segments: List<List<RecordedPoint>> = emptyList(),
    val current: GeoPoint? = null,
    val accuracyM: Float? = null,
    val altitudeM: Double? = null,
    val speedMps: Float? = null,
    val bearingDeg: Float? = null,
    val startedAtMs: Long = 0L,
    val gpsStatus: String? = null,
    val savedFileName: String? = null,
    val summary: String? = null,
    val error: String? = null,
)

object RecordingHub {
    private val _state = MutableStateFlow(RecordingState())
    val state: StateFlow<RecordingState> = _state

    @Synchronized
    fun update(transform: (RecordingState) -> RecordingState) {
        _state.value = transform(_state.value)
    }

    fun setError(message: String) {
        update { it.copy(error = message) }
    }
}

/**
 * Фоновая запись трека (foreground service с типом location).
 *
 * - GPS-провайдер через платформенный LocationManager (без Play Services);
 * - адаптивный фильтр [AdaptiveTrackFilter]: интервал/дистанция обновлений и приём точек
 *   зависят от движения, стоянки и точности;
 * - partial wake lock на время записи, чтобы экран мог быть выключен;
 * - постоянное уведомление с числом точек и кнопкой «Стоп»;
 * - остановка сохраняет GPX в filesDir/tracks/recordings/ (см. [RecordingStore]).
 */
class RecordingService : Service(), LocationListener {
    companion object {
        private const val TAG = "UltralightRec"
        private const val CHANNEL_ID = "recording"
        private const val NOTIF_ID = 1001
        private const val ACTION_START = "dev.ultralightmaps.app.action.START_RECORDING"
        private const val ACTION_STOP = "dev.ultralightmaps.app.action.STOP_RECORDING"
        private const val ACTION_PAUSE = "dev.ultralightmaps.app.action.PAUSE_RECORDING"
        private const val ACTION_RESUME = "dev.ultralightmaps.app.action.RESUME_RECORDING"

        fun start(context: Context) {
            val intent = Intent(context, RecordingService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            sendAction(context, ACTION_STOP, "остановки записи")
        }

        fun pause(context: Context) {
            sendAction(context, ACTION_PAUSE, "паузы записи")
        }

        fun resume(context: Context) {
            sendAction(context, ACTION_RESUME, "возобновления записи")
        }

        private fun sendAction(context: Context, action: String, label: String) {
            val intent = Intent(context, RecordingService::class.java).setAction(action)
            try {
                context.startService(intent)
            } catch (t: Throwable) {
                Log.w(TAG, "Не удалось отправить команду $label: $t")
            }
        }
    }

    private lateinit var locationManager: LocationManager
    private lateinit var notificationManager: NotificationManager
    private var wakeLock: PowerManager.WakeLock? = null
    private val filter = AdaptiveTrackFilter()
    private val points = ArrayList<RecordedPoint>()
    private val segments = ArrayList<MutableList<RecordedPoint>>()
    private var active = false
    private var paused = false
    private var startedAtMs = 0L
    private var requestIntervalMs = 1000L
    private var requestDistanceM = 0f
    private var lastNotificationAt = 0L
    private var lastNotifiedPoints = -1
    private var providerReceiverRegistered = false

    private val providerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!active || paused) return
            if (isGpsEnabled()) {
                RecordingHub.update {
                    it.copy(gpsStatus = if (points.isEmpty()) "Поиск GPS-фикса…" else null)
                }
                requestLocationUpdates(restart = true)
            } else {
                RecordingHub.update { it.copy(gpsStatus = "GPS выключен — включите геолокацию") }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
        try {
            ContextCompat.registerReceiver(
                this,
                providerReceiver,
                IntentFilter(LocationManager.PROVIDERS_CHANGED_ACTION),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            providerReceiverRegistered = true
        } catch (t: Throwable) {
            Log.w(TAG, "Не удалось зарегистрировать приёмник провайдеров: $t")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startRecording()
            ACTION_STOP -> stopAndSave()
            ACTION_PAUSE -> pauseRecording()
            ACTION_RESUME -> resumeRecording()
            else -> if (!active) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun isGpsEnabled(): Boolean =
        runCatching { locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Запись трека",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Фоновая запись GPS-трека"
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val state = RecordingHub.state.value
        val text = when {
            paused -> "Пауза · точек: ${points.size} (участок не пишется)"
            state.gpsStatus != null -> state.gpsStatus
            points.isNotEmpty() -> {
                val acc = state.accuracyM?.let { " · ${it.roundToInt()} м" } ?: ""
                "Точек: ${points.size}$acc"
            }
            else -> "Ожидание GPS-фикса…"
        }
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val pauseResumeIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, RecordingService::class.java).setAction(if (paused) ACTION_RESUME else ACTION_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle(if (paused) "Запись трека (пауза)" else "Запись трека")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, if (paused) "Продолжить" else "Пауза", pauseResumeIntent)
            .addAction(0, "Стоп", stopIntent)
            .build()
    }

    private fun notifyIfNeeded(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotificationAt < 10_000L && points.size - lastNotifiedPoints < 10) return
        lastNotificationAt = now
        lastNotifiedPoints = points.size
        runCatching { notificationManager.notify(NOTIF_ID, buildNotification()) }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "UltralightMaps:recording").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
    }

    @SuppressLint("MissingPermission")
    private fun startRecording() {
        if (active) return
        val fine = ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!fine) {
            RecordingHub.update {
                it.copy(active = false, error = "Нет разрешения на точную геолокацию")
            }
            stopSelf()
            return
        }
        filter.reset()
        points.clear()
        segments.clear()
        active = true
        paused = false
        startedAtMs = System.currentTimeMillis()
        requestIntervalMs = 1000L
        requestDistanceM = 0f
        lastNotificationAt = 0L
        lastNotifiedPoints = -1
        RecordingHub.update {
            RecordingState(
                active = true,
                paused = false,
                startedAtMs = startedAtMs,
                gpsStatus = if (isGpsEnabled()) "Поиск GPS-фикса…" else "GPS выключен — включите геолокацию",
            )
        }
        try {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                buildNotification(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                } else {
                    0
                },
            )
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground не удался", t)
            active = false
            RecordingHub.update {
                it.copy(active = false, error = "Не удалось запустить фоновую запись: ${t.message}")
            }
            stopSelf()
            return
        }
        acquireWakeLock()
        if (isGpsEnabled()) requestLocationUpdates(restart = true)
        Log.i(TAG, "Запись начата (startedAt=$startedAtMs)")
    }

    @SuppressLint("MissingPermission")
    private fun requestLocationUpdates(restart: Boolean) {
        if (!active || paused || !isGpsEnabled()) return
        if (restart) runCatching { locationManager.removeUpdates(this) }
        try {
            locationManager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                requestIntervalMs,
                requestDistanceM,
                this,
                Looper.getMainLooper(),
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Не удалось запросить обновления GPS", t)
            RecordingHub.update {
                it.copy(gpsStatus = "Ошибка GPS: ${t.message ?: t.javaClass.simpleName}")
            }
            runCatching { locationManager.removeUpdates(this) }
        }
    }

    override fun onLocationChanged(location: Location) {
        if (!active || paused) return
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
        val decision = filter.onSample(sample)
        val goodAccuracy = sample.accuracyM <= 50f
        if (goodAccuracy) {
            RecordingHub.update {
                it.copy(
                    current = GeoPoint(sample.lat, sample.lon),
                    accuracyM = sample.accuracyM,
                    altitudeM = sample.altitudeM,
                    speedMps = sample.speedMps,
                    bearingDeg = sample.bearingDeg,
                )
            }
        } else {
            RecordingHub.update { it.copy(accuracyM = sample.accuracyM) }
        }
        if (decision.accepted) {
            val point = RecordedPoint(
                lat = sample.lat,
                lon = sample.lon,
                eleM = sample.altitudeM,
                timeUnixMs = sample.timeUnixMs,
            )
            points.add(point)
            if (segments.isEmpty()) segments.add(ArrayList())
            segments.last().add(point)
            val segmentSnapshot = segments.map { it.toList() }
            RecordingHub.update {
                it.copy(
                    points = points.toList(),
                    segments = segmentSnapshot,
                    current = GeoPoint(sample.lat, sample.lon),
                    accuracyM = sample.accuracyM,
                    altitudeM = sample.altitudeM,
                    speedMps = sample.speedMps,
                    bearingDeg = sample.bearingDeg,
                    gpsStatus = null,
                )
            }
            Log.d(
                TAG,
                String.format(
                    Locale.US,
                    "Точка #%d: %.6f, %.6f, acc=%.0f м, moving=%s",
                    points.size, sample.lat, sample.lon, sample.accuracyM, decision.moving,
                ),
            )
            notifyIfNeeded(force = points.size == 1)
        } else if (points.isEmpty() && decision.rejectReason == "accuracy") {
            RecordingHub.update {
                it.copy(gpsStatus = "Слабый сигнал GPS (точность ${sample.accuracyM.roundToInt()} м) — ждём фикса")
            }
        }
        if (decision.intervalMs != requestIntervalMs || decision.minDistanceM != requestDistanceM) {
            requestIntervalMs = decision.intervalMs
            requestDistanceM = decision.minDistanceM
            requestLocationUpdates(restart = true)
            Log.d(TAG, "Параметры GPS: интервал ${requestIntervalMs} мс, дистанция ${requestDistanceM} м, moving=${decision.moving}")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

    override fun onProviderEnabled(provider: String) {
        if (provider == LocationManager.GPS_PROVIDER && active && !paused) {
            RecordingHub.update { it.copy(gpsStatus = if (points.isEmpty()) "Поиск GPS-фикса…" else null) }
            requestLocationUpdates(restart = true)
        }
    }

    override fun onProviderDisabled(provider: String) {
        if (provider == LocationManager.GPS_PROVIDER && active) {
            RecordingHub.update { it.copy(gpsStatus = "GPS выключен — включите геолокацию") }
        }
    }

    /** Пауза: GPS-обновления снимаются, точки не пишутся; участок не попадёт в трек. */
    private fun pauseRecording() {
        if (!active || paused) return
        paused = true
        runCatching { locationManager.removeUpdates(this) }
        releaseWakeLock()
        RecordingHub.update {
            it.copy(
                paused = true,
                gpsStatus = null,
                segments = segments.map { seg -> seg.toList() },
            )
        }
        notifyIfNeeded(force = true)
        Log.i(TAG, "Запись поставлена на паузу: точек ${points.size}, сегментов ${segments.size}")
    }

    /** Продолжение после паузы: следующие точки начинают новый сегмент `<trkseg>`. */
    @SuppressLint("MissingPermission")
    private fun resumeRecording() {
        if (!active || !paused) return
        paused = false
        filter.reset()
        // Новый сегмент начнётся с первой принятой после паузы точки.
        if (segments.isNotEmpty() && segments.last().isNotEmpty()) {
            segments.add(ArrayList())
        }
        RecordingHub.update {
            it.copy(
                paused = false,
                gpsStatus = if (isGpsEnabled()) "Поиск GPS-фикса…" else "GPS выключен — включите геолокацию",
                segments = segments.filter { seg -> seg.isNotEmpty() }.map { seg -> seg.toList() },
            )
        }
        requestIntervalMs = 1000L
        requestDistanceM = 0f
        acquireWakeLock()
        if (isGpsEnabled()) requestLocationUpdates(restart = true)
        notifyIfNeeded(force = true)
        Log.i(TAG, "Запись продолжена: точек ${points.size}, сегментов ${segments.size}")
    }

    private fun stopAndSave() {
        if (!active) {
            stopSelf()
            return
        }
        active = false
        paused = false
        runCatching { locationManager.removeUpdates(this) }
        val pts = points.toList()
        val segs = segments.filter { it.isNotEmpty() }.map { it.toList() }.ifEmpty {
            if (pts.isEmpty()) emptyList() else listOf(pts)
        }
        val started = startedAtMs
        var savedName: String? = null
        var summary: String? = null
        var error: String? = null
        if (pts.isEmpty()) {
            summary = "Точек не записано"
        } else {
            try {
                val name = recordingDisplayName(if (started > 0) started else pts.first().timeUnixMs)
                val file = RecordingStore.saveGpxSegments(this, name, segs)
                savedName = file.name
                summary = "Трек сохранён: ${file.name} (${pts.size} точек)"
            } catch (t: Throwable) {
                Log.e(TAG, "Не удалось сохранить GPX", t)
                error = "Не удалось сохранить GPX: ${t.message ?: t.javaClass.simpleName}"
            }
        }
        Log.i(TAG, "Запись остановлена: точек ${pts.size}, сегментов ${segs.size}, $summary ${error ?: ""}")
        RecordingHub.update {
            it.copy(
                active = false,
                paused = false,
                points = pts,
                segments = segs,
                gpsStatus = null,
                savedFileName = savedName,
                summary = summary,
                error = error,
            )
        }
        releaseWakeLock()
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Если пользователь смахнул задачу из недавних — сохраняем запись, чтобы не потерять трек.
        if (active) {
            Log.i(TAG, "onTaskRemoved: сохраняю запись и останавливаюсь")
            stopAndSave()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        if (active) {
            Log.w(TAG, "Служба уничтожена во время записи — сохраняю точки")
            stopAndSave()
        }
        if (providerReceiverRegistered) {
            runCatching { unregisterReceiver(providerReceiver) }
            providerReceiverRegistered = false
        }
        releaseWakeLock()
        super.onDestroy()
    }
}

/** Файл записи для списка/экспорта. */
data class RecordingFile(
    val file: File,
    val name: String,
    val pointCount: Int,
    val startedAtMs: Long?,
    val sizeBytes: Long,
)

/** Сохранение и чтение записей GPX в filesDir/tracks/recordings/record-*.gpx. */
object RecordingStore {
    private const val TAG = "UltralightRec"

    fun recordingsDir(context: Context): File = File(context.filesDir, "tracks/recordings")

    fun saveGpx(context: Context, name: String, points: List<RecordedPoint>): File =
        saveGpxSegments(context, name, listOf(points))

    fun saveGpxSegments(context: Context, name: String, segments: List<List<RecordedPoint>>): File {
        val allPoints = segments.flatten()
        require(allPoints.isNotEmpty()) { "нет записанных точек" }
        val dir = recordingsDir(context).apply { mkdirs() }
        val fmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val base = "record-" + fmt.format(java.util.Date(allPoints.first().timeUnixMs))
        var file = File(dir, "$base.gpx")
        var n = 2
        while (file.exists()) {
            file = File(dir, "$base-$n.gpx")
            n++
        }
        file.writeText(formatGpxSegments(name, segments))
        Log.i(TAG, "Записан GPX: ${file.absolutePath} (${allPoints.size} точек, ${segments.count { it.isNotEmpty() }} сегм.)")
        return file
    }

    fun listRecordings(context: Context): List<RecordingFile> {
        val files = recordingsDir(context).listFiles { f ->
            f.isFile && f.name.endsWith(".gpx", ignoreCase = true)
        } ?: return emptyList()
        return files.map { parseRecording(it) }
            .sortedByDescending { it.startedAtMs ?: it.file.lastModified() }
    }

    fun delete(file: File): Boolean = file.delete()

    private fun parseRecording(file: File): RecordingFile {
        val text = runCatching { file.readText() }.getOrDefault("")
        val summary = parseGpxSummary(text, file.nameWithoutExtension)
        val started = summary.startedAtMs ?: parseFileStamp(file.name)
        return RecordingFile(file, summary.name, summary.pointCount, started, file.length())
    }

    private fun parseFileStamp(name: String): Long? {
        val m = Regex("record-(\\d{8})-(\\d{6})").find(name) ?: return null
        return runCatching {
            SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.parse(m.groupValues[1] + "-" + m.groupValues[2])?.time
        }.getOrNull()
    }
}
