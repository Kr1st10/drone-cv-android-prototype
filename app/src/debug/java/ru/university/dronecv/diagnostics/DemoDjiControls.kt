package ru.university.dronecv.diagnostics

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import ru.university.dronecv.camera.DemoDetectionButton
import ru.university.dronecv.camera.DemoZoomButtons
import ru.university.dronecv.camera.LiveOverlay
import ru.university.dronecv.camera.LiveState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import ru.university.dronecv.camera.LiveController
import ru.university.dronecv.follow.SearchRequest

@Composable
internal fun DemoDjiControls(controller: LiveController<*>, ready: Boolean, model: DjiAttitudeViewModel = viewModel()) {
    val ui by model.ui.collectAsStateWithLifecycle()
    val follow by model.follow.collectAsStateWithLifecycle()
    val practical by model.practical.collectAsStateWithLifecycle()
    val settings by model.launchSettings.collectAsStateWithLifecycle()
    val bench by model.bench.collectAsStateWithLifecycle()
    val recording by model.benchRecording.collectAsStateWithLifecycle()
    val centering by model.centering.collectAsStateWithLifecycle()
    val selectedId = if (practical.planarApplied) practical.appliedPlanarCandidate?.control?.id else practical.candidate?.control?.id
    val settingsReady = settings.loaded && settings.profileId == selectedId && selectedId != null
    var dialog by remember { mutableStateOf<DemoAction?>(null) }
    LaunchedEffect(model, controller) { while (isActive) { model.refreshPlanarSelection(controller); delay(100) } }
    DisposableEffect(model, controller) { onDispose { model.stopFollow("Выход из камеры") } }
    DemoActions(ready, follow.running, ui.action == null && !bench.running && !recording.running && !centering.running,
        onFollow = { dialog = DemoAction.FOLLOW }, onScan = { dialog = DemoAction.SCAN }, onRead = model::readOnce)
    (if (ui.cancelling) "Завершаем обмен с DJI…" else ui.status ?: ui.action?.progress)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    follow.status?.let { status ->
        val message = if (status.startsWith("Поиск не запущен:")) status.substringBefore(" Измените ограничение") + " Для поиска нужен подготовленный профиль с достаточным пределом угла и времени." else status
        Text(message, style = MaterialTheme.typography.bodySmall)
    }
    if (follow.running && follow.profileIssues.isNotEmpty()) Text(follow.profileIssues.joinToString("; "), style = MaterialTheme.typography.bodySmall)
    practical.status?.let { if (!practical.applied) Text(it, style = MaterialTheme.typography.bodySmall) }
    dialog?.let { action ->
        key(action, selectedId, settingsReady) {
            var confirmed by remember { mutableStateOf(if (settingsReady) settings.choices.confirmed else false) }
            var right by remember { mutableStateOf("0") }
            var up by remember { mutableStateOf("0") }
            var error by remember { mutableStateOf<String?>(null) }
            DemoPreparationDialog(action, practical.applied, practical.planarApplied, settingsReady, confirmed, right, up, error,
                onConfirmed = { confirmed = it }, onRight = { right = it; error = null }, onUp = { up = it; error = null },
                onDismiss = { dialog = null }, onStart = {
                    val r = right.replace(',', '.').toDoubleOrNull()
                    val u = up.replace(',', '.').toDoubleOrNull()
                    when {
                        !practical.applied || !settingsReady -> error = "Нет готового профиля для текущей камеры; включите детекцию и проверьте профиль."
                        !confirmed -> error = "Подтвердите крепление и рабочее пространство."
                        action == DemoAction.SCAN && !practical.planarApplied -> error = "Для поиска нужен профиль 2D текущей камеры."
                        action == DemoAction.SCAN && (r == null || u == null || !r.isFinite() || !u.isFinite() || kotlin.math.abs(r) > 180 || kotlin.math.abs(u) > 60) -> error = "Введите числа: вправо/влево ±180°, вверх/вниз ±60°."
                        else -> {
                            model.startFollow(controller, confirmed, FollowDurationPolicy.PROFILE_LIMIT, FollowAnglePolicy.PROFILE_LIMIT,
                                settings.choices.fasterResponse, if (action == DemoAction.SCAN) SearchRequest(checkNotNull(r), checkNotNull(u)) else null)
                            dialog = null
                        }
                    }
                })
        }
    }
}

private enum class DemoAction { FOLLOW, SCAN }

@Composable
private fun DemoActions(ready: Boolean, following: Boolean, idle: Boolean, onFollow: () -> Unit, onScan: () -> Unit, onRead: () -> Unit) {
    OutlinedButton(onClick = onFollow, enabled = ready && idle && !following, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Непрерывное сопровождение DJI") }
    OutlinedButton(onClick = onScan, enabled = ready && idle && !following, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Сканирование сектора") }
    OutlinedButton(onClick = onRead, enabled = idle && !following, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Прочитать углы DJI") }
}

@Composable
private fun DemoPreparationDialog(action: DemoAction, applied: Boolean, planar: Boolean, settingsReady: Boolean,
    confirmed: Boolean, right: String, up: String, error: String?, onConfirmed: (Boolean) -> Unit,
    onRight: (String) -> Unit, onUp: (String) -> Unit, onDismiss: () -> Unit, onStart: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(if (action == DemoAction.SCAN) "Сканирование сектора" else "Подготовка сопровождения") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                if (!applied || !settingsReady) Text("Профиль текущей камеры не готов. Включите детекцию и проверьте профиль.")
                else {
                    Text(if (planar) "Выбран профиль 2D текущей камеры." else "Выбран профиль текущей камеры.")
                    Row { Checkbox(confirmed, onConfirmed); Text("Подтверждаю крепление и рабочее пространство") }
                    Text("Пределы угла и времени профиля, IMU и остальные проверки сохраняются.", style = MaterialTheme.typography.bodySmall)
                }
                if (action == DemoAction.SCAN) {
                    Text("От текущего положения: обход ±5° по обеим осям. Маршрут требует проверки бюджета времени и угла.", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(right, onRight, label = { Text("Вправо + / влево −, °") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text))
                    OutlinedTextField(up, onUp, label = { Text("Вверх + / вниз −, °") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text))
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(onClick = onStart) { Text("Запустить") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } })
}

@Preview(showBackground = true, name = "Демо: ожидание")
@Composable private fun PreviewDemoIdle() { MaterialTheme {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black)) { LiveOverlay(LiveState(), false, Modifier.fillMaxSize()) }
        Column(Modifier.fillMaxWidth().height(320.dp).padding(8.dp).verticalScroll(rememberScrollState())) {
            DemoDetectionButton(false, true) {}
            DemoZoomButtons(true) {}
            DemoActions(false, false, true, {}, {}, {})
            Text("Детекция остановлена", style = MaterialTheme.typography.bodySmall)
        }
    }
} }
@Preview(showBackground = true, name = "Демо: сектор")
@Composable private fun PreviewDemoScan() { MaterialTheme { DemoPreparationDialog(DemoAction.SCAN, true, true, true, false, "0", "0", null, {}, {}, {}, {}, {}) } }
@Preview(showBackground = true, name = "Демо: подготовка")
@Composable private fun PreviewDemoPreparation() { MaterialTheme { DemoPreparationDialog(DemoAction.FOLLOW, true, true, true, false, "0", "0", null, {}, {}, {}, {}, {}) } }
