package dev.ambience.acoustics

import dev.ambience.acoustics.io.Wav
import dev.ambience.acoustics.core.ImpulseResponse
import dev.ambience.acoustics.measure.Drift
import dev.ambience.acoustics.measure.DriftEstimate
import dev.ambience.acoustics.measure.LogSweep
import dev.ambience.acoustics.measure.SweepSequence
import dev.ambience.acoustics.session.MeasurementSession
import dev.ambience.acoustics.session.SessionConfig
import dev.ambience.dsp.Documents
import java.io.File
import kotlin.math.abs
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** PLAN_002 P3 (ADR_012) parity: clock-drift estimation and compensated processing. */
class DriftGoldenTest {
    private val dir = File(System.getProperty("golden.dir"))
    private val g: JsonObject = Documents.json.parseToJsonElement(File(dir, "measurement.json").readText()).jsonObject
    private val d = g.obj("drift")
    private val sweep = Documents.json.decodeFromJsonElement(LogSweep.serializer(), g.obj("sweep").getValue("params"))
    private fun wav(o: JsonObject) = Wav.read(File(dir, "measurement/" + o.getValue("wav").jsonPrimitive.content).readBytes()).samples

    @Test fun singleSweepBandEstimate() {
        val s = d.obj("single")
        val rec = wav(s)
        val bands = s.arr("bands").toList()
        assertEquals(bands, Drift.usableBands(sweep))
        assertClose(s.arr("nominal_arrivals_s"), Drift.bandArrivals(sweep.extractIr(rec, 1.0), bands), 1e-7, "band arrivals")
        val e = Drift.estimate(sweep, rec)
        assertEquals(s.num("measured"), e.measured, 1e-8)
        assertEquals(s.num("residual_s"), e.residualS, 1e-7)
        assertEquals(s.getValue("applied").jsonPrimitive.boolean, e.applied)
        assertClose(s.arr("stretched_head"), sweep.stretched(e.drift).sweep().copyOf(2000), 1e-9, "stretched sweep")
        val m = MeasurementSession(SessionConfig(excitation = sweep)).process(rec, sweep.fs)
        assertEquals(s.int("peak_index"), m.ir.peakIndex)
        assertEquals(s.num("drift_ppm"), m.quality.driftPpm!!, 1e-2)
        assertEquals(s.getValue("method").jsonPrimitive.content, m.quality.driftMethod)
        assertClose(s.arr("response_db"), m.response.db, 1e-6, "compensated response")
    }

    @Test fun sequenceSweepToSweep() {
        val s = d.obj("sequence")
        val seq = Documents.json.decodeFromJsonElement(SweepSequence.serializer(), g.obj("sequence").getValue("params"))
        val rec = wav(s)
        val m = MeasurementSession(SessionConfig(excitation = sweep)).processSequence(rec, sweep.fs, seq)
        assertEquals(s.getValue("method").jsonPrimitive.content, m.quality.driftMethod)
        assertEquals(s.num("drift_ppm"), m.quality.driftPpm!!, 1e-3)
        assertEquals(s.getValue("segment_lengths").jsonArray.map { it.jsonPrimitive.int },
            seq.segments(rec, m.quality.driftPpm!! * 1e-6).map { it.size })
        assertEquals(s.num("ir_snr_db"), m.quality.irSnrDb, 1e-6)
        assertClose(s.arr("response_db"), m.response.db, 1e-6, "compensated sequence response")
    }

    private fun JsonObject.obj(k: String) = getValue(k).jsonObject
    private fun JsonObject.arr(k: String) = getValue(k).jsonArray.map { it.jsonPrimitive.double }.toDoubleArray()
    private fun JsonObject.num(k: String) = getValue(k).jsonPrimitive.double
    private fun JsonObject.int(k: String) = getValue(k).jsonPrimitive.int

    private fun assertClose(want: DoubleArray, got: DoubleArray, tol: Double, what: String) {
        assertEquals("$what length", want.size, got.size)
        var worst = 0.0; var at = -1
        for (i in want.indices) { val x = abs(want[i] - got[i]); if (x > worst) { worst = x; at = i } }
        assertTrue("$what: max diff $worst at $at (tol $tol)", worst <= tol)
    }

    /** IRs whose recording-sample peaks move by drift·slot per sweep (one tap: no sub-sample part). */
    private fun arrivals(drift: Double, slot: Int = 360000) = (0 until 2).map { i ->
        ImpulseResponse(DoubleArray(400).also { it[100] = 1.0 }, 48000, 100, null, 90000 + Math.round(i * slot * drift).toInt())
    }

    @Test fun failedBandFitCannotVetoTheSweeps() {
        // The TD-17 case: band arrivals scattered by 4 ms gave -11 549 ppm and left two sweeps uncorrected.
        val dr = Drift.sequence(360000, arrivals(0.00196), DriftEstimate(0.0, -0.011549, 4.2e-3, 5, false))
        assertEquals("sequence", dr.method)
        assertTrue(dr.applied)
        assertEquals(0.00196, dr.measured, 3e-6)
    }

    @Test fun cleanBandFitStillVetoesADisagreeingSequence() {
        val clean = DriftEstimate(0.004, 0.004, 1e-4, 5, true)
        assertEquals(clean, Drift.sequence(360000, arrivals(0.00196), clean))
    }
}
