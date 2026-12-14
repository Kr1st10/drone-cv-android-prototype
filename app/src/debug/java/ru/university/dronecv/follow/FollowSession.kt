package ru.university.dronecv.follow

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.CompletableFuture
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import ru.university.dronecv.gimbal.DjiRsSpeedReply
import ru.university.dronecv.weact.ClassicStreamProfile
import ru.university.dronecv.weact.DjiRsSpeedExchange
import ru.university.dronecv.weact.DjiRsYawExchange
import ru.university.dronecv.weact.SerialIo
import ru.university.dronecv.weact.SlcanDjiRsTransport

/** Owns the controller, admission and transport. All public methods avoid transport I/O. */
internal data class FollowTransportConfig(val bitrate: Int, val txId: Int, val rxId: Int, val intervalMs: Long,
                                          val ioTimeoutNs: Long, val yawIntervalNs: Long, val yawBudgetNs: Long)

internal fun nextFollowDelayNs(cycleStartNs: Long, cycleEndNs: Long, periodNs: Long): Long {
    require(periodNs > 0)
    val elapsed = cycleEndNs - cycleStartNs
    if (elapsed < 0) return periodNs
    return periodNs - elapsed % periodNs
}

internal class FollowCycleTiming(
    private val nowNs: () -> Long,
    private val periodNs: Long,
    private val cycle: () -> Unit,
    private val scheduleNext: (Long) -> Unit,
) {
    fun run() {
        val started = nowNs()
        cycle()
        scheduleNext(nextFollowDelayNs(started, nowNs(), periodNs))
    }
}

internal class PracticalFollowAuthorization(val profile: FollowProfile, val transport: FollowTransportConfig,
    val check: (source: Long, captureNs: Long, nowNs: Long) -> String?)

private class FollowRevoked : InterruptedIOException("Follow revoked or observation expired")

