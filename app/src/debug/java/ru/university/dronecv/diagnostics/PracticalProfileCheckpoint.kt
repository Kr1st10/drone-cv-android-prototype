package ru.university.dronecv.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import ru.university.dronecv.camera.ExposureEvidence
import ru.university.dronecv.camera.ExposureResult
import java.security.MessageDigest

internal fun practicalGeometryKey(e: ExposureEvidence): String =
    "${e.result.logicalId}|${e.result.physicalId}|${e.result.zoom}|${e.result.sensorCrop}|${e.result.stabilizationOff}|${e.width}|${e.height}|${e.crop}|${e.rotation}"

/** Private checkpoint for an already assessed measurement; its checksum is not authentication. */
internal object PracticalProfileCheckpoint {
    const val MAX_BYTES = 65536

    fun encode(candidate: PracticalProfileCandidate): String {
        val m = candidate.measurement
        val g = m.geometry
        val p = JSONObject().put("recordingId", m.recordingId).put("sensor", m.sensor).put("device", m.device)
            .put("geometry", JSONObject().put("source", g.source).put("captureNs", g.captureNs)
                .put("logicalId", g.result.logicalId).put("physicalId", g.result.physicalId)
                .put("zoom", g.result.zoom).put("sensorCrop", g.result.sensorCrop)
                .put("stabilizationOff", g.result.stabilizationOff).put("width", g.width).put("height", g.height)
                .put("crop", JSONArray(g.crop)).put("rotation", g.rotation))
            .put("gyroAxis", JSONArray(m.gyroAxis)).put("bias", JSONArray(m.bias))
            .put("normalizedPerRadian", m.normalizedPerRadian).put("maxTestedSpeedTenths", m.maxTestedSpeedTenths)
            .put("pulses", JSONArray().also { a -> m.pulses.forEach { pulse ->
                a.put(JSONObject().put("yawTenths", pulse.yawTenths).put("angleRad", pulse.angleRad)
                    .put("visualChange", pulse.visualChange).put("onset", interval(pulse.onset))
                    .put("stop", interval(pulse.stop)).put("commandResponseRadPerSecond", pulse.commandResponseRadPerSecond)
                    .put("stopTailRad", pulse.stopTailRad))
            } }).put("quietRms", m.quietRms).put("observedMaxRate", m.observedMaxRate)
            .put("observedMaxAcceleration", m.observedMaxAcceleration)
        val w = candidate.workspace
        p.put("workspace", JSONObject().put("maxTravelRad", w.maxTravelRad).put("maxDurationNs", w.maxDurationNs)
            .put("maxSpeedTenths", w.maxSpeedTenths).put("maxCommandAcceleration", w.maxCommandAcceleration)
            .put("lambda", w.lambda).put("deadEnter", w.deadEnter).put("deadExit", w.deadExit))
        val payload = p.toString()
        val result = JSONObject().put("schema", 1).put("payload", payload).put("sha256", hash(payload)).toString()
        require(result.toByteArray(Charsets.UTF_8).size <= MAX_BYTES && decode(result).profile != null) { "invalid checkpoint candidate" }
        return result
    }

    fun decode(text: String): PracticalProfileResult {
        fun reject() = PracticalProfileResult(null, listOf("checkpoint_invalid"))
        if (text.length > MAX_BYTES || text.toByteArray(Charsets.UTF_8).size > MAX_BYTES) return reject()
        return try {
            strictJson(text)
            val envelope = JSONObject(text).exact("schema", "payload", "sha256")
            require(envelope.int("schema") == 1)
            val payload = envelope.get("payload") as String
            require(envelope.string("sha256") == hash(payload))
            strictJson(payload)
            val p = JSONObject(payload).exact("recordingId", "sensor", "device", "geometry", "gyroAxis", "bias",
                "normalizedPerRadian", "maxTestedSpeedTenths", "pulses", "quietRms", "observedMaxRate", "observedMaxAcceleration", "workspace")
            val g = p.obj("geometry").exact("source", "captureNs", "logicalId", "physicalId", "zoom", "sensorCrop",
                "stabilizationOff", "width", "height", "crop", "rotation")
            val crop = g.array("crop", 4, 4).let { a -> (0 until 4).map { a.int(it) } }
            val zoom = g.number("zoom").toFloat()
            val width = g.int("width"); val height = g.int("height"); val rotation = g.int("rotation")
            require(zoom.isFinite() && zoom > 0 && width in 1..100000 && height in 1..100000 &&
                rotation in listOf(0, 90, 180, 270) && crop[0] >= 0 && crop[1] >= 0 &&
                crop[2] <= width && crop[3] <= height && crop[0] < crop[2] && crop[1] < crop[3] && g.boolean("stabilizationOff"))
            require(g.long("source") >= 0 && g.long("captureNs") >= 0)
            val geometry = ExposureEvidence(g.long("source"), g.long("captureNs"), ExposureResult(g.string("logicalId"),
                g.string("physicalId"), zoom, g.string("sensorCrop"), true), width, height, crop, rotation)
            fun vector(key: String) = p.array(key, 3, 3).let { a -> (0 until 3).map { a.number(it) } }
            val pulses = p.array("pulses", 2, 64).let { a -> (0 until a.length()).map { i ->
                val v = (a.get(i) as JSONObject).exact("yawTenths", "angleRad", "visualChange", "onset", "stop", "commandResponseRadPerSecond", "stopTailRad")
                val yaw = v.int("yawTenths")
                require(yaw in -100..100 && yaw != 0)
                BenchFitPulse(yaw, v.number("angleRad"), v.number("visualChange"),
                    readInterval(v.obj("onset")), readInterval(v.obj("stop")), v.number("commandResponseRadPerSecond"), v.number("stopTailRad"))
            } }
            val m = BenchFitCandidate(p.string("recordingId"), p.string("sensor"), p.string("device"), geometry,
                vector("gyroAxis"), vector("bias"), p.number("normalizedPerRadian"), p.int("maxTestedSpeedTenths"), pulses,
                p.number("quietRms"), p.number("observedMaxRate"), p.number("observedMaxAcceleration"))
            val w = p.obj("workspace").exact("maxTravelRad", "maxDurationNs", "maxSpeedTenths", "maxCommandAcceleration", "lambda", "deadEnter", "deadExit")
            val limits = PracticalOperatorLimits(w.number("maxTravelRad"), w.long("maxDurationNs"), w.int("maxSpeedTenths"),
                w.number("maxCommandAcceleration"), w.number("lambda"), w.number("deadEnter"), w.number("deadExit"))
            validatePracticalProfile(m, practicalGeometryKey(geometry), limits, true)
        } catch (_: Exception) { reject() }
    }

    private fun strictJson(text: String) {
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

    private fun interval(i: BenchInterval) = JSONObject().put("fromNs", i.fromNs).put("toNs", i.toNs)
    private fun readInterval(o: JSONObject): BenchInterval {
        o.exact("fromNs", "toNs")
        val from = o.long("fromNs"); val to = o.long("toNs")
        require(from >= 0 && to >= from)
        return BenchInterval(from, to)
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
