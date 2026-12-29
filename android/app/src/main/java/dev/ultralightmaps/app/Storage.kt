package dev.ultralightmaps.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.maplibre.android.offline.OfflineManager
import java.io.File

/** Снимок пользовательских данных и кэшей приложения для окна «Память и кэш». */
data class StorageSnapshot(
    val packs: List<DownloadedPackInfo>,
    val tracks: List<TrackItem>,
    val packsBytes: Long,
    val ambientCacheBytes: Long,
    val demBytes: Long,
    val tracksBytes: Long,
    val lightPollutionBytes: Long,
    val lightPollutionCount: Int,
    val weatherCacheBytes: Long,
    val totalBytes: Long,
)

/** Подсчёт и очистка скачанных карт, кэшей и прочих сохранённых данных. */
object StorageManager {
    private const val AMBIENT_DB_NAME = "mbgl-offline.db"
    private const val LIGHTPOLLUTION_DIR = "lightpollution"
    private const val WEATHER_CACHE_NAME = "weather_cache.json"

    private fun dirSizeBytes(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    private fun ambientCacheFiles(context: Context): List<File> {
        val filesDir = context.applicationContext.filesDir
        return filesDir.listFiles()?.filter {
            it.isFile && it.name.startsWith(AMBIENT_DB_NAME)
        }.orEmpty()
    }

    private fun externalLightPollutionDir(context: Context): File =
        File(context.applicationContext.filesDir, LIGHTPOLLUTION_DIR)

    private fun externalLightPollutionPacks(context: Context): List<File> =
        externalLightPollutionDir(context).listFiles()?.filter {
            it.isDirectory && !it.name.startsWith(".") && File(it, "lp_meta.json").isFile
        }.orEmpty()

    private fun weatherCacheFile(context: Context): File =
        File(context.applicationContext.filesDir, WEATHER_CACHE_NAME)

    /** Считает размеры всех категорий; вызывать в фоне (IO). */
    fun snapshot(context: Context): StorageSnapshot {
        val app = context.applicationContext
        val packs = OfflineDataLoader.listDownloadedPacks(app)
        val tracks = TrackLibrary.listTracks(app).filter { it.kind != TrackLibrary.KIND_BUILTIN }
        val packsBytes = packs.sumOf { it.file.length() + it.manifestFile.length() }
        val ambientCacheBytes = ambientCacheFiles(app).sumOf { it.length() }
        val demDir = File(app.filesDir, "dem")
        val demBytes = dirSizeBytes(demDir)
        val tracksBytes = dirSizeBytes(TrackLibrary.importedDir(app)) +
            dirSizeBytes(RecordingStore.recordingsDir(app))
        val lpDir = externalLightPollutionDir(app)
        val lpPacks = externalLightPollutionPacks(app)
        val lightPollutionBytes = dirSizeBytes(lpDir)
        val weatherCacheBytes = weatherCacheFile(app).takeIf { it.isFile }?.length() ?: 0L
        return StorageSnapshot(
            packs = packs,
            tracks = tracks,
            packsBytes = packsBytes,
            ambientCacheBytes = ambientCacheBytes,
            demBytes = demBytes,
            tracksBytes = tracksBytes,
            lightPollutionBytes = lightPollutionBytes,
            lightPollutionCount = lpPacks.size,
            weatherCacheBytes = weatherCacheBytes,
            totalBytes = packsBytes + ambientCacheBytes + demBytes + tracksBytes +
                lightPollutionBytes + weatherCacheBytes,
        )
    }

    /** Удаляет DEM-кэш; встроенные DEM-тайлы восстанавливаются при следующей загрузке данных. */
    fun clearDemTiles(context: Context) {
        File(context.applicationContext.filesDir, "dem").deleteRecursively()
    }

    /** Удаляет импортированные внешние паки засветки (встроенные в assets остаются). */
    fun clearLightPollutionPacks(context: Context) {
        externalLightPollutionDir(context).listFiles()?.forEach { it.deleteRecursively() }
        LightPollutionRepository.reload()
    }

    fun clearWeatherCache(context: Context) {
        weatherCacheFile(context).delete()
    }

    /**
     * Очищает ambient-кэш тайлов MapLibre (mbgl-offline.db) и упаковывает БД,
     * чтобы файл уменьшился на диске. Результат приходит на главный поток.
     */
    fun clearAmbientCache(context: Context, onDone: (String?) -> Unit) {
        val app = context.applicationContext
        val main = Handler(Looper.getMainLooper())
        fun finish(error: String?) {
            main.post { onDone(error) }
        }
        try {
            val manager = OfflineManager.getInstance(app)
            manager.clearAmbientCache(object : OfflineManager.FileSourceCallback {
                override fun onSuccess() {
                    try {
                        manager.packDatabase(object : OfflineManager.FileSourceCallback {
                            override fun onSuccess() = finish(null)
                            override fun onError(message: String) = finish(null)
                        })
                    } catch (_: Throwable) {
                        finish(null)
                    }
                }

                override fun onError(message: String) {
                    finish(message)
                }
            })
        } catch (t: Throwable) {
            finish(t.message ?: t.javaClass.simpleName)
        }
    }
}
