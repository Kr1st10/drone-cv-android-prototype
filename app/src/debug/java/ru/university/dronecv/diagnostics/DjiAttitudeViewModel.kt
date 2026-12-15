package ru.university.dronecv.diagnostics

import ru.university.dronecv.follow.SdkSequenceOperation
import ru.university.dronecv.follow.SdkSequencePlan
import ru.university.dronecv.follow.DjiSequenceAllocator
import ru.university.dronecv.follow.processDjiSequenceAllocator
import android.app.Application
import android.os.SystemClock
import android.util.Log
import androidx.annotation.MainThread
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import ru.university.dronecv.camera.TargetStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import ru.university.dronecv.camera.YoloAnalysisKind
import ru.university.dronecv.camera.TrackingSampleKind
import ru.university.dronecv.follow.SearchRequest
import ru.university.dronecv.follow.SearchFrame
import ru.university.dronecv.follow.SearchVisionOutcome
import ru.university.dronecv.follow.SearchOutcomeKind
import ru.university.dronecv.follow.SearchStatus
import ru.university.dronecv.follow.SearchPhase
import ru.university.dronecv.camera.LiveController
import ru.university.dronecv.camera.LivePhase
import ru.university.dronecv.camera.TargetSignal
import ru.university.dronecv.follow.FollowSession
import ru.university.dronecv.follow.FollowState
import ru.university.dronecv.follow.searchMinimumRouteSeconds
import ru.university.dronecv.follow.PhysicalFollowProfile
import ru.university.dronecv.follow.geometryKey
import ru.university.dronecv.gimbal.DjiRsAttitudeExchange.Outcome
import ru.university.dronecv.gimbal.DjiRsAttitudeReader
import ru.university.dronecv.gimbal.DjiRsAttitudeReply
import ru.university.dronecv.weact.ClassicStreamProfile
import ru.university.dronecv.weact.GimbalNudge
import ru.university.dronecv.weact.NudgeAttitudeUnavailable
import ru.university.dronecv.weact.NudgeAxis
import ru.university.dronecv.weact.NudgeEvent
import ru.university.dronecv.weact.NudgePositionInvalid
import ru.university.dronecv.weact.NudgePositionRejected
import ru.university.dronecv.weact.NudgePositionTimeout
import ru.university.dronecv.weact.NudgeSample
import ru.university.dronecv.weact.SerialIo
import ru.university.dronecv.weact.SlcanAckTimeout
import ru.university.dronecv.weact.SlcanCommandRejected
import ru.university.dronecv.weact.SlcanCanTransmitUnconfirmed
import ru.university.dronecv.weact.SlcanDjiRsTransport
import ru.university.dronecv.weact.SlcanInvalidCanFrame
import ru.university.dronecv.weact.deltaFrom

private val profile = ClassicStreamProfile(bitrate = 1_000_000, txId = 0x223, rxId = 0x222)
private const val TIMEOUT_NS = 2_000_000_000L
private const val RECONNECT_TIMEOUT_MS = 10_000L
private const val RECONNECT_POLL_MS = 200L
private const val TAG = "DjiAttitude"
private const val CENTERING_TAG = "DjiCentering"

internal data class DjiAttitudeUi(
    val action: DjiAction? = null,
    val cancelling: Boolean = false,
    val firmware: String? = null,
    val status: String? = null,
    val turn: DjiTurnUi? = null,
    val framing: TurnFramingResult? = null,
)

internal enum class DjiAction(val progress: String, val sequenceOperation: SdkSequenceOperation) {
    READ("Читаем углы DJI…", SdkSequenceOperation.READ), TURN("Выполняем один поворот DJI…", SdkSequenceOperation.TURN),
    CENTER("Выполняется автоцентрирование DJI…", SdkSequenceOperation.CENTER),
}

internal data class DjiTurnUi(
    val transmission: String = "Не начата",
    val confirmation: String = "Не отправлена",
    val yawDelta: Double? = null,
)

internal data class BenchUi(val running: Boolean = false, val status: String? = null)
internal data class AutoBenchUi(val running: Boolean = false, val status: String? = null)
internal data class BenchRecordingUi(val running: Boolean = false, val snapshot: BenchMeasurementSnapshot? = null,
    val status: String? = null, val planar: Boolean = false)

internal data class PracticalUi(val evaluating: Boolean = false, val candidate: PracticalProfileCandidate? = null,
    val applied: Boolean = false, val status: String? = null,
    val planarCandidate: PlanarPracticalProfileCandidate? = null, val planarApplied: Boolean = false,
    val appliedPlanarCandidate: PlanarPracticalProfileCandidate? = null, val planarBankCount: Int = 0)

internal fun PracticalUi.invalidateAssessment(): PracticalUi = copy(evaluating = false, planarCandidate = null,
    candidate = if (applied) candidate else null, status = "Параметры изменились; оцените запись заново")

internal fun shouldFeedFollowAdapter(search: SearchRequest?, status: SearchStatus?): Boolean =
    search == null || status?.phase == SearchPhase.HANDOFF

internal data class FollowUi(
    val running: Boolean = false, val status: String? = null, val stopping: Boolean = false,
    val profileName: String? = null, val profileIssues: List<String> = listOf("Калибровочный пакет отсутствует"),
    val searchStatus: SearchStatus? = null,
)

