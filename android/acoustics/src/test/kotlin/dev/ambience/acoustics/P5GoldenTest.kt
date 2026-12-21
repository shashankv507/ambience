package dev.ambience.acoustics

import dev.ambience.acoustics.core.Regions
import dev.ambience.acoustics.io.Wav
import dev.ambience.acoustics.measure.HarmonicDistortions
import dev.ambience.acoustics.measure.LogSweep
import dev.ambience.acoustics.measure.PeriodicAnalysis
import dev.ambience.acoustics.measure.PeriodicExcitation
import dev.ambience.acoustics.measure.Resample
import dev.ambience.acoustics.measure.Robust
import dev.ambience.acoustics.session.Difference
import dev.ambience.acoustics.session.ExcitationCheck
import dev.ambience.acoustics.session.ExcitationCheckPlan
import dev.ambience.dsp.Grid
import dev.ambience.dsp.Documents
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** PLAN_002 P5 parity: periodic excitations, resampling, sweep distortion, outlier sweeps, cross-excitation check. */
class P5GoldenTest {
    private val dir = File(System.getProperty("golden.dir"))
    private val g: JsonObject = Documents.json.parseToJsonElement(File(dir, "measurement.json").readText()).jsonObject
    private val p = g.obj("p5")
    private val sweep = Documents.json.decodeFromJsonElement(LogSweep.serializer(), g.obj("sweep").getValue("params"))
    private fun wav(o: JsonObject) = Wav.read(File(dir, "measurement/" + o.getValue("wav").jsonPrimitive.content).readBytes()).samples

    @Test fun phasesAndResampling() {
        assertClose(p.arr("uniform_seed1"), PeriodicExcitation.uniform(1, 5), 1e-16, "splitmix64")
        val s = p.obj("stretch")
        assertClose(s.arr("output"), Resample.stretch(s.arr("input"), s.num("drift")), 1e-12, "stretch")
    }

    @Test fun pink() = periodic(p.obj("pink"))

    @Test fun multitone() = periodic(p.obj("multitone"))

    private fun periodic(o: JsonObject) {
        val ex = Documents.json.decodeFromJsonElement(PeriodicExcitation.serializer(), o.getValue("params"))
        assertEquals(o.int("bins"), ex.bins().size)
        if (ex.kind == "multitone") assertEquals(o.arr("bin_list").map { it.toInt() }, ex.bins().toList())
        assertEquals(o.int("signal_length"), ex.signal().size)
        assertClose(o.arr("period_head"), ex.period().copyOf(2000), 1e-12, "${ex.kind} period")
        val r = PeriodicAnalysis.analyse(ex, wav(o))
        assertEquals(o.num("drift_measured"), r.drift.measured, 1e-10)
        assertEquals(o.num("drift_residual_s"), r.drift.residualS, 1e-9)
        assertEquals(o.getValue("drift_applied").jsonPrimitive.boolean, r.drift.applied)
        assertEquals(o.int("periods"), r.periods)
        val probe = (r.freqs.indices step 97).toList()
        assertClose(o.arr("probe_freqs"), DoubleArray(probe.size) { r.freqs[probe[it]] }, 1e-9, "${ex.kind} probe freqs")
        assertClose(o.arr("probe_db"), DoubleArray(probe.size) { r.magnitudeDb(probe[it]) }, 1e-6, "${ex.kind} |H|")
        assertClose(o.arr("probe_u_db"), DoubleArray(probe.size) { r.uDb[probe[it]] }, 1e-6, "${ex.kind} u")
        if (ex.kind == "pink") {
            assertEquals(o.num("delay_s"), r.delayS!!, 1e-12)
            val ir = r.impulseResponse()
            assertEquals(o.int("source_peak_index"), ir.sourcePeakIndex)
            val want = o.arr("ir_head")
            assertClose(want, ir.samples.copyOf(want.size), 1e-9 * want.maxOf { abs(it) }, "pink IR")
        }
    }

    @Test fun sweepDistortion() {
        val d = p.obj("distortion")
        val freqs = Grid.FrequencyGrid(20.0, 20000.0, 48).freqs()
        val hd = HarmonicDistortions.measure(sweep, listOf(wav(d)), listOf(d.int("peak")), freqs)!!
        assertEquals(d.arr("orders").map { it.toInt() }, hd.orders)
        assertCloseNullable(d.getValue("thd_db"), hd.thdDb, 1e-6, "thd")
        assertCloseNullable(d.getValue("floor_db"), hd.floorDb, 1e-6, "floor")
        val regions = d.obj("regions")
        for (r in Regions.DEFAULT) {
            val want = regions[r.name]?.jsonArray ?: continue
            val (pct, limited) = hd.region(r)!!
            assertEquals(want[0].jsonPrimitive.double, pct, 1e-6 * pct)
            assertEquals(want[1].jsonPrimitive.boolean, limited)
        }
    }

