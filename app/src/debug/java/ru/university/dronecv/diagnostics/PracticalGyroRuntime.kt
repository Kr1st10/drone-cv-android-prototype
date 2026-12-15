package ru.university.dronecv.diagnostics

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import ru.university.dronecv.camera.ExposureEvidenceStore
import ru.university.dronecv.follow.GyroVector
import ru.university.dronecv.follow.PracticalGyroAnchor
import ru.university.dronecv.follow.PracticalGyroLimits
import ru.university.dronecv.follow.PracticalGyroMode
import ru.university.dronecv.camera.ExposureEvidence

internal enum class FollowDurationPolicy {
    PROFILE_LIMIT, NO_FIXED_LIMIT;

    fun durationNs(profileDurationNs: Long): Long? = when (this) {
        PROFILE_LIMIT -> profileDurationNs
        NO_FIXED_LIMIT -> null
    }
}

internal enum class FollowAnglePolicy {
    PROFILE_LIMIT, NO_ANGLE_LIMITS;

    fun travelRad(profileTravelRad: Double): Double? = when (this) {
        PROFILE_LIMIT -> profileTravelRad
        NO_ANGLE_LIMITS -> null
    }
}

private data class RuntimeMeasurement(val sensor: String, val device: String, val geometry: ExposureEvidence,
    val bias: List<Double>, val gyroAxis: List<Double>, val quietRms: Double, val observedMaxRate: Double,
    val observedMaxAcceleration: Double, val maxStopPathRad: Double, val workspace: PracticalOperatorLimits,
    val mode: PracticalGyroMode, val referenceRms: Double)

/** Owns the sensor listener; revocation runs only after the anchor monitor is released. */
internal class PracticalGyroRuntime private constructor(context: Context, private val m: RuntimeMeasurement,
    private val source: Long, epoch: Long, durationPolicy: FollowDurationPolicy, anglePolicy: FollowAnglePolicy,
    private val onInvalid: (String) -> Unit) : SensorEventListener, AutoCloseable {
    constructor(context: Context, candidate: PracticalProfileCandidate, source: Long, epoch: Long,
        durationPolicy: FollowDurationPolicy, anglePolicy: FollowAnglePolicy, onInvalid: (String) -> Unit) :
        this(context, candidate.measurement.let { m -> RuntimeMeasurement(m.sensor, m.device, m.geometry, m.bias,
            m.gyroAxis, m.quietRms, m.observedMaxRate, m.observedMaxAcceleration, m.pulses.maxOf { it.stopTailRad },
            candidate.workspace, PracticalGyroMode.YAW_AXIS, m.quietRms) }, source, epoch, durationPolicy, anglePolicy, onInvalid)
    constructor(context: Context, candidate: PlanarPracticalProfileCandidate, source: Long, epoch: Long,
        durationPolicy: FollowDurationPolicy, anglePolicy: FollowAnglePolicy, onInvalid: (String) -> Unit) :
        this(context, candidate.measurement.let { m -> RuntimeMeasurement(m.sensor, m.device, m.geometry, m.bias,
            listOf(0.0, 0.0, 0.0), m.quietRms, m.observedMaxRate, m.observedMaxVectorAcceleration, m.maxStopPathRad,
            candidate.workspace, PracticalGyroMode.TOTAL_ROTATION, m.referenceRms) }, source, epoch, durationPolicy, anglePolicy, onInvalid)
    private val manager = context.getSystemService(SensorManager::class.java)
    private val sensor = manager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val thread = HandlerThread("PracticalGyroscope")
    private val closed = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val notified = AtomicBoolean(false)
    private val failure = java.util.concurrent.atomic.AtomicReference<String?>(null)
    private fun invalidate(reason: String) {
        failure.compareAndSet(null, reason)
        if (!closed.get() && notified.compareAndSet(false, true)) onInvalid(reason)
    }
    private val quietWindow = SearchQuietWindow(m.bias, m.referenceRms)
    fun isQuietForSearch(nowNs: Long): Boolean = m.mode == PracticalGyroMode.TOTAL_ROTATION &&
        !closed.get() && failure.get() == null && quietWindow.isQuiet(nowNs)
    private val rateError = maxOf(0.0005, m.quietRms * 2)
    private val quietRate = maxOf(0.005, m.quietRms * 5, rateError * 2)
    private val maxRate = maxOf(m.observedMaxRate * 2, quietRate * 2)
    // Reserve room for fresh-frame and zero-command latency; this is a design margin, not proof of stopping.
    private val remainingTravel = m.workspace.maxTravelRad - maxOf(maxRate * 0.45, m.maxStopPathRad + rateError * 0.45)
    private val limits = PracticalGyroLimits(GyroVector(m.gyroAxis[0], m.gyroAxis[1], m.gyroAxis[2]),
        GyroVector(m.bias[0], m.bias[1], m.bias[2]), quietRate, maxRate, rateError,
        m.observedMaxAcceleration * 2, anglePolicy.travelRad(remainingTravel), 50_000_000, 100_000_000, 100_000_000,
        durationPolicy.durationNs(m.workspace.maxDurationNs), if (m.mode == PracticalGyroMode.TOTAL_ROTATION) maxRate else maxOf(rateError * 2, maxRate / 2),
        if (m.mode == PracticalGyroMode.TOTAL_ROTATION) null else anglePolicy.travelRad(remainingTravel / 2), m.mode)
    private val anchor = PracticalGyroAnchor(limits, epoch, SystemClock.elapsedRealtimeNanos(), 300_000_000,
        3_000_000_000, maxOf(0.001, m.quietRms * 3), maxOf(0.002, m.quietRms * 3),
        movingStart = true, startupTravelRad = remainingTravel, startupMaxRateRadS = m.observedMaxRate)

    fun start(): String? {
        if (closed.get() || !started.compareAndSet(false, true)) return "gyro_already_started_or_closed"
        val s = sensor ?: return "gyro_unavailable"
        val identity = "${s.vendor} ${s.name} v${s.version} type=${s.type} resolution=${s.resolution} minDelayUs=${s.minDelay}"
        val device = "${Build.MANUFACTURER} ${Build.MODEL} ${Build.FINGERPRINT}"
        if (identity != m.sensor || device != m.device) return "sensor_or_device_changed"
        val ok = try {
            thread.start()
            manager?.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME, Handler(thread.looper)) == true
        } catch (_: RuntimeException) { false }
        if (!ok) { if (thread.isAlive) thread.quitSafely(); return "gyro_registration_failed" }
        return null
    }
    fun check(actualSource: Long, capture: Long, now: Long): String? {
        failure.get()?.let { return it }
        if (closed.get() || source != actualSource) return "source_changed"
        val frame = ExposureEvidenceStore.get(actualSource, capture) ?: return "geometry_missing"
        val g = m.geometry
        if (frame.result != g.result || frame.width != g.width || frame.height != g.height || frame.crop != g.crop || frame.rotation != g.rotation) return "geometry_changed"
        val result = anchor.checkCurrent(now, SystemClock::elapsedRealtimeNanos)
        return if (result.valid) null else result.reason ?: "gyro_invalid"
    }
    override fun onSensorChanged(event: SensorEvent) {
        if (closed.get() || event.sensor.type != Sensor.TYPE_GYROSCOPE) return
        if (event.values.size >= 3) quietWindow.add(event.timestamp, event.values[0].toDouble(), event.values[1].toDouble(), event.values[2].toDouble(), event.accuracy)
        else quietWindow.clear()
        val result = if (event.values.size < 3) null else anchor.sample(event.timestamp, SystemClock.elapsedRealtimeNanos(),
            GyroVector(event.values[0].toDouble(), event.values[1].toDouble(), event.values[2].toDouble()), event.accuracy)
        val reason = result?.reason ?: if (result == null) "invalid_sample" else null
        if (reason != null && reason != "anchor_pending") invalidate(reason)
    }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        if (!closed.get() && sensor?.type == Sensor.TYPE_GYROSCOPE && accuracy <= 0) invalidate("invalid_accuracy")
    }
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        manager?.unregisterListener(this)
        if (thread.isAlive) thread.quitSafely()
    }
}

