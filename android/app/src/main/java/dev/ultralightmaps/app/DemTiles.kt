package dev.ultralightmaps.app

import android.content.Context
import uniffi.ultralight_ffi.DemTileFetcher
import uniffi.ultralight_ffi.DemTileResponse
import java.io.File

/**
 * DEM-тайлы Terrarium: сначала из filesDir/dem/z/x/y.png (встроенные скопированные и
 * скачанные на устройстве), затем из assets/dem/z/x/y.png.
 */
class AssetDemTileFetcher(private val context: Context) : DemTileFetcher {
    override fun loadTile(z: Int, x: Int, y: Int): DemTileResponse {
        val file = File(context.filesDir, "dem/$z/$x/$y.png")
        if (file.exists() && file.length() > 0L) {
            return DemTileResponse(data = file.readBytes(), error = null)
        }
        val assetPath = "dem/$z/$x/$y.png"
        try {
            context.assets.open(assetPath).use { input ->
                return DemTileResponse(data = input.readBytes(), error = null)
            }
        } catch (_: Throwable) {
            // нет и в assets
        }
        // Отсутствие тайла — это не ошибка транспорта, а отсутствие данных.
        return DemTileResponse(data = null, error = null)
    }
}
