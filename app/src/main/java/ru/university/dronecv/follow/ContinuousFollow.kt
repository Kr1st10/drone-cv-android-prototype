package ru.university.dronecv.follow

import ru.university.dronecv.gimbal.DjiRsSpeedCodec

internal data class FollowPlaneControl(val xx: Double, val xy: Double, val yx: Double, val yy: Double) {
    init {
        val values = listOf(xx, xy, yx, yy)
        require(values.all { it.isFinite() })
        val scale = values.maxOf { kotlin.math.abs(it) }
        require(scale >= 1e-9)
        val determinant = (xx / scale) * (yy / scale) - (xy / scale) * (yx / scale)
        require(kotlin.math.abs(determinant) >= 1e-3)
    }
}

/** Values must come from a separately validated installation and operating envelope. */
internal data class FollowProfile(
    val id: String,
    val geometry: String,
    val validationEvidence: String,
    val gain: Double,
    val lambda: Double,
    val maxSpeed: Double,
    val maxAcceleration: Double,
    val deadEnter: Double,
    val deadExit: Double,
    val plane: FollowPlaneControl? = null,
) {
    init {
        require(id.isNotBlank() && geometry.isNotBlank() && validationEvidence.isNotBlank())
        require(gain.isFinite() && kotlin.math.abs(gain) >= 1e-9)
        require(lambda.isFinite() && lambda > 0)
        require(maxSpeed.isFinite() && maxSpeed > 0 && maxSpeed * 10 <= DjiRsSpeedCodec.MAX_TENTHS_PER_SECOND)
        require(maxAcceleration.isFinite() && maxAcceleration > 0)
        require(plane == null || gain == plane.xx)
        require(deadEnter.isFinite() && deadExit.isFinite() && deadEnter >= 0 && deadExit > deadEnter)
    }
}

internal data class FollowContext(val generation: Long, val source: Long, val track: Long, val geometry: String)

internal data class FollowObservation(
    val context: FollowContext,
    val epoch: Long,
    val sequence: Long,
    val captureNs: Long,
    val confirmationNs: Long,
    val synchronizedClock: Boolean,
    val trackingValid: Boolean,
    val unambiguous: Boolean,
    val error: Double,
    val publicationNs: Long? = null,
    val verticalError: Double? = null,
)

internal enum class FollowState { IDLE, ACQUIRE, FOLLOW, HOLD, LOST, STOPPED, FAULT }
internal enum class FollowReason { STARTED, PROFILE_REQUIRED, WAITING, TRACKING, CENTERED, INVALID, EXPIRED, CONTEXT_CHANGED, STOPPED, TRANSPORT_FAULT, CLOCK_ERROR }
internal data class FollowDecision(val state: FollowState, val reason: FollowReason, val speedTenths: Int = 0, val epoch: Long = 0, val pitchSpeedTenths: Int = 0)

/**
 * Serial, side-effect-free with respect to hardware. All timestamps use one monotonic clock.
 * Call tick even without frames and recheck the returned decision at the actual TX boundary.
 * Zero is a requested neutral value, not evidence that a motor stopped or that TX succeeded.
 */
internal class ContinuousFollow {
    private var epoch = 0L
    private var state = FollowState.IDLE
    private var profile: FollowProfile? = null
    private var context: FollowContext? = null
    private var observation: FollowObservation? = null
    private var lastSequence = 0L
    private var lastCapture = 0L
    private var confirmationAfter = 0L
    private var lastNow = 0L
    private var lastSpeed = 0.0
    private var lastPitchSpeed = 0.0
    private var centered = true
    private var lastDecision = FollowDecision(FollowState.IDLE, FollowReason.WAITING)

    fun start(profile: FollowProfile?, context: FollowContext, nowNs: Long): FollowDecision {
        if (state == FollowState.FAULT) return lastDecision
        if (nowNs <= 0 || nowNs < lastNow) return revoke(FollowReason.CLOCK_ERROR)
        if (!advanceEpoch()) return lastDecision
        lastNow = nowNs
        if (profile != null && profile.geometry != context.geometry) return revoke(FollowReason.CONTEXT_CHANGED)
        this.profile = profile
        this.context = context
        observation = null
        lastSequence = 0
        lastCapture = 0
        confirmationAfter = 0
        lastSpeed = 0.0
        lastPitchSpeed = 0.0
        centered = true
        state = if (profile == null) FollowState.STOPPED else FollowState.ACQUIRE
        return decision(if (profile == null) FollowReason.PROFILE_REQUIRED else FollowReason.STARTED)
    }

