package dev.ultralightmaps.app

import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ultralightmaps.app.ui.MapScreen
import dev.ultralightmaps.app.ui.UltralightTheme
import kotlinx.coroutines.delay
import okhttp3.OkHttpClient
import org.maplibre.android.MapLibre
import org.maplibre.android.module.http.HttpRequestImpl
import org.maplibre.android.offline.OfflineManager

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // MapLibre требует инициализации до создания MapView.
        MapLibre.getInstance(this)
        // Свой User-Agent для тайлов онлайн-подложки (требование политик OSM/CyclOSM)
        // и увеличенный ambient-кэш (просмотренные тайлы переживают перезапуск и офлайн).
        runCatching {
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    chain.proceed(
                        chain.request().newBuilder()
                            .header("User-Agent", "UltralightMaps/0.1 (Android; hiking prototype)")
                            .build()
                    )
                }
                .build()
            HttpRequestImpl.setOkHttpClient(client)
        }.onFailure { Log.w("UltralightMap", "Не удалось настроить HTTP-клиент MapLibre: $it") }
        runCatching {
            OfflineManager.getInstance(this).setMaximumAmbientCacheSize(
                256L * 1024 * 1024,
                object : OfflineManager.FileSourceCallback {
                    override fun onSuccess() {
                        Log.i("UltralightMap", "Ambient-кэш MapLibre: лимит 256 МБ")
                    }

                    override fun onError(message: String) {
                        Log.w("UltralightMap", "Ambient-кэш MapLibre: $message")
                    }
                },
            )
        }.onFailure { Log.w("UltralightMap", "Не удалось настроить ambient-кэш: $it") }
        setContent {
            val prefs = remember { getSharedPreferences("ultralight_prefs", Context.MODE_PRIVATE) }
            var themeMode by remember { mutableStateOf(ThemeSchedule.loadMode(prefs)) }
            var autoNight by remember { mutableStateOf(ThemeSchedule.isNightNow(prefs)) }
            var autoRefresh by remember { mutableStateOf(0) }
            val lifecycleOwner = LocalLifecycleOwner.current
            LaunchedEffect(themeMode, autoRefresh, lifecycleOwner) {
                if (themeMode != ThemeMode.AUTO) return@LaunchedEffect
                lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    while (true) {
                        val nowMs = System.currentTimeMillis()
                        val state = ThemeSchedule.autoState(prefs, nowMs / 1000.0)
                        autoNight = state.isNight
                        val next = state.nextTransitionUnixSeconds ?: break
                        val waitMs = ((next - nowMs / 1000.0) * 1000.0).toLong() + 1_000L
                        delay(waitMs.coerceAtLeast(1_000L))
                    }
                }
            }
            val night = when (themeMode) {
                ThemeMode.DAY -> false
                ThemeMode.NIGHT -> true
                ThemeMode.AUTO -> autoNight
            }
            UltralightTheme(night = night) {
                MapScreen(
                    nightMode = night,
                    themeMode = themeMode,
                    onThemeModeChange = { mode ->
                        themeMode = mode
                        ThemeSchedule.saveMode(prefs, mode)
                        if (mode == ThemeMode.AUTO) {
                            autoNight = ThemeSchedule.isNightNow(prefs)
                        }
                    },
                    onLocationPlaceSaved = { autoRefresh++ },
                )
            }
        }
    }
}
