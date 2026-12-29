package dev.ultralightmaps.app

import android.content.Context
import org.json.JSONObject

/**
 * Пользовательские названия треков поверх имени из GPX.
 * Хранятся в SharedPreferences (`ultralight_prefs / track_names_json`), не меняют файл и
 * его SHA-256 (привязка скачанного офлайн-пака сохраняется). При экспорте GPX имя
 * подставляется в `<trk><name>`.
 */
object TrackNameStore {
    private const val PREFS = "ultralight_prefs"
    private const val KEY = "track_names_json"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun load(context: Context): JSONObject {
        val raw = prefs(context).getString(KEY, null) ?: return JSONObject()
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }

    @Synchronized
    fun snapshot(context: Context): Map<String, String> {
        val obj = load(context)
        val result = HashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val name = obj.optString(key).trim()
            if (name.isNotEmpty()) result[key] = name
        }
        return result
    }

    fun get(context: Context, trackId: String): String? =
        load(context).optString(trackId).trim().takeIf { it.isNotEmpty() }

    @Synchronized
    fun set(context: Context, trackId: String, name: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        val obj = load(context)
        obj.put(trackId, clean)
        prefs(context).edit().putString(KEY, obj.toString()).apply()
    }

    @Synchronized
    fun remove(context: Context, trackId: String) {
        val obj = load(context)
        if (!obj.has(trackId)) return
        obj.remove(trackId)
        prefs(context).edit().putString(KEY, obj.toString()).apply()
    }
}
