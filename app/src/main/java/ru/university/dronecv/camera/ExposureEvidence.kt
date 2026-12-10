package ru.university.dronecv.camera

/** Exact capture-result/image association; neither side substitutes a different exposure. */
internal fun exposurePhysicalId(logicalId: String?, reportedId: String?, confirmedNonLogical: Boolean?): String? =
    reportedId ?: logicalId?.takeIf { confirmedNonLogical == true }

internal data class ExposureResult(
    val logicalId: String?, val physicalId: String?, val zoom: Float?,
    val sensorCrop: String?, val stabilizationOff: Boolean,
)
internal data class ExposureEvidence(
    val source: Long, val captureNs: Long, val result: ExposureResult,
    val width: Int, val height: Int, val crop: List<Int>, val rotation: Int,
)
internal object ExposureEvidenceStore {
    private var binding = 0L
    private var activeSource: Long? = null
    private val results = LinkedHashMap<Long, ExposureResult>()
    private data class FrameDetails(val source: Long, val width: Int, val height: Int, val crop: List<Int>, val rotation: Int)
    private val pendingFrames = LinkedHashMap<Long, FrameDetails>()
    private val frames = LinkedHashMap<Long, ExposureEvidence>()
    private fun publish(timestamp: Long, details: FrameDetails, result: ExposureResult) {
        frames[timestamp] = ExposureEvidence(details.source, timestamp, result, details.width, details.height, details.crop, details.rotation)
        while (frames.size > 128) frames.remove(frames.keys.first())
    }
    @Synchronized fun bind(): Long { binding++; activeSource = null; results.clear(); pendingFrames.clear(); frames.clear(); return binding }
    @Synchronized fun unbind(token: Long) { if (token == binding) { binding++; activeSource = null; results.clear(); pendingFrames.clear(); frames.clear() } }
    @Synchronized fun activate(token: Long, source: Long) {
        if (token != binding) return
        activeSource = source; results.clear(); pendingFrames.clear(); frames.clear()
    }
    @Synchronized fun deactivate(token: Long, source: Long) {
        if (token == binding && activeSource == source) { activeSource = null; results.clear(); pendingFrames.clear(); frames.clear() }
    }
    @Synchronized fun result(token: Long, timestamp: Long, result: ExposureResult) {
        if (token != binding || activeSource == null || timestamp <= 0) return
        val frame = pendingFrames.remove(timestamp)
        if (frame != null) publish(timestamp, frame, result) else {
            results[timestamp] = result
            while (results.size > 128) results.remove(results.keys.first())
        }
    }
    @Synchronized fun frame(token: Long, source: Long, timestamp: Long, width: Int, height: Int, crop: List<Int>, rotation: Int) {
        if (token != binding || source != activeSource) return
        val details = FrameDetails(source, width, height, crop.toList(), rotation)
        val result = results.remove(timestamp)
        if (result != null) publish(timestamp, details, result) else {
            pendingFrames[timestamp] = details
            while (pendingFrames.size > 128) pendingFrames.remove(pendingFrames.keys.first())
        }
    }
    @Synchronized fun get(source: Long, timestamp: Long): ExposureEvidence? =
        frames[timestamp]?.takeIf { activeSource == source && it.source == source }
}
