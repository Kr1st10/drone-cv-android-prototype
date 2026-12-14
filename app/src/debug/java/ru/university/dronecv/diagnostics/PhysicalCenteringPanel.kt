package ru.university.dronecv.diagnostics

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Checkbox
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import ru.university.dronecv.follow.SearchRequest
import ru.university.dronecv.follow.SearchPhase
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.Locale
import ru.university.dronecv.camera.LiveController

@Composable
internal fun PhysicalSafetyAction(
    model: DjiAttitudeViewModel = viewModel(),
    fallback: @Composable () -> Unit,
) {
    val centering by model.centering.collectAsStateWithLifecycle()
    val follow by model.follow.collectAsStateWithLifecycle()
    val bench by model.bench.collectAsStateWithLifecycle()
    val autoBench by model.autoBenchState.collectAsStateWithLifecycle()
    when {
        centering.running -> Button(onClick = { model.stopCentering() }, enabled = !centering.stopping,
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("physical-pinned-stop")) { Text("Стоп автоцентрирования") }
        follow.running -> Button(onClick = { model.stopFollow() }, enabled = !follow.stopping,
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("physical-pinned-stop")) { Text("Стоп сопровождения DJI") }
        bench.running -> Button(onClick = model::stopBenchPulse,
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("physical-pinned-stop")) { Text("Остановить стендовый импульс") }
        autoBench.running -> Button(onClick = model::stopBenchPulse,
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("physical-pinned-stop")) { Text("Остановить автосерию") }
        else -> fallback()
    }
}

