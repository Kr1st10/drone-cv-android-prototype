package ru.university.dronecv.diagnostics

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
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
    DisposableEffect(model) { onDispose { model.cancelTurn() } }
    val ui by model.ui.collectAsStateWithLifecycle()
    val idle = ui.action == null
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var exportStatus by remember { mutableStateOf<String?>(null) }
    val saveTrace = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-ndjson")) { uri ->
        if (uri != null) {
            val snapshot = AndroidWeActTrace.buffer.snapshot()
            scope.launch {
                exportStatus = try {
                    withContext(Dispatchers.IO) {
                        val output = context.contentResolver.openOutputStream(uri) ?: error("Не удалось открыть файл")
                        output.bufferedWriter(Charsets.UTF_8).use { it.write(snapshot.toJsonLines()) }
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