internal class DjiAttitudeViewModel(
    application: Application,
    private val openWeAct: suspend () -> WeActConnection,
    private val nowNs: () -> Long = SystemClock::elapsedRealtimeNanos,
    initialSequence: Int? = null,
    private val reconnectTimeoutMs: Long = RECONNECT_TIMEOUT_MS,
    private val prepareWeAct: (suspend () -> PreparedWeAct)? = null,
    private val followPoseSource: BoundedFollowPoseSource = BoundedFollowPoseSource(),
    private val followProfileProvider: FollowProfileProvider = ImportedFollowProfileProvider(boundedSource = followPoseSource),
    testSequences: DjiSequenceAllocator? = null,
    checkpointDirectory: java.io.File = application.filesDir,
    checkpointWorker: java.util.concurrent.Executor = PracticalCheckpointWorker.executor,
) : AndroidViewModel(application) {
    constructor(application: Application) : this(application, AndroidWeActUsb(application)::open,
        prepareWeAct = AndroidWeActUsb(application)::prepare)

    private val mutableBench = MutableStateFlow(BenchUi())
    val bench = mutableBench.asStateFlow()
    private var benchPulse: BenchSpeedPulse? = null
    private val mutableBenchRecording = MutableStateFlow(BenchRecordingUi())
    val benchRecording = mutableBenchRecording.asStateFlow()
    @Volatile private var benchRecorder: BenchMeasurementRecorder? = null
    @Volatile private var autoBench: AutoBenchSeries? = null
    private val mutableAutoBench = MutableStateFlow(AutoBenchUi())
    val autoBenchState = mutableAutoBench.asStateFlow()
    private var benchRecordingEpoch = 0L
    private val mutableUi = MutableStateFlow(DjiAttitudeUi())
    val ui = mutableUi.asStateFlow()
    private val mutableCentering = MutableStateFlow(PhysicalCenteringUi())
    val centering = mutableCentering.asStateFlow()
    private val mutableFollow = MutableStateFlow(FollowProfileSelection.read(followProfileProvider).let { selection ->
        FollowUi(profileName = selection.packageData?.id, profileIssues = if (selection.profile == null)
            selection.issues.map { "${it.field}: ${it.detail}" } else listOf("Ожидаются метаданные экспозиции"))
    })
    val follow = mutableFollow.asStateFlow()
    private val mutablePractical = MutableStateFlow(PracticalUi())
    val practical = mutablePractical.asStateFlow()
    private val mutableLaunchSettings = MutableStateFlow(FollowLaunchSettingsState())
    val launchSettings = mutableLaunchSettings.asStateFlow()
    private val launchSettingsStore = FollowLaunchSettings(
        PracticalCheckpointWorker.executor,
        java.util.concurrent.Executor { task -> viewModelScope.launch(Dispatchers.Main.immediate) { task.run() } },
        read = { id -> application.getSharedPreferences("follow_launch_settings", 0).all[id] },
        write = { id, value -> application.getSharedPreferences("follow_launch_settings", 0).edit().putInt(id, value).commit() },
        publish = { mutableLaunchSettings.value = it },
    )
    private fun selectedPracticalId(): String? = mutablePractical.value.let { current ->
        if (!current.applied) null else if (current.planarApplied) current.appliedPlanarCandidate?.control?.id else current.candidate?.control?.id
    }
    @MainThread fun editLaunchSettings(transform: (FollowLaunchChoices) -> FollowLaunchChoices) {
        launchSettingsStore.edit(selectedPracticalId(), transform)
    }
    @Volatile private var practicalRevision = 0L
    private val checkpoint = CheckpointCoordinator(
        AndroidPracticalCheckpoint(java.io.File(checkpointDirectory, "practical-follow-profile.json")),
        checkpointWorker, java.util.concurrent.Executor { task -> viewModelScope.launch(Dispatchers.Main.immediate) { task.run() } })
    private var planarProfiles: List<PlanarPracticalProfileCandidate> = emptyList()
    private var planarBankReady = false
    private var planarBankFailed = false
    private var planarBankSaving = false
    private var planarAuto = false
    private var preferPlanarBank = true
    private val planarCheckpoint = CheckpointCoordinator(
        AndroidPlanarProfileBank(java.io.File(checkpointDirectory, "practical-follow-profile-bank.json"),
            java.io.File(checkpointDirectory, "practical-follow-profile-2d.json")),
        checkpointWorker, java.util.concurrent.Executor { task -> viewModelScope.launch(Dispatchers.Main.immediate) { task.run() } })
    init {
        viewModelScope.launch(Dispatchers.Main.immediate) {
            practical.collect { launchSettingsStore.select(selectedPracticalId()) }
        }
        checkpoint.load { result ->
            result.fold(onSuccess = { candidate ->
                if (candidate != null && practicalRevision == 0L) {
                    mutablePractical.value = PracticalUi(candidate = candidate, applied = true, status = "Сохранённый практический профиль восстановлен")
                    showPracticalSelection(candidate)
                }
            }, onFailure = { if (practicalRevision == 0L) mutablePractical.value = PracticalUi(status = "Не удалось восстановить практический профиль: ${it.message}") })
        }
        val planarRestoreRevision = practicalRevision
        planarCheckpoint.load { planar ->
            planar.fold(onSuccess = { profiles ->
                planarProfiles = profiles.orEmpty()
                planarBankReady = true
                if (preferPlanarBank && planarProfiles.isNotEmpty() && followSession == null) {
                    planarAuto = true
                    if (practicalRevision == planarRestoreRevision) {
                        practicalRevision++
                        mutablePractical.update { it.copy(applied = false, planarApplied = false, appliedPlanarCandidate = null,
                            status = "Профили 2D восстановлены; ожидается свежая геометрия камеры") }
                    }
                }
                mutablePractical.update { it.copy(planarBankCount = planarProfiles.size) }
            }, onFailure = { error ->
                planarBankReady = true; planarBankFailed = true; planarAuto = true
                mutablePractical.update { it.copy(applied = false, planarApplied = false, appliedPlanarCandidate = null,
                    status = "Банк профилей 2D не восстановлен: ${error.message}") }
            })
        }
    }
    private var practicalRuntime: PracticalGyroRuntime? = null
    private var followSession: FollowSession? = null
    private var followObservation: AutoCloseable? = null
    private var followExpiry: Job? = null
    private val sequenceAllocator = testSequences ?: initialSequence?.let { DjiSequenceAllocator(it) } ?: processDjiSequenceAllocator
    private var activeAttempt: Attempt? = null
    private var centeringJob: Job? = null
    @Volatile private var manualYawNs: Long? = null

    @MainThread
    fun startBenchRecording(controller: LiveController<*>?) {
        if (autoBench != null) return
        startBenchRecorder(controller, false)
    }

    @MainThread
    private fun startBenchRecorder(controller: LiveController<*>?, strict: Boolean, preservePractical: Boolean = false): Boolean {
        if (benchRecorder != null || benchPulse != null || followSession != null || activeAttempt != null || centeringJob != null) return false
        if (controller == null) { mutableBenchRecording.value = BenchRecordingUi(status = "Камера недоступна"); return false }
        val epoch = ++benchRecordingEpoch
        val recorder = BenchMeasurementRecorder(getApplication(), controller, strictSource = strict) {
            autoBench?.cancelled?.set(true)
            viewModelScope.launch(Dispatchers.Main) {
                if (epoch == benchRecordingEpoch && autoBench == null) finishBenchRecording("source_invalidated", force = true)
            }
        }
        val error = recorder.start()
        if (error != null) {
            recorder.close()
            mutableBenchRecording.value = BenchRecordingUi(status = error)
            return false
        }
        benchRecorder = recorder
        practicalRevision++
        if (!preservePractical) {
            mutablePractical.value = PracticalUi()
            clearSavedPractical()
            clearPracticalFollowDisplay()
        } else {
            mutablePractical.update { it.invalidateAssessment() }
        }
        mutableBenchRecording.value = BenchRecordingUi(running = true, status = "Идёт запись IMU и B; заранее выберите неподвижную цель и сохраняйте покой до и после импульсов")
        return true
    }

    @MainThread
    fun finishBenchRecording(reason: String = "operator", force: Boolean = false) {
        if (autoBench != null) { autoBench?.cancelled?.set(true); return }
        if (!force && benchPulse != null) return
        val recorder = benchRecorder ?: return
        benchRecorder = null
        benchRecordingEpoch++
        val snapshot = recorder.finish(reason)
        mutableBenchRecording.value = BenchRecordingUi(snapshot = snapshot,
            status = when (reason) {
                "source_invalidated" -> "Источник B изменился; неполная запись сохранена для диагностики"
                "operator" -> "Запись завершена; экспортируйте данные для анализа"
                else -> "Запись прервана; неполная запись сохранена для диагностики"
            })
    }

    @MainThread
    fun evaluatePractical(stillAndMountConfirmed: Boolean, travelDegrees: Double?, durationSeconds: Double?) {
        val snapshot = mutableBenchRecording.value.snapshot ?: return
        if (followSession != null || mutablePractical.value.evaluating) return
        if (mutableBenchRecording.value.planar) {
            mutablePractical.update { it.copy(status = "Для этой записи используйте оценку серии 2D") }; return
        }
        val travel = travelDegrees?.takeIf { it.isFinite() && it > 0 && it <= 180 } ?: run {
            mutablePractical.value = PracticalUi(status = "Укажите предел угла от 0 до 180°"); return
        }
        val duration = durationSeconds?.takeIf { it.isFinite() && it > 0 && it <= 60 } ?: run {
            mutablePractical.value = PracticalUi(status = "Укажите предел времени от 0 до 60 секунд"); return
        }
        val revision = ++practicalRevision
        clearSavedPractical()
        clearPracticalFollowDisplay()
        mutablePractical.value = PracticalUi(evaluating = true, status = "Проверяем запись…")
        viewModelScope.launch {
            val result = withContext(Dispatchers.Default) {
                val fit = fitBenchSeries(snapshot, stillAndMountConfirmed)
                if (fit.candidate == null) PracticalProfileResult(null, fit.issues) else {
                    val measured = fit.candidate
                    val operator = PracticalOperatorLimits(travel * Math.PI / 180, (duration * 1e9).toLong(),
                        measured.maxTestedSpeedTenths, measured.maxTestedSpeedTenths / 10.0, 0.25, 0.02, 0.04)
                    validatePracticalProfile(measured, practicalGeometryKey(measured.geometry), operator, stillAndMountConfirmed)
                }
            }
            if (revision != practicalRevision || mutableBenchRecording.value.snapshot !== snapshot) return@launch
            mutablePractical.value = PracticalUi(candidate = result.profile, status = result.profile?.let {
                "Кандидат измерен: ${it.measurement.pulses.size} импульсов, предел команды ${it.workspace.maxSpeedTenths / 10.0}°/с"
            } ?: "Запись отклонена: ${result.issues.joinToString()}")
        }
    }

    @MainThread fun clearPracticalCandidate() {
        if (followSession != null) return
        practicalRevision++
        mutablePractical.update { it.invalidateAssessment() }
    }

    @MainThread fun applyPractical() {
        if (followSession != null || !planarBankReady || planarBankFailed || planarBankSaving || mutablePractical.value.candidate == null) return
        practicalRevision++
        val candidate = checkNotNull(mutablePractical.value.candidate)
        planarAuto = false; preferPlanarBank = false
        mutablePractical.update { it.copy(applied = true, planarApplied = false, appliedPlanarCandidate = null, status = "Кандидат выбран; сохраняем профиль…") }
        showPracticalSelection(candidate)
        val expected = practicalRevision
        checkpoint.save(candidate) { result ->
            if (practicalRevision == expected) mutablePractical.update { state -> state.copy(status = result.fold(
                onSuccess = { "Практический профиль выбран и сохранён" },
                onFailure = { "Профиль выбран в памяти, но не сохранён: ${it.message}" })) }
        }
    }

    @MainThread fun evaluatePlanar(stillAndMountConfirmed: Boolean, travelDegrees: Double?, durationSeconds: Double?) {
        val snapshot = mutableBenchRecording.value.snapshot ?: return
        if (followSession != null || mutablePractical.value.evaluating) return
        val travel = travelDegrees?.takeIf { it.isFinite() && it > 0 && it <= 180 }
        val duration = durationSeconds?.takeIf { it.isFinite() && it > 0 && it <= 60 }
        if (travel == null || duration == null) {
            mutablePractical.update { it.copy(status = "Укажите предел угла 0…180° и времени 0…60 с") }; return
        }
        val revision = ++practicalRevision
        mutablePractical.update { it.copy(evaluating = true, status = "Проверяем серию 2D…") }
        viewModelScope.launch {
            val result = withContext(Dispatchers.Default) {
                val fit = fitPlanarBenchMeasurement(snapshot, stillAndMountConfirmed, stillAndMountConfirmed)
                val measured = fit.candidate
                if (measured == null) PlanarPracticalProfileResult(null, fit.issues) else {
                    val limits = PracticalOperatorLimits(travel * Math.PI / 180, (duration * 1e9).toLong(),
                        measured.maxTestedSpeedTenths, measured.maxTestedSpeedTenths / 10.0, 0.25, 0.02, 0.04)
                    validatePlanarPracticalProfile(measured, limits, stillAndMountConfirmed)
                }
            }
            if (revision != practicalRevision || mutableBenchRecording.value.snapshot !== snapshot) return@launch
            mutablePractical.update { it.copy(evaluating = false, planarCandidate = result.profile, status = result.profile?.let { p ->
                "2D: измерено ${p.measurement.pulses.size} импульсов, предел ${p.workspace.maxSpeedTenths / 10.0}°/с"
            } ?: "Серия 2D отклонена: ${result.issues.joinToString()}") }
        }
    }
    @MainThread fun applyPlanar() {
        if (followSession != null || !planarBankReady || planarBankFailed || planarBankSaving) return
        val candidate = mutablePractical.value.planarCandidate ?: return
        val updated = try { PlanarProfileBank.upsert(planarProfiles, candidate) } catch (_: IllegalArgumentException) {
            mutablePractical.update { it.copy(status = "Банк 2D заполнен или профиль неоднозначен") }; return
        }
        practicalRevision++
        planarBankSaving = true
        mutablePractical.update { it.copy(status = "Сохраняем профиль 2D…") }
        val expected = practicalRevision
        planarCheckpoint.save(updated) { result ->
            planarBankSaving = false
            result.fold(onSuccess = {
                planarProfiles = updated
                if (practicalRevision == expected) {
                    planarAuto = true; preferPlanarBank = true
                    mutablePractical.update { it.copy(applied = false, planarApplied = false, appliedPlanarCandidate = null) }
                }
                mutablePractical.update { it.copy(planarBankCount = updated.size,
                    status = if (practicalRevision == expected) "Профиль 2D сохранён; ожидается свежая геометрия" else it.status) }
            }, onFailure = { error -> if (practicalRevision == expected) mutablePractical.update { it.copy(status = "Профиль 2D не сохранён: ${error.message}") } })
        }
    }

    private fun showPracticalSelection(candidate: PracticalProfileCandidate) {
        mutableFollow.update { it.copy(profileName = candidate.control.id, profileIssues = listOf("Проверки выполнятся при запуске FOLLOW")) }
    }
    private fun clearPracticalFollowDisplay() {
        val selection = FollowProfileSelection.read(followProfileProvider)
        mutableFollow.update { it.copy(profileName = selection.packageData?.id, profileIssues = if (selection.profile == null)
            selection.issues.map { issue -> "${issue.field}: ${issue.detail}" } else listOf("Ожидаются метаданные экспозиции")) }
    }
    private fun clearSavedPractical() {
        val expected = practicalRevision
        checkpoint.clear { result -> result.exceptionOrNull()?.let { error ->
            if (practicalRevision == expected) mutablePractical.update { it.copy(status = "Не удалось удалить сохранённый профиль: ${error.message}") }
        } }
    }

    @MainThread
    fun startBenchPulse(yawTenths: Int?, durationMs: Int?, confirmed: Boolean) {
        if (autoBench != null || benchPulse != null || activeAttempt != null || centeringJob != null || followSession != null) return
        val request = try { BenchPulseRequest(requireNotNull(yawTenths), requireNotNull(durationMs)) }
            catch (_: IllegalArgumentException) { mutableBench.value = BenchUi(status = "Нужны скорость ±1…100 десятых градуса/с и длительность 1…250 мс"); return }
        if (!confirmed) { mutableBench.value = BenchUi(status = "Подтвердите условия стенда и независимую остановку"); return }
        val lease = processWeActLease.acquire() ?: run { mutableBench.value = BenchUi(status = processWeActLease.busyMessage()); return }
        val sequence = sequenceAllocator.reserve(4) ?: run { lease.close(); mutableBench.value = BenchUi(status = "Номера DJI SEQ исчерпаны"); return }
        val pulse = BenchSpeedPulse({ runBlocking { openWeAct().serial } }, profile, nowNs,
            { Log.i("DjiBench", it); AndroidWeActTrace.event("bench", it) })
        benchPulse = pulse
        mutableBench.value = BenchUi(true, "Идёт стендовый импульс; zero и покой контролируются отдельно")
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO + NonCancellable).launch {
            val result = pulse.run(request, sequence)
            if (result.releaseLease) lease.close() else lease.retainForFault(result.detail)
            withContext(Dispatchers.Main.immediate) {
                if (benchPulse === pulse) benchPulse = null
                mutableBench.value = BenchUi(false, result.detail)
            }
        }
    }

    @MainThread
    fun stopBenchPulse() { autoBench?.cancelled?.set(true); benchPulse?.cancelled?.set(true) }

    @MainThread
    fun startAutoBench(speed: Int?, duration: Int?, confirmed: Boolean, controller: LiveController<*>?, planar: Boolean = false) {
        if (autoBench != null || benchRecorder != null || benchPulse != null || activeAttempt != null || centeringJob != null || followSession != null) return
        if (speed == null || speed !in (if (planar) 2..300 else 1..100) || duration == null || duration !in 1..250 || !confirmed) {
            mutableAutoBench.value = AutoBenchUi(status = if (planar) "Введите скорость 2…300 и длительность 1…250 мс, подтвердите условия стенда" else "Введите скорость 1…100 и длительность 1…250 мс, подтвердите условия стенда")
            return
        }
        val lease = processWeActLease.acquire() ?: run { mutableAutoBench.value = AutoBenchUi(status = processWeActLease.busyMessage()); return }
        val sequences = sequenceAllocator.reserve(if (planar) 32 else 16) ?: run { lease.close(); mutableAutoBench.value = AutoBenchUi(status = "Номера DJI SEQ исчерпаны"); return }
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        fun event(detail: String) {
            val line = "time_ns=${nowNs()} event=$detail"
            Log.i("DjiBench", line); AndroidWeActTrace.event("bench", line)
        }
        lateinit var series: AutoBenchSeries
        series = AutoBenchSeries(cancelled, nowNs,
            { ns -> Thread.sleep(ns / 1_000_000L, (ns % 1_000_000L).toInt()) },
            { benchRecorder?.sourceFresh(nowNs()) == true },
            { request, range ->
                BenchSpeedPulse({ runBlocking { openWeAct().serial } }, profile, nowNs,
                    { line -> Log.i("DjiBench", line); AndroidWeActTrace.event("bench", line) }, cancelled = cancelled,
                    sourceValid = { benchRecorder?.sourceFresh(nowNs()) == true }).run(request, range)
            }, ::event, progress = { step ->
                viewModelScope.launch(Dispatchers.Main.immediate) {
                    if (autoBench === series) mutableAutoBench.value = AutoBenchUi(true, when (step) {
                        is AutoBenchProgress.Waiting -> if (step.nextPulse == null) "Завершающий покой: ${step.seconds} с"
                            else "Покой: ${step.seconds} с до импульса ${step.nextPulse}/${if (planar) 8 else 4}"
                        is AutoBenchProgress.Pulse -> "Импульс ${step.index}/${if (planar) 8 else 4}"
                    })
                }
            })
        autoBench = series
        if (!startBenchRecorder(controller, true, preservePractical = planar)) { autoBench = null; lease.close(); mutableAutoBench.value = AutoBenchUi(status = "Не удалось начать запись B и IMU"); return }
        mutableAutoBench.value = AutoBenchUi(true, "Идёт автосерия; держите установку неподвижно")
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO + NonCancellable).launch {
            val result = if (planar) series.runPlanar(speed, duration, sequences) else series.run(speed, duration, sequences)
            withContext(Dispatchers.Main.immediate) {
                var closeError: Throwable? = null
                if (autoBench === series) {
                    val recorder = benchRecorder
                    var snapshot: BenchMeasurementSnapshot? = null
                    if (result.success && !cancelled.get()) controller?.withActiveCenteringSource {
                        if (!cancelled.get()) {
                            snapshot = recorder?.sealAutoIfFresh(nowNs())
                        }
                    }
                    val initiallyCompleted = snapshot != null
                    if (snapshot == null) snapshot = recorder?.sealAutoAborted()
                    closeError = recorder?.cleanup()
                    val completed = initiallyCompleted && closeError == null
                    if (!completed) snapshot = snapshot?.copy(endReason = "auto_aborted")
                    autoBench = null; benchRecorder = null; benchRecordingEpoch++
                    mutableBenchRecording.value = BenchRecordingUi(snapshot = snapshot,
                        status = if (completed) "Запись завершена; экспортируйте данные для анализа" else "Запись прервана; неполная запись сохранена для диагностики",
                        planar = planar)
                    mutableAutoBench.value = AutoBenchUi(false, if (completed) result.detail else
                        if (closeError != null) "Автосерия прервана: ошибка закрытия записи" else if (result.success) "Автосерия прервана: источник B недоступен или операция остановлена" else result.detail)
                    try { event("series_end success=$completed release_lease=${result.releaseLease && closeError == null} cancelled=${cancelled.get()} reason=${if (closeError != null) "recorder_close_failed" else if (initiallyCompleted) "complete" else if (result.success) "source_unavailable" else result.reason}") } catch (_: Exception) { }
                }
                if (result.releaseLease && closeError == null) lease.close() else lease.retainForFault(if (closeError != null) "Ошибка закрытия записи: ${closeError?.javaClass?.simpleName}" else result.detail)
            }
        }
    }

    @MainThread
    fun readOnce() = start(DjiAction.READ)

    @MainThread
    fun turnOnce() = start(DjiAction.TURN)

    @MainThread
    fun turnOnce(controller: LiveController<*>, frames: DiagnosticFrames) = start(DjiAction.TURN, controller, frames)

    @MainThread
    fun beginFollowProfileImport(): Long? {
        if (!planarBankReady || planarBankFailed || planarBankSaving) return null
        practicalRevision++
        planarAuto = false; preferPlanarBank = false
        mutablePractical.update { it.copy(applied = false) }
        clearSavedPractical()
        if (followSession != null) stopFollow("Профиль изменён")
        val provider = followProfileProvider as? ImportedFollowProfileProvider ?: return null
        val revision = provider.beginImport()
        mutableFollow.update { it.copy(profileName = null, profileIssues = listOf("Выбор файла профиля…")) }
        return revision
    }

    @MainThread
    fun finishFollowProfileImport(uri: android.net.Uri?, revision: Long) {
        val provider = followProfileProvider as? ImportedFollowProfileProvider ?: return
        if (provider.revision() != revision) return
        if (uri == null) {
            if (provider.failImport(revision)) mutableFollow.update { it.copy(profileIssues = listOf("Выбор профиля отменён")) }
            return
        }
        mutableFollow.update { it.copy(profileIssues = listOf("Загрузка профиля…")) }
        viewModelScope.launch {
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val input = getApplication<Application>().contentResolver.openInputStream(uri) ?: error("Файл недоступен")
                    val bytes = input.use {
                        val output = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = it.read(buffer)
                            if (count < 0) break
                            require(output.size() + count <= 262_144) { "Файл больше 256 КиБ" }
                            output.write(buffer, 0, count)
                        }
                        output.toByteArray()
                    }
                    val decoder = Charsets.UTF_8.newDecoder()
                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    FollowPackageFile.parse(decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString())
                }
            }
            result.fold(onSuccess = { pkg ->
                if (provider.completeImport(revision, pkg)) {
                    val selected = FollowProfileSelection.read(provider)
                    mutableFollow.update { it.copy(profileName = pkg.id, profileIssues = if (selected.profile == null)
                        selected.issues.map { issue -> "${issue.field}: ${issue.detail}" }
                        else listOf("Ожидаются метаданные экспозиции и подтверждённая поза")) }
                }
            }, onFailure = { error ->
                if (provider.failImport(revision)) mutableFollow.update {
                    it.copy(profileName = null, profileIssues = listOf("Не удалось загрузить пакет: ${error.message}"))
                }
            })
        }
    }

    /** Called on main from the camera screen; never starts a session or opens transport. */
    @MainThread fun refreshPlanarSelection(controller: LiveController<*>) {
        if (!planarBankReady || planarBankFailed || !planarAuto || planarBankSaving || benchRecorder != null || benchPulse != null || mutablePractical.value.evaluating) return
        val frame = controller.currentCenteringExposure(nowNs())
        val next = PlanarProfileBank.select(planarProfiles, frame)
        val current = mutablePractical.value.appliedPlanarCandidate.takeIf { mutablePractical.value.planarApplied }
        if (followSession != null) {
            if (frame != null && next?.control?.id != current?.control?.id) stopFollow("Геометрия камеры изменилась; сеанс остановлен")
            return
        }
        if (next?.control?.id == current?.control?.id && mutablePractical.value.applied == (next != null)) return
        practicalRevision++
        mutablePractical.update { it.copy(applied = next != null, planarApplied = next != null, appliedPlanarCandidate = next,
            planarBankCount = planarProfiles.size,
            status = if (frame == null) "Ожидается свежая геометрия камеры" else if (next == null) "Нет профиля 2D для геометрии камеры" else "Профиль 2D выбран по геометрии камеры") }
        mutableFollow.update { it.copy(profileName = next?.control?.id,
            profileIssues = if (frame == null) listOf("Ожидается свежий кадр камеры") else if (next == null) listOf("Нет профиля 2D для геометрии камеры") else emptyList()) }
    }

    @MainThread
    fun startFollow(controller: LiveController<*>, practicalConfirmed: Boolean = false,
        durationPolicy: FollowDurationPolicy = FollowDurationPolicy.PROFILE_LIMIT,
        anglePolicy: FollowAnglePolicy = FollowAnglePolicy.PROFILE_LIMIT,
        fasterResponse: Boolean = false, searchRequest: SearchRequest? = null) {
        if (activeAttempt != null || centeringJob != null || followSession != null || benchRecorder != null || benchPulse != null) return
        if (!planarBankReady || planarBankSaving || planarBankFailed) {
            mutableFollow.update { it.copy(status = "Банк профилей 2D недоступен или загружается") }; return
        }
        refreshPlanarSelection(controller)
        if (planarAuto && (!mutablePractical.value.planarApplied || mutablePractical.value.appliedPlanarCandidate == null)) {
            mutableFollow.update { it.copy(status = "Нет профиля 2D для свежей геометрии камеры") }; return
        }
        if (mutablePractical.value.applied &&
            (!launchSettingsStore.state.loaded || launchSettingsStore.state.profileId != selectedPracticalId())) {
            mutableFollow.update { it.copy(status = "Настройки профиля ещё загружаются") }; return
        }
        if (mutablePractical.value.applied && !practicalConfirmed) {
            mutableFollow.update { it.copy(status = "Подтвердите крепление и рабочее пространство для выбранного профиля") }; return
        }
        var source: LiveController.SimulationSource? = null
        controller.withActiveCenteringSource { if (it.tracking) source = it }
        val selected = source
        if (selected == null) {
            mutableFollow.update { it.copy(status = "Для сопровождения включите режим B: YOLO + LK") }
            return
        }
        val profileLease = FollowProfileLease(followProfileProvider)
        val selection = profileLease.selection
        val followProfile = selection.profile
        val selectedPractical = mutablePractical.value
        val planarCandidate = selectedPractical.appliedPlanarCandidate.takeIf { selectedPractical.applied && selectedPractical.planarApplied }
        val practicalCandidate = selectedPractical.candidate.takeIf { selectedPractical.applied && !selectedPractical.planarApplied }
        if (searchRequest != null && (planarCandidate == null || !searchRequest.rightDeg.isFinite() || !searchRequest.upDeg.isFinite() || kotlin.math.abs(searchRequest.rightDeg) > 180 || kotlin.math.abs(searchRequest.upDeg) > 60)) {
            mutableFollow.update { it.copy(status = "Для поиска нужен выбранный 2D-профиль и углы: вправо ±180°, вверх ±60°") }; return
        }
        if (searchRequest != null && planarCandidate != null) {
            val minimumPathDeg = 47.0 + kotlin.math.hypot(searchRequest.rightDeg, searchRequest.upDeg)
            val estimatedSeconds = searchMinimumRouteSeconds(searchRequest, planarCandidate.control.maxSpeed)
            if (durationPolicy == FollowDurationPolicy.PROFILE_LIMIT && planarCandidate.workspace.maxDurationNs / 1e9 < estimatedSeconds) {
                mutableFollow.update { it.copy(status = "Поиск не запущен: предел времени меньше расчётных ${"%.1f".format(estimatedSeconds)} с для номинального маршрута и остановок. Разгон и инференс требуют дополнительного времени.") }; return
            }
            if (anglePolicy == FollowAnglePolicy.PROFILE_LIMIT && Math.toDegrees(planarCandidate.workspace.maxTravelRad) < minimumPathDeg) {
                mutableFollow.update { it.copy(status = "Поиск не запущен: предел угла меньше приблизительного пути ${"%.1f".format(minimumPathDeg)}° без резерва остановки. Измените ограничение явно или используйте подходящий профиль.") }; return
            }
        }
        val practicalControl = planarCandidate?.control ?: practicalCandidate?.control
        val practicalWorkspace = planarCandidate?.workspace ?: practicalCandidate?.workspace
        val sessionControl = practicalControl?.let { effectivePracticalFollowControl(it, fasterResponse) }
        val sessionPracticalRevision = practicalRevision
        val latestCapture = java.util.concurrent.atomic.AtomicLong(0L)
        fun changed() = if (practicalControl != null) practicalRevision != sessionPracticalRevision else profileLease.changed()
        fun issues(): List<String> {
            if (changed()) return listOf(profileLease.failureIssue()?.detail ?: "Профиль изменился; запустите сеанс заново")
            if (practicalControl != null) return sessionPracticalIssue(practicalRuntime, selected.id, latestCapture.get(), nowNs())
            if (followProfile == null) return selection.issues.map { "${it.field}: ${it.detail}" }
            val capture = latestCapture.get()
            val snapshot = profileLease.snapshot(selected.id, capture)
            profileLease.failureIssue()?.let { return listOf(it.detail) }
            if (snapshot != null && snapshot.source != selected.id) return listOf("Источник метаданных не совпадает с камерой")
            return followProfile.checkApplicability(snapshot, capture, nowNs()).map { "${it.field}: ${it.detail}" }
        }
        fun updateProfileUi() {
            val reasons = issues()
            mutableFollow.update { it.copy(profileName = practicalControl?.id ?: selection.packageData?.id, profileIssues = reasons) }
        }
        val lease = processWeActLease.acquire()
        if (lease == null) {
            mutableFollow.value = FollowUi(status = processWeActLease.busyMessage(), profileName = selection.packageData?.id,
                profileIssues = issues())
            return
        }
        val sessionHolder = AtomicReference<FollowSession?>(null)
        if (practicalControl != null) {
            val detail = "mode=${if (planarCandidate != null) "planar" else "yaw"} effective_lambda=${checkNotNull(sessionControl).lambda} max_speed=${sessionControl.maxSpeed} max_acceleration=${sessionControl.maxAcceleration} angle_policy=$anglePolicy duration_policy=$durationPolicy profile_travel_rad=${checkNotNull(practicalWorkspace).maxTravelRad} profile_duration_ns=${checkNotNull(practicalWorkspace).maxDurationNs}"
            val line = "time_ns=${nowNs()} event=practical_start $detail"
            Log.i("DjiFollow", line)
            AndroidWeActTrace.event("follow", line)
        }
        val runtime = if (practicalControl != null) try {
            val onInvalid: (String) -> Unit = { reason ->
                sessionHolder.get()?.stop()
                viewModelScope.launch(Dispatchers.Main) {
                    if (followSession === sessionHolder.get()) stopFollow("IMU: ${practicalReasonText(reason)}")
                }
            }
            if (planarCandidate != null) PracticalGyroRuntime(getApplication(), planarCandidate, selected.id,
                sessionPracticalRevision.coerceAtLeast(1), durationPolicy, anglePolicy, onInvalid)
            else PracticalGyroRuntime(getApplication(), checkNotNull(practicalCandidate), selected.id,
                sessionPracticalRevision.coerceAtLeast(1), durationPolicy, anglePolicy, onInvalid)
        } catch (_: IllegalArgumentException) {
            lease.close(); mutableFollow.update { it.copy(status = "Предел угла слишком мал для резерва остановки") }; return
        } else null
        val runtimeError = runtime?.start()
        if (runtimeError != null) { runtime?.close(); lease.close(); mutableFollow.update { it.copy(status = "IMU: $runtimeError") }; return }
        practicalRuntime = runtime
        val session = try {
            if (practicalControl == null) FollowSession.physical(nowNs, serialFactory = { runBlocking { openWeAct().serial } }, profile = followProfile,
                sequences = sequenceAllocator, applicability = { requestedCapture ->
                    if (changed()) null else profileLease.snapshot(selected.id, requestedCapture)
                }, log = { Log.i("DjiFollow", it); AndroidWeActTrace.event("follow", it) },
                onPose = { source, sample -> followPoseSource.publish(source, sample.receivedNs,
                    sample.angles.yawDegrees, sample.angles.pitchDegrees, sample.angles.rollDegrees) }, clearPose = followPoseSource::clear)
            else FollowSession.practical(nowNs, serialFactory = { runBlocking { openWeAct().serial } },
                authorization = ru.university.dronecv.follow.PracticalFollowAuthorization(checkNotNull(sessionControl),
                    ru.university.dronecv.follow.FollowTransportConfig(1_000_000, 0x223, 0x222, 50, 80_000_000, 1_000_000_000, 80_000_000)) { source, capture, now ->
                    if (changed()) "profile_changed" else runtime?.check(source, capture, now) ?: if (runtime == null) "gyro_unavailable" else null
                }, sequences = sequenceAllocator, log = { Log.i("DjiFollow", it); AndroidWeActTrace.event("follow", it) })
        } catch (error: Throwable) {
            runtime?.close(); practicalRuntime = null; lease.close(); throw error
        }
        sessionHolder.set(session)
        session.closeCompletion.whenComplete { _, error -> if (error == null) lease.close() }
        followSession = session
        if (searchRequest != null && !session.startSearch(searchRequest, selected.id) { now -> runtime?.isQuietForSearch(now) == true }) {
            stopFollow("Поиск недоступен: проверьте профиль и направление")
            return
        }
        val profileNotice = if (followProfile == null && practicalControl == null) ". Нет проверенного профиля: движение запрещено" else ""
        mutableFollow.value = FollowUi(true, if (searchRequest != null) "Подготовка поиска" else "Ожидается цель B$profileNotice", profileName = practicalControl?.id ?: selection.packageData?.id,
            profileIssues = issues())
        fun followStatus(normal: String) {
            val status = when (session.current().state) {
                FollowState.FAULT -> "Ошибка обмена DJI; новые операции заблокированы"
                FollowState.HOLD -> "Удержание центра$profileNotice"
                FollowState.FOLLOW -> "Сопровождение$profileNotice"
                else -> normal
            }
            mutableFollow.update { if (it.stopping) it else it.copy(status = status) }
        }
        val geometryStopped = java.util.concurrent.atomic.AtomicBoolean(false)
        val adapter = FollowBAdapter(selected.id, nowNs,
            start = { if (changed() || geometryStopped.get()) session.current() else session.start(sessionControl ?: followProfile?.profile, it) },
            observe = { value, revision ->
                latestCapture.set(value.captureNs)
                session.observe(value, revision)
                updateProfileUi()
                followStatus("Цель B наблюдается$profileNotice")
            },
            invalidate = { revision ->
                latestCapture.set(0L)
                session.invalidate(revision)
                followStatus("Цель B потеряна; ожидание новой подтверждённой рамки$profileNotice")
            },
            geometry = { capture ->
                if (practicalControl != null) {
                    val frame = ru.university.dronecv.camera.ExposureEvidenceStore.get(selected.id, capture)
                    frame?.let(::practicalGeometryKey)
                } else profileLease.snapshot(selected.id, capture)?.takeIf {
                    it.source == selected.id && it.captureNs == capture
                }?.installation?.geometryKey()
            }, captureAfterNs = session::followCaptureBarrierNs,
            visualLoss = { latestCapture.set(0L); session.invalidate(it, visualLoss = true) },
            candidateCapture = { latestCapture.set(it) },
            onGeometryChange = {
                geometryStopped.set(true)
                viewModelScope.launch(Dispatchers.Main) {
                    if (followSession === session) stopFollow("Геометрия камеры изменилась; сеанс остановлен")
                }
            })
        val subscription = controller.observePhysicalCentering(
            yolo = {}, lk = { signal ->
                if (searchRequest != null && signal?.kind == TrackingSampleKind.FRAME) {
                    val observation = signal.observation
                    val capture = observation.stamp.captureNs
                    if (capture != null) {
                        latestCapture.set(capture)
                        val geometry = ru.university.dronecv.camera.ExposureEvidenceStore.get(selected.id, capture)?.let(::practicalGeometryKey) ?: ""
                        session.observeSearchFrame(SearchFrame(observation.key.source, observation.key.generation,
                            observation.key.sequence, capture, signal.dispatchNs, geometry,
                            observation.stamp.timingIssue(signal.dispatchNs) == null))
                    }
                }
                if (shouldFeedFollowAdapter(searchRequest, session.searchStatus())) adapter.accept(signal)
            },
            onYoloOutcome = { outcome ->
                if (searchRequest != null) {
                    val capture = outcome.stamp.captureNs
                    if (capture != null) {
                        val geometry = ru.university.dronecv.camera.ExposureEvidenceStore.get(selected.id, capture)?.let(::practicalGeometryKey) ?: ""
                        val kind = if (outcome.stamp.timingIssue(outcome.completedNs) != null) SearchOutcomeKind.ERROR else when (outcome.kind) {
                            YoloAnalysisKind.SUCCESS -> if (outcome.hasDrone) SearchOutcomeKind.HIT else SearchOutcomeKind.EMPTY
                            YoloAnalysisKind.ERROR -> SearchOutcomeKind.ERROR
                            YoloAnalysisKind.DISCARDED -> SearchOutcomeKind.DISCARDED
                        }
                        session.observeSearchYolo(SearchVisionOutcome(outcome.key.source, outcome.key.generation,
                            outcome.key.sequence, capture, outcome.completedNs, kind, geometry))
                    }
                }
            },
            onInvalidated = {
                adapter.lost(hard = true)
                viewModelScope.launch { if (followSession === session) stopFollow("Камера остановлена или изменился источник") }
            })
        if (subscription == null || subscription.first != selected) {
            subscription?.second?.close()
            stopFollow("Источник B недоступен или занят")
            return
        }
        followObservation = subscription.second
        followExpiry = viewModelScope.launch {
            var profileChangeRevoked = false
            while (true) {
                delay(25)
                if (!controller.withSimulationSource(selected) {
                    if (shouldFeedFollowAdapter(searchRequest, session.searchStatus())) adapter.expire()
                }) break
                if (changed() && !profileChangeRevoked) {
                    profileChangeRevoked = true
                    controller.withSimulationSource(selected) { adapter.lost(hard = true) }
                }
                updateProfileUi()
                if (searchRequest != null) {
                    val status = session.searchStatus()
                    val displayStatus = if (status?.phase == SearchPhase.HANDOFF &&
                        session.current().state in setOf(FollowState.FOLLOW, FollowState.HOLD)) null else status
                    mutableFollow.update { it.copy(searchStatus = displayStatus) }
                    if (status?.phase == SearchPhase.COMPLETE || status?.phase == SearchPhase.INCOMPLETE) {
                        val message = if (status.phase == SearchPhase.COMPLETE)
                            "Обход 9 точек завершён; цель не обнаружена в ${status.emptyFrames} обработанных кадрах"
                        else "Поиск не завершён: ${status.reason ?: "неизвестная причина"}"
                        stopFollow(message); break
                    }
                }
                val practicalReason = session.practicalFailureReason()
                if (practicalReason != null) { stopFollow("IMU/геометрия: ${practicalReasonText(practicalReason)}"); break }
                if (session.current().state == FollowState.FAULT) followStatus("")
            }
        }
    }

    @MainThread
    fun stopFollow(status: String = "Сопровождение остановлено") {
        if ((followProfileProvider as? ImportedFollowProfileProvider)?.cancelPending() == true) {
            mutableFollow.update { it.copy(profileName = null, profileIssues = listOf("Загрузка профиля отменена")) }
        }
        val session = followSession ?: return
        if (mutableFollow.value.stopping) return
        mutableFollow.update { it.copy(stopping = true, status = "Завершаем сеанс сопровождения…") }
        followExpiry?.cancel()
        followExpiry = null
        followObservation?.close()
        followObservation = null
        session.stop()
        practicalRuntime?.close(); practicalRuntime = null
        session.close()
        session.closeCompletion.whenComplete { _, error ->
            viewModelScope.launch {
                if (followSession === session) {
                    if (error == null) {
                        followSession = null
                        mutableFollow.update { it.copy(running = false, stopping = false, status = status,
                            profileIssues = listOf(status)) }
                    } else {
                        mutableFollow.update { it.copy(running = true, stopping = true,
                            status = "Ошибка сеанса WeAct; новые операции недоступны") }
                    }
                }
            }
        }
    }

    override fun onCleared() {
        stopBenchPulse()
        stopFollow("Сопровождение остановлено")
        finishBenchRecording("viewmodel_cleared", force = true)
        super.onCleared()
    }

    @MainThread
    fun cancelTurn() {
        val attempt = activeAttempt ?: return
        if (attempt.action != DjiAction.TURN || !attempt.cancelAdmission()) return
        mutableUi.update { it.copy(cancelling = true) }
        attempt.job.cancel()
    }

    @MainThread
    fun startCentering(controller: LiveController<*>, lifecycle: Lifecycle? = null) {
        if (activeAttempt != null || centeringJob != null || followSession != null || benchRecorder != null || benchPulse != null) return
        val lease = processWeActLease.acquire()
        if (lease == null) {
            mutableCentering.value = PhysicalCenteringUi(reason = CenteringStop.ERROR, detail = processWeActLease.busyMessage())
            return
        }
        val manualUi = mutableUi.value
        val startNs = nowNs()
        mutableUi.value = DjiAttitudeUi(action = DjiAction.CENTER)
        mutableCentering.value = PhysicalCenteringUi(running = true)
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val session = checkNotNull(currentCoroutineContext()[Job])
            val frames = Channel<TargetSignal>(Channel.CONFLATED)
            val port = CenteringPort()
            // The observer and the final USB admission both run under the controller's source lock.
            var latestObservation: TargetSignal? = null
            var lastUnsafe: TargetSignal? = null
            var selectedSource: LiveController.SimulationSource? = null
            val lossRevision = AtomicLong(0)
            val frameRevisions = ConcurrentHashMap<TargetSignal, Long>()
            val frameDeadlines = ConcurrentHashMap<TargetSignal, Long>()
            var lastLossNs = startNs
            var wasUsable = false
            var trackId: Long? = null
            var lastUsableUntil = 0L
            var needsNewConfirmation = false
            var reason = CenteringStop.SOURCE_CHANGED
            var observation: AutoCloseable? = null
            var expiryWatcher: Job? = null
            val permissionPending = AtomicBoolean(false)
            val pausedForPermission = AtomicBoolean(false)
            val reactivated = AtomicBoolean(false)
            val preparation = controller.watchYoloPreparation { event ->
                val allowed = when (event) {
                    "activity_paused" -> {
                        if (permissionPending.get() || pausedForPermission.get()) {
                            pausedForPermission.set(true)
                            true
                        } else false
                    }
                    "camera_rebind", "camera_interrupted_or_rebound" -> pausedForPermission.get() && !reactivated.get()
                    "camera_source_activation" -> pausedForPermission.get() && reactivated.compareAndSet(false, true)
                    else -> false
                }
                if (!allowed) session.cancel(CenteringCancelled(CenteringStop.SOURCE_CHANGED))
            }
            try {
                if (preparation != null) {
                    val opening = Attempt(DjiAction.CENTER) { }
                    withContext(Dispatchers.IO + UsbPermissionNotice { active ->
                        permissionPending.set(active)
                        mutableCentering.update { it.copy(detail = if (active) "Подтвердите доступ к WeAct в Android" else null) }
                    }) {
                        if (prepareWeAct != null) {
                            val prepared = prepareWeAct.invoke()
                            port.openSerial = prepared.openInitial
                            port.reopen = prepared.reopenAfterDetach
                        } else {
                            port.opened = openTransport(opening) {
                                val connection = openWeAct()
                                port.reopen = connection.reopenAfterDetach
                                connection.serial
                            }
                        }
                    }
                    suspend fun subscribeToCamera(): Long {
                        var subscribedAt = 0L
                        observation = null
                        while (frames.tryReceive().isSuccess) { }
                        latestObservation = null
                        lastUnsafe = null
                        while (observation == null) {
                            lifecycle?.currentStateFlow?.first { it.isAtLeast(Lifecycle.State.RESUMED) }
                            controller.state.first { it.phase == LivePhase.RUNNING || it.phase == LivePhase.ERROR }
                            session.ensureActive()
                            if (controller.state.value.phase == LivePhase.ERROR) throw CenteringCancelled(CenteringStop.SOURCE_CHANGED)
                            controller.withActiveCenteringSource { activeSource ->
                                subscribedAt = nowNs()
                                selectedSource = activeSource
                                val subscription = controller.observePhysicalCentering(
                                    yolo = { frame ->
                                        latestObservation = frame
                                        if (frame.center == null && frame.timingIssue == null &&
                                            (frame.stamp.captureNs ?: 0L) > subscribedAt) {
                                            session.cancel(CenteringCancelled(CenteringStop.TARGET_LOST))
                                        }
                                        if (frame.center == null || frame.centeringIssue(startNs, nowNs(), PHYSICAL_CENTERING_POLICY.maxFrameAgeMs)?.stop != null) {
                                            lastUnsafe = frame
                                        }
                                        if (frames.trySend(frame).isFailure) session.cancel(CenteringCancelled(CenteringStop.FRAME_OVERFLOW))
                                    },
                                    lk = { signal ->
                                        val now = nowNs()
                                        if (wasUsable && now >= lastUsableUntil) {
                                            lossRevision.incrementAndGet()
                                            lastLossNs = now
                                            wasUsable = false
                                            trackId = null
                                            needsNewConfirmation = true
                                        }
                                        val converted = signal?.let { simulationFrame(it, activeSource.confirmationTtlNs) }
                                        val candidate = converted?.first
                                        val id = signal?.observation?.trackId
                                        val usable = id != null && candidate?.center != null && converted.second > now &&
                                            candidate.centeringIssue(subscribedAt, now, 250L) == null &&
                                            (candidate.stamp.captureNs ?: 0L) > lastLossNs &&
                                            (!needsNewConfirmation || (signal.observation.lastYoloStamp?.captureNs ?: 0L) > lastLossNs)
                                        if (!usable || (wasUsable && id != trackId)) {
                                            if (wasUsable) {
                                                lossRevision.incrementAndGet(); lastLossNs = now; needsNewConfirmation = true
                                                Log.i(CENTERING_TAG, "state=target_lost source=${activeSource.id} track_id=$trackId frame=${candidate?.frameId} revision=${lossRevision.get()}")
                                            }
                                            wasUsable = false
                                            trackId = null
                                            mutableCentering.update { it.copy(hold = CenteringStop.TARGET_LOST, offsetPercent = null, frameAgeMs = null) }
                                        }
                                        if (usable && (!wasUsable && (candidate!!.stamp.captureNs ?: 0L) <= lastLossNs)) return@observePhysicalCentering
                                        if (usable) {
                                            wasUsable = true
                                            needsNewConfirmation = false
                                            trackId = id
                                            val frame = checkNotNull(candidate)
                                            lastUsableUntil = minOf(checkNotNull(converted).second, checkNotNull(frame.stamp.captureNs) + 250_000_000L)
                                            latestObservation = frame
                                            if (frameRevisions.size > 1024) { frameRevisions.clear(); frameDeadlines.clear() }
                                            frameRevisions[frame] = lossRevision.get()
                                            frameDeadlines[frame] = checkNotNull(converted).second
                                            Log.i(CENTERING_TAG, "source=yolo_lk source_id=${frame.sourceId} generation=${signal.observation.key.generation} track_id=$id frame=${frame.frameId} frame_age_ms=${frame.stamp.ageAt(now)} yolo_age_ms=${signal.confirmationAgeMs} offset_percent=${frame.horizontalOffsetPercent} revision=${lossRevision.get()}")
                                            if (frames.trySend(frame).isFailure) session.cancel(CenteringCancelled(CenteringStop.FRAME_OVERFLOW))
                                        }
                                    },
                                    onInvalidated = {
                                        if (pausedForPermission.get()) mutableCentering.update { it.copy(ready = false) }
                                        else session.cancel(CenteringCancelled(CenteringStop.SOURCE_CHANGED))
                                    },
                                )
                                observation = subscription?.second
                                if (observation != null) {
                                    pausedForPermission.set(false)
                                    reactivated.set(false)
                                    mutableCentering.update { it.copy(ready = true) }
                                }
                            }
                            if (observation == null) {
                                if (controller.withActiveCenteringSource {}) throw CenteringCancelled(CenteringStop.SOURCE_BUSY)
                                delay(25)
                            }
                        }
                        return subscribedAt
                    }
                    val readyNs = subscribeToCamera()
                    val source = checkNotNull(selectedSource)
                    if (source.tracking) expiryWatcher = launch {
                        while (true) {
                            delay(25)
                            val current = selectedSource ?: continue
                            controller.withSimulationSource(current) {
                                val now = nowNs()
                                if (wasUsable && now >= lastUsableUntil) {
                                    lossRevision.incrementAndGet()
                                    lastLossNs = now
                                    wasUsable = false
                                    trackId = null
                                    needsNewConfirmation = true
                                    mutableCentering.update { it.copy(hold = CenteringStop.TARGET_LOST, offsetPercent = null, frameAgeMs = null) }
                                    Log.i(CENTERING_TAG, "state=target_lost reason=expired source=${current.id} revision=${lossRevision.get()}")
                                }
                            }
                        }
                    }
                    val policy = if (source.tracking) PHYSICAL_CENTERING_POLICY.copy(maxFrameAgeMs = 250, frameTimeoutMs = 250,
                        stopOnInvalidFrame = false, waitOnLoss = true, progressGuard = true) else PHYSICAL_CENTERING_POLICY
                    reason = runCenteringLoop(frames, readyNs, policy, nowNs, { frame, after, issue ->
                        if (source.tracking && issue != null && issue != CenteringFrameIssue.EARLY) {
                            mutableCentering.update { it.copy(hold = CenteringStop.TARGET_LOST, offsetPercent = null) }
                        } else recordFrame(frame, after, issue)
                    },
                        onHold = { hold ->
                            if (mutableCentering.value.hold != hold) Log.i(CENTERING_TAG, "state=${hold.code} source=${source.id}")
                            mutableCentering.update { it.copy(hold = hold, offsetPercent = if (hold == CenteringStop.TARGET_LOST) null else it.offsetPercent, completedSteps = if (hold == CenteringStop.CENTERED && !source.tracking) 0 else it.completedSteps, steps = if (hold == CenteringStop.CENTERED && !source.tracking) emptyList() else it.steps) }
                        },
                        prepareFrame = { frame, now ->
                            if (!source.tracking || (frameRevisions[frame] == lossRevision.get() && (frameDeadlines[frame] ?: 0L) > now)) frame
                            else frame.copy(status = TargetStatus.NO_TARGET, center = null, confidence = null)
                        }, lossRevision = { frame -> if (source.tracking) frameRevisions[frame] else null },
                        currentLossRevision = { if (source.tracking) lossRevision.get() else null },
                        mayStopForStepLimit = { frame, afterNs ->
                            var current = false
                            controller.withActiveCenteringSource { currentSource ->
                                current = selectedSource == currentSource && currentSource.id == frame.sourceId && trackingAdmissionValid(frameRevisions[frame], frameRevisions[frame],
                                    lossRevision.get(), frameDeadlines[frame], frame, afterNs, nowNs())
                            }
                            current
                        }) { step, direction, frame, afterNs ->
                        val result = withContext(UsbPermissionNotice { active ->
                            permissionPending.set(active)
                        }) { runCenteringStep(port, step, direction) { admit ->
                            if (pausedForPermission.get()) throw BeforeTurnReconnected(nowNs())
                            val currentSource = checkNotNull(selectedSource)
                            val sourceActive = controller.withSimulationSource(currentSource) {
                                session.ensureActive()
                                val latest = checkNotNull(latestObservation)
                                if (currentSource.id != frame.sourceId || currentSource.id != latest.sourceId) {
                                    throw CenteringCancelled(CenteringStop.SOURCE_CHANGED)
                                }
                                if (source.tracking && !trackingAdmissionValid(frameRevisions[frame], frameRevisions[latest],
                                        lossRevision.get(), frameDeadlines[latest], latest, afterNs, nowNs())) {
                                    Log.i(CENTERING_TAG, "admission=denied reason=loss_or_expiry source=${currentSource.id} frame=${frame.frameId} latest=${latest.frameId} revision=${lossRevision.get()}")
                                    throw FrameDisqualified(CenteringRejection(latest, CenteringStepResult.Reconsider(latest.frameId + 1)))
                                }
                                checkCenteringAdmission(frame, latest, if (source.tracking) null else lastUnsafe, direction, afterNs, nowNs())?.let {
                                    throw FrameDisqualified(it)
                                }
                                val yoloAge = if (source.tracking) frameDeadlines[latest]?.let {
                                    (nowNs() - (it - currentSource.confirmationTtlNs)) / 1_000_000.0
                                } else null
                                Log.i(CENTERING_TAG, "admission=allowed source=${currentSource.id} track_id=$trackId frame=${latest.frameId} age_ms=${latest.stamp.ageAt(nowNs())} yolo_age_ms=$yoloAge offset_percent=${latest.horizontalOffsetPercent} direction=${direction.code}")
                                admit()
                            }
                            if (!sourceActive) {
                                if (pausedForPermission.get()) throw BeforeTurnReconnected(nowNs())
                                throw CenteringCancelled(CenteringStop.SOURCE_CHANGED)
                            }
                        } }
                        if (pausedForPermission.get() && result is CenteringStepResult.RetryAfter) {
                            observation?.close()
                            CenteringStepResult.RetryAfter(subscribeToCamera())
                        } else result
                    }
                } else if (controller.withActiveCenteringSource {}) {
                    reason = CenteringStop.SOURCE_BUSY
                }
            } catch (cancelled: CenteringCancelled) {
                reason = cancelled.reason
            } catch (cancelled: CancellationException) {
                reason = CenteringStop.STOPPED
                throw cancelled
            } catch (error: Exception) {
                Log.w(CENTERING_TAG, "Centering session failed", error)
                mutableCentering.update { it.copy(detail = (error as? IOException)?.displayFailure() ?: if (error is SecurityException) "Доступ к WeAct не предоставлен" else "Ошибка обмена с WeAct") }
                reason = CenteringStop.ERROR
            } finally {
                expiryWatcher?.cancel()
                preparation?.close()
                observation?.close()
                frames.cancel()
                if (port.opened != null) {
                    mutableCentering.update { it.copy(stopping = true) }
                    withContext(NonCancellable) {
                        try {
                            withContext(Dispatchers.IO) { port.close() }
                        } catch (error: Exception) {
                            Log.w(CENTERING_TAG, "Could not close WeAct CAN channel", error)
                            mutableCentering.update { it.copy(detail = it.detail ?:
                                (error as? IOException)?.displayFailure() ?: "Не удалось закрыть порт WeAct") }
                            if (reason == CenteringStop.CENTERED || reason == CenteringStop.STEP_LIMIT) reason = CenteringStop.ERROR
                        }
                    }
                }
                val current = mutableCentering.value
                val result = current.copy(running = false, stopping = false, reason = reason,
                    offsetPercent = if (reason == CenteringStop.TARGET_LOST) null else current.offsetPercent,
                    detail = if (reason == CenteringStop.STOPPED && current.detail == "Ожидаем подключения WeAct…") null else current.detail)
                Log.i(CENTERING_TAG, "finished reason=${reason.code} completed_steps=${result.completedSteps} " +
                    "offset_percent=${result.offsetPercent} frame_age_ms=${result.frameAgeMs} detail=${result.detail}")
                centeringJob = null
                mutableUi.value = manualUi
                mutableCentering.value = result
            }
        }
        centeringJob = job
        job.invokeOnCompletion { lease.close() }
        job.start()
    }

    @MainThread
    fun stopCentering(reason: CenteringStop = CenteringStop.STOPPED) {
        val job = centeringJob?.takeIf { it.isActive } ?: return
        activeAttempt?.cancelAdmission()
        mutableCentering.update { it.copy(stopping = true) }
        job.cancel(CenteringCancelled(reason))
    }

    private fun recordFrame(frame: TargetSignal, afterNs: Long, issue: CenteringFrameIssue?) {
        if (issue != CenteringFrameIssue.EARLY) recordFrame(frame)
        Log.i(CENTERING_TAG, "frame=${frame.frameId} capture_ns=${frame.stamp.captureNs} required_after_ns=$afterNs " +
            "capture_to_signal_ms=${frame.captureToSignalMs} offset_percent=${frame.horizontalOffsetPercent} issue=${issue?.code}")
    }

    private fun recordFrame(frame: TargetSignal) {
        mutableCentering.update { it.copy(hold = null, offsetPercent = frame.horizontalOffsetPercent,
            captureToSignalMs = frame.captureToSignalMs, frameAgeMs = frame.stamp.ageAt(nowNs())) }
    }

    private suspend fun runCenteringStep(
        port: CenteringPort,
        step: Int,
        direction: CenteringDirection,
        permit: (() -> Unit) -> Unit,
    ): CenteringStepResult {
        val attempt = Attempt(DjiAction.CENTER, direction, permit) { attempt ->
            val record = attempt.stepResult(step, direction)
            mutableCentering.update { ui ->
                ui.copy(steps = (ui.steps.filter { it.number < step } + record).takeLast(12), detail = attempt.status,
                    completedSteps = if (record.verified) step else ui.completedSteps)
            }
        }
        val sequence = reserveSequence(attempt.action) ?: throw IOException("DJI SEQ exhausted")
        activeAttempt = attempt
        var rejectedBeforeSend = false
        var primaryFailure: Throwable? = null
        try {
            attempt.publish()
            exchange(attempt, sequence, port)
            val completedNs = attempt.completedNs
            if (completedNs != null && attempt.status == null) {
                return CenteringStepResult.Completed(completedNs)
            }
            return CenteringStepResult.Stopped(if (attempt.timedOut) CenteringStop.STEP_TIMEOUT else CenteringStop.ERROR)
        } catch (recovered: BeforeTurnReconnected) {
            rejectedBeforeSend = true
            mutableCentering.update { it.copy(detail = null) }
            return CenteringStepResult.RetryAfter(recovered.atNs)
        } catch (rejected: FrameDisqualified) {
            rejectedBeforeSend = true
            val (frame, result) = rejected.rejection
            if (result is CenteringStepResult.Stopped) recordFrame(frame)
            Log.i(CENTERING_TAG, "step=$step direction=${direction.code} frame=${frame.frameId} admission=$result")
            return result
        } catch (error: Throwable) {
            primaryFailure = error
            throw error
        } finally {
            if (rejectedBeforeSend) {
                mutableCentering.update { it.copy(steps = it.steps.filter { record -> record.number < step }) }
            } else {
                attempt.publish()
                Log.i(CENTERING_TAG, "step=${attempt.stepResult(step, direction)} completed_ns=${attempt.completedNs}")
            }
            try {
                if (prepareWeAct != null && port.opened != null) {
                    try {
                        withContext(NonCancellable + Dispatchers.IO) { port.close() }
                    } catch (closeError: Throwable) {
                        val primary = primaryFailure
                        if (primary == null) throw closeError
                        if (primary !== closeError) primary.addSuppressed(closeError)
                    }
                }
            } finally {
                activeAttempt = null
            }
        }
    }

    private class BeforeTurnReconnected(val atNs: Long) : Exception()
    private class CenteringCancelled(val reason: CenteringStop) : CancellationException(reason.code)
    private class FrameDisqualified(val rejection: CenteringRejection) : RuntimeException()

    private fun start(action: DjiAction, controller: LiveController<*>? = null, frames: DiagnosticFrames? = null) {
        if (activeAttempt != null || centeringJob != null || followSession != null || benchRecorder != null || benchPulse != null) return
        val lease = processWeActLease.acquire()
        if (lease == null) {
            mutableUi.value = DjiAttitudeUi(status = processWeActLease.busyMessage())
            return
        }
        val sequence = reserveSequence(action)
        if (sequence == null) {
            lease.close()
            mutableUi.value = DjiAttitudeUi(status = "Номера DJI SEQ исчерпаны")
            return
        }
        manualYawNs = null
        val framing = try {
            if (controller != null && frames != null) TurnFraming(frames, nowNs).also { it.attach(controller) } else null
        } catch (error: Throwable) {
            lease.close()
            throw error
        }
        val attempt = Attempt(action, onManualYaw = { manualYawNs = nowNs() })
        activeAttempt = attempt
        mutableUi.value = DjiAttitudeUi(action = action)
        AndroidWeActTrace.event("manual_start", "action=$action sequence=${sequence.before}")
        attempt.job = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                exchange(attempt, sequence)
            } finally {
                val result = attempt.result()
                AndroidWeActTrace.event("manual_result", "action=$action sequence=${sequence.before} status=${result.status} turn=${result.turn}")
                mutableUi.value = if (framing != null)
                    result.copy(action = DjiAction.TURN, status = "Ожидаем кадр после измерения yaw…") else result
                val framingResult = withContext(NonCancellable) { framing?.finish(result.turn?.yawDelta, manualYawNs) }
                activeAttempt = null
                mutableUi.value = result.copy(framing = framingResult)
            }
        }
        attempt.job.invokeOnCompletion { lease.close() }
    }

    private fun reserveSequence(action: DjiAction): SdkSequencePlan? = SdkSequencePlan.reserve(sequenceAllocator, action.sequenceOperation)

    private suspend fun exchange(attempt: Attempt, sequence: SdkSequencePlan, port: CenteringPort? = null): Unit {
        val parentNotice = currentCoroutineContext()[UsbPermissionNotice]
        withContext(Dispatchers.IO + UsbPermissionNotice { active ->
            parentNotice?.show?.invoke(active)
            if (active) showReconnect(attempt, "Подтвердите доступ к WeAct в Android")
            else showReconnect(attempt, if (attempt.needsMeasurement) "Ожидаем подключения WeAct…" else attempt.action.progress)
        }) {
            attempt.status = try {
                performExchange(attempt, sequence, port)
            } catch (_: NudgePositionRejected) {
                if (attempt.action == DjiAction.CENTER) "DJI отклонил команду" else null
            } catch (error: SecurityException) {
                Log.w(TAG, "USB permission failed", error)
                "Доступ к WeAct не предоставлен"
            } catch (error: IOException) {
                Log.w(TAG, "USB–CAN exchange failed stage=${attempt.stage} transmission=${attempt.turn?.transmission}", error)
                attempt.timedOut = error is SocketTimeoutException ||
                    (error is NudgeAttitudeUnavailable && error.outcome == Outcome.Timeout)
                error.displayFailure()
            }
        }
    }

    private suspend fun performExchange(attempt: Attempt, sequence: SdkSequencePlan, port: CenteringPort?): String? {
        val exchangeContext = currentCoroutineContext()
        var reopen = port?.reopen
        val open: suspend () -> SerialIo = {
            val connection = openWeAct()
            reopen = connection.reopenAfterDetach
            connection.serial
        }
        val perform: (SlcanDjiRsTransport) -> String? = { transport ->
            exchangeContext.ensureActive()
            when (attempt.action) {
                DjiAction.READ -> DjiRsAttitudeReader(transport, sequence.before, nowNs).readOnce(TIMEOUT_NS).outcome.display()
                DjiAction.TURN, DjiAction.CENTER -> measureTurn(attempt, sequence, transport, exchangeContext::ensureActive)
            }
        }
        try {
            if (port == null) return withTransport(attempt, open, perform)
            val transport = port.opened ?: openTransport(attempt, port.openSerial ?: open).also {
                port.opened = it
                port.reopen = reopen
            }
            return try {
                runInterruptible { perform(transport.can) }
            } catch (cancelled: CancellationException) {
                transport.can.invalidateTransmission()
                throw cancelled
            }
        } catch (error: IOException) {
            Log.w(CENTERING_TAG, "exchange_failure stage=${attempt.stage} transmission=${attempt.turn?.transmission}", error)
            if (port != null && !attempt.commandStarted && (error.isWeActDetached() ||
                (error is WeActUsbException && error.issue == WeActUsbIssue.ABSENT))) {
                exchangeContext.ensureActive()
                try { port.close() } catch (closeError: IOException) {
                    Log.w(CENTERING_TAG, "Could not close detached WeAct", closeError)
                }
                showReconnect(attempt, "Ожидаем подключения WeAct…")
                val reopenSelected = checkNotNull(port.reopen)
                awaitSerial(reopenSelected).use { }
                exchangeContext.ensureActive()
                port.openSerial = reopenSelected
                Log.i(CENTERING_TAG, "reconnected_before_command waiting_for_fresh_frame")
                throw BeforeTurnReconnected(nowNs())
            }
            if (!attempt.needsMeasurement || attempt.retriedManualYaw || !error.isWeActDetached()) throw error
            exchangeContext.ensureActive()
            if (port != null) {
                try {
                    port.close()
                } catch (closeError: IOException) {
                    Log.w(CENTERING_TAG, "Could not close detached WeAct", closeError)
                }
            }
        }

        showReconnect(attempt, "Ожидаем подключения WeAct…")
        withTransport(attempt, open = { awaitSerial(checkNotNull(reopen)) }) { transport ->
            showReconnect(attempt, "Повторно читаем углы DJI…")
            val followup = readDjiYaw(transport, sequence.recovery, nowNs)
            attempt.recordYaw(followup)
        }
        return if (attempt.direction == null) null else "WeAct отключился. Угол прочитан после переподключения"
    }

    private fun measureTurn(
        attempt: Attempt,
        sequence: SdkSequencePlan,
        transport: SlcanDjiRsTransport,
        ensureActive: () -> Unit,
    ): String? {
        val direction = attempt.direction
        attempt.stage = "baseline_yaw"
        val measurement = GimbalNudge(NudgeAxis.YAW, positive = direction != CenteringDirection.LEFT).measure(
            transport, TIMEOUT_NS, nowNs,
            pauseMs = { transport.serviceInputFor(it) { ensureActive() } },
            attitudeSequence = sequence.before,
            positionSequence = sequence.position,
            sampleSettling = direction != null,
            admitPosition = { ensureActive(); attempt.admitPosition() },
            observe = attempt::observe,
        )
        if (direction == null) {
            attempt.recordYaw(measurement.after)
            return null
        }
        return attempt.verifyCentering(nowNs)
    }

    private fun showReconnect(attempt: Attempt, status: String) {
        if (attempt.direction == null) {
            mutableUi.update { it.copy(firmware = attempt.firmware, turn = attempt.turn, status = status) }
        } else {
            attempt.status = status
            attempt.publish()
        }
    }

    private suspend fun awaitSerial(reopen: suspend () -> SerialIo): SerialIo =
        awaitWeActReconnect(reconnectTimeoutMs, RECONNECT_POLL_MS, SystemClock::elapsedRealtime, reopen)

    private suspend fun <T> withTransport(
        attempt: Attempt,
        open: suspend () -> SerialIo,
        block: (SlcanDjiRsTransport) -> T,
    ): T = openTransport(attempt, open).use { transport ->
        try {
            runInterruptible { block(transport.can) }
        } catch (cancelled: CancellationException) {
            transport.can.invalidateTransmission()
            throw cancelled
        }
    }

    private suspend fun openTransport(attempt: Attempt, open: suspend () -> SerialIo): OpenTransport {
        val exchangeContext = currentCoroutineContext()
        val serial = open()
        val can = SlcanDjiRsTransport(serial, profile, TIMEOUT_NS, nowNs)
        val transport = OpenTransport(serial, can)
        try {
            runInterruptible {
                exchangeContext.ensureActive()
                attempt.firmware = can.version()
                exchangeContext.ensureActive()
                can.open()
                exchangeContext.ensureActive()
            }
            return transport
        } catch (error: Throwable) {
            if (error is CancellationException) can.invalidateTransmission()
            try {
                transport.close()
            } catch (closeError: Throwable) {
                error.addSuppressed(closeError)
            }
            throw error
        }
    }

    private class OpenTransport(private val serial: SerialIo, val can: SlcanDjiRsTransport) : AutoCloseable {
        override fun close() = serial.use { can.close() }
    }

    private class CenteringPort : AutoCloseable {
        var opened: OpenTransport? = null
        var reopen: (suspend () -> SerialIo)? = null
        var openSerial: (suspend () -> SerialIo)? = null

        override fun close() {
            val transport = opened
            opened = null
            transport?.close()
        }
    }

    private class Attempt(
        val action: DjiAction,
        val direction: CenteringDirection? = null,
        private val permit: ((() -> Unit) -> Unit) = { it() },
        private val onManualYaw: () -> Unit = {},
        private val progress: (Attempt) -> Unit = {},
    ) {
        private enum class Admission { OPEN, ADMITTED, CANCELLED }

        private val admission = AtomicReference(Admission.OPEN)
        lateinit var job: Job
        var firmware: String? = null
        var status: String? = null
        private var before: DjiRsAttitudeReply.Angles? = null
        private var after: DjiRsAttitudeReply.Angles? = null
        private var settled: DjiRsAttitudeReply.Angles? = null
        private var recovered: DjiRsAttitudeReply.Angles? = null
        private var accepted = false
        var completedNs: Long? = null
            private set
        var timedOut = false
        var stage: String = "open_usb_can"
        var commandStarted = false
        var retriedManualYaw = false
        var unconfirmedCanAck = false
        var turn = if (action == DjiAction.READ) null else DjiTurnUi()
            private set
        val needsMeasurement get() = accepted && if (direction == null) turn?.yawDelta == null else settled == null

        // The UI can invalidate the admission while serial I/O is still unwinding.
        fun cancelAdmission(): Boolean = admission.getAndSet(Admission.CANCELLED) != Admission.CANCELLED

        fun admitPosition() = permit {
            if (!admission.compareAndSet(Admission.OPEN, Admission.ADMITTED)) {
                throw CancellationException("DJI position transmission cancelled before admission")
            }
        }

        fun observe(event: NudgeEvent) {
            val result = checkNotNull(turn)
            turn = when (event) {
                is NudgeEvent.PositionRequested -> {
                    commandStarted = true
                    stage = "position_command"
                    result.copy(transmission = "Не подтверждена", confirmation = "Подтверждение не получено")
                }
                NudgeEvent.PositionTransmitted -> result.copy(transmission = "Подтверждена")
                is NudgeEvent.PositionAccepted -> {
                    accepted = true
                    result.copy(confirmation = "Принята")
                }
                is NudgeEvent.PositionRejected -> result.copy(confirmation = "Отклонена (код ${event.code})")
                is NudgeEvent.Attitude -> {
                    stage = "yaw_${event.sample.label}"
                    val angle = (event.exchange.outcome as? Outcome.Reply)?.value as? DjiRsAttitudeReply.Angles
                    when (event.sample) {
                        NudgeSample.BEFORE -> before = angle
                        NudgeSample.AFTER -> after = angle
                        NudgeSample.SETTLED -> settled = angle
                    }
                    if (direction != null && angle != null && event.sample != NudgeSample.BEFORE) {
                        result.copy(yawDelta = angle.deltaFrom(checkNotNull(before)).yawDegrees)
                    } else result
                }
            }
            publish()
        }

        fun recordYaw(after: DjiRsAttitudeReply.Angles) {
            turn = checkNotNull(turn).copy(yawDelta = after.deltaFrom(checkNotNull(before)).yawDegrees)
            if (direction != null) recovered = after else onManualYaw()
        }

        fun verifyCentering(nowNs: () -> Long): String? {
            val issue = checkYawMovement(checkNotNull(direction), checkNotNull(before), checkNotNull(after), checkNotNull(settled))
            if (issue == null) completedNs = nowNs()
            return issue?.label ?: if (unconfirmedCanAck)
                "Сеанс остановлен: подтверждение CAN не синхронизировано после тайм-аута" else null
        }

        fun publish() = progress(this)

        fun stepResult(number: Int, direction: CenteringDirection) = PhysicalStepUi(number, direction,
            checkNotNull(turn), before?.yawDegrees, after?.yawDegrees, settled?.yawDegrees, recovered?.yawDegrees,
            verified = completedNs != null)

        fun result() = DjiAttitudeUi(
            firmware = firmware,
            status = if (admission.get() == Admission.CANCELLED) "Попытка поворота отменена" else status,
            turn = turn,
        )
    }

    private fun Outcome.display(): String = when (this) {
        is Outcome.Reply -> value.display()
        Outcome.Timeout -> "DJI не ответил"
        is Outcome.TransportError -> throw cause
    }

    private fun Throwable.isWeActDetached(): Boolean =
        (this is WeActUsbException && issue == WeActUsbIssue.DETACHED) ||
            cause?.isWeActDetached() == true || suppressed.any { it.isWeActDetached() }

    private fun IOException.displayFailure(): String {
        if (isWeActDetached()) return "Адаптер WeAct отключён"
        return when (this) {
            is WeActUsbException -> when (issue) {
                WeActUsbIssue.ABSENT -> "Адаптер WeAct не найден"
                WeActUsbIssue.ACCESS_DENIED -> "Доступ к WeAct не предоставлен"
                WeActUsbIssue.PERMISSION_TIMEOUT -> "Истекло время ожидания USB-разрешения WeAct"
                WeActUsbIssue.DETACHED -> "Адаптер WeAct отключён"
                WeActUsbIssue.AMBIGUOUS -> "Не удалось однозначно определить исходный WeAct"
            }
            is SlcanCanTransmitUnconfirmed -> when (cause) {
                is java.net.SocketTimeoutException -> "Тайм-аут подтверждения передачи CAN от WeAct"
                is SlcanInvalidCanFrame -> "Некорректный кадр SLCAN от WeAct; передача не подтверждена"
                is SlcanCommandRejected -> "WeAct отклонил передачу CAN"
                else -> "Передача CAN от WeAct не подтверждена"
            }
            is SlcanInvalidCanFrame -> "Некорректный кадр SLCAN от WeAct"
            is NudgePositionTimeout -> "DJI не подтвердил команду за 2 с"
            is NudgePositionInvalid -> "Некорректное подтверждение DJI (${reason.name})"
            is NudgeAttitudeUnavailable -> {
                val stage = if (sample == NudgeSample.BEFORE) "Исходный угол" else "Угол после поворота"
                val reason = (outcome as? Outcome.TransportError)?.cause?.displayFailure() ?: outcome.display()
                "$stage: $reason"
            }
            is WeActReconnectTimeout -> "Истекло время ожидания исходного WeAct"
            is SocketTimeoutException -> "Тайм-аут обмена через WeAct"
            else -> "Ошибка обмена через WeAct"
        }
    }

    private fun DjiRsAttitudeReply.display(): String = when (this) {
        is DjiRsAttitudeReply.Angles -> String.format(
            Locale.getDefault(), "yaw %.1f° · pitch %.1f° · roll %.1f°", yawDegrees, pitchDegrees, rollDegrees,
        )
        is DjiRsAttitudeReply.Invalid -> "Некорректный ответ DJI (${reason.name})"
        is DjiRsAttitudeReply.DeviceError -> "DJI вернул ошибку (код $code)"
        DjiRsAttitudeReply.NotReady -> "DJI ещё не готов передать углы"
    }
}

