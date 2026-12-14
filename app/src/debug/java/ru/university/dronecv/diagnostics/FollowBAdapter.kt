package ru.university.dronecv.diagnostics

import ru.university.dronecv.camera.TrackingSignal
import ru.university.dronecv.follow.FollowContext
import ru.university.dronecv.follow.FollowDecision
import ru.university.dronecv.follow.FollowObservation

/** Called under the camera publication lock. Loss is delivered before a subsequent frame. */
internal class FollowBAdapter(
    private val source: Long,
    private val nowNs: () -> Long,
    private val start: (FollowContext) -> FollowDecision,
    private val observe: (FollowObservation, Long) -> Unit,
    private val invalidate: (Long) -> Unit,
    private val geometry: (Long) -> String? = { null },
    private val captureAfterNs: () -> Long = { 0L },
    private val visualLoss: (Long) -> Unit = invalidate,
    private val candidateCapture: (Long) -> Unit = {},
    private val onGeometryChange: () -> Unit = {},
) {
    private var context: FollowContext? = null
    private var sessionContext: FollowContext? = null
    private var contextRevoked = false
    private var epoch = 0L
    private var revokedAt = 0L
    private var revision = 0L
    private var usable = false
    private var validUntil = 0L

    fun accept(signal: TrackingSignal?) {
        if (contextRevoked) return
        val now = nowNs()
        if (usable && now >= validUntil) lost()
        val frame = signal?.let { simulationFrame(it) }
        val item = signal?.observation
        val capture = item?.stamp?.captureNs
        val confirmation = item?.lastYoloStamp?.captureNs
        val candidate = if (signal != null && item != null && item.trackId != null &&
            item.reason != "yolo_ambiguous_or_other_target" &&
            item.key.source == source && frame?.first?.center != null && capture != null && confirmation != null &&
            item.stamp.timingIssue(now) == null && item.lastYoloStamp?.timingIssue(now) == null &&
            now >= capture && now - capture < 250_000_000L && now >= confirmation &&
            now - confirmation < 1_000_000_000L && confirmation <= capture) {
            FollowContext(item.key.generation, source, item.trackId,
                geometry(capture) ?: "${signal.width}x${signal.height}")
        } else null
        val bound = sessionContext
        val fresh = item != null && capture != null && item.stamp.timingIssue(now) == null &&
            now >= capture && now - capture < 250_000_000L
        val actualGeometry = if (fresh) geometry(checkNotNull(capture)) else null
        if (bound != null && item != null &&
            (item.key.source != bound.source || item.key.generation != bound.generation ||
                (actualGeometry != null && actualGeometry != bound.geometry))) {
            contextRevoked = true
            lost(hard = true)
            onGeometryChange()
            return
        }
        if (candidate == null || (context != null && candidate != context)) {
            if (usable || context != null) {
                revision++
                val previous = context
                val sameSourceAndGeometry = signal == null || (previous != null && item != null &&
                    item.key.source == previous.source && item.key.generation == previous.generation &&
                    capture != null && item.stamp.timingIssue(now) == null &&
                    (item.lastYoloStamp?.let { yolo ->
                        yolo.timingIssue(now) == null && yolo.captureNs?.let { it <= capture } == true
                    } ?: true) && geometry(capture) == previous.geometry)
                if (candidate == null && sameSourceAndGeometry) visualLoss(revision) else invalidate(revision)
                revokedAt = now
                usable = false
                context = null
            }
        }
        if (candidate == null) return
        if (context == null) {
            val barrier = maxOf(revokedAt, captureAfterNs())
            if (checkNotNull(capture) <= barrier || checkNotNull(confirmation) <= barrier) return
            candidateCapture(capture)
            val acquired = start(candidate)
            if (acquired.state == ru.university.dronecv.follow.FollowState.FAULT ||
                (acquired.state == ru.university.dronecv.follow.FollowState.STOPPED &&
                    acquired.reason != ru.university.dronecv.follow.FollowReason.PROFILE_REQUIRED)) return
            context = candidate
            if (sessionContext == null) sessionContext = candidate
            epoch = acquired.epoch
        }
        usable = true
        validUntil = minOf(checkNotNull(capture) + 250_000_000L, checkNotNull(confirmation) + 1_000_000_000L)
        val actual = checkNotNull(signal)
        observe(FollowObservation(candidate, epoch, checkNotNull(item).key.sequence,
            checkNotNull(capture), checkNotNull(confirmation), true, true, true,
            (checkNotNull(frame).first.center!!.x - actual.width / 2.0) / actual.width, actual.dispatchNs,
            (frame.first.center!!.y - actual.height / 2.0) / actual.height), revision)
    }

    fun lost(hard: Boolean = false) {
        revision++
        revokedAt = nowNs()
        usable = false
        context = null
        if (hard) invalidate(revision) else visualLoss(revision)
    }

    fun expire() {
        if (usable && nowNs() >= validUntil) lost()
    }
}