@Composable
internal fun PhysicalCenteringControls(
    controller: LiveController<*>,
    yoloReady: Boolean,
    model: DjiAttitudeViewModel = viewModel(),
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val usb by model.ui.collectAsStateWithLifecycle()
    val state by model.centering.collectAsStateWithLifecycle()
    val follow by model.follow.collectAsStateWithLifecycle()
    val practical by model.practical.collectAsStateWithLifecycle()
    val recording by model.benchRecording.collectAsStateWithLifecycle()
    val bench by model.bench.collectAsStateWithLifecycle()
    val settings by model.launchSettings.collectAsStateWithLifecycle()
    val selectedId = if (practical.planarApplied) practical.appliedPlanarCandidate?.control?.id else practical.candidate?.control?.id
    val settingsReady = settings.loaded && settings.profileId == selectedId
    val choices = if (settingsReady) settings.choices else FollowLaunchChoices()
    val practicalConfirmed = choices.confirmed
    val noFixedDuration = choices.noFixedDuration
    val noAngleLimits = choices.noAngleLimits
    val fasterResponse = choices.fasterResponse
    var rightDegrees by remember { mutableStateOf("0") }
    var upDegrees by remember { mutableStateOf("0") }
    var searchError by remember { mutableStateOf<String?>(null) }
    var importRevision by remember { mutableStateOf<Long?>(null) }
    val importProfile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        importRevision?.let { model.finishFollowProfileImport(uri, it) }
        importRevision = null
    }
    LaunchedEffect(model, controller) {
        while (isActive) { model.refreshPlanarSelection(controller); delay(100) }
    }
    DisposableEffect(model, controller) {
        onDispose { model.stopCentering(CenteringStop.CAMERA_LEFT); model.stopFollow("Выход из камеры") }
    }
    OutlinedButton(
        onClick = { if (state.running) model.stopCentering() else model.startCentering(controller, lifecycle) },
        enabled = if (state.running) !state.stopping else yoloReady && usb.action == null && !follow.running && !recording.running && !bench.running,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("physical-centering-toggle"),
    ) { Text(if (state.running) "Стоп автоцентрирования" else "Автоцентрирование DJI") }
    if (practical.planarBankCount > 0 && !follow.running) Text(
        "Сохранено профилей 2D: ${practical.planarBankCount}. Выбор — по свежей геометрии камеры.", style = MaterialTheme.typography.bodySmall)
    if (practical.applied && !follow.running) Row {
        Checkbox(practicalConfirmed, { checked -> model.editLaunchSettings { current -> current.copy(confirmed = checked) } }, enabled = settingsReady)
        Text("Подтверждаю крепление и рабочее пространство", style = MaterialTheme.typography.bodySmall)
    }
    if (practical.applied && !follow.running) Row {
        Checkbox(noFixedDuration, { checked -> model.editLaunchSettings { current -> current.copy(noFixedDuration = checked) } }, enabled = settingsReady)
        Text("Без ограничения времени", style = MaterialTheme.typography.bodySmall)
    }
    if (practical.applied && !follow.running) Row {
        Checkbox(noAngleLimits, { checked -> model.editLaunchSettings { current -> current.copy(noAngleLimits = checked) } }, enabled = settingsReady)
        Text("Без программного ограничения угла", style = MaterialTheme.typography.bodySmall)
    }
    if (practical.applied && !follow.running) Row {
        Checkbox(fasterResponse, { checked -> model.editLaunchSettings { current -> current.copy(fasterResponse = checked) } }, enabled = settingsReady)
        Text("Быстрее реагировать (λ 1,0 вместо 0,5 с⁻¹; пределы профиля сохраняются)", style = MaterialTheme.typography.bodySmall)
    }
    if (practical.applied && !follow.running) Text(
        if (settings.saveFailed) "Не удалось сохранить настройки профиля" else if (!settingsReady) "Загрузка настроек профиля…" else "Настройки сохраняются для этого профиля",
        style = MaterialTheme.typography.bodySmall)
    if (practical.applied && !follow.running) Text(
        if (noAngleLimits) "Программный предел поворота отключён; проверьте свободный ход и кабели"
        else "Предел угла и контроль IMU сохраняются", style = MaterialTheme.typography.bodySmall)
    if (practical.applied && !follow.running && !noFixedDuration) {
        val workspace = if (practical.planarApplied) practical.appliedPlanarCandidate?.workspace else practical.candidate?.workspace
        workspace?.let { Text("Предел времени профиля: ${decimal(it.maxDurationNs / 1e9)} с", style = MaterialTheme.typography.bodySmall) }
    }
    if (practical.planarApplied && !follow.running) Text("IMU проверяет общую скорость и ускорение; отдельного контроля roll и абсолютной позы нет", style = MaterialTheme.typography.bodySmall)
    OutlinedButton(
        onClick = { if (follow.running) model.stopFollow() else {
            val confirmed = practicalConfirmed
            val durationPolicy = if (practical.applied && noFixedDuration) FollowDurationPolicy.NO_FIXED_LIMIT else FollowDurationPolicy.PROFILE_LIMIT
            val anglePolicy = if (practical.applied && noAngleLimits) FollowAnglePolicy.NO_ANGLE_LIMITS else FollowAnglePolicy.PROFILE_LIMIT
            val faster = fasterResponse
            model.startFollow(controller, confirmed, durationPolicy, anglePolicy, faster)
        } },
        enabled = if (follow.running) !follow.stopping else yoloReady && usb.action == null && !state.running && !recording.running && !bench.running && (!practical.applied || (settingsReady && practicalConfirmed)),
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("continuous-follow-toggle"),
    ) { Text(if (follow.running) "Стоп сопровождения DJI" else "Непрерывное сопровождение DJI") }
    if (practical.planarApplied && !follow.running) {
        OutlinedTextField(value = rightDegrees, onValueChange = { rightDegrees = it; searchError = null },
            label = { Text("Вправо + / влево −, °") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text), modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = upDegrees, onValueChange = { upDegrees = it; searchError = null },
            label = { Text("Вверх + / вниз −, °") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text), modifier = Modifier.fillMaxWidth())
        Text("Обход ±5° по обеим осям. Пределы 5 с и 30° обычно недостаточны для девяти точек: маршрут около 47° плюс начальный поворот и запас остановки. При необходимости явно измените ограничения выше.", style = MaterialTheme.typography.bodySmall)
        searchError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        OutlinedButton(onClick = {
            val right = rightDegrees.replace(',', '.').toDoubleOrNull()
            val up = upDegrees.replace(',', '.').toDoubleOrNull()
            if (right == null || up == null || !right.isFinite() || !up.isFinite() || kotlin.math.abs(right) > 180 || kotlin.math.abs(up) > 60) {
                searchError = "Введите числа: вправо/влево ±180°, вверх/вниз ±60°"
            } else {
                val duration = if (noFixedDuration) FollowDurationPolicy.NO_FIXED_LIMIT else FollowDurationPolicy.PROFILE_LIMIT
                val angle = if (noAngleLimits) FollowAnglePolicy.NO_ANGLE_LIMITS else FollowAnglePolicy.PROFILE_LIMIT
                val confirmed = practicalConfirmed
                val faster = fasterResponse
                model.startFollow(controller, confirmed, duration, angle, faster, SearchRequest(right, up))
            }
        }, enabled = yoloReady && usb.action == null && !state.running && !recording.running && !bench.running && settingsReady && practicalConfirmed,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Найти в секторе ±5°") }
    }
    follow.searchStatus?.let { search ->
        val phase = when (search.phase) {
            SearchPhase.INITIALIZING -> "Подготовка поиска"
            SearchPhase.TRANSIT -> "Поворот к точке"
            SearchPhase.SETTLING -> "Ожидание остановки"
            SearchPhase.DWELL -> "Обработка кадров точки"
            SearchPhase.HANDOFF -> "Цель обнаружена; переход к сопровождению"
            SearchPhase.COMPLETE -> "Обход 9 точек завершён; цель не обнаружена в ${search.emptyFrames} обработанных кадрах"
            SearchPhase.INCOMPLETE -> "Поиск не завершён: ${search.reason ?: "неизвестная причина"}"
        }
        Text("$phase · точек ${search.pointsCompleted}/9 · пустых кадров ${search.emptyFrames}", style = MaterialTheme.typography.bodySmall)
    }
    OutlinedButton(onClick = {
        model.beginFollowProfileImport()?.let { revision ->
            importRevision = revision
            importProfile.launch(arrayOf("text/plain", "application/octet-stream"))
        }
    }, enabled = importRevision == null,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Импортировать профиль FOLLOW") }
    follow.status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    Text("Профиль: ${follow.profileName ?: "не выбран"}", style = MaterialTheme.typography.bodySmall)
    Text(if (follow.profileIssues.isEmpty()) "Профиль применим" else "Движение заблокировано: ${follow.profileIssues.joinToString("; ")}",
        style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun PhysicalCenteringReadings(model: DjiAttitudeViewModel = viewModel()) {
    val state by model.centering.collectAsStateWithLifecycle()
    if (!state.running && state.reason == null) return
    val status = when {
        state.stopping -> "Завершаем обмен с DJI…"
        state.reason == CenteringStop.SOURCE_CHANGED -> "Камера остановлена или изменился её источник"
        state.reason != null -> checkNotNull(state.reason).label()
        state.hold == CenteringStop.TARGET_LOST -> "Поиск цели"
        state.hold == CenteringStop.CENTERED -> "По горизонтали в центре · ожидание кадра"
        state.steps.lastOrNull()?.number == state.completedSteps + 1 -> "Выполняется шаг"
        state.offsetPercent != null -> "Сопровождение"
        else -> "Ожидается свежий кадр"
    }
    val count = "шагов: ${state.completedSteps}"
    Text("DJI · $status · $count", style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.testTag("physical-centering-status").semantics { liveRegion = LiveRegionMode.Polite })
    state.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    state.offsetPercent?.let { Text("Смещение ${decimal(it)}%", style = MaterialTheme.typography.bodySmall) }
    state.captureToSignalMs?.let { Text("Экспозиция → сигнал ${decimal(it)} мс", style = MaterialTheme.typography.bodySmall) }
    state.frameAgeMs?.let { Text("Возраст при проверке ${decimal(it)} мс", style = MaterialTheme.typography.bodySmall) }
    for (step in state.steps.asReversed()) {
        val direction = if (step.direction == CenteringDirection.RIGHT) "вправо" else "влево"
        val movement = step.command.yawDelta?.let { "${decimal(it)}°" } ?: "не измерен"
        val verification = when {
            step.verified -> "стабилизировался"
            step.settled != null || step.recovered != null || !state.running -> "стабилизация не подтверждена"
            else -> "проверяется"
        }
        Text("Шаг ${step.number} $direction · WeAct ${step.command.transmission.lowercase()}",
            style = MaterialTheme.typography.bodySmall)
        Text("Команда DJI · ${step.command.confirmation}", style = MaterialTheme.typography.bodySmall)
        Text("Поворот yaw $movement · $verification", style = MaterialTheme.typography.bodySmall)
        val angles = listOfNotNull(
            step.before?.let { "до ${decimal(it)}°" },
            step.after?.let { "после ${decimal(it)}°" },
            step.settled?.let { "контроль ${decimal(it)}°" },
            step.recovered?.let { "после переподключения ${decimal(it)}°" },
        )
        if (angles.isNotEmpty()) Text("Yaw ${angles.joinToString(" · ")}", style = MaterialTheme.typography.bodySmall)
    }
}

private fun decimal(value: Double): String = String.format(Locale.getDefault(), "%.1f", value)
