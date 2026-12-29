package dev.ultralightmaps.app.ui

import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.ultralightmaps.app.GeoPoint
import dev.ultralightmaps.app.barometricDeltaMeters
import dev.ultralightmaps.app.normalizeAngleDelta
import kotlin.math.abs

/**
 * Компас на датчиках: rotation vector (или акселерометр + магнитометр как запасной
 * вариант). Магнитный азимут переводится в истинный добавлением магнитного склонения
 * (GeomagneticField для текущей позиции). Обновления сглаживаются и выдаются в UI
 * не чаще ~10 Гц и при изменении от 2°, чтобы не дёргать карту и рекомпозицию.
 */
internal class CompassTracker(private val onAzimuth: (Float) -> Unit) : SensorEventListener {
    private val rotationMatrix = FloatArray(9)
    private val orientation = FloatArray(3)
    private val gravity = FloatArray(3)
    private val geomagnetic = FloatArray(3)
    private var hasGravity = false
    private var hasGeomagnetic = false
    private var declinationDeg = 0f
    private var declLat = Double.NaN
    private var declLon = Double.NaN
    private var declTimeMs = 0L
    private var smoothed: Float? = null
    private var lastEmitMs = 0L
    private var lastEmitted = Float.NaN

    fun useLocation(location: GeoPoint?) {
        if (location == null) return
        val now = System.currentTimeMillis()
        val moved = declLat.isNaN() || abs(location.lat - declLat) > 0.01 || abs(location.lon - declLon) > 0.01
        if (moved || now - declTimeMs > 10 * 60 * 1000L) {
            declLat = location.lat
            declLon = location.lon
            declTimeMs = now
            runCatching {
                val field = GeomagneticField(location.lat.toFloat(), location.lon.toFloat(), 0f, now)
                declinationDeg = field.declination
            }
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                emitFromMatrix()
            }
            Sensor.TYPE_ACCELEROMETER -> {
                System.arraycopy(event.values, 0, gravity, 0, 3)
                hasGravity = true
                emitFromAccelMag()
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                System.arraycopy(event.values, 0, geomagnetic, 0, 3)
                hasGeomagnetic = true
                emitFromAccelMag()
            }
        }
    }

    private fun emitFromAccelMag() {
        if (!hasGravity || !hasGeomagnetic) return
        if (SensorManager.getRotationMatrix(rotationMatrix, null, gravity, geomagnetic)) {
            emitFromMatrix()
        }
    }

    private fun emitFromMatrix() {
        SensorManager.getOrientation(rotationMatrix, orientation)
        val magneticAzimuth = Math.toDegrees(orientation[0].toDouble()).toFloat()
        val trueAzimuth = (((magneticAzimuth + declinationDeg) % 360f) + 360f) % 360f
        val prev = smoothed
        val s = if (prev == null) {
            trueAzimuth
        } else {
            val delta = normalizeAngleDelta((trueAzimuth - prev).toDouble()).toFloat()
            (((prev + delta * 0.25f) % 360f) + 360f) % 360f
        }
        smoothed = s
        val now = SystemClock.elapsedRealtime()
        val changed = lastEmitted.isNaN() || abs(normalizeAngleDelta((s - lastEmitted).toDouble())) >= 2.0
        if (now - lastEmitMs >= 100L && changed) {
            lastEmitMs = now
            lastEmitted = s
            onAzimuth(s)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}

@Composable
fun rememberCompassAzimuth(location: GeoPoint?): Float? {
    val context = LocalContext.current
    var azimuth by remember { mutableStateOf<Float?>(null) }
    val tracker = remember { CompassTracker { azimuth = it } }
    LaunchedEffect(location?.lat, location?.lon) { tracker.useLocation(location) }
    DisposableEffect(Unit) {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val rotation = sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val magnet = sm?.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
        if (sm != null) {
            if (rotation != null) {
                sm.registerListener(tracker, rotation, SensorManager.SENSOR_DELAY_UI)
            } else if (accel != null && magnet != null) {
                sm.registerListener(tracker, accel, SensorManager.SENSOR_DELAY_UI)
                sm.registerListener(tracker, magnet, SensorManager.SENSOR_DELAY_UI)
            }
        }
        onDispose { sm?.unregisterListener(tracker) }
    }
    return azimuth
}

/** Показание барометра: абсолютное давление и относительное изменение высоты от опоры. */
data class BaroReading(val pressureHpa: Float, val deltaM: Double)

/**
 * Барометр (TYPE_PRESSURE). Опорное давление сбрасывается при смене [resetKey]
 * (например, при старте новой записи). Если датчика нет — возвращает null.
 */
@Composable
fun rememberBarometer(resetKey: Long): BaroReading? {
    val context = LocalContext.current
    var reading by remember { mutableStateOf<BaroReading?>(null) }
    val latestKey by rememberUpdatedState(resetKey)
    DisposableEffect(Unit) {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val pressureSensor = sm?.getDefaultSensor(Sensor.TYPE_PRESSURE)
        var baselineHpa: Float? = null
        var lastKey = latestKey
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val p = event.values[0]
                if (!p.isFinite() || p <= 0f) return
                if (lastKey != latestKey) {
                    lastKey = latestKey
                    baselineHpa = null
                }
                val base = baselineHpa
                if (base == null) {
                    baselineHpa = p
                    reading = BaroReading(p, 0.0)
                    return
                }
                val delta = barometricDeltaMeters(base, p)
                val prev = reading
                if (prev == null || abs(prev.pressureHpa - p) >= 0.05f || abs(prev.deltaM - delta) >= 0.15) {
                    reading = BaroReading(p, delta)
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        if (sm != null && pressureSensor != null) {
            sm.registerListener(listener, pressureSensor, SensorManager.SENSOR_DELAY_UI)
        }
        onDispose { sm?.unregisterListener(listener) }
    }
    return reading
}

/**
 * Наличие сети (для индикатора и онлайн-подложки): true, если у активной сети есть
 * capability INTERNET. Слушает изменения через registerDefaultNetworkCallback.
 */
@Composable
fun rememberIsOnline(): Boolean {
    val context = LocalContext.current
    fun currentOnline(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
    var online by remember { mutableStateOf(currentOnline()) }
    DisposableEffect(Unit) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val main = Handler(Looper.getMainLooper())
        val callback = object : ConnectivityManager.NetworkCallback() {
            private fun publish() {
                val value = currentOnline()
                Log.d("UltralightNet", "network callback: online=$value")
                main.post { online = value }
            }

            override fun onAvailable(network: Network) = publish()
            override fun onLost(network: Network) = publish()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = publish()
            override fun onUnavailable() = publish()
        }
        val registered = runCatching { cm?.registerDefaultNetworkCallback(callback) }.isSuccess
        onDispose {
            if (registered) runCatching { cm?.unregisterNetworkCallback(callback) }
        }
    }
    return online
}