internal class SearchQuietWindow(private val bias: List<Double>, referenceRms: Double) {
    private data class Sample(val time: Long, val squared: Double)
    private val samples = ArrayDeque<Sample>()
    private val threshold = maxOf(0.003, 4 * referenceRms)
    @Synchronized fun clear() = samples.clear()
    @Synchronized fun add(time: Long, x: Double, y: Double, z: Double, accuracy: Int) {
        if (bias.size != 3 || !threshold.isFinite() || !x.isFinite() || !y.isFinite() || !z.isFinite() ||
            bias.any { !it.isFinite() } || time <= 0 || accuracy <= 0 || (samples.isNotEmpty() && time <= samples.last().time)) {
            samples.clear(); return
        }
        val squared = (x-bias[0])*(x-bias[0]) + (y-bias[1])*(y-bias[1]) + (z-bias[2])*(z-bias[2])
        if (!squared.isFinite()) { samples.clear(); return }
        samples.addLast(Sample(time, squared))
        while (samples.size > 2 && samples.elementAt(1).time <= time - 300_000_000L) samples.removeFirst()
        while (samples.size > 512) samples.removeFirst()
    }
    @Synchronized fun isQuiet(now: Long): Boolean {
        if (samples.size < 2 || now < samples.last().time || now - samples.last().time > 100_000_000L ||
            samples.first().time > now - 300_000_000L) return false
        var previous = samples.first().time
        var sum = 0.0
        for (sample in samples) {
            if (sample.time - previous > 50_000_000L) return false
            previous = sample.time
            sum += sample.squared
        }
        return kotlin.math.sqrt(sum / samples.size) < threshold
    }
}
