package ru.university.dronecv.diagnostics

import java.util.concurrent.atomic.AtomicBoolean

internal data class AutoBenchResult(val success: Boolean, val releaseLease: Boolean, val detail: String, val reason: String)
internal sealed interface AutoBenchProgress {
    data class Waiting(val seconds: Int, val nextPulse: Int?) : AutoBenchProgress
    data class Pulse(val index: Int) : AutoBenchProgress
}

internal class AutoBenchSeries(
    val cancelled: AtomicBoolean = AtomicBoolean(false),
    private val nowNs: () -> Long,
    private val pause: (Long) -> Unit,
    private val sourceValid: () -> Boolean,
    private val pulse: (BenchPulseRequest, IntRange) -> BenchPulseResult,
    private val event: (String) -> Unit,
    private val progress: (AutoBenchProgress) -> Unit = {},
) {
    fun run(speed: Int, duration: Int, sequences: IntRange): AutoBenchResult {
        require(speed in 1..100 && duration in 1..250 && sequences.count() == 16)
        val requests = List(4) { BenchPulseRequest(if (it % 2 == 0) speed else -speed, duration) }
        return runRequests(requests, sequences, "series_start speed=$speed duration_ms=$duration plan=+-+- quiet_s=3")
    }

    fun runPlanar(speed: Int, duration: Int, sequences: IntRange): AutoBenchResult {
        require(speed in 2..300 && duration in 1..250 && sequences.count() == 32)
        val diagonal = kotlin.math.floor(speed / kotlin.math.sqrt(2.0)).toInt()
        require(diagonal > 0)
        val directions = listOf(speed to 0, -speed to 0, 0 to speed, 0 to -speed,
            diagonal to diagonal, -diagonal to -diagonal, diagonal to -diagonal, -diagonal to diagonal)
        val requests = directions.map { (yaw, pitch) -> BenchPulseRequest(yaw, duration, pitch, planar = true) }
        return runRequests(requests, sequences, "series_start speed=$speed duration_ms=$duration plan=planar8 quiet_s=3")
    }

    private fun runRequests(requests: List<BenchPulseRequest>, sequences: IntRange, startEvent: String): AutoBenchResult {
        fun active() = !cancelled.get() && sourceValid()
        fun waitQuiet(nextPulse: Int?): Boolean {
            val end = nowNs() + 3_000_000_000L
            var displayed = 0
            while (active()) {
                val left = end - nowNs()
                if (left <= 0) return active()
                val seconds = ((left + 999_999_999L) / 1_000_000_000L).toInt()
                if (seconds != displayed) { displayed = seconds; progress(AutoBenchProgress.Waiting(seconds, nextPulse)) }
                pause(minOf(left, 50_000_000L))
            }
            return false
        }
        fun aborted() = AutoBenchResult(false, true, "Автосерия остановлена; запись неполная", if (cancelled.get()) "cancelled" else "source_unavailable")
        return try {
            event(startEvent)
            for (i in requests.indices) {
                if (!waitQuiet(i + 1)) return aborted()
                val request = requests[i]
                val first = sequences.first + i * 4
                event("series_pulse index=${i + 1} yaw_tenths=${request.yawTenths} pitch_tenths=${request.pitchTenths}")
                if (!active()) return aborted()
                progress(AutoBenchProgress.Pulse(i + 1))
                val result = pulse(request, first..first + 3)
                if (!result.success) return AutoBenchResult(false, result.releaseLease, result.detail, "pulse_failed")
            }
            if (!waitQuiet(null)) return aborted()
            AutoBenchResult(true, true, "Автосерия завершена; экспортируйте запись для анализа", "complete")
        } catch (error: Throwable) {
            AutoBenchResult(false, false, "Ошибка автосерии: ${error.javaClass.simpleName}", "exception")
        }
    }
}
