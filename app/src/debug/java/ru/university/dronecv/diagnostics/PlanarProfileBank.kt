package ru.university.dronecv.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import ru.university.dronecv.camera.ExposureEvidence

/** Bounded bank of independently verified checkpoints; geometry is unique. */
internal object PlanarProfileBank {
    const val MAX_PROFILES = 2
    const val MAX_BYTES = 2 * PlanarProfileCheckpoint.MAX_BYTES + 1024

    private data class Geometry(val result: ru.university.dronecv.camera.ExposureResult, val width: Int, val height: Int,
        val crop: List<Int>, val rotation: Int)
    private fun key(e: ExposureEvidence) = Geometry(e.result, e.width, e.height, e.crop, e.rotation)
    fun select(profiles: List<PlanarPracticalProfileCandidate>, exposure: ExposureEvidence?): PlanarPracticalProfileCandidate? {
        return exposure?.let { frame -> profiles.singleOrNull { key(it.measurement.geometry) == key(frame) } }
    }

    fun validate(profiles: List<PlanarPracticalProfileCandidate>): List<PlanarPracticalProfileCandidate> {
        require(profiles.size <= MAX_PROFILES)
        profiles.forEach { require(PlanarProfileCheckpoint.decode(PlanarProfileCheckpoint.encode(it)).profile == it) }
        require(profiles.map { key(it.measurement.geometry) }.toSet().size == profiles.size)
        require(profiles.map { it.control.id }.toSet().size == profiles.size)
        return profiles
    }

    fun upsert(profiles: List<PlanarPracticalProfileCandidate>, candidate: PlanarPracticalProfileCandidate): List<PlanarPracticalProfileCandidate> {
        validate(profiles)
        require(PlanarProfileCheckpoint.decode(PlanarProfileCheckpoint.encode(candidate)).profile == candidate)
        val geometry = key(candidate.measurement.geometry)
        return validate(profiles.filterNot { key(it.measurement.geometry) == geometry } + candidate)
    }

    fun encode(profiles: List<PlanarPracticalProfileCandidate>): String {
        validate(profiles)
        val result = JSONObject().put("schema", 1).put("profiles", JSONArray().also { a ->
            profiles.forEach { a.put(PlanarProfileCheckpoint.encode(it)) }
        }).toString()
        require(result.toByteArray(Charsets.UTF_8).size <= MAX_BYTES)
        return result
    }

    fun decode(text: String): List<PlanarPracticalProfileCandidate> {
        require(text.toByteArray(Charsets.UTF_8).size <= MAX_BYTES)
        PlanarProfileCheckpoint.strictJson(text)
        val root = JSONObject(text)
        require(root.keys().asSequence().toSet() == setOf("schema", "profiles") && root.get("schema") == 1)
        val a = root.get("profiles") as JSONArray
        require(a.length() <= MAX_PROFILES)
        return validate((0 until a.length()).map { i ->
            val encoded = a.get(i) as String
            PlanarProfileCheckpoint.decode(encoded).profile ?: error("checkpoint_invalid")
        })
    }
}
