package ru.university.dronecv.diagnostics

import kotlin.math.abs
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import ru.university.dronecv.camera.TargetSignal

internal const val CENTERING_DEAD_ZONE_PERCENT = 10

internal enum class CenteringDirection(val code: String) { RIGHT("right"), LEFT("left") }

internal enum class CenteringStop(val code: String) {
    CENTERED("centered"), TARGET_LOST("target_lost"), FRAME_TIMEOUT("frame_timeout"),
    STALE_FRAME("stale_frame"), FRAME_CLOCK("invalid_frame_clock"), STEP_TIMEOUT("step_timeout"),
    STEP_LIMIT("step_limit"), SOURCE_CHANGED("source_changed"), STOPPED("stopped"),
    CAMERA_LEFT("camera_left"), SOURCE_BUSY("source_busy"), FRAME_OVERFLOW("frame_overflow"), ERROR("error"),
}

internal enum class CenteringFrameIssue(val code: String, val stop: CenteringStop? = null) {
    INVALID_CLOCK("invalid_frame_clock", CenteringStop.FRAME_CLOCK),
    EARLY("before_required_capture"), STALE("stale_frame", CenteringStop.STALE_FRAME),
}

internal data class CenteringPolicy(
    val maxFrameAgeMs: Long,
    val frameTimeoutMs: Long,
    val stepLimit: Int,
    val stopOnInvalidFrame: Boolean = false,
    val continuous: Boolean = false,
    val waitOnLoss: Boolean = false,
    val progressGuard: Boolean = false,
)

internal sealed interface CenteringStepResult {
    data class Completed(val elapsedRealtimeNs: Long) : CenteringStepResult
    data class Reconsider(val firstFrameId: Long) : CenteringStepResult
    data class RetryAfter(val elapsedRealtimeNs: Long) : CenteringStepResult
    data class Stopped(val reason: CenteringStop) : CenteringStepResult
}

internal val TargetSignal.horizontalOffsetPercent: Double?
    get() = center?.let { (it.x / width - 0.5) * 100 }

internal fun Double.centeringDirection(): CenteringDirection? = when {
    abs(this) <= CENTERING_DEAD_ZONE_PERCENT -> null
    this > 0 -> CenteringDirection.RIGHT
    else -> CenteringDirection.LEFT
}

internal fun TargetSignal.centeringIssue(afterNs: Long, nowNs: Long, maxFrameAgeMs: Long): CenteringFrameIssue? {
    val age = stamp.ageAt(nowNs)
    return when {
        timingIssue != null || age == null || dispatchNs > nowNs -> CenteringFrameIssue.INVALID_CLOCK
        checkNotNull(stamp.captureNs) <= afterNs -> CenteringFrameIssue.EARLY
        age > maxFrameAgeMs -> CenteringFrameIssue.STALE
        else -> null
    }
}

