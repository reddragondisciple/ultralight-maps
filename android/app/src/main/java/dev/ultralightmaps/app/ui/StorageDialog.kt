package dev.ultralightmaps.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ultralightmaps.app.DownloadedPackInfo
import dev.ultralightmaps.app.StorageSnapshot
import dev.ultralightmaps.app.TrackItem
import dev.ultralightmaps.app.TrackLibrary
import dev.ultralightmaps.app.fmtSize

@Composable
fun StorageDialog(
    snapshot: StorageSnapshot?,
    ambientClearing: Boolean,
    message: String?,
    onDismiss: () -> Unit,
    onDeletePack: (DownloadedPackInfo) -> Unit,
    onDeleteTrack: (TrackItem) -> Unit,
    onClearAmbientCache: () -> Unit,
    onClearDem: () -> Unit,
    onClearLightPollution: () -> Unit,
    onClearWeather: () -> Unit,
) {
    val palette = LocalAppPalette.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Память и кэш") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                if (snapshot == null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.size(10.dp))
                        Text("Подсчёт занятого места…", style = MaterialTheme.typography.bodySmall)
                    }
                } else {
                    Text(
                        text = "Всего сохранено: ${fmtSize(snapshot.totalBytes)}",
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
                if (message != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (message.startsWith("Не удалось")) palette.negative else palette.positive,
                    )
                }
                if (snapshot != null) {
                    SectionTitle("Карты")
                    StorageHeaderRow(
                        title = "Скачанные офлайн-паки (${snapshot.packs.size})",
                        value = fmtSize(snapshot.packsBytes),
                    )
                    if (snapshot.packs.isEmpty()) {
                        HintRow("Скачанных паков нет — используется встроенный пак.")
                    } else {
                        snapshot.packs.forEach { pack ->
                            StorageItemRow(
                                title = pack.name,
                                detail = "${pack.resolvedTiles} тайлов · ${fmtSize(pack.outputBytes)}",
                                actionLabel = "Удалить",
                                actionColor = palette.negative,
                                onAction = { onDeletePack(pack) },
                            )
                        }
                    }
                    CacheRow(
                        title = "Кэш онлайн-карт",
                        bytes = snapshot.ambientCacheBytes,
                        hint = "CyclOSM · просмотренные тайлы",
                        actionLabel = if (ambientClearing) "Очистка…" else "Очистить",
                        enabled = snapshot.ambientCacheBytes > 0L && !ambientClearing,
                        onAction = onClearAmbientCache,
                    )
                    CacheRow(
                        title = "DEM-тайлы (рельеф)",
                        bytes = snapshot.demBytes,
                        hint = "высоты рельефа (встроенные восстановятся)",
                        actionLabel = "Очистить",
                        enabled = snapshot.demBytes > 0L,
                        onAction = onClearDem,
                    )

                    SectionTitle("Треки")
                    StorageHeaderRow(
                        title = "Импортированные и записи (${snapshot.tracks.size})",
                        value = fmtSize(snapshot.tracksBytes),
                    )
                    if (snapshot.tracks.isEmpty()) {
                        HintRow("Своих треков нет — только встроенный «Горный король 180».")
                    } else {
                        snapshot.tracks.forEach { item ->
                            val kind = if (item.kind == TrackLibrary.KIND_RECORDING) "запись" else "импорт"
                            StorageItemRow(
                                title = item.name + if (item.isActive) " · активный" else "",
                                detail = "$kind · ${item.pointCount} точек · ${fmtSize(item.sizeBytes)}",
                                actionLabel = "Удалить",
                                actionColor = palette.negative,
                                onAction = { onDeleteTrack(item) },
                            )
                        }
                    }

                    SectionTitle("Прочее")
                    CacheRow(
                        title = "Паки засветки (${snapshot.lightPollutionCount})",
                        bytes = snapshot.lightPollutionBytes,
                        hint = "только импортированные; встроенные остаются",
                        actionLabel = "Очистить",
                        enabled = snapshot.lightPollutionCount > 0,
                        onAction = onClearLightPollution,
                    )
                    CacheRow(
                        title = "Кэш погоды",
                        bytes = snapshot.weatherCacheBytes,
                        hint = "последний прогноз Open-Meteo для фоторежима",
                        actionLabel = "Очистить",
                        enabled = snapshot.weatherCacheBytes > 0L,
                        onAction = onClearWeather,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Закрыть") } },
    )
}

@Composable
private fun SectionTitle(text: String) {
    val palette = LocalAppPalette.current
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = palette.link,
        modifier = Modifier.padding(top = 12.dp, bottom = 2.dp),
    )
}

@Composable
private fun StorageHeaderRow(title: String, value: String) {
    val palette = LocalAppPalette.current
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = palette.textSecondary,
        )
    }
}

@Composable
private fun HintRow(text: String) {
    val palette = LocalAppPalette.current
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = palette.textSecondary,
        modifier = Modifier.padding(start = 8.dp, top = 2.dp, bottom = 2.dp),
    )
}

@Composable
private fun CacheRow(
    title: String,
    bytes: Long,
    hint: String,
    actionLabel: String,
    enabled: Boolean,
    onAction: () -> Unit,
) {
    val palette = LocalAppPalette.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${fmtSize(bytes)} · $hint",
                style = MaterialTheme.typography.bodySmall,
                color = palette.textSecondary,
            )
        }
        TextButton(
            onClick = onAction,
            enabled = enabled,
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
        ) {
            Text(actionLabel, maxLines = 1)
        }
    }
}

@Composable
private fun StorageItemRow(
    title: String,
    detail: String,
    actionLabel: String,
    actionColor: Color,
    onAction: () -> Unit,
) {
    val palette = LocalAppPalette.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(start = 8.dp, top = 2.dp, bottom = 2.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = palette.textSecondary,
            )
        }
        TextButton(
            onClick = onAction,
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
        ) {
            Text(actionLabel, color = actionColor, maxLines = 1)
        }
    }
}
