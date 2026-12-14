package ru.university.dronecv.diagnostics

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import ru.university.dronecv.camera.ExposureEvidence
import ru.university.dronecv.camera.ExposureResult
import java.security.MessageDigest
import kotlin.math.sqrt

class PlanarProfileCheckpointTest {
    private fun candidate(): PlanarPracticalProfileCandidate {
        val commands = listOf(100 to 0, -100 to 0, 0 to 100, 0 to -100, 70 to 70, -70 to -70, 70 to -70, -70 to 70)
        val pulses = commands.mapIndexed { i, (yaw, pitch) ->
            val t = 2_000_000_000L + i * 1_000_000_000L
            val y = yaw / 10.0 * 0.2; val p = pitch / 10.0 * 0.2
            PlanarPulseEvidence(PlanarPulseTimes(yaw, pitch, 200, t, t + 10, t + 20,
                t + 200_000_000L, t + 200_000_010L, t + 200_000_020L, 5 + i * 4), t - 10, if (i < 7) t + 1_000_000_000L - 10 else t + 500_000_000L,
                -0.02 * y + 0.005 * p, 0.003 * y - 0.015 * p, y, p, 0.001)
        }
        val fit = refitPlanarEvidence(pulses)!!
        val geometry = ExposureEvidence(1, 200, ExposureResult("0", "1", 1f, "0,0,100,100", true),
            100, 100, listOf(0, 0, 100, 100), 0)
        val m = BenchPlanarFitCandidate("fixture", "device", "sensor", geometry, listOf(0.0, 0.0, 0.0),
            0.001, fit.jacobian, 0.1, 0.5, 0.001, sqrt(9800.0).toInt(), pulses, fit.residual, 9_600_000_000L, 10_000_000L, 0.0005)
        return validatePlanarPracticalProfile(m, PracticalOperatorLimits(0.3, 5_000_000_000, 98, 9.8, 0.25, 0.02, 0.04), true).profile!!
    }
    private fun edit(text: String, edit: (JSONObject) -> Unit): String {
        val e = JSONObject(text); val p = JSONObject(e.getString("payload")); edit(p); val raw = p.toString()
        val hash = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
        return e.put("payload", raw).put("sha256", hash).toString()
    }
    @Test fun roundTripRefitsAndValidatesSummary() {
        val candidate = candidate()
        val encoded = PlanarProfileCheckpoint.encode(candidate)
        assertEquals(candidate, PlanarProfileCheckpoint.decode(encoded).profile)
        assertNull(PlanarProfileCheckpoint.decode(edit(encoded) { it.put("maxTestedSpeedTenths", 300) }).profile)
        assertNull(PlanarProfileCheckpoint.decode(edit(encoded) { it.getJSONArray("pulses").getJSONObject(4).put("deltaY", 10.0) }).profile)
        assertNull(PlanarProfileCheckpoint.decode(edit(encoded) { it.put("maxStopPathRad", 0.0) }).profile)
        assertNull(PlanarProfileCheckpoint.decode(edit(encoded) { it.put("unexpected", 1) }).profile)
        assertNull(PlanarProfileCheckpoint.decode(edit(encoded) { it.getJSONObject("geometry").put("width", 0) }).profile)
        assertNull(PlanarProfileCheckpoint.decode(edit(encoded) { it.getJSONArray("pulses").getJSONObject(1).put("sequence", 5) }).profile)
        assertNull(PlanarProfileCheckpoint.decode(edit(encoded) { it.put("quietRms", "NaN") }).profile)
        assertNull(PlanarProfileCheckpoint.decode(edit(encoded) { p ->
            val a = p.getJSONArray("pulses")
            for (i in 0 until a.length()) a.getJSONObject(i).put("deltaY", a.getJSONObject(i).getDouble("deltaX"))
        }).profile)
        val invalid = candidate.measurement.copy(geometry = candidate.measurement.geometry.copy(width = 0))
        assertNull(validatePlanarPracticalProfile(invalid, candidate.workspace, true).profile)
    }
    @Test fun rejectsMalformedEnvelopeAndChecksum() {
        val good = PlanarProfileCheckpoint.encode(candidate())
        listOf("{", " ".repeat(65537), JSONObject(good).put("sha256", "bad").toString(),
            good.replaceFirst("\"schema\":", "\"schema\":1,\"schema\":"))
            .forEach { assertNull(PlanarProfileCheckpoint.decode(it).profile) }
    }
    @Test fun rejectsOldSchemaAndMalformedFrontier() {
        val good = PlanarProfileCheckpoint.encode(candidate())
        assertEquals(2, JSONObject(good).getInt("schema"))
        assertNull(PlanarProfileCheckpoint.decode(JSONObject(good).put("schema", 1).toString()).profile)
        listOf(-1L, 50_000_001L, Long.MAX_VALUE).forEach { gap ->
            assertNull(PlanarProfileCheckpoint.decode(edit(good) { it.put("sealGapNs", gap) }).profile)
        }
        listOf(0L, 9_500_000_019L, Long.MAX_VALUE).forEach { horizon ->
            assertNull(PlanarProfileCheckpoint.decode(edit(good) { it.put("analysisEndNs", horizon) }).profile)
        }
        listOf(-0.1, 0.03).forEach { rms ->
            assertNull(PlanarProfileCheckpoint.decode(edit(good) { it.put("referenceRms", rms) }).profile)
        }
        assertNull(PlanarProfileCheckpoint.decode(edit(good) { it.put("referenceRms", "NaN") }).profile)
        assertNull(PlanarProfileCheckpoint.decode(edit(good) { it.put("quietRms", 0.0001) }).profile)
        assertNotNull(PlanarProfileCheckpoint.decode(edit(good) { it.put("sealGapNs", 50_000_000L) }).profile)
        assertNull(PlanarProfileCheckpoint.decode(edit(good) { p -> p.getJSONArray("pulses").getJSONObject(7).put("zeroAccepted", 9_600_000_001L) }).profile)
        assertNull(PlanarProfileCheckpoint.decode(edit(good) { p -> p.getJSONArray("pulses").getJSONObject(1).put("visualStart", 2_999_999_989L) }).profile)
        assertNull(PlanarProfileCheckpoint.decode(edit(good) { it.remove("analysisEndNs") }).profile)
        assertNull(PlanarProfileCheckpoint.decode(edit(good) { p -> p.getJSONArray("pulses").getJSONObject(7).put("visualEnd", 9_600_000_001L) }).profile)
        assertNull(PlanarProfileCheckpoint.decode(edit(good) { p -> p.getJSONArray("pulses").getJSONObject(0).put("outFirst", 1_000_000_000L) }).profile)
    }