/** The transport returns a completion timestamp only after the step has finished. */
internal suspend fun runCenteringLoop(
    frames: ReceiveChannel<TargetSignal>,
    startNs: Long,
    policy: CenteringPolicy,
    nowNs: () -> Long,
    onFrame: (TargetSignal, requiredAfterNs: Long, CenteringFrameIssue?) -> Unit,
    onHold: (CenteringStop) -> Unit = {},
    prepareFrame: (TargetSignal, Long) -> TargetSignal = { frame, _ -> frame },
    lossRevision: (TargetSignal) -> Long? = { null },
    currentLossRevision: () -> Long? = { null },
    mayStopForStepLimit: (TargetSignal, Long) -> Boolean = { _, _ -> true },
    move: suspend (step: Int, CenteringDirection, TargetSignal, requiredAfterNs: Long) -> CenteringStepResult,
): CenteringStop {
    var afterNs = startNs
    var completedSteps = 0
    var firstFrameId = 0L
    var lastSteppedFrameId = 0L
    var previousOffset: Double? = null
    var unproductiveSteps = 0
    var previousRevision: Long? = null
    while (true) {
        suspend fun nextFrame(): Pair<TargetSignal, CenteringFrameIssue?> {
            var frame: TargetSignal
            var issue: CenteringFrameIssue?
            do {
                do {
                    frame = frames.receive()
                    currentCoroutineContext().ensureActive()
                } while (frame.frameId < firstFrameId || frame.frameId <= lastSteppedFrameId)
                issue = frame.centeringIssue(afterNs, nowNs(), policy.maxFrameAgeMs)
                if (issue == null) frame = prepareFrame(frame, nowNs())
                onFrame(frame, afterNs, issue)
            } while (issue != null && (!policy.stopOnInvalidFrame || issue.stop == null))
            return frame to issue
        }
        val received = if (policy.waitOnLoss) withTimeoutOrNull(policy.frameTimeoutMs) { nextFrame() }
            else if (policy.continuous) nextFrame()
            else withTimeoutOrNull(policy.frameTimeoutMs) { nextFrame() } ?: return CenteringStop.FRAME_TIMEOUT
        if (received == null) {
            previousOffset = null
            unproductiveSteps = 0
            onHold(CenteringStop.TARGET_LOST)
            continue
        }
        val (frame, issue) = received
        issue?.stop?.let { return it }
        val revision = lossRevision(frame)
        val currentRevision = currentLossRevision()
        if (currentRevision != null && revision != currentRevision) {
            previousOffset = null
            unproductiveSteps = 0
            onHold(CenteringStop.TARGET_LOST)
            continue
        }
        if (revision != previousRevision) {
            previousOffset = null
            unproductiveSteps = 0
            previousRevision = revision
        }
        val offset = frame.horizontalOffsetPercent
        val hold = if (offset == null) CenteringStop.TARGET_LOST else if (offset.centeringDirection() == null) CenteringStop.CENTERED else null
        if (hold != null) {
            if (!policy.continuous || (hold == CenteringStop.TARGET_LOST && !policy.waitOnLoss)) return hold
            if (hold == CenteringStop.CENTERED && !policy.progressGuard) completedSteps = 0
            if (hold == CenteringStop.TARGET_LOST || hold == CenteringStop.CENTERED) { previousOffset = null; unproductiveSteps = 0 }
            onHold(hold)
            continue
        }
        val direction = checkNotNull(offset).centeringDirection()!!
        val nextUnproductive = previousOffset?.let { if (abs(offset) >= it - 1.0) unproductiveSteps + 1 else 0 } ?: 0
        if (policy.progressGuard) {
            if (nextUnproductive >= policy.stepLimit) {
                if (mayStopForStepLimit(frame, afterNs)) return CenteringStop.STEP_LIMIT
                previousOffset = null
                unproductiveSteps = 0
                onHold(CenteringStop.TARGET_LOST)
                continue
            }
        } else if (completedSteps >= policy.stepLimit) return CenteringStop.STEP_LIMIT

        when (val result = move(completedSteps + 1, direction, frame, afterNs)) {
            is CenteringStepResult.Stopped -> {
                if (!policy.continuous || (result.reason != CenteringStop.CENTERED &&
                        !(policy.waitOnLoss && result.reason == CenteringStop.TARGET_LOST))) return result.reason
                if (result.reason == CenteringStop.CENTERED && !policy.progressGuard) completedSteps = 0
                previousOffset = null
                unproductiveSteps = 0
                onHold(result.reason)
            }
            is CenteringStepResult.Reconsider -> firstFrameId = result.firstFrameId
            is CenteringStepResult.RetryAfter -> afterNs = result.elapsedRealtimeNs
            is CenteringStepResult.Completed -> {
                previousOffset = abs(offset)
                unproductiveSteps = nextUnproductive
                lastSteppedFrameId = frame.frameId
                afterNs = result.elapsedRealtimeNs
                completedSteps++
            }
        }
    }
}
