package dev.ultralightmaps.app

import java.util.Locale

/** Поиск объекта DSO по обозначению, английскому названию, коду или русскому созвездию. */
fun dsoMatchesQuery(
    id: String,
    commonName: String,
    constellation: String,
    constellationRu: String,
    query: String,
): Boolean {
    val q = query.trim().lowercase(Locale.ROOT)
    if (q.isEmpty()) return true
    return id.lowercase(Locale.ROOT).contains(q) ||
        commonName.lowercase(Locale.ROOT).contains(q) ||
        constellation.lowercase(Locale.ROOT).contains(q) ||
        constellationRu.lowercase(Locale.ROOT).contains(q)
}
