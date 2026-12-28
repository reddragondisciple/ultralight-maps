package dev.ultralightmaps.app

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Color
import android.util.Log
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor

/**
 * Оценка засветки в точке по собственным пакам, собранным из годовых композитов
 * VIIRS VNL (average_masked, EOG Colorado School of Mines, CC-BY-4.0;
 * переупаковка T. Hengl, Zenodo 17294744) скриптом tools/build_lightpollution.py.
 *
 * Паки — каталоги с lp_meta.json, glow_grid.bin, radiance_grid.bin (uint16 LE) и
 * (необязательно) tiles/. Встроенные лежат в assets/lightpollution/<id>/, внешние —
 * в filesDir/lightpollution/<id>/ (подхватываются при старте). Для точки выбирается
 * подходящий пак с самым мелким шагом сетки, при равенстве — с более новым годом;
 * внешний пак имеет приоритет над встроенным с теми же параметрами.
 *
 * Зоны 0…7b, LPI и mag/arcsec² — оценка по шкале, откалиброванной сравнением с
 * Light Pollution Atlas 2025 на тестовом треке; это не физическая модель неба.
 */
data class LightPollutionInfo(
    val zone: String,
    val lpiRange: String,
    val brightnessMagRange: String,
    val colorRgb: Int,
    val glowIndex: Double,
    val radiance: Double,
    val year: Int,
    val title: String,
)

object LightPollutionRepository {
    private const val TAG = "UltralightLP"
    private const val ASSET_ROOT = "lightpollution"
    private const val META_FILE = "lp_meta.json"
    private const val GLOW_FILE = "glow_grid.bin"
    private const val RADIANCE_FILE = "radiance_grid.bin"
    private const val GRID_CACHE_LIMIT = 2

    private data class Meta(
        val id: String,
        val title: String,
        val kind: String,
        val year: Int,
        val minLon: Double,
        val maxLon: Double,
        val minLat: Double,
        val maxLat: Double,
        val stepDeg: Double,
        val width: Int,
        val height: Int,
        val glowScale: Double,
        val radianceScale: Double,
        val thresholds: DoubleArray,
        val zoneLabels: List<String>,
        val zoneLpi: List<String>,
        val zoneMag: List<String>,
        val zoneColors: List<Int>,
    ) {
        fun contains(lat: Double, lon: Double): Boolean =
            lon >= minLon && lon <= maxLon && lat >= minLat && lat <= maxLat
    }

    private class Pack(val meta: Meta, val assetDir: String?, val fileDir: File?) {
        val key: String = fileDir?.absolutePath ?: assetDir.orEmpty()
    }

    private class Grids(val glow: ShortArray, val radiance: ShortArray)

    @Volatile
    private var packs: List<Pack>? = null

