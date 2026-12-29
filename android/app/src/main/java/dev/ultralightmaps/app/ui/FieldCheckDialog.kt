package dev.ultralightmaps.app.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.ultralightmaps.app.FieldCheckItem
import dev.ultralightmaps.app.FieldCheckLogic
import dev.ultralightmaps.app.FieldCheckRunner
import dev.ultralightmaps.app.FieldCheckStatus
import dev.ultralightmaps.app.OfflineMapData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun hasPermission(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

private fun hasFineLocation(context: Context): Boolean =
    hasPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)

private fun needsNotifications(context: Context): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        !hasPermission(context, Manifest.permission.POST_NOTIFICATIONS)

private fun needsBackgroundLocation(context: Context): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
        !hasPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION)

@Composable
fun FieldCheckDialog(
    data: OfflineMapData?,
    isOnline: Boolean,
    onlineBasemap: Boolean,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val palette = LocalAppPalette.current
    val activity = context as? Activity

    val dataState = rememberUpdatedState(data)
    val onlineState = rememberUpdatedState(isOnline)
    val basemapState = rememberUpdatedState(onlineBasemap)
    val runner = remember(appContext) {
        FieldCheckRunner(
            context = appContext,
            dataProvider = { dataState.value },
            isOnlineProvider = { onlineState.value },
            onlineBasemapProvider = { basemapState.value },
        )
    }
    val state by runner.state.collectAsState()

    var attempt by remember { mutableStateOf(0) }
    var stage by remember { mutableStateOf(0) }
    var exportMessage by remember { mutableStateOf<String?>(null) }
    var exportText by remember { mutableStateOf("") }
    val exportScope = rememberCoroutineScope()

    val fineLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { stage = 2 }
    val notificationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { stage = 4 }
    val backgroundLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { stage = 6 }
    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri != null) {
            val text = exportText
            exportScope.launch {
                val res = runCatching {
                    withContext(Dispatchers.IO) {
                        appContext.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(text.toByteArray(Charsets.UTF_8))
                        } ?: error("не удалось открыть файл для записи")
                    }
                }
                exportMessage = res.fold(
                    onSuccess = { "Отчёт экспортирован" },
                    onFailure = { "Не удалось экспортировать: ${it.message}" },
                )
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose { runner.dispose() }
    }

    // Не даём экрану погаснуть, пока идёт ожидание GPS-фикса на улице.
    DisposableEffect(state.running, activity) {
        val window = activity?.window
        if (state.running) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            if (state.running) window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // Последовательный запрос разрешений (точная геолокация → уведомления → фоновая),
    // затем автоматический старт проверки. Повтор («Повторить») проходит ту же цепочку.
    LaunchedEffect(stage, attempt) {
        when (stage) {
            0 -> stage = if (hasFineLocation(appContext)) 2 else 1
            1 -> {
                try {
                    fineLauncher.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION,
                        )
                    )
                } catch (_: Throwable) {
                    stage = 2
                }
            }
            2 -> stage = when {
                !hasFineLocation(appContext) -> 6
                needsNotifications(appContext) -> 3
                else -> 4
            }
            3 -> {
                try {
                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } catch (_: Throwable) {
                    stage = 4
                }
            }
            4 -> stage = if (needsBackgroundLocation(appContext)) 5 else 6
            5 -> {
                try {
                    backgroundLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                } catch (_: Throwable) {
                    stage = 6
                }
            }
            6 -> {
                runner.start()
                stage = 7
            }
            else -> Unit
        }
    }

    val gpsItem = state.items.firstOrNull { it.id == FieldCheckLogic.ITEM_GPS }
    val permsItem = state.items.firstOrNull { it.id == FieldCheckLogic.ITEM_PERMISSIONS }
    val showLocationSettings = !state.running && state.finished &&
        gpsItem?.status == FieldCheckStatus.FAIL && gpsItem.summary.contains("выключена")
    val showAppSettings = !state.running && state.finished &&
        permsItem?.status == FieldCheckStatus.FAIL

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Полевая проверка") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = "Выйдите на открытое место. Проверка сама запросит разрешения, " +
                        "запустит короткую тестовую запись с паузой, дождётся GPS-фикса, проверит " +
                        "библиотеку треков, сегменты GPX, навигацию и возврат по записи, датчики, " +
                        "карту и сеть. После появления фикса пройдитесь 20–30 м.",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                )
                Spacer(Modifier.height(8.dp))
                if (state.running) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.size(8.dp))
                        Text(
                            text = "${state.phase} · ${FieldCheckLogic.formatElapsed(state.elapsedSec)}",
                            style = MaterialTheme.typography.titleSmall,
                        )
                    }
                } else if (state.finished) {
                    val color = when (state.overall) {
                        FieldCheckStatus.FAIL -> palette.negative
                        FieldCheckStatus.WARN -> palette.warning
                        else -> palette.positive
                    }
                    Text(
                        text = state.summary.ifBlank { FieldCheckLogic.summarize(state.items) },
                        style = MaterialTheme.typography.titleSmall,
                        color = color,
                    )
                    if (state.cancelled) {
                        Text(
                            text = "Проверка остановлена — отчёт по собранным данным сохранён.",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary,
                        )
                    }
                } else {
                    Text("Подготовка проверки…", style = MaterialTheme.typography.titleSmall)
                }
                Spacer(Modifier.height(8.dp))
                state.items.forEach { item ->
                    FieldCheckItemRow(item)
                    Spacer(Modifier.height(6.dp))
                }
                if (state.reportFileName != null) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "Отчёт сохранён в памяти приложения: ${state.reportFileName}",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                    )
                    TextButton(
                        onClick = {
                            val text = state.reportText ?: return@TextButton
                            exportText = text
                            exportMessage = null
                            exportLauncher.launch(state.reportFileName ?: "field-check.txt")
                        },
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
                    ) {
                        Text("Экспортировать отчёт…")
                    }
                }
                if (exportMessage != null) {
                    Text(
                        text = exportMessage!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (exportMessage!!.startsWith("Не удалось")) {
                            palette.negative
                        } else {
                            palette.positive
                        },
                    )
                }
                if (showLocationSettings) {
                    TextButton(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
                    ) {
                        Text("Открыть настройки геолокации")
                    }
                }
                if (showAppSettings) {
                    TextButton(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.parse("package:${appContext.packageName}"),
                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
                    ) {
                        Text("Открыть разрешения приложения")
                    }
                }
            }
        },
        confirmButton = {
            if (state.running) {
                TextButton(onClick = { runner.stop() }) { Text("Остановить") }
            } else {
                TextButton(
                    onClick = {
                        exportMessage = null
                        attempt += 1
                        stage = 0
                    }
                ) {
                    Text("Повторить")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Закрыть") }
        },
    )
}

