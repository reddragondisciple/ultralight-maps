package dev.ultralightmaps.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ultralightmaps.app.TrackItem
import dev.ultralightmaps.app.TrackLibrary
import dev.ultralightmaps.app.fmtDistance
import dev.ultralightmaps.app.fmtSize
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal enum class TrackLibraryTab(val label: String) {
    LOADED("Загруженные"),
    DRAWN("Построенные"),
    RECORDED("Записанные"),
}

/**
 * Библиотека треков: выдвижная панель поверх карты с тремя закладками
 * (загруженные, построенные, записанные). Список с поиском, метриками,
 * мини-профилем, включением/выключением показа на карте, предпросмотром и действиями
 * «сделать активным / экспорт / удалить». Выбранный (предпросматриваемый) трек
 * отображается на карте под панелью.
 */
@Composable
internal fun TrackLibrarySheet(
    tracks: List<TrackItem>,
    packHashes: Set<String>,
    visibleTrackIds: Set<String>,
    previewTrackId: String?,
    initialTab: TrackLibraryTab = TrackLibraryTab.LOADED,
    isOnline: Boolean,
    placeResolving: Boolean,
    actionsEnabled: Boolean = true,
    onPreview: (TrackItem?) -> Unit,
    onActivate: (TrackItem) -> Unit,
    onToggleVisible: (TrackItem) -> Unit,
    onExport: (TrackItem) -> Unit,
    onDelete: (TrackItem) -> Unit,
    onRename: (TrackItem, String) -> Unit,
    onImport: () -> Unit,
    onStartDrawing: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalAppPalette.current
    val dateFormat = remember { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()) }
    var query by remember { mutableStateOf("") }
    var pendingDelete by remember { mutableStateOf<TrackItem?>(null) }
    var pendingRename by remember { mutableStateOf<TrackItem?>(null) }
    var renameText by remember { mutableStateOf("") }
    var selectedTab by remember { mutableStateOf(initialTab) }

    val loadedTracks = tracks.filter { it.kind != TrackLibrary.KIND_RECORDING && !it.isDrawn }
    val drawnTracks = tracks.filter { it.kind != TrackLibrary.KIND_RECORDING && it.isDrawn }
    val recordedTracks = tracks.filter { it.kind == TrackLibrary.KIND_RECORDING }
    val tabTracks = when (selectedTab) {
        TrackLibraryTab.LOADED -> loadedTracks
        TrackLibraryTab.DRAWN -> drawnTracks
        TrackLibraryTab.RECORDED -> recordedTracks
    }
    val q = query.trim().lowercase(Locale.getDefault())
    val filtered = tabTracks
        .filter { item ->
            q.isEmpty() || item.name.lowercase(Locale.getDefault()).contains(q) ||
                kindLabel(item).lowercase(Locale.getDefault()).contains(q)
        }
        .sortedByDescending { it.isActive }

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        color = palette.card,
        contentColor = palette.bodyText,
        tonalElevation = 3.dp,
        shadowElevation = 12.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
                ),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Треки",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Всего: ${tracks.size} · на карте: ${tracks.count { it.isActive || it.id in visibleTrackIds }}",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                    )
                }
                Text(
                    text = "✕",
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.textSecondary,
                    modifier = Modifier
                        .semantics { contentDescription = "Закрыть библиотеку треков" }
                        .clickable { onPreview(null); onDismiss() }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }

            // Закладки: загруженные / построенные / записанные
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TrackTabButton(
                    label = TrackLibraryTab.LOADED.label,
                    count = loadedTracks.size,
                    selected = selectedTab == TrackLibraryTab.LOADED,
                    modifier = Modifier.weight(1f),
                ) {
                    selectedTab = TrackLibraryTab.LOADED
                    query = ""
                }
                TrackTabButton(
                    label = TrackLibraryTab.DRAWN.label,
                    count = drawnTracks.size,
                    selected = selectedTab == TrackLibraryTab.DRAWN,
                    modifier = Modifier.weight(1f),
                ) {
                    selectedTab = TrackLibraryTab.DRAWN
                    query = ""
                }
                TrackTabButton(
                    label = TrackLibraryTab.RECORDED.label,
                    count = recordedTracks.size,
                    selected = selectedTab == TrackLibraryTab.RECORDED,
                    modifier = Modifier.weight(1f),
                ) {
                    selectedTab = TrackLibraryTab.RECORDED
                    query = ""
                }
            }

            // Строка поиска
            Surface(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = palette.bodyText),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.weight(1f),
                        decorationBox = { inner ->
                            if (query.isEmpty()) {
                                Text(
                                    text = "Поиск по названию",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.textSecondary,
                                )
                            }
                            inner()
                        },
                    )
                    if (query.isNotEmpty()) {
                        Text(
                            text = "✕",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.textSecondary,
                            modifier = Modifier
                                .clickable { query = "" }
                                .padding(start = 8.dp, end = 2.dp),
                        )
                    }
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Действия закладки: импорт — в «Загруженных», построение — в «Построенных».
                if (selectedTab == TrackLibraryTab.LOADED) {
                    Button(
                        onClick = {
                            query = ""
                            onImport()
                        },
                        enabled = actionsEnabled,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Импортировать GPX")
                    }
                } else if (selectedTab == TrackLibraryTab.DRAWN) {
                    Button(
                        onClick = onStartDrawing,
                        enabled = actionsEnabled,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Построить трек")
                    }
                }
                if (filtered.isEmpty()) {
                    val emptyText = if (q.isNotEmpty()) {
                        "Ничего не найдено"
                    } else {
                        when (selectedTab) {
                            TrackLibraryTab.LOADED ->
                                "Загруженных треков пока нет. Нажмите «Импортировать GPX»."
                            TrackLibraryTab.DRAWN ->
                                "Построенных треков пока нет. Нажмите «Построить трек», " +
                                    "чтобы отметить точки на карте."
                            TrackLibraryTab.RECORDED ->
                                "Записанных треков пока нет. Нажмите ● на левой панели, чтобы начать запись."
                        }
                    }
                    Text(
                        text = emptyText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.textSecondary,
                        modifier = Modifier.padding(16.dp),
                    )
                }
                filtered.forEach { item ->
                    TrackItemCard(
                        item = item,
                        packHashes = packHashes,
                        visibleOnMap = item.isActive || item.id in visibleTrackIds,
                        previewed = previewTrackId == item.id,
                        isOnline = isOnline,
                        placeResolving = placeResolving,
                        dateText = item.startedAtMs?.let { dateFormat.format(Date(it)) } ?: "—",
                        onPreview = onPreview,
                        onActivate = onActivate,
                        onToggleVisible = onToggleVisible,
                        onExport = onExport,
                        onRenameRequest = {
                            pendingRename = item
                            renameText = item.name
                        },
                        onDeleteRequest = { pendingDelete = item },
                    )
                }
                Spacer(Modifier.height(18.dp))
            }
        }
    }

    pendingDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Удалить трек?") },
            text = { Text("«${item.name}» будет удалён из библиотеки. Это действие нельзя отменить.") },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    onDelete(item)
                }) {
                    Text("Удалить", color = palette.negative)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("Отмена") }
            },
        )
    }

    pendingRename?.let { item ->
        val trimmed = renameText.trim()
        AlertDialog(
            onDismissRequest = { pendingRename = null },
            title = { Text("Переименовать трек") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { if (it.length <= 120) renameText = it },
                    singleLine = true,
                    label = { Text("Название") },
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingRename = null
                        onRename(item, trimmed)
                    },
                    enabled = trimmed.isNotEmpty() && trimmed != item.name,
                ) {
                    Text("Сохранить")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRename = null }) { Text("Отмена") }
            },
        )
    }
}