internal class FollowSession private constructor(
    private val serialFactory: () -> SerialIo,
    private val physical: Boolean,
    private val physicalProfile: PhysicalFollowProfile?,
    private val config: FollowTransportConfig?,
    private val nowNs: () -> Long,
    private val log: (String) -> Unit,
    private val sequences: DjiSequenceAllocator,
    private val applicability: (Long) -> ApplicabilitySnapshot? = { null },
    private val manualCycles: Boolean = false,
    private val simulationProfile: SimulationProfile? = null,
    private val onPose: (Long, DjiRsYawExchange.Sample) -> Unit = { _, _ -> },
    private val simulationBootstrap: Boolean = false,
    private val clearPose: () -> Unit = {},
    private val practical: PracticalFollowAuthorization? = null,
) : AutoCloseable {
    private val lock = Any()
    private val executor = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "follow-io").apply { isDaemon = true } }
    private var scheduledCycle: java.util.concurrent.ScheduledFuture<*>? = null
    private val periodNs = Math.multiplyExact(config?.intervalMs ?: 50L, 1_000_000L).also { require(it > 0) }
    private val controller = ContinuousFollow()
    private val admission = FollowAdmission()
    private var gateEpoch: Long? = null
    private var decision = FollowDecision(FollowState.IDLE, FollowReason.WAITING)
    private var context: FollowContext? = null
    private var profile: FollowProfile? = null
    private var observation: FollowObservation? = null
    private var lossRevision = 0L
    private var stopSequence: Int? = null
    private var sequenceExhausted = false
    private var channelUncertain = false
    private var closed = false
    private var fault = false
    private var primaryFailure: Throwable? = null
    private var transport: SlcanDjiRsTransport? = null
    private var serial: SerialIo? = null
    val closeCompletion = CompletableFuture<Unit>()
    private var acceptedExchanges = 0L
    private var motionAttempted = false
    private var neutralPending = false
    // Both flags are guarded by lock; only an ordinary target loss may finish a begun packet.
    private var firstOutCommitted = false
    private var finishAfterVisualLoss = false
    private var hardRevoked = false
    private var visualZeroBarrierNs = 0L
    private val yawHistory = FollowYawHistory()
    private var nextYawNs: Long? = null
    private var bootstrapBarrierNs: Long? = null
    private var practicalFailure: String? = null
    private var search: SearchController? = null
    private var searchDriving = false
    private var searchEverMoved = false
    private var searchPoseReading = false
    private var searchPoseWriteStarted = false
    private var searchBarrierNs = 0L
    private var searchQuietProvider: (Long) -> Boolean = { false }
    fun practicalFailureReason(): String? = synchronized(lock) { practicalFailure }

    private fun takeSequence(nonzero: Boolean = false): Int? {
        val needsStop = nonzero && stopSequence == null
        val allocation = sequences.reserve(if (needsStop) 2 else 1)
        if (allocation != null) {
            if (needsStop) stopSequence = allocation.last
            return allocation.first
        }
        sequenceExhausted = true
        fault = true
        primaryFailure = IllegalStateException("DJI sequence exhausted")
        decision = controller.transportFault()
        admission.revoke(); gateEpoch = null
        neutralPending = motionAttempted
        return null
    }
    private fun currentApplicability(captureNs: Long): ApplicabilitySnapshot? =
        try { applicability(captureNs) } catch (_: Exception) { null }

    private fun practicalCheck(source: Long, capture: Long, now: Long): String? =
        try { practical?.check?.invoke(source, capture, now) } catch (_: Exception) { "practical_check_failed" }

    private fun profileIssues(snapshot: ApplicabilitySnapshot?, captureNs: Long, now: Long): List<ProfileIssue>? =
        physicalProfile?.checkApplicability(snapshot, captureNs, now)
            ?: simulationProfile?.checkApplicability(snapshot, captureNs, now)

    private val events = ConcurrentLinkedQueue<String>()
    private val eventCount = AtomicInteger()
    private val droppedEvents = AtomicInteger()

    private fun event(kind: String, detail: String = "") {
        if (eventCount.incrementAndGet() <= 1024) events.add("time_ns=${nowNs()} event=$kind $detail")
        else { eventCount.decrementAndGet(); droppedEvents.incrementAndGet() }
    }

    private fun flushEvents() {
        val dropped = droppedEvents.getAndSet(0)
        if (dropped > 0) try { log("time_ns=${nowNs()} event=log_overflow dropped=$dropped") } catch (_: Exception) { }
        while (true) {
            val item = events.poll() ?: break
            eventCount.decrementAndGet()
            try { log(item) } catch (_: Exception) { }
        }
    }

    private inner class TracedSerial(private val delegate: SerialIo) : SerialIo {
        private var phase: String? = null
        private var fragment: Int? = null
        private var djiSequence: Int? = null
        override fun traceContext(operationId: Long?, phase: String?, fragment: Int?, djiSequence: Int?) {
            this.phase = phase; this.fragment = fragment; this.djiSequence = djiSequence
            delegate.traceContext(operationId, phase, fragment, djiSequence)
        }
        override fun traceEvent(kind: String, detail: String?) = delegate.traceEvent(kind, detail)
        override fun read(timeoutNs: Long) = delegate.read(timeoutNs)
        override fun pollAvailable(timeoutNs: Long) = delegate.pollAvailable(timeoutNs)
        override fun write(bytes: ByteArray, timeoutNs: Long) {
            if (phase == "write" && fragment == 0) {
                if (searchPoseReading) searchPoseWriteStarted = true
                event("first_out", "sequence=$djiSequence fragment=$fragment bytes=${bytes.size}")
            }
            delegate.write(bytes, timeoutNs)
        }
        override fun close() = delegate.close()
    }

    init { if (!manualCycles) synchronized(lock) { scheduleCycle(0) } }

    private fun scheduleCycle(delayNs: Long) {
        scheduledCycle = executor.schedule({
            FollowCycleTiming(System::nanoTime, periodNs, {
                try {
                    cycle()
                } catch (error: Throwable) {
                    synchronized(lock) {
                        fault = true; channelUncertain = true
                        if (primaryFailure == null) primaryFailure = error
                        admission.revoke(); gateEpoch = null; decision = controller.transportFault()
                    }
                }
            }) { delay ->
                synchronized(lock) {
                    if (!closed && (!fault || (sequenceExhausted && neutralPending && !channelUncertain))) {
                        scheduleCycle(delay)
                    }
                }
            }.run()
        }, delayNs, TimeUnit.NANOSECONDS)
    }

    internal fun runTestCycle() { check(manualCycles); executor.submit { cycle() }.get() }

    fun startSearch(request: SearchRequest, source: Long, quietProvider: (Long) -> Boolean = { false }): Boolean = synchronized(lock) {
        if (closed || fault || search != null || motionAttempted || practical?.profile?.plane == null) return false
        val created = try { SearchController(request,source,checkNotNull(practical).profile,nowNs()) } catch (_: IllegalArgumentException) { return false }
        search=created;searchDriving=true;searchBarrierNs=Long.MAX_VALUE;searchQuietProvider=quietProvider
        event("search_start", "source=$source right=${request.rightDeg} up=${request.upDeg}")
        true
    }
    fun searchStatus(): SearchStatus? = synchronized(lock) { search?.status() }
    fun followCaptureBarrierNs(): Long = synchronized(lock) { if(searchDriving || neutralPending) Long.MAX_VALUE else maxOf(searchBarrierNs, visualZeroBarrierNs) }
    fun observeSearchFrame(frame: SearchFrame) = synchronized(lock) {
        val c=search ?: return
        if (!searchDriving) return
        c.acceptFrame(frame,nowNs())
        if (!c.active() && !c.handoff && motionAttempted) neutralPending=true
    }
    fun observeSearchYolo(outcome: SearchVisionOutcome) = synchronized(lock) {
        val c=search ?: return
        if (!searchDriving) return
        val now=nowNs();c.acceptYolo(outcome,now)
        if(c.handoff) {
            admission.revoke();gateEpoch=null
            if(motionAttempted) neutralPending=true else { searchDriving=false;searchBarrierNs=now;event("search_handoff", "reason=${if (searchEverMoved) "already_neutral" else "no_motion"} barrier_ns=$now") }
        } else if(!c.active() && motionAttempted) neutralPending=true
    }

    fun start(profile: FollowProfile?, context: FollowContext): FollowDecision = synchronized(lock) {
        if (closed || fault || searchDriving || neutralPending || firstOutCommitted) return decision
        admission.revoke()
        clearPose()
        neutralPending = motionAttempted
        this.context = context
        bootstrapBarrierNs = null
        val allowedProfile = when {
            physical -> profile?.takeIf { it == physicalProfile?.profile || it == practical?.profile }
            simulationProfile != null -> profile?.takeIf { it == simulationProfile.profile }
            else -> profile
        }
        this.profile = allowedProfile
        observation = null
        decision = controller.start(allowedProfile, context, nowNs())
        gateEpoch = if (allowedProfile != null && decision.state == FollowState.ACQUIRE && allowedProfile.maxSpeed <= 360.0) admission.enable() else null
        if (allowedProfile != null && decision.state == FollowState.ACQUIRE && gateEpoch == null) decision = controller.stop()
        decision
    }

    fun observe(observation: FollowObservation, lossRevision: Long): FollowDecision = synchronized(lock) {
        if (closed || fault || lossRevision != this.lossRevision) return decision
        this.observation = observation
        event("observation", "sequence=${observation.sequence} error=${observation.error} error_y=${observation.verticalError} capture_ns=${observation.captureNs} publication_ns=${observation.publicationNs} confirmation_ns=${observation.confirmationNs} source=${observation.context.source} generation=${observation.context.generation} track=${observation.context.track} revision=$lossRevision")
        decision = controller.observe(observation, nowNs())
        if (decision.state in setOf(FollowState.LOST, FollowState.STOPPED, FollowState.FAULT)) {
            admission.revoke(); gateEpoch = null; neutralPending = motionAttempted
        }
        decision
    }

    fun invalidate(lossRevision: Long, visualLoss: Boolean = false): FollowDecision = synchronized(lock) {
        clearPose()
        search?.fail("source_invalidated")
        event("revoke", "reason=loss revision=$lossRevision visual=$visualLoss")
        if (!visualLoss) hardRevoked = true
        finishAfterVisualLoss = visualLoss && firstOutCommitted && !hardRevoked
        if (lossRevision > this.lossRevision) this.lossRevision = lossRevision
        admission.revoke(); gateEpoch = null; observation = null; neutralPending = motionAttempted
        bootstrapBarrierNs = null
        if (!fault) decision = controller.stop()
        decision
    }

    fun stop(): FollowDecision = synchronized(lock) {
        clearPose()
        search?.fail("stop")
        hardRevoked = true
        finishAfterVisualLoss = false
        event("revoke", "reason=stop")
        admission.revoke(); gateEpoch = null; observation = null; neutralPending = motionAttempted
        bootstrapBarrierNs = null
        if (!fault) decision = controller.stop()
        decision
    }

    fun current(): FollowDecision = synchronized(lock) { decision }
    fun acceptedExchanges(): Long = synchronized(lock) { acceptedExchanges }

    /** First read is permitted only with a valid profile, live observation and matching camera metadata. */
    private fun bootstrapPose(): Boolean {
        if (!physical && !simulationBootstrap) return false
        data class Request(val observation: FollowObservation, val revision: Long, val epoch: Long, val sequence: Int)
        val request = synchronized(lock) {
            if (closed || fault || gateEpoch == null) return false
            val expectedInstallation = physicalProfile?.calibration?.installation ?: simulationProfile?.calibration?.installation
            if (expectedInstallation == null && practical == null) return false
            val observed = observation ?: return false
            if (decision.state !in setOf(FollowState.FOLLOW, FollowState.HOLD)) return false
            val now = nowNs()
            if (now < observed.captureNs || now - observed.captureNs >= 250_000_000L ||
                now < observed.confirmationNs || now - observed.confirmationNs >= 1_000_000_000L) return false
            if (bootstrapBarrierNs != null) {
                if (!motionAttempted && observed.captureNs <= checkNotNull(bootstrapBarrierNs)) return true
                return false
            }
            if (motionAttempted) return false
            if (practical != null) {
                val issue = practicalCheck(observed.context.source, observed.captureNs, now)
                if (issue == "anchor_pending") return true
                if (issue != null) { practicalFailure = issue; event("practical_revoke", "reason=$issue"); admission.revoke(); gateEpoch = null; decision = controller.stop(); return true }
            } else {
                val snapshot = currentApplicability(observed.captureNs) ?: return true
                if (snapshot.source != observed.context.source || snapshot.captureNs != observed.captureNs ||
                    snapshot.installation != expectedInstallation) {
                    admission.revoke(); gateEpoch = null; decision = controller.stop(); return true
                }
            }
            val sequence = takeSequence() ?: return true
            Request(observed, lossRevision, checkNotNull(gateEpoch), sequence)
        }
        try {
            val settings = checkNotNull(config)
            fun checkActive() = synchronized(lock) {
                val now = nowNs()
                if (closed || fault || gateEpoch != request.epoch || lossRevision != request.revision ||
                    now < request.observation.captureNs || now - request.observation.captureNs >= 250_000_000L ||
                    now < request.observation.confirmationNs || now - request.observation.confirmationNs >= 1_000_000_000L ||
                    context != request.observation.context || observation?.context != request.observation.context ||
                    (if (practical != null) practicalCheck(request.observation.context.source, request.observation.captureNs, nowNs()) != null
                    else currentApplicability(request.observation.captureNs)?.installation !=
                        (physicalProfile?.calibration?.installation ?: simulationProfile?.calibration?.installation)))
                    throw FollowRevoked()
            }
            checkActive()
            val can = transport ?: SlcanDjiRsTransport(serial ?: TracedSerial(serialFactory()).also { serial = it },
                ClassicStreamProfile(settings.bitrate, settings.txId, settings.rxId), settings.ioTimeoutNs, nowNs).also {
                checkActive(); it.open(); transport = it
            }
            event("pose_bootstrap", "sequence=${request.sequence} capture_ns=${request.observation.captureNs}")
            val sample = DjiRsYawExchange(can, nowNs).read(request.sequence, nowNs() + settings.yawBudgetNs, ::checkActive)
            synchronized(lock) {
                checkActive()
                onPose(request.observation.context.source, sample)
                bootstrapBarrierNs = nowNs()
                event("yaw_received", "sequence=${request.sequence} received_ns=${sample.receivedNs} yaw=${sample.angles.yawDegrees} pitch=${sample.angles.pitchDegrees} roll=${sample.angles.rollDegrees} bootstrap=true")
            }
        } catch (_: FollowRevoked) {
            event("pose_bootstrap_cancelled", "sequence=${request.sequence}")
        } catch (error: Exception) {
            synchronized(lock) {
                fault = true; channelUncertain = true; if (primaryFailure == null) primaryFailure = error
                admission.revoke(); gateEpoch = null; decision = controller.transportFault()
                event("pose_bootstrap_fault", "sequence=${request.sequence} error=${error.javaClass.simpleName}")
            }
        }
        return true
    }

    private fun cycle() {
        flushEvents()
        if (synchronized(lock) { !closed && !fault } && transport != null) {
            try { transport?.serviceAvailable(checkNotNull(config).ioTimeoutNs) }
            catch (error: Exception) {
                synchronized(lock) {
                    fault = true; channelUncertain = true; if (primaryFailure == null) primaryFailure = error
                    admission.revoke(); gateEpoch = null; decision = controller.transportFault()
                    event("tx_uncertain", "reason=idle_input error=${error.javaClass.simpleName}")
                }
            }
        }
        if (synchronized(lock) { neutralPending && (!fault || sequenceExhausted) }) {
            sendNeutral()
            return
        }
        if (synchronized(lock) { searchDriving }) { searchCycle(); return }
        if (bootstrapPose()) return
        val ticket: FollowAdmission.Ticket
        val speed: Int
        val pitchSpeed: Int
        val seq: Int
        val committedObservation: FollowObservation
        val committedLossRevision: Long
        val committedSnapshot: ApplicabilitySnapshot?
        synchronized(lock) {
            if (closed || fault) return
            decision = controller.tick(nowNs())
            val observed = observation
            val enabled = gateEpoch
            if (decision.state !in setOf(FollowState.FOLLOW, FollowState.HOLD) || observed == null || enabled == null) {
                if (decision.state == FollowState.LOST || decision.state == FollowState.STOPPED || decision.state == FollowState.FAULT) {
                    if (gateEpoch != null) event("revoke", "reason=${decision.reason}")
                    admission.revoke(); gateEpoch = null; neutralPending = motionAttempted
                }
                return
            }
            val rev = lossRevision
            val ctx = context
            val p = profile
            val timestamp = nowNs()
            val practicalIssue = if (practical != null) practicalCheck(observed.context.source, observed.captureNs, timestamp) else null
            if (practicalIssue == "anchor_pending" && !motionAttempted) return
            if (practicalIssue != null) {
                practicalFailure = practicalIssue; event("practical_revoke", "reason=$practicalIssue")
                admission.revoke(); gateEpoch = null; neutralPending = motionAttempted; decision = controller.stop(); return
            }
            val enforceApplicability = (physical || simulationProfile != null) && practical == null
            val snapshot = if (enforceApplicability) currentApplicability(observed.captureNs) else null
            if (enforceApplicability &&
                (snapshot?.source != observed.context.source ||
                    profileIssues(snapshot, observed.captureNs, timestamp)?.isNotEmpty() != false)) {
                admission.revoke(); gateEpoch = null; neutralPending = motionAttempted
                decision = controller.stop()
                return
            }
            committedSnapshot = snapshot
            val allocated = takeSequence(decision.speedTenths != 0 || decision.pitchSpeedTenths != 0) ?: return
            ticket = admission.begin(enabled) {
                !closed && !fault && rev == lossRevision && ctx == context && p != null && p == profile &&
                    observed === observation && observed.context == ctx && observed.epoch == decision.epoch &&
                    observed.synchronizedClock && observed.trackingValid && observed.unambiguous &&
                    timestamp >= observed.captureNs && timestamp - observed.captureNs < 250_000_000L &&
                    timestamp >= observed.confirmationNs && timestamp - observed.confirmationNs < 1_000_000_000L
            } ?: return
            hardRevoked = false
            event("admission", "source=${observed.context.source} epoch=${decision.epoch}")
            speed = decision.speedTenths
            pitchSpeed = decision.pitchSpeedTenths
            if (speed != 0 || pitchSpeed != 0) motionAttempted = true
            committedObservation = observed
            committedLossRevision = rev
            seq = allocated
            event("tx_commit", "sequence=$seq yaw_tenths=$speed pitch_tenths=$pitchSpeed capture_ns=${observed.captureNs} observation_sequence=${observed.sequence}")
            yawHistory.command(nowNs(), speed)
        }
        var activeSequence = seq
        try {
            val settings = checkNotNull(config)
            synchronized(lock) {
                if (closed || fault || gateEpoch != ticket.epoch) {
                    admission.finish(ticket, FollowAdmission.Outcome.REJECTED)
                    if (transport == null) { motionAttempted = false; neutralPending = false; stopSequence = null }
                    event("tx_result", "sequence=$seq result=revoked_before_open")
                    return
                }
            }
            val can = transport ?: SlcanDjiRsTransport(serial ?: TracedSerial(serialFactory()).also { serial = it }, ClassicStreamProfile(settings.bitrate, settings.txId, settings.rxId), settings.ioTimeoutNs, nowNs).also {
                it.open(); transport = it
            }
            fun checkActive() {
                synchronized(lock) {
                    val now = nowNs()
                    val practicalIssue = if (practical != null) practicalCheck(committedObservation.context.source, committedObservation.captureNs, now) else null
                    val completingVisualLoss = firstOutCommitted && finishAfterVisualLoss && !hardRevoked
                    if (closed || fault || (!completingVisualLoss && (gateEpoch != ticket.epoch || lossRevision != committedLossRevision)) ||
                        context != committedObservation.context ||
                        practicalIssue != null ||
                        (practical == null && (physical || simulationProfile != null) && (currentApplicability(committedObservation.captureNs) != committedSnapshot ||
                            profileIssues(committedSnapshot, committedObservation.captureNs, now)?.isNotEmpty() != false)) ||
                        now < committedObservation.captureNs || now - committedObservation.captureNs >= 250_000_000L ||
                        now < committedObservation.confirmationNs || now - committedObservation.confirmationNs >= 1_000_000_000L
                    ) {
                        if (practicalIssue != null) { practicalFailure = practicalIssue; event("practical_revoke", "reason=$practicalIssue") }
                        admission.revoke(); gateEpoch = null; neutralPending = motionAttempted
                        decision = controller.stop()
                        throw FollowRevoked()
                    }
                }
            }
            val reply = DjiRsSpeedExchange(can, nowNs).takeover(seq, speed, 0, pitchSpeed, false,
                nowNs() + settings.ioTimeoutNs, beforeFirstOut = {
                    synchronized(lock) {
                        checkActive()
                        firstOutCommitted = true
                    }
                }, checkActive = ::checkActive)
            val finishWithZero = synchronized(lock) {
                firstOutCommitted = false
                finishAfterVisualLoss = false
                if (reply == DjiRsSpeedReply.Accepted) {
                    event("ack", "sequence=$seq")
                    event("tx_result", "sequence=$seq result=accepted")
                    admission.finish(ticket, FollowAdmission.Outcome.COMPLETED)
                    acceptedExchanges++
                }
                else {
                    admission.finish(ticket, FollowAdmission.Outcome.UNCERTAIN)
                    fault = true; channelUncertain = true; primaryFailure = IllegalStateException("DJI rejected or invalidated speed command")
                    decision = controller.transportFault(); gateEpoch = null
                }
                neutralPending && reply == DjiRsSpeedReply.Accepted
            }
            if (finishWithZero) {
                sendNeutral()
                return
            }
            val yawSeq = synchronized(lock) {
                val now = nowNs()
                val due = nextYawNs
                if (due == null) { nextYawNs = now + settings.yawIntervalNs; null }
                else if (now < due || closed || fault || gateEpoch != ticket.epoch) null
                else { nextYawNs = now + settings.yawIntervalNs; takeSequence() }
            }
            if (yawSeq != null) {
                activeSequence = yawSeq
                val yaw = DjiRsYawExchange(can, nowNs).read(yawSeq, nowNs() + settings.yawBudgetNs) {
                    synchronized(lock) {
                        if (closed || fault || gateEpoch != ticket.epoch) throw FollowRevoked()
                    }
                }
                synchronized(lock) {
                    if (closed || fault || gateEpoch != ticket.epoch || lossRevision != committedLossRevision || context != committedObservation.context) throw FollowRevoked()
                    onPose(committedObservation.context.source, yaw)
                    val sample = yawHistory.received(yaw.receivedNs, yaw.angles.yawDegrees)
                    event("yaw_received", "sequence=$yawSeq received_ns=${sample.receivedNs} yaw=${sample.yawDegrees} pitch=${yaw.angles.pitchDegrees} roll=${yaw.angles.rollDegrees} unwrapped=${sample.unwrappedDegrees}")
                }
            }
        } catch (error: FollowRevoked) {
            // The transport wraps cancellation after any submitted fragment. A bare revocation
            // therefore means no fragment of this request was attempted on a clean channel.
            synchronized(lock) {
                firstOutCommitted = false; finishAfterVisualLoss = false
                admission.finish(ticket, FollowAdmission.Outcome.REJECTED)
                event("tx_result", "sequence=$activeSequence result=revoked_before_out")
            }
        } catch (error: Exception) {
            event("tx_uncertain", "sequence=$activeSequence error=${error.javaClass.simpleName}")
            synchronized(lock) {
                firstOutCommitted = false; finishAfterVisualLoss = false
                admission.finish(ticket, FollowAdmission.Outcome.UNCERTAIN)
                fault = true; channelUncertain = true; if (primaryFailure == null) primaryFailure = error
                decision = controller.transportFault(); gateEpoch = null
            }
        }
    }

    private fun searchCycle() {
        val c = synchronized(lock) { search?.takeIf { searchDriving } } ?: return
        val now=nowNs()
        val quiet=try { searchQuietProvider(now) } catch (_: Exception) { false }
        synchronized(lock) { c.setQuiet(quiet) }
        val frame=synchronized(lock) { c.latestFrame() }
        if(frame == null) { synchronized(lock) { c.step(now) }; return }
        val issue=practicalCheck(frame.source,frame.captureNs,now)
        if(issue == "anchor_pending") return
        if(issue != null) { synchronized(lock) { c.fail(issue);if(motionAttempted) neutralPending=true };return }
        if(synchronized(lock) { c.pollPoseDue(now) }) {
            val revision=synchronized(lock) { c.revision }
            try {
                val seq=synchronized(lock) { takeSequence() } ?: return
                val settings=checkNotNull(config)
                fun checkSearch() = synchronized(lock) {
                    if(closed || fault) throw FollowRevoked()
                    if((!searchDriving || !c.active() || c.revision != revision) && !(searchPoseWriteStarted && c.handoff)) throw FollowRevoked()
                }
                checkSearch()
                val can=transport ?: SlcanDjiRsTransport(serial ?: TracedSerial(serialFactory()).also { serial=it },
                    ClassicStreamProfile(settings.bitrate,settings.txId,settings.rxId),settings.ioTimeoutNs,nowNs).also {
                    checkSearch();it.open();transport=it
                }
                searchPoseWriteStarted=false;searchPoseReading=true
                val pose=try { DjiRsYawExchange(can,nowNs).read(seq,nowNs()+settings.yawBudgetNs,::checkSearch) }
                    finally { searchPoseReading=false;searchPoseWriteStarted=false }
                synchronized(lock) { if(!closed && !fault && searchDriving && c.active() && c.revision==revision) c.pose(pose.angles.yawDegrees,pose.angles.pitchDegrees,pose.receivedNs) }
            } catch (_: FollowRevoked) { return }
            catch (error: Exception) { synchronized(lock) { fault=true;channelUncertain=true;primaryFailure=error;admission.revoke();gateEpoch=null;decision=controller.transportFault();c.fail("pose_fault") };return }
        }
        val afterIoNow=nowNs()
        val quietAfterIo=try { searchQuietProvider(afterIoNow) } catch (_: Exception) { false }
        val command=synchronized(lock) {
            c.setQuiet(quietAfterIo)
            val command=c.step(nowNs())
            if(c.zeroRequested) {
                if(motionAttempted) neutralPending=true
                else if(c.active() && c.status().phase==SearchPhase.SETTLING) { val t=nowNs();c.beginSettlingWithoutMotion(t);event("search_settling", "reason=already_neutral time_ns=$t") }
            }
            command
        } ?: return
        if(command.first==0 && command.second==0) return
        val revision:Long;val seq:Int
        synchronized(lock) {
            if(closed || fault || !searchDriving || !c.active()) return
            revision=c.revision;seq=takeSequence(true) ?: return;motionAttempted=true;searchEverMoved=true
            event("search_tx", "sequence=$seq yaw_tenths=${command.first} pitch_tenths=${command.second}")
        }
        try {
            val settings=checkNotNull(config);val can=checkNotNull(transport)
            val reply=DjiRsSpeedExchange(can,nowNs).takeover(seq,command.first,0,command.second,false,nowNs()+settings.ioTimeoutNs) {
                synchronized(lock) {
                    val f=c.latestFrame();val t=nowNs()
                    if(closed || fault || !searchDriving || !c.active() || c.revision!=revision || f==null ||
                        t<f.captureNs || t-f.captureNs>=250_000_000L || practicalCheck(f.source,f.captureNs,t)!=null) throw FollowRevoked()
                }
            }
            synchronized(lock) {
                if(reply != DjiRsSpeedReply.Accepted) { fault=true;channelUncertain=true;primaryFailure=IllegalStateException("DJI search reply rejected");decision=controller.transportFault();c.fail("search_ack_fault") }
                else { acceptedExchanges++;event("search_ack", "sequence=$seq") }
            }
        } catch (_: FollowRevoked) { synchronized(lock) { neutralPending=motionAttempted } }
        catch (error: Exception) { synchronized(lock) { fault=true;channelUncertain=true;primaryFailure=error;decision=controller.transportFault();c.fail("search_tx_fault") } }
    }

    /** Zero is a request; neither an ACK nor a closed port establishes physical rest. */
    private fun sendNeutral() {
        val pair = synchronized(lock) {
            if (!neutralPending || channelUncertain || (fault && !sequenceExhausted)) return
            val can = transport ?: return
            val reserved = stopSequence ?: return
            stopSequence = null
            can to reserved
        }
        try {
            val settings = checkNotNull(config)
            event("tx_commit", "sequence=${pair.second} yaw_tenths=0 reason=revocation")
            synchronized(lock) { yawHistory.command(nowNs(), 0) }
            val reply = DjiRsSpeedExchange(pair.first, nowNs).takeover(pair.second, 0, 0, 0, false, nowNs() + settings.ioTimeoutNs)
            synchronized(lock) {
                if (reply == DjiRsSpeedReply.Accepted) {
                    val ackTime=nowNs();event("zero_ack", "sequence=${pair.second}"); neutralPending = false; motionAttempted = false; acceptedExchanges++
                    visualZeroBarrierNs = maxOf(visualZeroBarrierNs, ackTime)
                    search?.let { c ->
                        c.zeroAcknowledged(ackTime)
                        if(c.handoff) { searchBarrierNs=ackTime;searchDriving=false;event("search_handoff", "reason=zero_ack barrier_ns=$ackTime") }
                    }
                }
                else { fault = true; channelUncertain = true; primaryFailure = IllegalStateException("DJI rejected zero request"); decision = controller.transportFault() }
            }
        } catch (error: Exception) {
            synchronized(lock) { fault = true; channelUncertain = true; if (primaryFailure == null) primaryFailure = error; decision = controller.transportFault() }
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true; hardRevoked = true; finishAfterVisualLoss = false; scheduledCycle?.cancel(false); clearPose(); admission.revoke(); gateEpoch = null; observation = null; neutralPending = motionAttempted
            decision = controller.stop()
        }
        executor.execute {
            sendNeutral()
            flushEvents()
            var failure = synchronized(lock) { primaryFailure }
            for (resource in listOf(transport, serial)) {
                try { resource?.close() } catch (error: Throwable) {
                    if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
                }
            }
            if (failure == null) closeCompletion.complete(Unit) else closeCompletion.completeExceptionally(failure)
        }
        executor.shutdown()
    }

    companion object {
        fun physical(nowNs: () -> Long, serialFactory: () -> SerialIo, profile: PhysicalFollowProfile? = null,
                     log: (String) -> Unit = {}, applicability: (Long) -> ApplicabilitySnapshot? = { null },
                     sequences: DjiSequenceAllocator = processDjiSequenceAllocator,
                     onPose: (Long, DjiRsYawExchange.Sample) -> Unit = { _, _ -> },
                     clearPose: () -> Unit = {}): FollowSession =
            FollowSession(serialFactory, true, profile, profile?.transport, nowNs, log, sequences, applicability, onPose = onPose, clearPose = clearPose)

        fun practical(nowNs: () -> Long, serialFactory: () -> SerialIo, authorization: PracticalFollowAuthorization,
                      log: (String) -> Unit = {}, sequences: DjiSequenceAllocator = processDjiSequenceAllocator,
                      manualCycles: Boolean = false): FollowSession =
            FollowSession(serialFactory, true, null, authorization.transport, nowNs, log, sequences, manualCycles = manualCycles, practical = authorization)

        fun simulated(nowNs: () -> Long, serial: SimulatedFollowSerial = SimulatedFollowSerial(),
                      initialSequence: Int = 0x1234, manualCycles: Boolean = false,
                      sequences: DjiSequenceAllocator = DjiSequenceAllocator(initialSequence),
                      log: (String) -> Unit = {}): FollowSession =
            FollowSession({ serial }, false, null, FollowTransportConfig(500_000, 0x321, 0x322, 50, 200_000_000L,
                1_000_000_000L, 100_000_000L), nowNs, log, sequences, manualCycles = manualCycles)
        fun simulatedProfile(nowNs: () -> Long, serial: SimulatedFollowSerial, profile: SimulationProfile,
                             applicability: (Long) -> ApplicabilitySnapshot?, manualCycles: Boolean = false,
                             sequences: DjiSequenceAllocator = DjiSequenceAllocator(),
                             bootstrap: Boolean = false,
                             onPose: (Long, DjiRsYawExchange.Sample) -> Unit = { _, _ -> }): FollowSession =
            FollowSession({ serial }, false, null, profile.transport, nowNs, {}, sequences, applicability,
                manualCycles, simulationProfile = profile, onPose = onPose, simulationBootstrap = bootstrap)

    }
}
