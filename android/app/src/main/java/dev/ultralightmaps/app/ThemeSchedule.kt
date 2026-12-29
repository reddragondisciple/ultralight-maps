package dev.ultralightmaps.app

import android.content.SharedPreferences
import uniffi.ultralight_ffi.skyEventsBetween
import uniffi.ultralight_ffi.skyStateAt

/** Режим оформления: день, ночь или автоматически по Солнцу. */
enum class ThemeMode(val prefValue: String, val label: String) {
    DAY("day", "День"),
    NIGHT("night", "Ночь"),
    AUTO("auto", "Авто");

    companion object {
        fun fromPref(value: String?): ThemeMode? = entries.firstOrNull { it.prefValue == value }
    }
}

/** Текущее состояние авто-режима и момент следующей смены дня/ночи (UTC, секунды). */
data class AutoThemeState(
    val isNight: Boolean,
    val nextTransitionUnixSeconds: Double?,
)

/**
 * Расписание авто-режима: ночь включается после захода и выключается после восхода Солнца
 * в месте последнего включения геолокации ([saveLastLocation]).
 */
object ThemeSchedule {
    private const val PREF_THEME_MODE = "theme_mode"
    private const val PREF_LEGACY_NIGHT = "night_mode"
    private const val PREF_LAST_LOCATION_LAT = "last_location_lat"
    private const val PREF_LAST_LOCATION_LON = "last_location_lon"
    // Восход/закат в astro-core считаются по пересечению центром Солнца высоты -0.8333°
    // (верхний край диска у горизонта с учётом рефракции).
    private const val SUNSET_ALTITUDE_DEG = -0.8333

    fun loadMode(prefs: SharedPreferences): ThemeMode {
        ThemeMode.fromPref(prefs.getString(PREF_THEME_MODE, null))?.let { return it }
        return if (prefs.getBoolean(PREF_LEGACY_NIGHT, false)) ThemeMode.NIGHT else ThemeMode.DAY
    }

    fun saveMode(prefs: SharedPreferences, mode: ThemeMode) {
        prefs.edit()
            .putString(PREF_THEME_MODE, mode.prefValue)
            .putBoolean(PREF_LEGACY_NIGHT, mode == ThemeMode.NIGHT)
            .apply()
    }

    /** Запоминает место последнего включения локации для авто-режима. */
    fun saveLastLocation(prefs: SharedPreferences, lat: Double, lon: Double) {
        prefs.edit()
            .putString(PREF_LAST_LOCATION_LAT, lat.toString())
            .putString(PREF_LAST_LOCATION_LON, lon.toString())
            .apply()
    }

    fun lastLocation(prefs: SharedPreferences): Pair<Double, Double>? {
        val lat = prefs.getString(PREF_LAST_LOCATION_LAT, null)?.toDoubleOrNull() ?: return null
        val lon = prefs.getString(PREF_LAST_LOCATION_LON, null)?.toDoubleOrNull() ?: return null
        return lat to lon
    }

    /** Ночь ли сейчас в месте последней локации; без сохранённого места — день. */
    fun isNightNow(
        prefs: SharedPreferences,
        nowUnixSeconds: Double = System.currentTimeMillis() / 1000.0,
    ): Boolean {
        val (lat, lon) = lastLocation(prefs) ?: return false
        return runCatching {
            skyStateAt(nowUnixSeconds, lat, lon).sunAltitudeDeg < SUNSET_ALTITUDE_DEG
        }.getOrDefault(false)
    }

    /**
     * Расписание авто-режима: ночь ли сейчас и когда ближайшие восход или закат
     * в месте последнего включения локации. Без сохранённого места — всегда день.
     */
    fun autoState(
        prefs: SharedPreferences,
        nowUnixSeconds: Double = System.currentTimeMillis() / 1000.0,
    ): AutoThemeState {
        val (lat, lon) = lastLocation(prefs) ?: return AutoThemeState(isNight = false, nextTransitionUnixSeconds = null)
        val isNight = runCatching {
            skyStateAt(nowUnixSeconds, lat, lon).sunAltitudeDeg < SUNSET_ALTITUDE_DEG
        }.getOrDefault(false)
        val next = runCatching {
            val events = skyEventsBetween(lat, lon, nowUnixSeconds, nowUnixSeconds + 2 * 86_400.0)
            listOfNotNull(events.sunrise, events.sunset)
                .filter { it > nowUnixSeconds + 1.0 }
                .minOrNull()
        }.getOrNull()
        return AutoThemeState(isNight = isNight, nextTransitionUnixSeconds = next)
    }
}
