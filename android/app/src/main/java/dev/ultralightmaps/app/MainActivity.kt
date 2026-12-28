package dev.ultralightmaps.app

import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ultralightmaps.app.ui.MapScreen
import dev.ultralightmaps.app.ui.UltralightTheme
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
            var night by remember { mutableStateOf(prefs.getBoolean("night_mode", false)) }
            UltralightTheme(night = night) {
                MapScreen(
                    nightMode = night,
                    onNightModeChange = { value ->
                        night = value
                        prefs.edit().putBoolean("night_mode", value).apply()
                    },
                )
            }
        }
    }
}