    @Test fun outlierSweeps() {
        val r = p.obj("robust")
        val freqs = r.arr("freqs")
        val sweeps = r.getValue("sweeps_db").jsonArray.map { row -> row.jsonArray.map { it.jsonPrimitive.double }.toDoubleArray() }
        val dev = Robust.deviationDb(freqs, sweeps)
        r.getValue("deviation").jsonArray.forEachIndexed { i, row ->
            assertClose(row.jsonArray.map { it.jsonPrimitive.double }.toDoubleArray(), dev[i], 1e-9, "deviation $i")
        }
        assertEquals(r.arr("outliers").map { it.toInt() }, Robust.outliers(freqs, sweeps))
    }

    @Test fun excitationCheck() {
        val c = p.obj("check")
        val plan = Documents.json.decodeFromJsonElement(ExcitationCheckPlan.serializer(), c.getValue("plan"))
        assertEquals(c.int("signal_length"), plan.signal().size)
        val res = ExcitationCheck.run(plan, wav(c), plan.fs)
        assertEquals(c.getValue("verdict").jsonPrimitive.content, res.verdict)
        assertClose(c.arr("pink_response_db"), res.pinkResponse.db, 1e-6, "pink response")
        for ((k, v) in c.obj("offset_db")) assertEquals("offset $k", v.jsonPrimitive.double, res.offsetDb.getValue(k), 1e-6)
        for ((k, v) in c.obj("drift_ppm")) assertEquals("drift $k", v.jsonPrimitive.double, res.driftPpm.getValue(k), 1e-3)
        assertEquals("periodic", res.sweep.quality.driftMethod)  // the sweeps take the stream's drift
        val want = c.getValue("regions").jsonArray
        assertEquals(want.size, res.regions.size)
        want.forEachIndexed { i, w ->
            val o = w.jsonObject
            val got = res.regions[i]
            assertEquals(o.getValue("name").jsonPrimitive.content, got.name)
            checkDiff(o.getValue("pink"), got.pink, "${got.name} pink")
            checkDiff(o.getValue("multitone"), got.multitone, "${got.name} multitone")
            val gap = o.getValue("gap").jsonObject
            assertEquals(gap.num("nonlinear_db"), got.gap!!.nonlinearDb, 1e-6)
            assertEquals(gap.num("noise_db"), got.gap!!.noiseDb, 1e-6)
            assertEquals(gap.getValue("nonlinear_limited").jsonPrimitive.boolean, got.gap!!.nonlinearLimited)
            assertEquals(o.getValue("differs").jsonPrimitive.boolean, got.differs)
        }
    }

    private fun checkDiff(want: JsonElement, got: Difference?, what: String) {
        if (want is JsonNull) { assertEquals(what, null, got); return }
        val o = want.jsonObject
        assertEquals("$what median", o.num("median_db"), got!!.medianDb, 1e-6)
        assertEquals("$what rms", o.num("rms_db"), got.rmsDb, 1e-6)
        assertEquals("$what limit", o.num("limit_db"), got.limitDb, 1e-6)
        assertEquals("$what differs", o.getValue("differs").jsonPrimitive.boolean, got.differs)
    }

    private fun assertCloseNullable(want: JsonElement, got: DoubleArray, tol: Double, what: String) {
        val w = want.jsonArray.map { it.jsonPrimitive.doubleOrNull ?: Double.NaN }
        assertEquals("$what length", w.size, got.size)
        var worst = 0.0; var at = -1
        for (i in w.indices) {
            assertEquals("$what NaN at $i", w[i].isNaN(), got[i].isNaN())
            if (w[i].isNaN()) continue
            // below -120 dB both are floating-point residue (deconvolution suppresses the band edge): only check that
            if (w[i] < -120) { assertTrue("$what residue at $i", got[i] < -110); continue }
            if (abs(w[i] - got[i]) > worst) { worst = abs(w[i] - got[i]); at = i }
        }
        assertTrue("$what: max diff $worst at $at (${if (at >= 0) w[at] else 0.0}) (tol $tol)", worst <= tol)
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
