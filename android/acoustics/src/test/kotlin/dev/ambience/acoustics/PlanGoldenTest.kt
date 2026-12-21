package dev.ambience.acoustics

import dev.ambience.acoustics.io.Wav
import dev.ambience.acoustics.measure.Drift
import dev.ambience.acoustics.measure.LogSweep
import dev.ambience.acoustics.measure.SweepSequence
import dev.ambience.acoustics.session.Measurement
import dev.ambience.acoustics.session.MeasurementSession
import dev.ambience.acoustics.session.Merge
import dev.ambience.acoustics.session.Planner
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

/** PLAN_002 P4 (ADR_013) parity: shaped sweep, band limit, sweep plan, top-up plan, merged top-up. */
class PlanGoldenTest {
    private val dir = File(System.getProperty("golden.dir"))
    private val g: JsonObject = Documents.json.parseToJsonElement(File(dir, "measurement.json").readText()).jsonObject
    private val p = g.obj("plan")
    private val sweep = Documents.json.decodeFromJsonElement(LogSweep.serializer(), g.obj("sweep").getValue("params"))
    private val base = Documents.json.decodeFromJsonElement(LogSweep.serializer(), p.getValue("base"))
    private fun wav(o: JsonObject) = Wav.read(File(dir, "measurement/" + o.getValue("wav").jsonPrimitive.content).readBytes()).samples

    @Test fun shapedSweep() {
        assertEquals(base, Planner.bandLimited(sweep, calibrated = false))
        val s = p.obj("shaped")
        val shaped = Documents.json.decodeFromJsonElement(LogSweep.serializer(), s.getValue("params"))
        assertTrue(shaped.shaped)
        val body = shaped.sweep()
        assertEquals(s.int("body_length"), body.size)
        assertClose(s.arr("body_head"), body.copyOf(2000), 1e-9, "shaped body head")
        val k = s.int("knot_index")
        assertClose(s.arr("body_at_knot"), body.copyOfRange(k, k + 1000), 1e-9, "shaped body across a knot")
        val probe = s.arr("probe_hz")
        assertClose(s.arr("time_at"), DoubleArray(probe.size) { shaped.timeAt(probe[it]) }, 1e-12, "time_at")
        assertEquals(s.num("min_rate"), shaped.minRate, 1e-12)
        val bands = s.arr("bands").toList()
        assertEquals(bands, Drift.usableBands(shaped))
        assertClose(s.arr("band_times"), Drift.bandTimes(shaped, bands), 1e-9, "band times")
        assertClose(s.arr("stretched_head"), shaped.stretched(0.002).sweep().copyOf(2000), 1e-9, "stretched shaped sweep")

        val d = p.obj("shaped_drift")
        val rec = wav(d)
        val e = Drift.estimate(shaped, rec)
        assertEquals(d.num("measured"), e.measured, 1e-8)
        assertEquals(d.num("residual_s"), e.residualS, 1e-7)
        assertEquals(d.getValue("applied").jsonPrimitive.boolean, e.applied)
        val m = MeasurementSession(SessionConfig(excitation = shaped)).process(rec, shaped.fs)
        assertClose(d.arr("response_db"), m.response.db, 1e-6, "shaped drift response")
    }

    @Test fun planTopUpAndMerge() {
        assertClose(p.arr("edges"), Planner.shapeEdges(base.fStart, base.fEnd), 1e-9, "shape edges")
        val seq = SweepSequence(base, 2)
        val s = MeasurementSession(SessionConfig(excitation = base))
        val ref = p.obj("reference")
        val m = s.add(s.processSequence(wav(ref), base.fs, seq, "P"))
        assertClose(ref.arr("response_db"), m.response.db, 1e-6, "reference response")
        assertClose(ref.arr("noise_floor_db"), m.noiseFloorDb!!, 1e-3, "reference floor")  // Welch FFT noise, as MeasurementGoldenTest
        assertClose(ref.arr("regional_u"), m.regionalUncertaintyDb()!!, 1e-6, "reference regional u")
        assertRegions(ref, m, 1e-6)

        val plan = Planner.planSweep(base, m, repeats = 2)
        val pl = p.obj("plan")
        assertClose(pl.arr("shape_hz"), plan.sweep.shapeHz.toDoubleArray(), 1e-9, "plan knots")
        assertClose(pl.arr("shape_weights"), plan.sweep.shapeWeights.toDoubleArray(), 1e-6, "plan weights")
        assertClose(pl.arr("predicted_u_db"), plan.predictedUDb, 1e-6, "plan predicted u")
        pl.obj("region_u_db").forEach { (k, v) -> assertEquals("plan $k", v.jsonPrimitive.double, plan.regionUDb.getValue(k), 1e-6) }

        val top = Planner.planTopUp(m, seq)!!
        val t = p.obj("top_up")
        assertEquals(t.int("repeats"), top.sequence.repeats)
        assertEquals(t.getValue("cause").jsonPrimitive.content, top.cause)
        assertEquals(t.getValue("regions").jsonArray.map { it.jsonPrimitive.content }, top.regions)
        assertClose(t.arr("shape_hz"), top.sequence.sweep.shapeHz.toDoubleArray(), 1e-9, "top-up knots")
        assertClose(t.arr("shape_weights"), top.sequence.sweep.shapeWeights.toDoubleArray(), 1e-6, "top-up weights")
        t.obj("region_u_db").forEach { (k, v) -> assertEquals("top-up $k", v.jsonPrimitive.double, top.regionUDb.getValue(k), 1e-6) }

        val topRec = wav(t)
        val part = MeasurementSession(SessionConfig(excitation = base)).processSequence(topRec, base.fs, top.sequence)
        val mg = p.obj("merged")
        assertEquals(mg.num("level_offset_db"), Merge.levelOffsetDb(m, part), 1e-6)
        val merged = s.addTopUp("P", topRec, base.fs, top.sequence)
        assertEquals(1, s.measurements.size)
        assertEquals(mg.int("sweeps"), merged.quality.sweeps)
        assertClose(mg.arr("response_db"), merged.response.db, 1e-6, "merged response")
        assertClose(mg.arr("regional_u"), merged.regionalUncertaintyDb()!!, 1e-6, "merged regional u")
        assertClose(mg.arr("uncertainty_6"), merged.uncertaintyDb(6.0)!!, 1e-6, "merged u 1/6")
        assertRegions(mg, merged, 1e-6)
        assertEquals(mg.getValue("issues").jsonArray.map { it.jsonPrimitive.content }, merged.quality.issues)
    }

    private fun assertRegions(o: JsonObject, m: Measurement, tol: Double) {
        val want = o.getValue("regions").jsonArray.map { it.jsonObject }
        assertEquals(want.map { it.getValue("name").jsonPrimitive.content }, m.quality.regions.map { it.name })
        want.zip(m.quality.regions).forEach { (w, r) ->
            assertEquals("${r.name} f_hi", w.num("f_hi"), r.fHi, 1e-9)
            assertEquals("${r.name} snr", w.num("snr_db"), r.snrDb, tol)
            assertEquals("${r.name} u", w.num("uncertainty_db"), r.uncertaintyDb, tol)
        }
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
}
