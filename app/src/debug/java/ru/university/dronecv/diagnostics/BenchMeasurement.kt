package ru.university.dronecv.diagnostics

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import java.util.UUID
import org.json.JSONObject
import org.json.JSONArray
import ru.university.dronecv.camera.ExposureEvidence
import ru.university.dronecv.camera.ExposureEvidenceStore
import ru.university.dronecv.camera.LiveController
import ru.university.dronecv.camera.TrackingSignal
import ru.university.dronecv.weact.UsbTraceSnapshot
import ru.university.dronecv.weact.toJsonLines

internal sealed interface BenchRecord {
    data class Gyro(val timestampNs: Long, val receiveNs: Long, val x: Float, val y: Float, val z: Float, val accuracy: Int) : BenchRecord
    data class Visual(val timestampNs: Long?, val receiveNs: Long, val source: Long, val generation: Long,
        val sequence: Long, val track: Long?, val x: Double?, val width: Int, val height: Int,
        val timebase: String, val issue: String?, val lastYoloNs: Long?, val normalizedError: Double?,
        val reason: String?, val geometry: ExposureEvidence?, val y: Double? = null,
        val normalizedErrorY: Double? = null) : BenchRecord
    data class Loss(val receiveNs: Long, val source: String) : BenchRecord
}

internal data class BenchMeasurementSnapshot(val id: String, val sensor: String, val device: String, val startedNs: Long,
    val stoppedNs: Long, val endReason: String, val dropped: Long, val records: List<BenchRecord>, val usbStartTotal: Long,
    val usb: UsbTraceSnapshot, val preStartGyro: Long = 0, val preStartVisual: Long = 0) {
    fun toJsonLines(): String = buildString {
        fun emit(o: JSONObject) { append(o.toString()).append('\n') }
        val endTotal = try { Math.addExact(usb.dropped, usb.entries.size.toLong()) } catch (_: ArithmeticException) { -1L }
        val recordingDropped = usbRecordingDropped(usbStartTotal, endTotal, usb.entries.size)
        emit(JSONObject().put("type", "bench_measurement").put("version", 1).put("id", id)
            .put("clock", "elapsed_realtime_ns").put("sensor", sensor).put("device", device).put("started_ns", startedNs)
            .put("stopped_ns", stoppedNs).put("end_reason", endReason).put("dropped", dropped).put("usb_start_total", usbStartTotal)
            .put("usb_end_total", endTotal).put("usb_recording_dropped", recordingDropped ?: JSONObject.NULL)
            .put("pre_start_gyro_excluded", preStartGyro).put("pre_start_visual_excluded", preStartVisual))
        records.forEach { record ->
            val o = JSONObject()
            when (record) {
                is BenchRecord.Gyro -> o.put("type", "gyro").put("timestamp_ns", record.timestampNs)
                    .put("receive_ns", record.receiveNs).put("x_rad_s", record.x.toDouble())
                    .put("y_rad_s", record.y.toDouble()).put("z_rad_s", record.z.toDouble()).put("accuracy", record.accuracy)
                is BenchRecord.Visual -> o.put("type", "visual").put("timestamp_ns", record.timestampNs ?: JSONObject.NULL)
                    .put("receive_ns", record.receiveNs).put("source", record.source).put("generation", record.generation)
                    .put("sequence", record.sequence).put("track", record.track ?: JSONObject.NULL)
                    .put("x", record.x ?: JSONObject.NULL).put("width", record.width).put("height", record.height)
                    .put("timebase", record.timebase).put("issue", record.issue ?: JSONObject.NULL)
                    .put("last_yolo_ns", record.lastYoloNs ?: JSONObject.NULL)
                    .put("normalized_error", record.normalizedError ?: JSONObject.NULL)
                    .put("y", record.y ?: JSONObject.NULL).put("normalized_error_y", record.normalizedErrorY ?: JSONObject.NULL)
                    .put("reason", record.reason ?: JSONObject.NULL)
                    .put("geometry", record.geometry?.let { g -> JSONObject()
                        .put("logical_id", g.result.logicalId ?: JSONObject.NULL).put("physical_id", g.result.physicalId ?: JSONObject.NULL)
                        .put("zoom", g.result.zoom?.toDouble() ?: JSONObject.NULL).put("sensor_crop", g.result.sensorCrop ?: JSONObject.NULL)
                        .put("stabilization_off", g.result.stabilizationOff).put("crop", JSONArray(g.crop))
                        .put("rotation", g.rotation).put("width", g.width).put("height", g.height)
                    } ?: JSONObject.NULL)
                is BenchRecord.Loss -> o.put("type", "loss").put("receive_ns", record.receiveNs).put("source", record.source)
            }
            emit(o)
        }
        append(usbRecordingSuffix(usbStartTotal, endTotal, usb).toJsonLines("elapsed_realtime_ns"))
    }
}