    private val gridCache = object : LinkedHashMap<String, Grids>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Grids>?): Boolean =
            size > GRID_CACHE_LIMIT
    }

    private fun JSONArray.toDoubleArray(): DoubleArray = DoubleArray(length()) { getDouble(it) }

    private fun JSONArray.toStringList(): List<String> = List(length()) { getString(it) }

    private fun parseMeta(text: String): Meta? = try {
        val o = JSONObject(text)
        val m = Meta(
            id = o.optString("id", "?"),
            title = o.optString("title", "Кавказ"),
            kind = o.optString("kind", "regional"),
            year = o.getInt("year"),
            minLon = o.getDouble("min_lon"),
            maxLon = o.getDouble("max_lon"),
            minLat = o.getDouble("min_lat"),
            maxLat = o.getDouble("max_lat"),
            stepDeg = o.getDouble("step_deg"),
            width = o.getInt("width"),
            height = o.getInt("height"),
            glowScale = o.getDouble("glow_scale"),
            radianceScale = o.getDouble("radiance_scale"),
            thresholds = o.getJSONArray("glow_thresholds").toDoubleArray(),
            zoneLabels = o.getJSONArray("zone_labels").toStringList(),
            zoneLpi = o.getJSONArray("zone_lpi").toStringList(),
            zoneMag = o.getJSONArray("zone_mag").toStringList(),
            zoneColors = o.getJSONArray("zone_colors").toStringList().map { Color.parseColor(it) },
        )
        if (m.width <= 0 || m.height <= 0 || m.thresholds.size != m.zoneLabels.size - 1) {
            Log.w(TAG, "Пак ${m.id}: некорректные размеры или пороги зон")
            null
        } else {
            m
        }
    } catch (e: Throwable) {
        Log.w(TAG, "Некорректные метаданные пака засветки", e)
        null
    }

    @Synchronized
    private fun loadPacks(context: Context): List<Pack> {
        packs?.let { return it }
        val app = context.applicationContext
        val result = ArrayList<Pack>()
        // Внешние паки: filesDir/lightpollution/<id>/lp_meta.json
        try {
            val root = File(app.filesDir, ASSET_ROOT)
            val dirs = root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty()
            for (dir in dirs) {
                val metaFile = File(dir, META_FILE)
                if (!metaFile.isFile) continue
                val meta = parseMeta(metaFile.readText(Charsets.UTF_8)) ?: continue
                result.add(Pack(meta, null, dir))
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Не удалось прочитать внешние паки засветки", e)
        }
        // Встроенные паки: assets/lightpollution/<id>/lp_meta.json
        try {
            val assets = app.assets
            val names = assets.list(ASSET_ROOT)?.toList().orEmpty().sorted()
            for (name in names) {
                val dir = "$ASSET_ROOT/$name"
                val metaText = try {
                    assets.open("$dir/$META_FILE").bufferedReader(Charsets.UTF_8).use { it.readText() }
                } catch (_: Throwable) {
                    null
                } ?: continue
                val meta = parseMeta(metaText) ?: continue
                result.add(Pack(meta, dir, null))
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Не удалось перечислить встроенные паки засветки", e)
        }
        Log.i(TAG, "Паки засветки: " + result.joinToString { "${it.meta.id}(${it.meta.stepDeg}°)" })
        packs = result
        return result
    }

    /** Лучший пак для точки: минимальный шаг сетки, затем более новый год, затем внешний. */
    private fun pickPack(all: List<Pack>, lat: Double, lon: Double): Pack? =
        all.asSequence()
            .filter { it.meta.contains(lat, lon) }
            .sortedWith(
                compareBy<Pack> { it.meta.stepDeg }
                    .thenByDescending { it.meta.year }
                    .thenBy { if (it.fileDir == null) 1 else 0 }
            )
            .firstOrNull()

    private fun readGrid(input: InputStream, cells: Int, name: String): ShortArray {
        val bytes = input.use { it.readBytes() }
        require(bytes.size == cells * 2) { "размер $name не совпал: ${bytes.size} вместо ${cells * 2}" }
        val arr = ShortArray(cells)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(arr)
        return arr
    }

    private fun loadGrids(context: Context, pack: Pack): Grids? {
        synchronized(gridCache) { gridCache[pack.key]?.let { return it } }
        return try {
            val assets: AssetManager = context.applicationContext.assets
            fun open(name: String): InputStream =
                if (pack.fileDir != null) File(pack.fileDir, name).inputStream()
                else assets.open("${pack.assetDir}/$name")
            val cells = pack.meta.width * pack.meta.height
            val g = Grids(
                glow = readGrid(open(GLOW_FILE), cells, GLOW_FILE),
                radiance = readGrid(open(RADIANCE_FILE), cells, RADIANCE_FILE),
            )
            synchronized(gridCache) { gridCache[pack.key] = g }
            g
        } catch (e: Throwable) {
            Log.w(TAG, "Не удалось загрузить сетки пака ${pack.meta.id}", e)
            null
        }
    }

    /** Билинейная интерполяция по центрам ячеек сетки; за краями — ближайшая ячейка. */
    private fun sample(grid: ShortArray, m: Meta, lat: Double, lon: Double): Double {
        val fx = (lon - m.minLon) / m.stepDeg - 0.5
        val fy = (m.maxLat - lat) / m.stepDeg - 0.5
        val x0 = floor(fx).toInt()
        val y0 = floor(fy).toInt()
        val tx = fx - x0
        val ty = fy - y0
        val xa = x0.coerceIn(0, m.width - 1)
        val xb = (x0 + 1).coerceIn(0, m.width - 1)
        val ya = y0.coerceIn(0, m.height - 1)
        val yb = (y0 + 1).coerceIn(0, m.height - 1)
        fun v(x: Int, y: Int): Double = (grid[y * m.width + x].toInt() and 0xFFFF).toDouble()
        val top = v(xa, ya) * (1 - tx) + v(xb, ya) * tx
        val bottom = v(xa, yb) * (1 - tx) + v(xb, yb) * tx
        return top * (1 - ty) + bottom * ty
    }

    fun estimate(context: Context, lat: Double, lon: Double): LightPollutionInfo? {
        val all = loadPacks(context)
        val pack = pickPack(all, lat, lon) ?: return null
        val g = loadGrids(context, pack) ?: return null
        val m = pack.meta
        val glow = sample(g.glow, m, lat, lon) / m.glowScale
        val radiance = sample(g.radiance, m, lat, lon) / m.radianceScale
        var zone = 0
        while (zone < m.thresholds.size && glow >= m.thresholds[zone]) zone++
        return LightPollutionInfo(
            zone = m.zoneLabels[zone],
            lpiRange = m.zoneLpi[zone],
            brightnessMagRange = m.zoneMag[zone],
            colorRgb = m.zoneColors[zone],
            glowIndex = glow,
            radiance = radiance,
            year = m.year,
            title = m.title,
        )
    }

    /** Сбрасывает кэш паков/сеток (после импорта или удаления внешнего пака). */
    @Synchronized
    fun reload() {
        packs = null
        gridCache.clear()
    }

    /**
     * Импортирует zip-пак засветки (lp_meta.json + glow_grid.bin + radiance_grid.bin +
     * необязательные tiles/ и NOTICE.txt) в filesDir/lightpollution/<id>/.
     * Верхний каталог архива (если он один) отбрасывается. Возвращает title пака.
     */
    @Synchronized
    fun importPackZip(context: Context, input: InputStream): String {
        val root = File(context.applicationContext.filesDir, ASSET_ROOT).apply { mkdirs() }
        val tmpDir = File(root, ".import-${System.currentTimeMillis()}").apply { mkdirs() }
        var totalBytes = 0L
        val limitBytes = 160L * 1024 * 1024
        try {
            ZipInputStream(BufferedInputStream(input)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val rawName = entry.name.replace('\\', '/')
                    if (rawName.startsWith("/")) continue
                    val parts = rawName.split('/').filter { it.isNotEmpty() }
                    if (parts.isEmpty() || parts.any { it == ".." }) continue
                    val relParts = if (parts.size >= 2) parts.drop(1) else parts
                    val rel = relParts.joinToString("/")
                    val allowed = rel == META_FILE || rel == GLOW_FILE || rel == RADIANCE_FILE ||
                        rel == "NOTICE.txt" || (rel.startsWith("tiles/") && rel.endsWith(".png"))
                    if (!allowed) continue
                    val dest = File(tmpDir, rel)
                    if (!dest.canonicalPath.startsWith(tmpDir.canonicalPath + File.separator)) continue
                    dest.parentFile?.mkdirs()
                    dest.outputStream().use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = zis.read(buf)
                            if (n < 0) break
                            totalBytes += n
                            if (totalBytes > limitBytes) throw IllegalStateException("архив слишком большой")
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
            val metaFile = File(tmpDir, META_FILE)
            require(metaFile.isFile) { "в архиве нет $META_FILE" }
            val metaText = metaFile.readText(Charsets.UTF_8)
            val meta = parseMeta(metaText) ?: throw IllegalStateException("некорректные метаданные пака")
            val cells = meta.width * meta.height
            val glowFile = File(tmpDir, GLOW_FILE)
            val radFile = File(tmpDir, RADIANCE_FILE)
            require(glowFile.isFile && glowFile.length() == cells * 2L) { "нет или неверный размер $GLOW_FILE" }
            require(radFile.isFile && radFile.length() == cells * 2L) { "нет или неверный размер $RADIANCE_FILE" }
            val safeId = meta.id.filter { it.isLetterOrDigit() || it == '_' || it == '-' }
                .take(64).ifEmpty { "pack-${System.currentTimeMillis()}" }
            val target = File(root, safeId)
            if (target.exists()) {
                val backup = File(root, ".old-$safeId-${System.currentTimeMillis()}")
                if (!target.renameTo(backup)) target.deleteRecursively()
                else backup.deleteRecursively()
            }
            if (!tmpDir.renameTo(target)) {
                tmpDir.copyRecursively(target, overwrite = true)
                tmpDir.deleteRecursively()
            }
            reload()
            Log.i(TAG, "Импортирован пак засветки '$safeId' (${meta.title}), ${totalBytes / 1024} КБ")
            return meta.title
        } catch (t: Throwable) {
            tmpDir.deleteRecursively()
            throw t
        }
    }

    /** Описание области покрытия (для сообщения о точке вне глобального слоя). */
    fun coverageLabel(context: Context): String {
        val global = loadPacks(context).firstOrNull { it.meta.kind == "global" }?.meta
            ?: return "слой недоступен"
        return "глобальный слой: ${fmtDeg(global.minLat)}–${fmtDeg(global.maxLat)}° с.ш., " +
            "${fmtDeg(global.minLon)}–${fmtDeg(global.maxLon)}° в.д."
    }

    private fun fmtDeg(v: Double): String =
        if (v == v.toInt().toDouble()) v.toInt().toString() else v.toString()
}
