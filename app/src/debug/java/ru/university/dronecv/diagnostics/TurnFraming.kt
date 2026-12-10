package ru.university.dronecv.diagnostics

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import ru.university.dronecv.camera.LiveController
import ru.university.dronecv.camera.TrackingSignal
import ru.university.dronecv.tracking.VisualPhase

internal data class TurnFramingResult(val before: Double?, val after: Double?, val yaw: Double?, val reason: String?)

/** A passive observer; it never controls the manual turn. */
internal class TurnFraming(private val frames: DiagnosticFrames, private val now: () -> Long) {
    private val events = Channel<Unit>(Channel.CONFLATED)
    private val token = frames.currentToken()
    private var subscription: AutoCloseable? = null
    private var before: TrackingSignal? = null
    private var initial = true
    private var initialReason: String? = null
    private val lock = Any()
    private var latest: TrackingSignal? = null
    private var terminalReason: String? = null

    fun attach(controller: LiveController<*>) {
        subscription = controller.observeFraming({ frame ->
            synchronized(lock) {
                if (initial) {
                    initial = false
                    before = frame?.takeIf { suitable(it) }
                    if (before == null) initialReason = "Нет подходящего свежего кадра до поворота"
                } else {
                    val original = before
                    if (frame == null) {
                        latest = null
                    } else if (original != null && (frame.observation.phase != VisualPhase.TRACKING ||
                        frame.observation.trackId != original.observation.trackId ||
                        frame.observation.key.generation != original.observation.key.generation ||
                        frame.observation.key.source != original.observation.key.source)) {
                        terminalReason = terminalReason ?: "Трек потерян или недоступен"
                    } else latest = frame
                    events.trySend(Unit)
                }
            }
        }, {
            synchronized(lock) { terminalReason = terminalReason ?: "Источник или режим изменён"; events.trySend(Unit) }
        })
        if (subscription == null) initialReason = "Источник YOLO + LK недоступен"
    }

    private fun suitable(frame: TrackingSignal): Boolean {
        val time = now()
        val age = frame.observation.stamp.ageAt(time)
        return frame.observation.phase == VisualPhase.TRACKING && frame.observation.trackId != null &&
            frame.center != null && time < frame.displayUntilNs && age != null && age in 0.0..250.0
    }

    private fun x(frame: TrackingSignal): Double = (checkNotNull(frame.center).x / frame.width - 0.5) * 100.0

    suspend fun finish(yaw: Double?, measuredNs: Long?): TurnFramingResult {
        val original = before
        val result = when {
            yaw == null || measuredNs == null -> TurnFramingResult(original?.let(::x), null, yaw, "Ошибка измерения yaw")
            original == null -> TurnFramingResult(null, null, yaw, initialReason)
            else -> withTimeoutOrNull(2_000) {
                while (true) {
                    events.receive()
                    val ready = synchronized(lock) {
                        val reason = terminalReason
                        val frame = latest
                        val capture = frame?.observation?.stamp?.captureNs
                        when {
                            reason != null -> TurnFramingResult(x(original), null, yaw, reason)
                            frame != null && suitable(frame) && capture != null && capture > measuredNs ->
                                TurnFramingResult(x(original), x(frame), yaw, null)
                            else -> null
                        }
                    }
                    if (ready != null) return@withTimeoutOrNull ready
                }
                @Suppress("UNREACHABLE_CODE") TurnFramingResult(null, null, null, null)
            } ?: TurnFramingResult(x(original), null, yaw, "Нет подходящего свежего кадра после измерения yaw")
        }
        subscription?.close()
        events.close()
        val payload = JSONObject().put("x_before_percent", result.before ?: JSONObject.NULL)
            .put("x_after_percent", result.after ?: JSONObject.NULL).put("yaw_delta_degrees", result.yaw ?: JSONObject.NULL)
            .put("reason", result.reason ?: JSONObject.NULL).toString()
        frames.event(token, "dji_turn_framing", payload, now())
        return result
    }
}