internal fun usbRecordingDropped(startTotal: Long, endTotal: Long, retained: Int): Long? {
    if (startTotal < 0 || endTotal < startTotal || retained < 0 || retained.toLong() > endTotal) return null
    return (endTotal - startTotal - retained).coerceAtLeast(0)
}

internal fun usbRecordingSuffix(startTotal: Long, endTotal: Long, snapshot: UsbTraceSnapshot): UsbTraceSnapshot {
    val actualTotal = try { Math.addExact(snapshot.dropped, snapshot.entries.size.toLong()) } catch (_: ArithmeticException) { -1L }
    val dropped = if (snapshot.dropped < 0 || actualTotal != endTotal) null else usbRecordingDropped(startTotal, endTotal, snapshot.entries.size)
    val count = if (dropped == null) 0 else (endTotal - startTotal).coerceAtMost(snapshot.entries.size.toLong()).toInt()
    return snapshot.copy(entries = snapshot.entries.takeLast(count))
}

/** A bounded recording retains an explicit loss count; overflow never authorizes calibration. */
internal class BenchRecordBuffer(private val capacity: Int = 24_000, private val startedNs: Long = 0) {
    init { require(capacity > 0 && startedNs >= 0) }
    private val records = ArrayDeque<BenchRecord>()
    private var dropped = 0L
    private var sealed = false
    private var preStartGyro = 0L
    private var preStartVisual = 0L
    @Synchronized fun add(record: BenchRecord) {
        if (sealed) return
        when (record) {
            is BenchRecord.Gyro -> if (record.timestampNs > 0 && record.timestampNs < startedNs) { preStartGyro++; return }
            is BenchRecord.Visual -> if (record.timestampNs != null && record.timestampNs > 0 && record.timestampNs < startedNs) { preStartVisual++; return }
            is BenchRecord.Loss -> Unit
        }
        if (records.size == capacity) { records.removeFirst(); dropped++ }
        records.addLast(record)
    }
    @Synchronized fun excludeGyroBeforeStart(timestampNs: Long): Boolean {
        if (timestampNs <= 0 || timestampNs >= startedNs) return false
        if (!sealed) preStartGyro++
        return true
    }
    @Synchronized fun excludedBeforeStart(): Pair<Long, Long> = preStartGyro to preStartVisual
    @Synchronized fun snapshot(): Pair<Long, List<BenchRecord>> = dropped to records.toList()
    @Synchronized fun seal(): Pair<Long, List<BenchRecord>> { sealed = true; return dropped to records.toList() }
}