@Composable
private fun TrackTabButton(
    label: String,
    count: Int,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val palette = LocalAppPalette.current
    val shape = RoundedCornerShape(12.dp)
    val background = if (selected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
    }
    val borderColor = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        palette.textSecondary.copy(alpha = 0.25f)
    }
    val contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else palette.bodyText
    Box(
        modifier = modifier
            .clip(shape)
            .background(background, shape)
            .border(1.dp, borderColor, shape)
            .semantics { contentDescription = "$label, треков: $count" }
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = if (selected) contentColor else palette.textSecondary,
            )
        }
    }
}

@Composable
private fun TrackItemCard(
    item: TrackItem,
    packHashes: Set<String>,
    visibleOnMap: Boolean,
    previewed: Boolean,
    isOnline: Boolean,
    placeResolving: Boolean,
    dateText: String,
    onPreview: (TrackItem?) -> Unit,
    onActivate: (TrackItem) -> Unit,
    onToggleVisible: (TrackItem) -> Unit,
    onExport: (TrackItem) -> Unit,
    onRenameRequest: () -> Unit,
    onDeleteRequest: () -> Unit,
) {
    val palette = LocalAppPalette.current
    val shape = RoundedCornerShape(14.dp)
    val borderColor = when {
        previewed || item.isActive -> MaterialTheme.colorScheme.primary
        else -> palette.textSecondary.copy(alpha = 0.2f)
    }
    val background = when {
        previewed -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
        item.isActive -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
        else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.2f)
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, borderColor, shape)
            .clickable { onPreview(if (previewed) null else item) },
        shape = shape,
        color = background,
        contentColor = palette.bodyText,
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (item.isActive) {
                            Text(
                                text = "✓ ",
                                style = MaterialTheme.typography.titleSmall,
                                color = palette.positive,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        Text(
                            text = item.name,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (item.isActive) palette.positive else palette.bodyText,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    // У записи дата/время уже в названии — не дублируем их в строке метаданных.
                    val datePart = if (item.kind == TrackLibrary.KIND_RECORDING) {
                        ""
                    } else {
                        item.startedAtMs?.let { " · $dateText" } ?: ""
                    }
                    Text(
                        text = "${kindLabel(item)}$datePart · ${fmtSize(item.sizeBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(6.dp))
                CompactToggleChip(
                    label = if (visibleOnMap) "На карте ✓" else "На карте",
                    selected = visibleOnMap,
                    enabled = !item.isActive,
                    onClick = { onToggleVisible(item) },
                )
            }
            val distance = if (item.lengthM > 0.0) fmtDistance(item.lengthM) else "длина —"
            val gain = String.format(Locale.US, "набор %.0f м", item.elevationGainM)
            val range = if (item.eleMinM != null && item.eleMaxM != null) {
                String.format(Locale.US, " · %.0f–%.0f м", item.eleMinM, item.eleMaxM)
            } else {
                ""
            }
            val packInfo = packLabel(item, packHashes)
            Text(
                text = "$distance · $gain$range · ${item.pointCount} точек" +
                    if (packInfo.isNotEmpty()) " · $packInfo" else "",
                style = MaterialTheme.typography.bodySmall,
                color = if (previewed && packInfo == "пак не скачан") palette.warning else palette.bodyText,
            )
            val placeText = item.place?.takeIf { it.isNotBlank() }
            when {
                placeText != null -> {
                    Text(
                        text = "Место: $placeText",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.link,
                    )
                    val full = item.placeFull?.takeIf { it.isNotBlank() && it != placeText }
                    if (full != null && previewed) {
                        Text(
                            text = full,
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary,
                        )
                    }
                }
                item.kind == TrackLibrary.KIND_RECORDING -> {
                    val hint = when {
                        placeResolving && isOnline -> "Место: определяется…"
                        !isOnline -> "Место: нет сети"
                        else -> "Место: не определено"
                    }
                    Text(
                        text = hint,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                    )
                }
            }
            if (item.profile.size >= 2) {
                Spacer(Modifier.height(4.dp))
                ElevationProfile(
                    values = item.profile,
                    modifier = Modifier.fillMaxWidth().height(if (previewed) 48.dp else 30.dp),
                )
            }
            if (previewed) {
                Spacer(Modifier.height(6.dp))
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (!item.isActive) {
                        Button(
                            onClick = { onActivate(item) },
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                        ) {
                            Text("Сделать активным")
                        }
                    } else {
                        Text(
                            text = "Активный трек",
                            style = MaterialTheme.typography.labelLarge,
                            color = palette.positive,
                            modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
                        )
                    }
                    TextButton(
                        onClick = onRenameRequest,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text("Переименовать")
                    }
                    TextButton(
                        onClick = { onExport(item) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text("Экспорт")
                    }
                    if (item.kind != TrackLibrary.KIND_BUILTIN) {
                        TextButton(
                            onClick = onDeleteRequest,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text("Удалить", color = palette.negative)
                        }
                    }
                }
            }
        }
    }
}

private fun kindLabel(item: TrackItem): String = when {
    item.isDrawn -> "построенный"
    item.kind == TrackLibrary.KIND_BUILTIN -> "встроенный"
    item.kind == TrackLibrary.KIND_IMPORTED -> "GPX"
    item.kind == TrackLibrary.KIND_RECORDING -> "запись"
    else -> item.kind
}

private fun packLabel(item: TrackItem, packHashes: Set<String>): String = when {
    item.kind == TrackLibrary.KIND_BUILTIN -> "встроенный пак"
    item.sha256 != null && item.sha256 in packHashes -> "пак скачан"
    else -> "пак не скачан"
}
