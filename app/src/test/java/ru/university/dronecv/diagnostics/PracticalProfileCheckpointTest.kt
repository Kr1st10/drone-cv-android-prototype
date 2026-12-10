package ru.university.dronecv.diagnostics

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import ru.university.dronecv.camera.ExposureEvidence
import ru.university.dronecv.camera.ExposureResult
import java.security.MessageDigest

class PracticalProfileCheckpointTest {
    private fun candidate(): PracticalProfileCandidate {
        val geometry = ExposureEvidence(1, 200, ExposureResult("0", "1", 1f, "0,0,100,100", true),
            100, 100, listOf(0, 0, 100, 100), 0)
        val pulses = listOf(10, -10, 10, -10).mapIndexed { i, yaw ->
            BenchFitPulse(yaw, yaw / 1000.0, yaw / 500.0, BenchInterval(100L + i * 10, 101L + i * 10),
                BenchInterval(105L + i * 10, 106L + i * 10), yaw / 100.0, 0.001)
        }
        val m = BenchFitCandidate("fixture", "sensor", "device", geometry, listOf(1.0, 0.0, 0.0),
            listOf(0.0, 0.0, 0.0), 2.0, 10, pulses, 0.001, 0.1, 0.5)
        return validatePracticalProfile(m, practicalGeometryKey(geometry),
            PracticalOperatorLimits(0.3, 5_000_000_000, 10, 1.0, 0.3, 0.01, 0.02), true).profile!!
    }

    private fun editPayload(text: String, edit: (JSONObject) -> Unit): String {
        val envelope = JSONObject(text)
        val payload = JSONObject(envelope.getString("payload"))
        edit(payload)
        val raw = payload.toString()
        val hash = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
        return envelope.put("payload", raw).put("sha256", hash).toString()
    }

    @Test fun roundTripRecomputesControlAndRetainsMeasurement() {
        val candidate = candidate()
        val altered = candidate.copy(responseRatio = 99.0, control = candidate.control.copy(gain = 42.0))
        val restored = PracticalProfileCheckpoint.decode(PracticalProfileCheckpoint.encode(altered))
        assertEquals(emptyList<String>(), restored.issues)
        assertEquals(candidate, restored.profile)
    }

    @Test fun invalidatedAssessmentStopsSpinnerAndKeepsSelectedAndFallbackProfiles() {
        val yaw = candidate()
        val state = PracticalUi(evaluating = true, candidate = yaw, applied = true, planarApplied = true)
        val reset = state.invalidateAssessment()
        assertFalse(reset.evaluating)
        assertSame(yaw, reset.candidate)
        assertTrue(reset.applied)
        assertTrue(reset.planarApplied)
        assertNull(reset.planarCandidate)
    }

    @Test fun sessionDurationChoiceDoesNotChangeStoredProfile() {
        val candidate = candidate()
        val before = PracticalProfileCheckpoint.encode(candidate)
        assertEquals(5_000_000_000L, FollowDurationPolicy.PROFILE_LIMIT.durationNs(candidate.workspace.maxDurationNs))
        assertNull(FollowDurationPolicy.NO_FIXED_LIMIT.durationNs(candidate.workspace.maxDurationNs))
        assertEquals(candidate.workspace.maxTravelRad, FollowAnglePolicy.PROFILE_LIMIT.travelRad(candidate.workspace.maxTravelRad)!!, 0.0)
        assertNull(FollowAnglePolicy.NO_ANGLE_LIMITS.travelRad(candidate.workspace.maxTravelRad))
        assertEquals(before, PracticalProfileCheckpoint.encode(candidate))
        assertEquals(5_000_000_000L, PracticalProfileCheckpoint.decode(before).profile!!.workspace.maxDurationNs)
    }

    @Test fun rejectsMalformedVersionHashAndOversizedInput() {
        val good = PracticalProfileCheckpoint.encode(candidate())
        listOf("{", " ".repeat(PracticalProfileCheckpoint.MAX_BYTES + 1),
            JSONObject(good).put("schema", 2).toString(), JSONObject(good).put("sha256", "bad").toString(),
            good.replaceFirst("\"schema\":", "\"schema\":1,\"schema\":"))
            .forEach { assertNull(PracticalProfileCheckpoint.decode(it).profile) }
    }

    @Test fun rejectsMissingNonfiniteGeometryAndInvalidLimits() {
        val good = PracticalProfileCheckpoint.encode(candidate())
        val inputs = listOf(
            editPayload(good) { it.remove("sensor") },
            editPayload(good) { it.put("quietRms", "NaN") },
            editPayload(good) { it.getJSONObject("geometry").put("width", -1) },
            editPayload(good) { it.getJSONObject("workspace").put("maxSpeedTenths", 100) },
            editPayload(good) { it.getJSONArray("pulses").getJSONObject(0).put("commandResponseRadPerSecond", -1.0) }
        )
        inputs.forEach { assertNull(PracticalProfileCheckpoint.decode(it).profile) }
        assertEquals(listOf("operator_limits_invalid"), PracticalProfileCheckpoint.decode(inputs[3]).issues)
        assertEquals(listOf("command_response_invalid"), PracticalProfileCheckpoint.decode(inputs[4]).issues)
    }
}
