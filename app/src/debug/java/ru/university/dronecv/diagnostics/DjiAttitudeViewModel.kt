package ru.university.dronecv.diagnostics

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
import kotlin.random.Random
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import ru.university.dronecv.camera.LiveController
import ru.university.dronecv.camera.LivePhase
import ru.university.dronecv.camera.TargetSignal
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

internal enum class DjiAction(val progress: String, val sequenceCount: Int) {
    READ("Читаем углы DJI…", 1), TURN("Выполняем один поворот DJI…", 4),
    CENTER("Выполняется автоцентрирование DJI…", 7),
}

internal data class DjiTurnUi(
    val transmission: String = "Не начата",
    val confirmation: String = "Не отправлена",
    val yawDelta: Double? = null,
)

internal class DjiAttitudeViewModel(
    application: Application,
    private val openWeAct: suspend () -> WeActConnection,
    private val nowNs: () -> Long = SystemClock::elapsedRealtimeNanos,
    initialSequence: Int = Random.nextInt(0x10000),
    private val reconnectTimeoutMs: Long = RECONNECT_TIMEOUT_MS,
    private val prepareWeAct: (suspend () -> PreparedWeAct)? = null,
) : AndroidViewModel(application) {
    constructor(application: Application) : this(application, AndroidWeActUsb(application)::open,
        prepareWeAct = AndroidWeActUsb(application)::prepare)

    private val mutableUi = MutableStateFlow(DjiAttitudeUi())
    val ui = mutableUi.asStateFlow()
    private val mutableCentering = MutableStateFlow(PhysicalCenteringUi())
    val centering = mutableCentering.asStateFlow()
    private var nextSequence = initialSequence
    private var activeAttempt: Attempt? = null
    private var centeringJob: Job? = null
    @Volatile private var manualYawNs: Long? = null

    @MainThread
    fun readOnce() = start(DjiAction.READ)

    @MainThread
    fun turnOnce() = start(DjiAction.TURN)

    @MainThread
    fun turnOnce(controller: LiveController<*>, frames: DiagnosticFrames) = start(DjiAction.TURN, controller, frames)

    @MainThread
    fun cancelTurn() {
        val attempt = activeAttempt ?: return
        if (attempt.action != DjiAction.TURN || !attempt.cancelAdmission()) return
        mutableUi.update { it.copy(cancelling = true) }
        attempt.job.cancel()
    }

    @MainThread
    fun startCentering(controller: LiveController<*>, lifecycle: Lifecycle? = null) {
        if (activeAttempt != null || centeringJob != null) return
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
        activeAttempt = attempt
        val sequence = reserveSequence(attempt.action)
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
        if (activeAttempt != null || centeringJob != null) return
        manualYawNs = null
        val framing = if (controller != null && frames != null) TurnFraming(frames, nowNs).also { it.attach(controller) } else null
        val attempt = Attempt(action, onManualYaw = { manualYawNs = nowNs() })
        activeAttempt = attempt
        mutableUi.value = DjiAttitudeUi(action = action)
        val sequence = reserveSequence(action)
        AndroidWeActTrace.event("manual_start", "action=$action sequence=$sequence")
        attempt.job = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                exchange(attempt, sequence)
            } finally {
                val result = attempt.result()
                AndroidWeActTrace.event("manual_result", "action=$action sequence=$sequence status=${result.status} turn=${result.turn}")
                mutableUi.value = if (framing != null)
                    result.copy(action = DjiAction.TURN, status = "Ожидаем кадр после измерения yaw…") else result
                val framingResult = withContext(NonCancellable) { framing?.finish(result.turn?.yawDelta, manualYawNs) }
                activeAttempt = null
                mutableUi.value = result.copy(framing = framingResult)
            }
        }
    }

    private fun reserveSequence(action: DjiAction): Int = nextSequence.also {
        nextSequence = (nextSequence + action.sequenceCount) and 0xFFFF
    }

    private suspend fun exchange(attempt: Attempt, sequence: Int, port: CenteringPort? = null): Unit {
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

    private suspend fun performExchange(attempt: Attempt, sequence: Int, port: CenteringPort?): String? {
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
                DjiAction.READ -> DjiRsAttitudeReader(transport, sequence, nowNs).readOnce(TIMEOUT_NS).outcome.display()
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
            val followup = if (attempt.direction == null) readDjiTurnFollowup(transport, sequence, nowNs)
                else readDjiYaw(transport, (sequence + 6) and 0xFFFF, nowNs)
            attempt.recordYaw(followup)
        }
        return if (attempt.direction == null) null else "WeAct отключился. Угол прочитан после переподключения"
    }

    private fun measureTurn(
        attempt: Attempt,
        sequence: Int,
        transport: SlcanDjiRsTransport,
        ensureActive: () -> Unit,
    ): String? {
        val direction = attempt.direction
        attempt.stage = "baseline_yaw"
        val measurement = GimbalNudge(NudgeAxis.YAW, positive = direction != CenteringDirection.LEFT).measure(
            transport, TIMEOUT_NS, nowNs,
            pauseMs = { transport.serviceInputFor(it) { ensureActive() } },
            attitudeSequence = sequence,
            positionSequence = (sequence + if (direction == null) 2 else 3) and 0xFFFF,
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
): DjiRsAttitudeReply.Angles = readDjiYaw(transport, (turnSequence + 3) and 0xFFFF, nowNs)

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