internal class BenchMeasurementRecorder(context: Context, private val controller: LiveController<*>,
    private val strictSource: Boolean = false, private val onInvalidated: () -> Unit = {}) : SensorEventListener, AutoCloseable {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val sensor = manager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val id = UUID.randomUUID().toString()
    private val startedNs = SystemClock.elapsedRealtimeNanos()
    private val buffer = BenchRecordBuffer(startedNs = startedNs)
    private val usbStartTotal = AndroidWeActTrace.buffer.snapshot().let {
        try { Math.addExact(it.dropped, it.entries.size.toLong()) } catch (_: ArithmeticException) { -1L }
    }
    private var observer: AutoCloseable? = null
    @Volatile private var running = false
    private var attempted = false
    private var callbackThread: HandlerThread? = null
    private var finished: BenchMeasurementSnapshot? = null
    private var cleaned = false
    private var cleanupFailure: Throwable? = null
    private data class SourceIdentity(val source: Long, val generation: Long, val track: Long,
        val result: ru.university.dronecv.camera.ExposureResult, val width: Int, val height: Int,
        val crop: List<Int>, val rotation: Int)
    @Volatile private var identity: SourceIdentity? = null
    @Volatile private var latestCaptureNs = 0L
    @Volatile private var latestYoloNs = 0L
    private val invalid = java.util.concurrent.atomic.AtomicBoolean(false)

    fun sourceFresh(now: Long): Boolean = !invalid.get() && running && identity != null &&
        now >= latestCaptureNs && now - latestCaptureNs < 250_000_000L &&
        now >= latestYoloNs && now - latestYoloNs < 1_000_000_000L

    private fun invalidateSource() { if (invalid.compareAndSet(false, true)) onInvalidated() }

    @Synchronized fun start(): String? {
        if (attempted || finished != null) return "Запись уже запускалась"
        attempted = true
        val s = sensor ?: return "Гироскоп недоступен"
        running = true
        var initial = true
        var initialUsable = false
        observer = controller.observeFraming({ signal ->
            if (initial) {
                initial = false
                initialUsable = signal != null && isUsableVisual(signal, SystemClock.elapsedRealtimeNanos()) &&
                    (!strictSource || acceptSource(signal))
                if (initialUsable) visual(signal)
            } else if (running) {
                visual(signal)
                if (strictSource && (signal == null || !isUsableVisual(signal, SystemClock.elapsedRealtimeNanos()) || !acceptSource(signal))) invalidateSource()
            }
        }) {
            if (running) {
                buffer.add(BenchRecord.Loss(SystemClock.elapsedRealtimeNanos(), "visual"))
                invalidateSource()
            }
        }
            ?: run { running = false; buffer.seal(); return "Поток отслеживания B недоступен или занят" }
        if (!initialUsable) {
            running = false; buffer.seal(); observer?.close(); observer = null
            return "Сначала получите рамку B на неподвижной цели"
        }
        val thread = try { HandlerThread("BenchGyroscope").also { it.start() } } catch (_: RuntimeException) {
            running = false; buffer.seal(); observer?.close(); observer = null
            return "Не удалось запустить запись гироскопа"
        }
        callbackThread = thread
        val registered = try { manager?.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME, Handler(thread.looper)) == true }
        catch (_: RuntimeException) { false }
        if (!registered) {
            running = false
            buffer.seal()
            observer?.close(); observer = null
            thread.quitSafely(); callbackThread = null
            return "Не удалось включить гироскоп"
        }
        return null
    }
    @Synchronized override fun onSensorChanged(event: SensorEvent) {
        if (!running || event.sensor.type != Sensor.TYPE_GYROSCOPE) return
        if (buffer.excludeGyroBeforeStart(event.timestamp)) return
        if (event.values.size < 3) { buffer.add(BenchRecord.Loss(SystemClock.elapsedRealtimeNanos(), "gyro_invalid")); if (strictSource) invalidateSource(); return }
        val x = event.values[0]; val y = event.values[1]; val z = event.values[2]
        if (!x.isFinite() || !y.isFinite() || !z.isFinite()) {
            buffer.add(BenchRecord.Loss(SystemClock.elapsedRealtimeNanos(), "gyro_invalid")); if (strictSource) invalidateSource(); return
        }
        buffer.add(BenchRecord.Gyro(event.timestamp, SystemClock.elapsedRealtimeNanos(), x, y, z, event.accuracy))
    }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    private fun visual(signal: TrackingSignal?) {
        if (!running) return
        val now = SystemClock.elapsedRealtimeNanos()
        if (signal == null) { buffer.add(BenchRecord.Loss(now, "visual")); return }
        val o = signal.observation
        val valid = isUsableVisual(signal, now)
        val center = if (valid) simulationFrame(signal).first.center else null
        val geometry = o.stamp.captureNs?.let { ExposureEvidenceStore.get(o.key.source, it) }
        buffer.add(BenchRecord.Visual(o.stamp.captureNs, now, o.key.source, o.key.generation, o.key.sequence,
            o.trackId, signal.center?.x, signal.width, signal.height, o.stamp.timebase.name,
            o.stamp.timingIssue(signal.dispatchNs), o.lastYoloStamp?.captureNs,
            center?.let { (it.x - signal.width / 2.0) / signal.width }, o.reason, geometry,
            signal.center?.y, center?.let { (it.y - signal.height / 2.0) / signal.height }))
    }
    private fun acceptSource(signal: TrackingSignal): Boolean {
        val o = signal.observation
        val capture = o.stamp.captureNs ?: return false
        val yolo = o.lastYoloStamp?.captureNs ?: return false
        val track = o.trackId ?: return false
        val geometry = ExposureEvidenceStore.get(o.key.source, capture) ?: return false
        val next = SourceIdentity(o.key.source, o.key.generation, track, geometry.result,
            geometry.width, geometry.height, geometry.crop, geometry.rotation)
        if (identity != null && identity != next) return false
        identity = next
        latestCaptureNs = capture
        latestYoloNs = yolo
        return true
    }
    private fun isUsableVisual(signal: TrackingSignal, now: Long): Boolean {
        val o = signal.observation
        val capture = o.stamp.captureNs
        val confirmation = o.lastYoloStamp?.captureNs
        return o.trackId != null && o.reason != "yolo_ambiguous_or_other_target" && capture != null &&
            confirmation != null && o.stamp.timingIssue(now) == null && o.lastYoloStamp?.timingIssue(now) == null &&
            now >= capture && now - capture < 250_000_000L && now >= confirmation &&
            now - confirmation < 1_000_000_000L && confirmation <= capture && simulationFrame(signal).first.center != null
    }
    @Synchronized fun sealAutoIfFresh(now: Long): BenchMeasurementSnapshot? {
        if (!sourceFresh(now)) return null
        return seal("operator")
    }
    @Synchronized fun sealAutoAborted(): BenchMeasurementSnapshot = seal("auto_aborted")
    @Synchronized private fun seal(reason: String): BenchMeasurementSnapshot {
        finished?.let { return it }
        running = false
        val (dropped, records) = buffer.seal()
        val stopped = SystemClock.elapsedRealtimeNanos()
        return BenchMeasurementSnapshot(id, sensor?.let { "${it.vendor} ${it.name} v${it.version} type=${it.type} resolution=${it.resolution} minDelayUs=${it.minDelay}" } ?: "unknown",
            "${Build.MANUFACTURER} ${Build.MODEL} ${Build.FINGERPRINT}",
            startedNs, stopped, reason, dropped, records, usbStartTotal, AndroidWeActTrace.buffer.snapshot(),
            buffer.excludedBeforeStart().first, buffer.excludedBeforeStart().second).also { finished = it }
    }
    @Synchronized fun cleanup(): Throwable? {
        if (cleaned) return cleanupFailure
        cleaned = true
        val resources = (callbackThread to observer).also { callbackThread = null; observer = null }
        var error: Throwable? = null
        fun close(block: () -> Unit) { try { block() } catch (e: Throwable) { if (error == null) error = e else error?.addSuppressed(e) } }
        close { manager?.unregisterListener(this) }
        close { resources.first?.quitSafely() }
        close { resources.second?.close() }
        cleanupFailure = error
        return error
    }
    fun finish(reason: String = "operator"): BenchMeasurementSnapshot {
        val snapshot = seal(reason)
        cleanup()?.let { throw it }
        return snapshot
    }
    override fun close() { finish("closed") }
}