    fun observe(value: FollowObservation, nowNs: Long): FollowDecision {
        if (state != FollowState.ACQUIRE && state != FollowState.FOLLOW && state != FollowState.HOLD) return lastDecision
        if (value.epoch != epoch) return tick(nowNs)
        if (nowNs < lastNow || nowNs <= 0) return revoke(FollowReason.CLOCK_ERROR)
        if (value.sequence < lastSequence || value.captureNs < lastCapture) return tick(nowNs)
        if (value.context != context) return revoke(FollowReason.CONTEXT_CHANGED)
        if (!value.trackingValid) return lose(FollowReason.INVALID, nowNs)
        if ((value.captureNs == lastCapture) != (value.sequence == lastSequence)) return revoke(FollowReason.INVALID)
        if (!value.synchronizedClock || !value.unambiguous || !value.error.isFinite() ||
            (profile?.plane != null && value.verticalError?.isFinite() != true) ||
            value.sequence <= 0 || value.captureNs <= 0 || value.confirmationNs <= 0 ||
            value.confirmationNs > value.captureNs || value.captureNs > nowNs) return revoke(FollowReason.INVALID)
        if (observation?.let { value.confirmationNs < it.confirmationNs } == true) return revoke(FollowReason.INVALID)
        if (value.confirmationNs <= confirmationAfter) return tick(nowNs)
        if (!fresh(value, nowNs)) return lose(FollowReason.EXPIRED, nowNs)
        observation = value
        lastSequence = value.sequence
        lastCapture = value.captureNs
        return tick(nowNs)
    }

    fun tick(nowNs: Long): FollowDecision {
        if (state == FollowState.LOST) {
            if (nowNs < lastNow || nowNs <= 0) return revoke(FollowReason.CLOCK_ERROR)
            lastNow = nowNs
            state = FollowState.ACQUIRE
            return decision(FollowReason.WAITING)
        }
        if (state != FollowState.ACQUIRE && state != FollowState.FOLLOW && state != FollowState.HOLD) return lastDecision
        if (nowNs < lastNow || nowNs <= 0) return revoke(FollowReason.CLOCK_ERROR)
        val elapsed = (nowNs - lastNow) / 1e9
        lastNow = nowNs
        val current = observation ?: return decision(FollowReason.WAITING)
        if (!fresh(current, nowNs)) return lose(FollowReason.EXPIRED, nowNs)
        val p = checkNotNull(profile)
        val plane = p.plane
        if (plane != null) return tickPlane(current, p, plane, elapsed)
        val magnitude = kotlin.math.abs(current.error)
        centered = if (centered) magnitude < p.deadExit else magnitude <= p.deadEnter
        val target = if (centered) 0.0 else (-p.lambda * current.error / p.gain).coerceIn(-p.maxSpeed, p.maxSpeed)
        val delta = p.maxAcceleration * elapsed
        lastSpeed = target.coerceIn(lastSpeed - delta, lastSpeed + delta).coerceIn(-p.maxSpeed, p.maxSpeed)
        val quantized = kotlin.math.round(lastSpeed * 10).toInt().coerceIn(-kotlin.math.floor(p.maxSpeed * 10).toInt(), kotlin.math.floor(p.maxSpeed * 10).toInt())
        state = if (centered && quantized == 0) FollowState.HOLD else FollowState.FOLLOW
        return decision(if (centered) FollowReason.CENTERED else FollowReason.TRACKING, quantized)
    }

