package dev.ultralightmaps.app

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import org.json.JSONObject
import okhttp3.Protocol
import okhttp3.Request
import uniffi.ultralight_ffi.ExtractOutcomeFfi
import uniffi.ultralight_ffi.ExtractProgressFfi
import uniffi.ultralight_ffi.ExtractProgressListener
import uniffi.ultralight_ffi.ExtractRequest
import uniffi.ultralight_ffi.RangeFetcher
import uniffi.ultralight_ffi.RangeResponse
import uniffi.ultralight_ffi.TrackCoordinate
import uniffi.ultralight_ffi.extractCorridorPack
import java.io.File
import java.util.concurrent.TimeUnit

const val DEFAULT_PACK_SOURCE_URL =
    "https://data.source.coop/protomaps/openstreetmap/v4.pmtiles"

private const val NET_TAG = "UltralightNet"

/**
 * HTTP Range-транспорт для Rust-ядра: читает архив Protomaps порциями по 16 КБ
 * через OkHttp (синхронно; вызывается из потоков Rust).
 */
class OkHttpRangeFetcher(private val url: String) : RangeFetcher {
    private val client = OkHttpClient.Builder()
        // Source Cooperative (Cloudflare) виснет на HTTP/2 при Range-запросах
        // (то же самое наблюдалось с Node fetch); принудительно HTTP/1.1.
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val maxAttempts = 5

    override fun fetchRange(offset: Long, length: Int): RangeResponse {
        if (length <= 0) return RangeResponse(data = ByteArray(0), error = null)
        val end = offset + length - 1
        var lastError = "unknown error"

        for (attempt in 1..maxAttempts) {
            if (attempt > 1) {
                Thread.sleep(300L shl (attempt - 2))
            }
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("Range", "bytes=$offset-$end")
                    .header("Connection", "close")
                    .header("Accept-Encoding", "identity")
                    .header("User-Agent", "ultralight-maps-android/0.1 (offline pack extractor)")
                    .build()
                client.newCall(request).execute().use { response ->
                    val code = response.code
                    if (code == 206) {
                        val body = response.body?.bytes() ?: ByteArray(0)
                        if (body.size == length) {
                            return RangeResponse(data = body, error = null)
                        }
                        lastError = "short read ${body.size} != $length at $offset"
                    } else if (code == 416) {
                        return RangeResponse(data = null, error = "HTTP 416 for bytes=$offset-$end")
                    } else {
                        // Важно не читать тело при 200: сервер вернул бы весь 125-ГБ архив.
                        lastError = "HTTP $code for bytes=$offset-$end"
                        if (code in 400..499 && code != 429) {
                            return RangeResponse(data = null, error = lastError)
                        }
                    }
                }
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
            }
        }
        Log.w(NET_TAG, "giving up on $offset+$length: $lastError")
        return RangeResponse(data = null, error = "failed after $maxAttempts attempts: $lastError")
    }
}

object DevicePackExtractor {
    /**
     * Блокирующее извлечение пака (вызывать с Dispatchers.IO). По завершении файл
     * сохраняется как новый скачанный пак filesDir/packs/dl-*.pmtiles + манифест
     * dl-*.json (атомарно), старые паки не затрагиваются.
     */
    fun extract(
        context: Context,
        sourceUrl: String,
        trackPoints: List<TrackCoordinate>,
        trackSha256: String,
        trackName: String = "Трек",
        bufferMeters: Double = 5000.0,
        minZoom: Int = 0,
        maxZoom: Int = 15,
        chunkSize: Int = 16_384,
        concurrency: Int = 8,
        onProgress: (ExtractProgressFfi) -> Unit,
    ): ExtractOutcomeFfi {
        val fetcher = OkHttpRangeFetcher(sourceUrl)
        val listener = object : ExtractProgressListener {
            override fun onProgress(progress: ExtractProgressFfi) {
                onProgress(progress)
            }
        }
        val request = ExtractRequest(
            sourceUrl = sourceUrl,
            trackPoints = trackPoints,
            bufferM = bufferMeters,
            minZoom = minZoom,
            maxZoom = maxZoom,
            chunkSize = chunkSize,
            concurrency = concurrency,
        )
        val outcome = extractCorridorPack(fetcher, request, listener)

        val packId = OfflineDataLoader.newUniquePackId(context, trackSha256)
        val target = OfflineDataLoader.downloadedPackFile(context, packId)
        val dir = target.parentFile ?: throw IllegalStateException("нет каталога для пака")
        dir.mkdirs()
        val tmp = File(dir, target.name + ".tmp")
        tmp.writeBytes(outcome.data)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        val manifest = OfflineDataLoader.downloadedPackManifest(context, packId)
        val corridor = bufferMeters / 1000.0
        val corridorText = if (corridor == corridor.toLong().toDouble()) {
            corridor.toLong().toString()
        } else {
            String.format(java.util.Locale.US, "%.1f", corridor)
        }
        val json = JSONObject()
            .put("id", packId)
            .put("name", "$trackName · z≤$maxZoom, $corridorText км")
            .put("track_name", trackName)
            .put("created_at", System.currentTimeMillis())
            .put("source_url", sourceUrl)
            .put("track_sha256", trackSha256)
            .put("buffer_m", bufferMeters)
            .put("min_zoom", minZoom)
            .put("max_zoom", maxZoom)
            .put("requested_tiles", outcome.requestedTiles)
            .put("resolved_tiles", outcome.resolvedTiles)
            .put("missing_tiles", outcome.missingTiles)
            .put("source_leaf_dirs", outcome.sourceLeafDirs)
            .put("output_bytes", outcome.data.size)
        manifest.writeText(json.toString())
        Log.i("UltralightMap", "Скачан пак $packId: ${outcome.resolvedTiles} тайлов, ${outcome.data.size} Б")
        return outcome
    }
}
