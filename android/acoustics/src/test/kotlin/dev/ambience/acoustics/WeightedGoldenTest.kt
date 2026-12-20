package dev.ambience.acoustics

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.fit.FitConstraints
import dev.ambience.acoustics.fit.PeqFitter
import dev.ambience.acoustics.io.Wav
import dev.ambience.acoustics.measure.LogSweep
import dev.ambience.acoustics.session.Combine
import dev.ambience.acoustics.session.MeasurementSession
import dev.ambience.acoustics.session.RegionVerifier
import dev.ambience.acoustics.session.RoomProfile
import dev.ambience.acoustics.session.SessionConfig
import dev.ambience.dsp.Documents
import dev.ambience.dsp.FilterSet
import java.io.File
import kotlin.math.abs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** PLAN_002 P2 (ADR_011) parity: uncertainty-weighted averaging, gated fitting, per-region verification. */
class WeightedGoldenTest {
    private val dir = File(System.getProperty("golden.dir"))
    private val g: JsonObject = Documents.json.parseToJsonElement(File(dir, "measurement.json").readText()).jsonObject
    private val w = g.obj("weighted")
    private val sweep = Documents.json.decodeFromJsonElement(LogSweep.serializer(), g.obj("sweep").getValue("params"))
    private val freqs = g.arr("freqs")

    private val session by lazy {
        MeasurementSession(SessionConfig(excitation = sweep)).also { s ->
            g.list("positions").forEach { p ->
                val wav = File(dir, "measurement/" + p.jsonObject.getValue("wav").jsonPrimitive.content).readBytes()
                s.addRecording(Wav.read(wav).samples, sweep.fs)
            }
        }
    }

    @Test fun syntheticWeightedAverage() {
        val s = w.obj("synthetic")
        val mags = s.rows("mags_db"); val u = s.rows("u_db"); val sm = s.rows("smoothed_db")
        for ((name, got) in listOf("plain" to Combine.weightedAverage(freqs, mags, u), "smooth" to Combine.weightedAverage(freqs, mags, u, sm))) {
            assertClose(s.arr("db_$name"), got.db, 1e-6, "$name average")
            assertClose(s.arr("u_$name"), got.uncertaintyDb, 1e-6, "$name uncertainty")
            assertClose(s.arr("noise_u_$name"), got.noiseUncertaintyDb, 1e-6, "$name noise uncertainty")
            assertClose(s.arr("tau_$name"), got.tauDb, 1e-6, "$name tau")
        }
    }

    @Test fun sessionWeightedAverage() {
        val s = w.obj("session")
        w.obj("session").rows("regional_u").forEachIndexed { i, want ->
            assertClose(want, session.measurements[i].regionalUncertaintyDb()!!, 1e-6 + 1e-3 * want.max(), "regional u $i")
        }
        val wa = session.weighted()!!
        assertClose(s.arr("db"), wa.db, 1e-6, "weighted average")
        assertClose(g.arr("average_db"), session.average().db, 1e-6, "session average uses weights")
        assertClose(s.arr("u"), wa.uncertaintyDb, 1e-4, "average uncertainty")
        assertClose(s.arr("noise_u"), wa.noiseUncertaintyDb, 1e-6, "noise uncertainty")
        assertClose(s.arr("u_frac3"), session.weighted(3.0)!!.uncertaintyDb, 1e-4, "1/3-octave uncertainty")
    }

    /** Optimiser compared by outcome (as fitterOutcome), with the uncertainty gate on. */
    @Test fun gatedFit() {
        val fit = g.obj("fit")
        val c = Documents.json.decodeFromJsonElement(FitConstraints.serializer(), fit.getValue("constraints"))
        val u = w.obj("session").arr("u")
        val result = PeqFitter().fit(FrequencyResponse(freqs, fit.arr("measured_db")), fit.arr("target_db"), c, u)
        val py = w.obj("fit").obj("metrics"); val m = result.metrics
        println("gated kotlin=$m\ngated python=$py\nfilters=${result.filters.filters}")
        assertTrue("peak error within 0.3 dB of Python", m.getValue("peak_rms_after_db") <= py.num("peak_rms_after_db") + 0.3)
        assertTrue("boost cap holds", m.getValue("max_correction_boost_db") <= c.maxBoostDb + 1e-9)
        result.filters.filters.forEach { f ->
            assertTrue("gate: $f", abs(f.gainDb) >= PeqFitter.GATE_K * PeqFitter.interp(f.fc, freqs, u) - 0.01)
        }
    }

    @Test fun regionVerification() {
        val base = session.buildProfile("Golden room", tone = null)
        val fit = g.obj("fit")
        val profile = RoomProfile(base.name, base.createdUtc, FrequencyResponse(freqs, fit.arr("measured_db")), fit.arr("target_db"),
            base.target, FilterSet(emptyList()), Documents.json.decodeFromJsonElement(FitConstraints.serializer(), fit.getValue("constraints")),
            base.report, base.fitMetrics, base.predicted, base.positions, base.excitation, base.device, base.room, null, null,
            null, w.obj("session").arr("noise_u"))
        val v = w.obj("verify")
        val got = RegionVerifier.verify(profile, FrequencyResponse(freqs, v.arr("corrected_db")), w.obj("session").arr("noise_u"))
        val want = v.list("regions")
        assertEquals(want.size, got.size)
        want.forEachIndexed { i, e ->
            val o = e.jsonObject
            assertEquals(o.getValue("name").jsonPrimitive.content, got[i].name)
            assertEquals(o.num("rms_before_db"), got[i].rmsBeforeDb, 1e-6)
            assertEquals(o.num("rms_after_db"), got[i].rmsAfterDb, 1e-6)
            assertEquals(o.num("uncertainty_db"), got[i].uncertaintyDb, 1e-6)
            assertEquals(o.getValue("peaks_only").jsonPrimitive.boolean, got[i].peaksOnly)
            assertEquals(o.getValue("verdict").jsonPrimitive.content, got[i].verdict)
        }
    }

    private fun JsonObject.obj(k: String) = getValue(k).jsonObject
    private fun JsonObject.list(k: String): JsonArray = getValue(k).jsonArray
    private fun JsonObject.arr(k: String) = getValue(k).jsonArray.map { it.jsonPrimitive.double }.toDoubleArray()
    private fun JsonObject.rows(k: String) = getValue(k).jsonArray.map { r -> r.jsonArray.map { it.jsonPrimitive.double }.toDoubleArray() }
    private fun JsonObject.num(k: String) = getValue(k).jsonPrimitive.double

    private fun assertClose(want: DoubleArray, got: DoubleArray, tol: Double, what: String) {
        assertEquals("$what length", want.size, got.size)
        var worst = 0.0; var at = -1
        for (i in want.indices) { val d = abs(want[i] - got[i]); if (d > worst) { worst = d; at = i } }
        assertTrue("$what: max diff $worst at $at (tol $tol)", worst <= tol)
    }
}