    private fun tickPlane(current: FollowObservation, p: FollowProfile, plane: FollowPlaneControl, elapsed: Double): FollowDecision {
        val y = current.verticalError ?: return revoke(FollowReason.INVALID)
        val magnitude = kotlin.math.hypot(current.error, y)
        if (!magnitude.isFinite()) return revoke(FollowReason.INVALID)
        centered = if (centered) magnitude < p.deadExit else magnitude <= p.deadEnter
        val scale = listOf(plane.xx, plane.xy, plane.yx, plane.yy).maxOf { kotlin.math.abs(it) }
        val xx = plane.xx / scale; val xy = plane.xy / scale
        val yx = plane.yx / scale; val yy = plane.yy / scale
        val det = xx * yy - xy * yx
        var targetYaw = if (centered) 0.0 else -p.lambda * ((yy * current.error - xy * y) / det) / scale
        var targetPitch = if (centered) 0.0 else -p.lambda * ((xx * y - yx * current.error) / det) / scale
        val targetNorm = kotlin.math.hypot(targetYaw, targetPitch)
        val maxDelta = p.maxAcceleration * elapsed
        if (!targetNorm.isFinite() || !maxDelta.isFinite()) return revoke(FollowReason.INVALID)
        if (targetNorm > p.maxSpeed) {
            targetYaw *= p.maxSpeed / targetNorm
            targetPitch *= p.maxSpeed / targetNorm
        }
        val dy = targetYaw - lastSpeed; val dp = targetPitch - lastPitchSpeed
        val deltaNorm = kotlin.math.hypot(dy, dp)
        if (!deltaNorm.isFinite()) return revoke(FollowReason.INVALID)
        val factor = if (deltaNorm > maxDelta) maxDelta / deltaNorm else 1.0
        lastSpeed += dy * factor
        lastPitchSpeed += dp * factor
        var yaw = kotlin.math.round(lastSpeed * 10).toInt()
        var pitch = kotlin.math.round(lastPitchSpeed * 10).toInt()
        val speedLimit = p.maxSpeed * 10
        val quantizedNorm = kotlin.math.hypot(yaw.toDouble(), pitch.toDouble())
        if (quantizedNorm > speedLimit) {
            val quantizedScale = speedLimit / quantizedNorm
            yaw = (yaw * quantizedScale).toInt()
            pitch = (pitch * quantizedScale).toInt()
        }
        state = if (centered && yaw == 0 && pitch == 0) FollowState.HOLD else FollowState.FOLLOW
        return decision(if (centered) FollowReason.CENTERED else FollowReason.TRACKING, yaw, pitch)
    }

    fun stop(): FollowDecision = revoke(FollowReason.STOPPED)

    /** Ambiguous transport outcomes latch until the controller is replaced after external recovery. */
    fun transportFault(): FollowDecision {
        if (state != FollowState.FAULT && epoch < Long.MAX_VALUE) epoch++
        state = FollowState.FAULT
        observation = null
        lastSpeed = 0.0
        lastPitchSpeed = 0.0
        return decision(FollowReason.TRANSPORT_FAULT)
    }

    private fun fresh(value: FollowObservation, now: Long) =
        now >= value.captureNs && now - value.captureNs < 250_000_000L &&
            now >= value.confirmationNs && now - value.confirmationNs < 1_000_000_000L

    private fun lose(reason: FollowReason, nowNs: Long): FollowDecision {
        confirmationAfter = maxOf(confirmationAfter, nowNs)
        if (!advanceEpoch()) return lastDecision
        state = FollowState.LOST
        observation = null
        lastSpeed = 0.0
        lastPitchSpeed = 0.0
        return decision(reason)
    }

    private fun revoke(reason: FollowReason): FollowDecision {
        if (state == FollowState.FAULT) return lastDecision
        if (!advanceEpoch()) return lastDecision
        state = FollowState.STOPPED
        observation = null
        lastSpeed = 0.0
        lastPitchSpeed = 0.0
        return decision(reason)
    }

    private fun advanceEpoch(): Boolean {
        if (epoch == Long.MAX_VALUE) {
            state = FollowState.FAULT
            observation = null
            lastSpeed = 0.0
            lastPitchSpeed = 0.0
            decision(FollowReason.INVALID)
            return false
        }
        epoch++
        return true
    }

    private fun decision(reason: FollowReason, speed: Int = 0, pitch: Int = 0): FollowDecision =
        FollowDecision(state, reason, speed, epoch, pitch).also { lastDecision = it }
}
