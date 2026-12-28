package dev.ultralightmaps.app

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import uniffi.ultralight_ffi.TrackCoordinate
import uniffi.ultralight_ffi.listDemTiles
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val DEM_TAG = "UltralightDem"
private const val TERRARIUM_BASE_URL = "https://s3.amazonaws.com/elevation-tiles-prod/terrarium"

data class DemDownloadResult(
    val totalTiles: Int,
    val alreadyPresent: Int,
    val downloaded: Int,
    val failed: Int,
)

/**
 * Скачивает недостающие DEM-тайлы Terrarium для коридора вокруг трека в filesDir/dem/z/x/y.png.
 * Список тайлов считает Rust-ядро (`listDemTiles`); источник — открытые AWS Terrain Tiles.
 */
object DemDownloader {
    private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)

    fun downloadForTrack(
        context: Context,
        trackPoints: List<TrackCoordinate>,
        bufferMeters: Double,
        minZoom: Int = 9,
        maxZoom: Int = 12,
        concurrency: Int = 6,
        onProgress: (done: Int, total: Int) -> Unit,
    ): DemDownloadResult {
        val tiles = listDemTiles(trackPoints, bufferMeters, minZoom, maxZoom)
        val root = File(context.filesDir, "dem")
        val missing = tiles.filter { tile ->
            val f = File(root, "${tile.z}/${tile.x}/${tile.y}.png")
            !(f.exists() && f.length() > 0L)
        }
        val total = missing.size
        val alreadyPresent = tiles.size - total
        if (total == 0) {
            onProgress(0, 0)
            return DemDownloadResult(tiles.size, alreadyPresent, 0, 0)
        }

        val client = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        val done = AtomicInteger(0)
        val failed = AtomicInteger(0)
        onProgress(0, total)
        val pool = Executors.newFixedThreadPool(concurrency.coerceAtLeast(1))
        try {
            val futures = missing.map { tile ->
                pool.submit {
                    val dest = File(root, "${tile.z}/${tile.x}/${tile.y}.png")
                    val url = "$TERRARIUM_BASE_URL/${tile.z}/${tile.x}/${tile.y}.png"
                    var ok = false
                    var lastError = "unknown"
                    for (attempt in 1..4) {
                        if (attempt > 1) Thread.sleep(300L shl (attempt - 2))
                        try {
                            val request = Request.Builder()
                                .url(url)
                                .header("User-Agent", "ultralight-maps-android/0.1 (dem)")
                                .build()
                            client.newCall(request).execute().use { response ->
                                val code = response.code
                                if (code == 200) {
                                    val bytes = response.body?.bytes() ?: ByteArray(0)
                                    if (bytes.size > 8 && PNG_MAGIC.indices.all { bytes[it] == PNG_MAGIC[it] }) {
                                        dest.parentFile?.mkdirs()
                                        val tmp = File(dest.parentFile, dest.name + ".tmp")
                                        tmp.writeBytes(bytes)
                                        if (!tmp.renameTo(dest)) {
                                            tmp.copyTo(dest, overwrite = true)
                                            tmp.delete()
                                        }
                                        ok = true
                                    } else {
                                        lastError = "bad body (${bytes.size} bytes)"
                                    }
                                } else {
                                    lastError = "HTTP $code"
                                    if (code in 400..499 && code != 429) break
                                }
                            }
                        } catch (t: Throwable) {
                            lastError = t.message ?: t.javaClass.simpleName
                        }
                        if (ok) break
                    }
                    if (!ok) {
                        failed.incrementAndGet()
                        Log.w(DEM_TAG, "DEM tile ${tile.z}/${tile.x}/${tile.y} failed: $lastError")
                    }
                    onProgress(done.incrementAndGet(), total)
                }
            }
            futures.forEach { it.get() }
        } finally {
            pool.shutdown()
        }
        val failedCount = failed.get()
        return DemDownloadResult(
            totalTiles = tiles.size,
            alreadyPresent = alreadyPresent,
            downloaded = total - failedCount,
            failed = failedCount,
        )
    }
}