internal fun readDjiTurnFollowup(
    transport: SlcanDjiRsTransport,
    turnSequence: Int,
    nowNs: () -> Long,
): DjiRsAttitudeReply.Angles = readDjiYaw(transport, turnSequence + 3, nowNs)

private fun readDjiYaw(
    transport: SlcanDjiRsTransport,
    sequence: Int,
    nowNs: () -> Long,
): DjiRsAttitudeReply.Angles {
    val outcome = DjiRsAttitudeReader(transport, sequence, nowNs)
        .readOnce(TIMEOUT_NS).outcome
    return (outcome as? Outcome.Reply)?.value as? DjiRsAttitudeReply.Angles
        ?: throw NudgeAttitudeUnavailable(NudgeSample.AFTER, outcome)
}

private fun practicalReasonText(reason: String): String = when (reason) {
    "anchor_pending" -> "ожидаются корректные данные IMU (anchor_pending)"
    "anchor_not_quiet" -> "установка движется (anchor_not_quiet)"
    "anchor_timeout" -> "не удалось получить данные IMU за 3 с (anchor_timeout)"
    else -> reason
}

private fun sessionPracticalIssue(runtime: PracticalGyroRuntime?, source: Long, capture: Long, now: Long): List<String> =
    practicalStartupIssues(capture, now) { runtime?.check(source, capture, now) ?: if (runtime == null) "gyro_unavailable" else null }

internal fun practicalStartupIssues(capture: Long, now: Long, check: () -> String?): List<String> {
    if (capture <= 0 || now < capture || now - capture >= 250_000_000L) return listOf("Ожидается свежий кадр камеры")
    return check()?.let { listOf(when (it) {
        "anchor_pending" -> "Ожидаются корректные данные IMU"
        "geometry_changed" -> "Геометрия профиля не подходит текущей камере или zoom"
        else -> it
    }) } ?: emptyList()
}
