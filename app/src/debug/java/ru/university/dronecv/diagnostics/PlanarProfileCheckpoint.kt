package ru.university.dronecv.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import ru.university.dronecv.camera.ExposureEvidence
import ru.university.dronecv.camera.ExposureResult
import java.security.MessageDigest

internal object PlanarProfileCheckpoint {
    const val MAX_BYTES = 65536
    fun encode(candidate: PlanarPracticalProfileCandidate): String {
        val m = candidate.measurement; val g = m.geometry; val w = candidate.workspace
        val p = JSONObject().put("recordingId", m.recordingId).put("sensor", m.sensor).put("device", m.device)
            .put("geometry", JSONObject().put("source", g.source).put("captureNs", g.captureNs)
                .put("logicalId", g.result.logicalId).put("physicalId", g.result.physicalId).put("zoom", g.result.zoom)
                .put("sensorCrop", g.result.sensorCrop).put("stabilizationOff", g.result.stabilizationOff)
                .put("width", g.width).put("height", g.height).put("crop", JSONArray(g.crop)).put("rotation", g.rotation))
            .put("bias", JSONArray(m.bias)).put("quietRms", m.quietRms).put("observedMaxRate", m.observedMaxRate)
            .put("observedMaxVectorAcceleration", m.observedMaxVectorAcceleration).put("maxStopPathRad", m.maxStopPathRad)
            .put("maxTestedSpeedTenths", m.maxTestedSpeedTenths)
            .put("analysisEndNs", m.analysisEndNs).put("sealGapNs", m.sealGapNs).put("referenceRms", m.referenceRms)
            .put("pulses", JSONArray().also { a -> m.pulses.forEach { e -> val t = e.times
                a.put(JSONObject().put("sequence", t.sequence).put("yaw", t.yawTenths).put("pitch", t.pitchTenths).put("duration", t.durationMs)
                    .put("outFirst", t.firstOutStartNs).put("outLast", t.lastOutEndNs).put("accepted", t.acceptedNs)
                    .put("zeroFirst", t.zeroFirstOutStartNs).put("zeroLast", t.zeroLastOutEndNs).put("zeroAccepted", t.zeroAcceptedNs)
                    .put("visualStart", e.visualStartNs).put("visualEnd", e.visualEndNs).put("deltaX", e.deltaX).put("deltaY", e.deltaY)
                    .put("commandYaw", e.commandYawDegrees).put("commandPitch", e.commandPitchDegrees).put("stopPath", e.stopPathRad))
            } })
            .put("workspace", JSONObject().put("maxTravelRad", w.maxTravelRad).put("maxDurationNs", w.maxDurationNs)
                .put("maxSpeedTenths", w.maxSpeedTenths).put("maxCommandAcceleration", w.maxCommandAcceleration)
                .put("lambda", w.lambda).put("deadEnter", w.deadEnter).put("deadExit", w.deadExit))
        val payload = p.toString()
        val result = JSONObject().put("schema", 2).put("payload", payload).put("sha256", hash(payload)).toString()
        require(result.toByteArray(Charsets.UTF_8).size <= MAX_BYTES && decode(result).profile != null)
        return result
    }
    fun decode(text: String): PlanarPracticalProfileResult {
        fun reject() = PlanarPracticalProfileResult(null, listOf("checkpoint_invalid"))
        if (text.toByteArray(Charsets.UTF_8).size > MAX_BYTES) return reject()
        return try {
            strictJson(text)
            val env = JSONObject(text).exact("schema", "payload", "sha256")
            require(env.int("schema") == 2)
            val payload = env.get("payload") as String
            require(env.string("sha256") == hash(payload)); strictJson(payload)
            val p = JSONObject(payload).exact("recordingId", "sensor", "device", "geometry", "bias", "quietRms", "observedMaxRate",
                "observedMaxVectorAcceleration", "maxStopPathRad", "maxTestedSpeedTenths", "analysisEndNs", "sealGapNs", "referenceRms", "pulses", "workspace")
            val g = p.obj("geometry").exact("source", "captureNs", "logicalId", "physicalId", "zoom", "sensorCrop",
                "stabilizationOff", "width", "height", "crop", "rotation")
            val crop = g.array("crop", 4, 4).let { a -> (0 until 4).map { a.int(it) } }
            val zoom = g.number("zoom").toFloat(); val width = g.int("width"); val height = g.int("height"); val rotation = g.int("rotation")
            require(zoom.isFinite() && zoom > 0 && width in 1..100000 && height in 1..100000 && rotation in listOf(0, 90, 180, 270) &&
                crop[0] >= 0 && crop[1] >= 0 && crop[2] <= width && crop[3] <= height && crop[0] < crop[2] && crop[1] < crop[3] &&
                g.boolean("stabilizationOff") && g.long("source") >= 0 && g.long("captureNs") >= 0)
            val geometry = ExposureEvidence(g.long("source"), g.long("captureNs"), ExposureResult(g.string("logicalId"), g.string("physicalId"),
                zoom, g.string("sensorCrop"), true), width, height, crop, rotation)
            val bias = p.array("bias", 3, 3).let { a -> (0 until 3).map { a.number(it) } }
            val pulses = p.array("pulses", 8, 8).let { a -> (0 until a.length()).map { i ->
                val e = (a.get(i) as JSONObject).exact("sequence", "yaw", "pitch", "duration", "outFirst", "outLast", "accepted", "zeroFirst",
                    "zeroLast", "zeroAccepted", "visualStart", "visualEnd", "deltaX", "deltaY", "commandYaw", "commandPitch", "stopPath")
                PlanarPulseEvidence(PlanarPulseTimes(e.int("yaw"), e.int("pitch"), e.int("duration"), e.long("outFirst"), e.long("outLast"),
                    e.long("accepted"), e.long("zeroFirst"), e.long("zeroLast"), e.long("zeroAccepted"), e.int("sequence")), e.long("visualStart"), e.long("visualEnd"),
                    e.number("deltaX"), e.number("deltaY"), e.number("commandYaw"), e.number("commandPitch"), e.number("stopPath"))
            } }
            val fit = refitPlanarEvidence(pulses) ?: return reject()
            val m = BenchPlanarFitCandidate(p.string("recordingId"), p.string("device"), p.string("sensor"), geometry, bias,
                p.number("quietRms"), fit.jacobian, p.number("observedMaxRate"), p.number("observedMaxVectorAcceleration"),
                p.number("maxStopPathRad"), p.int("maxTestedSpeedTenths"), pulses, fit.residual,
                p.long("analysisEndNs"), p.long("sealGapNs"), p.number("referenceRms"))
            val w = p.obj("workspace").exact("maxTravelRad", "maxDurationNs", "maxSpeedTenths", "maxCommandAcceleration", "lambda", "deadEnter", "deadExit")
            val limits = PracticalOperatorLimits(w.number("maxTravelRad"), w.long("maxDurationNs"), w.int("maxSpeedTenths"),
                w.number("maxCommandAcceleration"), w.number("lambda"), w.number("deadEnter"), w.number("deadExit"))
            validatePlanarPracticalProfile(m, limits, true)
        } catch (_: Exception) { reject() }
    }