    @Test fun syntheticBankRoundTripAndExactGeometrySelection() {
        val one = candidate()
        val g = one.measurement.geometry
        val fiveMeasurement = one.measurement.copy(recordingId="synthetic-five", geometry=g.copy(result=g.result.copy(zoom=5f, physicalId="4")))
        val five = checkNotNull(validatePlanarPracticalProfile(fiveMeasurement, one.workspace, true).profile)
        val saved=PlanarProfileBank.decode(PlanarProfileBank.encode(listOf(one,five)))
        assertEquals(listOf(one,five),saved)
        assertEquals(one,PlanarProfileBank.select(saved,g))
        assertEquals(five,PlanarProfileBank.select(saved,fiveMeasurement.geometry))
        assertEquals(one,PlanarProfileBank.select(saved,g))
        assertEquals(one,PlanarProfileBank.select(saved,g.copy(source=3,captureNs=999)))
        assertNull(PlanarProfileBank.select(saved,null))
        assertNull(PlanarProfileBank.select(saved,g.copy(result=g.result.copy(zoom=5f))))
        assertNull(PlanarProfileBank.select(saved,g.copy(crop=listOf(0,0,99,100))))
        assertEquals(listOf(one,five),PlanarProfileBank.upsert(listOf(one),five))
        val replacementMeasurement=five.measurement.copy(recordingId="replacement", geometry=g)
        val replacement=checkNotNull(validatePlanarPracticalProfile(replacementMeasurement,one.workspace,true).profile)
        assertEquals(listOf(five,replacement),PlanarProfileBank.upsert(listOf(one,five),replacement))
    }

    @Test fun syntheticBankRejectsDuplicateGeometryBadEntryAndQuota() {
        val one=candidate(); val encoded=PlanarProfileCheckpoint.encode(one)
        fun rejects(action: () -> Unit) { try { action(); fail("invalid bank accepted") } catch (_: Exception) {} }
        rejects { PlanarProfileBank.validate(listOf(one,one)) }
        rejects { PlanarProfileBank.decode(JSONObject().put("schema",1).put("profiles",org.json.JSONArray().put(encoded).put(encoded)).toString()) }
        rejects { PlanarProfileBank.decode(JSONObject().put("schema",1).put("profiles",org.json.JSONArray().put("broken")).toString()) }
        rejects { PlanarProfileBank.decode(" ".repeat(PlanarProfileBank.MAX_BYTES+1)) }
        val variants=(1..3).map { i -> val g=one.measurement.geometry.copy(result=one.measurement.geometry.result.copy(zoom=i.toFloat()))
            val m=one.measurement.copy(recordingId="synthetic-$i",geometry=g)
            checkNotNull(validatePlanarPracticalProfile(m,one.workspace,true).profile) }
        rejects { PlanarProfileBank.encode(variants) }
        val duplicateId = checkNotNull(validatePlanarPracticalProfile(
            one.measurement.copy(geometry = variants[1].measurement.geometry), one.workspace, true).profile)
        rejects { PlanarProfileBank.encode(listOf(one, duplicateId)) }
    }

}
