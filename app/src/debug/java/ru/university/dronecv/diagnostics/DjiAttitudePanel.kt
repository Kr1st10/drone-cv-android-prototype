package ru.university.dronecv.diagnostics

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.university.dronecv.weact.toJsonLines

@Composable
internal fun DjiAttitudePanel(model: DjiAttitudeViewModel = viewModel(), controller: ru.university.dronecv.camera.LiveController<*>? = null, frames: DiagnosticFrames? = null) {
    DisposableEffect(model) { onDispose { model.cancelTurn(); model.stopBenchPulse() } }
    val ui by model.ui.collectAsStateWithLifecycle()
    val follow by model.follow.collectAsStateWithLifecycle()
    val bench by model.bench.collectAsStateWithLifecycle()
    val autoBench by model.autoBenchState.collectAsStateWithLifecycle()
    val recording by model.benchRecording.collectAsStateWithLifecycle()
    val practical by model.practical.collectAsStateWithLifecycle()
    val idle = ui.action == null && !follow.running && !bench.running && !recording.running
    var benchSpeed by remember { mutableStateOf("") }
    var benchDuration by remember { mutableStateOf("") }
    var benchConfirmed by remember { mutableStateOf(false) }
    var practicalConfirmed by remember(recording.snapshot?.id) { mutableStateOf(false) }
    var practicalTravel by remember { mutableStateOf("") }
    var practicalDuration by remember { mutableStateOf("") }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var exportStatus by remember { mutableStateOf<String?>(null) }
    val saveMeasurement = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-ndjson")) { uri ->
        val snapshot = recording.snapshot
        if (uri != null && snapshot != null) scope.launch {
            exportStatus = try {
                withContext(Dispatchers.IO) {
                    val output = context.contentResolver.openOutputStream(uri) ?: error("Не удалось открыть файл")
                    output.bufferedWriter(Charsets.UTF_8).use { it.write(snapshot.toJsonLines()) }
                }
                "Запись стенда сохранена"
            } catch (error: Exception) { "Не удалось сохранить запись: ${error.message}" }
        }
    }
    val saveTrace = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-ndjson")) { uri ->
        if (uri != null) {
            val snapshot = AndroidWeActTrace.buffer.snapshot()
            scope.launch {
                exportStatus = try {
                    withContext(Dispatchers.IO) {
                        val output = context.contentResolver.openOutputStream(uri) ?: error("Не удалось открыть файл")
                        output.bufferedWriter(Charsets.UTF_8).use { it.write(snapshot.toJsonLines("elapsed_realtime_ns")) }
                    }
                    "Трасса USB сохранена"
                } catch (error: Exception) {
                    "Не удалось сохранить трассу USB: ${error.message}"
                }
            }
        }
    }
    Button(onClick = model::readOnce, enabled = idle, modifier = Modifier.fillMaxWidth()) {
        Text("Прочитать углы DJI")
    }
    OutlinedButton(onClick = { if (controller != null && frames != null) model.turnOnce(controller, frames) else model.turnOnce() }, enabled = idle, modifier = Modifier.fillMaxWidth()) {
        Text("Один поворот DJI")
    }
    OutlinedButton(onClick = { saveTrace.launch("weact-usb-trace.ndjson") }, modifier = Modifier.fillMaxWidth()) {
        Text("Экспорт трассы USB")
    }
    exportStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    Text("До записи получите рамку B на неподвижной цели", style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = {
        if (recording.running) model.finishBenchRecording() else model.startBenchRecording(controller)
    }, enabled = !autoBench.running && !bench.running && ui.action == null && !follow.running, modifier = Modifier.fillMaxWidth()) {
        Text(if (recording.running) "Закончить запись стенда" else "Начать запись стенда")
    }
    OutlinedButton(onClick = { saveMeasurement.launch("bench-measurement.ndjson") },
        enabled = !recording.running && recording.snapshot != null, modifier = Modifier.fillMaxWidth()) {
        Text("Экспорт записи стенда")
    }
    recording.status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (recording.snapshot != null && !recording.running) {
        OutlinedTextField(practicalTravel, { practicalTravel = it; model.clearPracticalCandidate() }, enabled = idle && !practical.evaluating,
            label = { Text("Предел угла от начала сеанса, °") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(practicalDuration, { practicalDuration = it; model.clearPracticalCandidate() }, enabled = idle && !practical.evaluating,
            label = { Text("Предел длительности, с") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        Row {
            Checkbox(practicalConfirmed, { practicalConfirmed = it; model.clearPracticalCandidate() }, enabled = idle && !practical.evaluating)
            Text(if (recording.planar) "Цель была неподвижна; установку не трогали всю серию; крепление и рабочее пространство проверены"
                else "Цель была неподвижна; крепление и рабочее пространство проверены", style = MaterialTheme.typography.bodySmall)
        }
        if (!recording.planar) OutlinedButton(onClick = { model.evaluatePractical(practicalConfirmed, practicalTravel.toDoubleOrNull(), practicalDuration.toDoubleOrNull()) },
            enabled = idle && !practical.evaluating, modifier = Modifier.fillMaxWidth()) { Text("Оценить серию ±") }
        OutlinedButton(onClick = model::applyPractical, enabled = idle && practical.candidate != null && (!practical.applied || practical.planarApplied),
            modifier = Modifier.fillMaxWidth()) { Text("Выбрать практический профиль yaw") }
        if (recording.planar) OutlinedButton(onClick = { model.evaluatePlanar(practicalConfirmed, practicalTravel.toDoubleOrNull(), practicalDuration.toDoubleOrNull()) },
            enabled = idle && !practical.evaluating, modifier = Modifier.fillMaxWidth()) { Text("Оценить серию 2D") }
        OutlinedButton(onClick = model::applyPlanar, enabled = idle && practical.planarCandidate != null && (!practical.planarApplied || practical.planarCandidate != practical.appliedPlanarCandidate),
            modifier = Modifier.fillMaxWidth()) { Text("Выбрать профиль 2D") }
    }
    practical.status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (practical.candidate != null) Text("Пределы стендовые и приблизительные; остановка не гарантирована", style = MaterialTheme.typography.bodySmall)
    Text("Стенд: один импульс yaw; CAN 1 Мбит/с, TX 0x223, RX 0x222", style = MaterialTheme.typography.bodySmall)
    OutlinedTextField(value = benchSpeed, onValueChange = { benchSpeed = it }, enabled = !autoBench.running && !bench.running && ui.action == null && !follow.running,
        label = { Text("Скорость, десятые градуса/с (yaw: ±100; 2D: 2…300)") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
    OutlinedTextField(value = benchDuration, onValueChange = { benchDuration = it }, enabled = !autoBench.running && !bench.running && ui.action == null && !follow.running,
        label = { Text("Длительность, мс (1…250)") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
    Row {
        Checkbox(checked = benchConfirmed, onCheckedChange = { benchConfirmed = it }, enabled = !autoBench.running && !bench.running && ui.action == null && !follow.running)
        Text("Установка и CAN проверены; независимая остановка доступна", style = MaterialTheme.typography.bodySmall)
    }
    OutlinedButton(onClick = {
        if (bench.running) model.stopBenchPulse()
        else {
            val confirmed = benchConfirmed
            benchConfirmed = false
            model.startBenchPulse(benchSpeed.toIntOrNull(), benchDuration.toIntOrNull(), confirmed)
        }
    }, enabled = bench.running || (ui.action == null && !follow.running && !bench.running && !autoBench.running), modifier = Modifier.fillMaxWidth()) {
        Text(if (bench.running) "Остановить стендовый импульс" else "Запустить стендовый импульс")
    }
    bench.status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    Text("Автосерия: + − + −; перед первым, между импульсами и после последнего — по 3 с", style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = {
        if (autoBench.running) model.stopBenchPulse() else {
            val confirmed = benchConfirmed
            benchConfirmed = false
            model.startAutoBench(benchSpeed.toIntOrNull(), benchDuration.toIntOrNull(), confirmed, controller)
        }
    }, enabled = autoBench.running || (idle && !bench.running && !autoBench.running), modifier = Modifier.fillMaxWidth()) {
        Text(if (autoBench.running) "Остановить автосерию" else "Записать автосерию ±")
    }
    Text("2D: ±yaw, ±pitch и четыре диагонали; паузы по 3 с. Скорость 2…300 десятых градуса/с — только предел стендового испытания.", style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = {
        val confirmed = benchConfirmed
        benchConfirmed = false
        model.startAutoBench(benchSpeed.toIntOrNull(), benchDuration.toIntOrNull(), confirmed, controller, planar = true)
    }, enabled = idle && !bench.running && !autoBench.running, modifier = Modifier.fillMaxWidth()) {
        Text("Записать автосерию 2D")
    }
    autoBench.status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    ui.firmware?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    Column(modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        ui.turn?.let { turn ->
            val delta = turn.yawDelta?.let {
                String.format(Locale.getDefault(), if (it == 0.0) "%.1f°" else "%+.1f°", it)
            } ?: "Не измерен"
            Text("Передача WeAct: ${turn.transmission}", style = MaterialTheme.typography.bodySmall)
            Text("Команда DJI: ${turn.confirmation}", style = MaterialTheme.typography.bodySmall)
            Text("Фактический поворот (yaw): $delta", style = MaterialTheme.typography.bodySmall)
        }
        ui.framing?.let { framing ->
            fun format(value: Double?) = value?.let { String.format(Locale.getDefault(), "%+.2f%%", it) } ?: "—"
            Text("X до: ${format(framing.before)} · X после: ${format(framing.after)}", style = MaterialTheme.typography.bodySmall)
            framing.reason?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
        val status = if (ui.cancelling) "Завершаем обмен с DJI…" else ui.status ?: ui.action?.progress
        status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}