@Composable
private fun FieldCheckItemRow(item: FieldCheckItem) {
    val palette = LocalAppPalette.current
    val statusColor = when (item.status) {
        FieldCheckStatus.OK -> palette.positive
        FieldCheckStatus.WARN -> palette.warning
        FieldCheckStatus.FAIL -> palette.negative
        FieldCheckStatus.RUNNING -> MaterialTheme.colorScheme.primary
        FieldCheckStatus.SKIP, FieldCheckStatus.PENDING -> palette.textSecondary
    }
    val summaryColor = when (item.status) {
        FieldCheckStatus.OK -> palette.positive
        FieldCheckStatus.WARN -> palette.warning
        FieldCheckStatus.FAIL -> palette.negative
        else -> palette.textSecondary
    }
    Row(modifier = Modifier.fillMaxWidth()) {
        Box(modifier = Modifier.size(22.dp), contentAlignment = Alignment.Center) {
            if (item.status == FieldCheckStatus.RUNNING) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = statusColor,
                )
            } else {
                Text(
                    text = statusSymbol(item.status),
                    color = statusColor,
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        Spacer(Modifier.size(6.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.titleSmall,
                color = if (item.status == FieldCheckStatus.FAIL) palette.negative else palette.bodyText,
            )
            if (item.summary.isNotBlank()) {
                Text(
                    text = item.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = summaryColor,
                )
            }
            item.details.forEach { line ->
                Text(
                    text = "• $line",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                )
            }
        }
    }
}

private fun statusSymbol(status: FieldCheckStatus): String = when (status) {
    FieldCheckStatus.OK -> "✓"
    FieldCheckStatus.WARN -> "⚠"
    FieldCheckStatus.FAIL -> "✕"
    FieldCheckStatus.SKIP -> "—"
    FieldCheckStatus.RUNNING -> "…"
    FieldCheckStatus.PENDING -> "·"
}