    internal fun strictJson(text: String) {
        var pos = 0
        fun whitespace() { while (pos < text.length && text[pos] in " \t\r\n") pos++ }
        fun string(): String {
            require(pos < text.length && text[pos++] == '"')
            val start = pos
            while (pos < text.length) {
                val c = text[pos++]
                if (c == '"') return text.substring(start, pos - 1)
                require(c >= ' ')
                if (c == '\\') {
                    require(pos < text.length)
                    when (text[pos++]) {
                        '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                        'u' -> { require(pos + 4 <= text.length && text.substring(pos, pos + 4).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }); pos += 4 }
                        else -> error("invalid escape")
                    }
                }
            }
            error("unterminated string")
        }
        fun value(depth: Int) {
            require(depth <= 16)
            whitespace(); require(pos < text.length)
            when (text[pos]) {
                '{' -> {
                    pos++; whitespace(); val seen = mutableSetOf<String>()
                    if (pos < text.length && text[pos] == '}') { pos++; return }
                    while (true) {
                        whitespace(); val key = string()
                        require('\\' !in key && seen.add(key))
                        whitespace(); require(pos < text.length && text[pos++] == ':')
                        value(depth + 1); whitespace(); require(pos < text.length)
                        when (text[pos++]) { '}' -> return; ',' -> Unit; else -> error("invalid object") }
                    }
                }
                '[' -> {
                    pos++; whitespace()
                    if (pos < text.length && text[pos] == ']') { pos++; return }
                    while (true) {
                        value(depth + 1); whitespace(); require(pos < text.length)
                        when (text[pos++]) { ']' -> return; ',' -> Unit; else -> error("invalid array") }
                    }
                }
                '"' -> { string() }
                else -> {
                    val start = pos
                    while (pos < text.length && text[pos] !in ",]} \t\r\n") pos++
                    val token = text.substring(start, pos)
                    require(token == "true" || token == "false" || token == "null" ||
                        token.matches(Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")))
                }
            }
        }
        value(0); whitespace(); require(pos == text.length)
    }

    private fun hash(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun JSONObject.exact(vararg keys: String): JSONObject {
        require(keys().asSequence().toSet() == keys.toSet())
        return this
    }
    private fun JSONObject.string(key: String): String = (get(key) as String).also { require(it.isNotBlank() && it.length <= 2048) }
    private fun JSONObject.obj(key: String) = get(key) as JSONObject
    private fun JSONObject.boolean(key: String) = get(key) as Boolean
    private fun JSONObject.array(key: String, min: Int, max: Int) = (get(key) as JSONArray).also { require(it.length() in min..max) }
    private fun JSONObject.number(key: String) = finite(get(key))
    private fun JSONArray.number(index: Int) = finite(get(index))
    private fun finite(value: Any): Double = (value as Number).toDouble().also { require(it.isFinite()) }
    private fun JSONObject.long(key: String) = integer(get(key))
    private fun JSONArray.int(index: Int) = integer(get(index)).also { require(it in Int.MIN_VALUE..Int.MAX_VALUE) }.toInt()
    private fun JSONObject.int(key: String) = long(key).also { require(it in Int.MIN_VALUE..Int.MAX_VALUE) }.toInt()
    private fun integer(value: Any): Long {
        require(value is Int || value is Long)
        return (value as Number).toLong()
    }
}
