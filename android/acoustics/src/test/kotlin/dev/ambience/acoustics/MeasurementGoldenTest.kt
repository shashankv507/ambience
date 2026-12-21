package dev.ambience.acoustics

import dev.ambience.acoustics.analysis.Analysis
import dev.ambience.acoustics.analysis.AnalysisContext
import dev.ambience.acoustics.analysis.Decay
import dev.ambience.acoustics.analysis.ModeInfo
import dev.ambience.acoustics.analysis.localDeviation
import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.core.ImpulseResponse
import dev.ambience.acoustics.fit.FitConstraints
import dev.ambience.acoustics.fit.PeqFitter
import dev.ambience.acoustics.fit.Tonal
import dev.ambience.acoustics.fit.TonalSettings
import dev.ambience.acoustics.io.Wav
import dev.ambience.acoustics.math.Peaks
import dev.ambience.acoustics.measure.LogSweep
import dev.ambience.acoustics.measure.Quality
import dev.ambience.acoustics.measure.Noise
import dev.ambience.acoustics.measure.SweepSequence
import dev.ambience.acoustics.response.FractionalOctave
import dev.ambience.acoustics.response.Mean
import dev.ambience.acoustics.response.PowerAverage
import dev.ambience.acoustics.response.RoomEqSmoothing
import dev.ambience.acoustics.session.MeasurementSession
import dev.ambience.acoustics.session.SessionConfig
import dev.ambience.dsp.Documents
import dev.ambience.dsp.FilterSet
import java.io.File
import kotlin.math.abs
import kotlinx.serialization.json.JsonArray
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

/** Kotlin port vs Python reference, stage by stage (golden/measurement.json, ADR_003). */
class MeasurementGoldenTest {
    private val dir = File(System.getProperty("golden.dir"))
    private val g: JsonObject = Documents.json.parseToJsonElement(File(dir, "measurement.json").readText()).jsonObject
    private val sweep = Documents.json.decodeFromJsonElement(LogSweep.serializer(), g.obj("sweep").getValue("params"))
    private val freqs = g.arr("freqs")
    private val recordings = g.list("positions").map { p ->
        Wav.read(File(dir, "measurement/" + p.jsonObject.getValue("wav").jsonPrimitive.content).readBytes()).samples
    }

    @Test fun sweepGeneration() {
        val body = sweep.sweep()
        assertEquals(g.obj("sweep").int("body_length"), body.size)
        assertEquals(g.obj("sweep").int("signal_length"), sweep.signal().size)
        assertClose(g.obj("sweep").arr("body_head"), body.copyOf(2000), 1e-12, "sweep body")
    }

    @Test fun impulseExtractionAndQuality() {
        g.list("positions").forEachIndexed { i, pj ->
            val p = pj.jsonObject
            val ir = sweep.extractIr(recordings[i], 1.0)
            assertEquals("source peak $i", p.int("source_peak_index"), ir.sourcePeakIndex)
            assertEquals("peak $i", p.int("peak_index"), ir.peakIndex)
            assertEquals("ir length $i", p.int("ir_length"), ir.samples.size)
            assertEquals(p.num("delay_s"), ir.delayS!!, 1e-12)
            val peak = abs(ir.samples[ir.peakIndex])
            assertClose(p.arr("ir_head"), ir.samples.copyOf(2400), 1e-7 * peak, "ir $i")
            val q = Quality.assess(recordings[i], ir, sweep.fs, sweep.preSilenceS, sweep = sweep)
            val gq = p.obj("quality")
            assertEquals(gq.num("peak_dbfs"), q.peakDbfs, 1e-9)
            assertEquals(gq.num("clip_fraction"), q.clipFraction, 1e-12)
            assertEquals(gq.num("ir_snr_db"), q.irSnrDb, 1e-6)
            val bands = gq.obj("band_snr_db")
            assertEquals(bands.keys.map { it.toDouble() }.toSet(), q.bandSnrDb.keys.map { it.toDouble() }.toSet())
            bands.forEach { (k, v) -> assertEquals("band $k", v.jsonPrimitive.double, q.bandSnrDb.entries.first { it.key.toDouble() == k.toDouble() }.value, 1e-6) }
            assertEquals(gq.list("issues").size, q.issues.size)
        }
    }

    @Test fun repeatedSweepSequence() {
        val gs = g.obj("sequence")
        val seq = Documents.json.decodeFromJsonElement(SweepSequence.serializer(), gs.getValue("params"))
        assertEquals(gs.int("signal_length"), seq.signal().size)
        val rec = Wav.read(File(dir, "measurement/" + gs.getValue("wav").jsonPrimitive.content).readBytes()).samples
        assertEquals(gs.list("segment_lengths").map { it.jsonPrimitive.int }, seq.segments(rec).map { it.size })
        val m = MeasurementSession(SessionConfig(excitation = sweep)).processSequence(rec, sweep.fs, seq)
        assertEquals(gs.int("peak_index"), m.ir.peakIndex)
        assertEquals(gs.num("delay_s"), m.ir.delayS!!, 1e-12)
        assertClose(gs.arr("ir_head"), m.ir.samples.copyOf(2400), 1e-7 * abs(m.ir.samples[m.ir.peakIndex]), "averaged ir")
        assertClose(gs.arr("response_db"), m.response.db, 1e-6, "sequence response")
        val q = gs.obj("quality")
        assertEquals(q.int("sweeps"), m.quality.sweeps)
        assertEquals(q.num("repeat_rms_db"), m.quality.repeatRmsDb!!, 1e-6)
        assertEquals(q.num("ir_snr_db"), m.quality.irSnrDb, 1e-6)
        assertEquals(q.num("peak_dbfs"), m.quality.peakDbfs, 1e-9)
        q.obj("band_snr_db").forEach { (k, v) ->
            assertEquals("band $k", v.jsonPrimitive.double, m.quality.bandSnrDb.entries.first { it.key.toDouble() == k.toDouble() }.value, 1e-6)
        }
        assertEquals(q.list("issues").size, m.quality.issues.size)
    }

    @Test fun noiseProfileGainAndResidual() {
        val n = g.obj("noise")
        val rec = recordings[0]
        val quiet = rec.copyOf(n.int("length"))
        val prof = Noise.profile(quiet, sweep.fs, freqs)
        assertClose(n.arr("psd").map { 10 * kotlin.math.log10(it) }.toDoubleArray(), prof.psdDb, 1e-6, "noise psd")
        assertClose(n.arr("band_level_db"), prof.bandLevelDb, 1e-6, "band levels")
        assertClose(n.arr("stationarity_db"), prof.stationarityDb, 1e-6, "stationarity")
        val gain = sweep.noiseGain(freqs, rec.size)
        assertClose(n.arr("noise_gain").map { 10 * kotlin.math.log10(it) }.toDoubleArray(), gain.map { 10 * kotlin.math.log10(it) }.toDoubleArray(), 1e-6, "noise gain")
        val r = sweep.residual(rec, sweep.extractIr(rec, 1.0))
        assertEquals(n.int("residual_length"), r.size)
        val rms = kotlin.math.sqrt(r.sumOf { it * it } / r.size)
        assertEquals(n.num("residual_rms"), rms, 1e-3 * n.num("residual_rms"))
    }

    @Test fun uncertaintyAndRegions() {
        val s = session()
        g.list("positions").forEachIndexed { i, pj ->
            val p = pj.jsonObject
            val m = s.measurements[i]
            assertClose(p.arr("noise_floor_db"), m.noiseFloorDb!!, 1e-3, "floor $i")
            assertClose(p.arr("t_eff_s"), m.tEffS!!, 1e-12, "t_eff $i")
            assertClose(p.arr("uncertainty_6"), m.uncertaintyDb(6.0)!!, 1e-6, "uncertainty $i")
            checkRegions(p.list("regions"), m.quality.regions)
        }
        val gs = g.obj("sequence")
        val seq = Documents.json.decodeFromJsonElement(SweepSequence.serializer(), gs.getValue("params"))
        val rec = Wav.read(File(dir, "measurement/" + gs.getValue("wav").jsonPrimitive.content).readBytes()).samples
        val m = MeasurementSession(SessionConfig(excitation = sweep)).processSequence(rec, sweep.fs, seq)
        assertClose(gs.arr("noise_floor_db"), m.noiseFloorDb!!, 1e-3, "sequence floor")
        assertClose(gs.arr("uncertainty_12"), m.uncertaintyDb(12.0)!!, 1e-6, "sequence uncertainty")
        checkRegions(gs.list("regions"), m.quality.regions)
    }

    private fun checkRegions(want: JsonArray, got: List<dev.ambience.acoustics.measure.RegionQuality>) {
        assertEquals(want.size, got.size)
        want.forEachIndexed { i, w ->
            val o = w.jsonObject
            assertEquals(o.getValue("name").jsonPrimitive.content, got[i].name)
            assertEquals(o.num("snr_db"), got[i].snrDb, 1e-3)
            assertEquals(o.num("uncertainty_db"), got[i].uncertaintyDb, 1e-6 + 1e-3 * got[i].uncertaintyDb)
            val rep = o.getValue("repeat_db").jsonPrimitive.doubleOrNull
            if (rep == null) assertEquals(null, got[i].repeatDb) else assertEquals(rep, got[i].repeatDb!!, 1e-6 + 1e-3 * rep)
            val dist = o["distortion_pct"]?.jsonPrimitive?.doubleOrNull
            if (dist == null) assertEquals(null, got[i].distortionPct) else assertEquals(dist, got[i].distortionPct!!, 1e-6 * dist)
            assertEquals(o["distortion_limited"]?.jsonPrimitive?.boolean ?: false, got[i].distortionLimited)
        }
    }

    @Test fun responsesAndAverage() {
        val session = session()
        g.list("positions").forEachIndexed { i, p ->
            assertClose(p.jsonObject.arr("response_db"), session.measurements[i].response.db, 1e-6, "response $i")
        }
        assertClose(g.arr("average_db"), session.average().db, 1e-6, "average")
    }

    @Test fun smoothingAndDeviation() {
        val avg = FrequencyResponse(freqs, g.arr("average_db"))
        val s = g.obj("smoothing")
        assertClose(s.arr("room_eq"), RoomEqSmoothing().apply(avg).db, 1e-9, "room_eq")
        assertClose(s.arr("frac3_power"), FractionalOctave(3.0, Mean.POWER).apply(avg).db, 1e-9, "1/3 power")
        assertClose(s.arr("frac1_db"), FractionalOctave(1.0, Mean.DB).apply(avg).db, 1e-9, "1/1 db")
        val (fine, dev) = localDeviation(avg)
        assertClose(g.obj("local_deviation").arr("fine"), fine, 1e-9, "fine")
        assertClose(g.obj("local_deviation").arr("dev"), dev, 1e-9, "dev")
    }

    @Test fun peakDetection() {
        g.list("peaks").forEach { cj ->
            val c = cj.jsonObject
            val found = Peaks.find(c.arr("x"), c.num("prominence"))
            assertEquals(c.arr("peaks").map { it.toInt() }, found.map { it.index })
            assertClose(c.arr("prominences"), found.map { it.prominence }.toDoubleArray(), 1e-12, "prominence")
            assertClose(c.arr("left_ips"), found.map { it.leftIp }.toDoubleArray(), 1e-12, "left ips")
            assertClose(c.arr("right_ips"), found.map { it.rightIp }.toDoubleArray(), 1e-12, "right ips")
        }
    }

    @Test fun reverberation() {
        val d = g.obj("decay")
        val ir = ImpulseResponse(d.arr("ir"), d.int("fs"), d.int("peak_index"))
        d.obj("rt60_s").forEach { (band, v) ->
            val got = Decay.bandDecay(ir, band.toDouble()).rt60S
            val want = v.jsonPrimitive.doubleOrNull
            if (want == null) assertEquals(null, got) else assertEquals("rt60 $band", want, got!!, 1e-6 * want)
        }
    }

    @Test fun analysisReport() {
        val s = session()
        val report = s.analyze()
        val m = g.obj("analysis").obj("metrics")
        assertEquals(m.num("low_cutoff_hz"), report.metrics["low_cutoff_hz"] as Double, 1e-9)
        assertEquals(m.num("correction_upper_hz"), report.metrics["correction_upper_hz"] as Double, 1e-9)
        @Suppress("UNCHECKED_CAST") val modes = report.metrics["modes"] as List<ModeInfo>
        assertClose(m.list("modes").map { it.jsonObject.num("freq") }.toDoubleArray(), modes.map { it.freq }.toDoubleArray(), 1e-9, "modes")
        val bands = m.list("protected_bands").map { b -> b.jsonArray.map { it.jsonPrimitive.double } }
        assertEquals(bands.size, report.protectedBands.size)
        bands.zip(report.protectedBands).forEach { (w, gb) -> assertEquals(w[0], gb.first, 1e-6); assertEquals(w[1], gb.second, 1e-6) }
        val want = g.obj("analysis").list("findings").map { it.jsonObject.getValue("kind").jsonPrimitive.content to it.jsonObject["frequency_hz"]?.jsonPrimitive?.doubleOrNull }
        assertEquals(want.map { it.first }, report.findings.map { it.kind })
        want.zip(report.findings).forEach { (w, f) -> if (w.second != null) assertEquals(w.second!!, f.frequencyHz!!, 1e-6) }
    }

    /** The optimiser differs from scipy's, so compare outcomes and hard limits, not parameters. */
    @Test fun fitterOutcome() {
        val fit = g.obj("fit")
        val c = Documents.json.decodeFromJsonElement(FitConstraints.serializer(), fit.getValue("constraints"))
        val measured = FrequencyResponse(freqs, fit.arr("measured_db"))
        val result = PeqFitter().fit(measured, fit.arr("target_db"), c)
        val py = fit.obj("metrics")
        val m = result.metrics
        println("fit kotlin=$m\nfit python=$py\nfilters=${result.filters.filters}")
        assertTrue("peak error after (${m["peak_rms_after_db"]}) within 0.3 dB of Python", m.getValue("peak_rms_after_db") <= py.num("peak_rms_after_db") + 0.3)
        assertTrue("worst residual peak", m.getValue("max_peak_after_db") <= py.num("max_peak_after_db") + 1.0)
        assertTrue("boost cap holds", m.getValue("max_correction_boost_db") <= c.maxBoostDb + 1e-9)
        assertTrue("filter budget", result.filters.filters.size <= c.maxFilters)
        result.filters.filters.forEach { f ->
            assertTrue("no filter below speaker limit: $f", f.fc >= (c.lowLimitHz ?: 0.0) - 1e-6)
            if (f.gainDb > 0) assertTrue("boosts stay broad: $f", f.q <= c.maxBoostQ + 1e-9)
        }
    }

    /** Tone layer (ADR_006): deterministic stages exact, optimiser compared by outcome. */
    @Test fun toneCorrection() {
        val t = g.obj("tone")
        val modal = Documents.json.decodeFromJsonElement(FitConstraints.serializer(), g.obj("fit").getValue("constraints"))
        val modalFilters = Documents.json.decodeFromJsonElement(FilterSet.serializer(), g.obj("fit").getValue("filters"))
        val settings = Documents.json.decodeFromJsonElement(TonalSettings.serializer(), t.getValue("settings"))
        assertEquals(TonalSettings(), settings)
        val c = Tonal.constraints(modal, settings)!!
        assertEquals(Documents.json.decodeFromJsonElement(FitConstraints.serializer(), t.getValue("constraints")), c)
        assertEquals(Documents.json.decodeFromJsonElement(FitConstraints.serializer(), t.getValue("constraints_calibrated")),
            Tonal.constraints(modal, settings, calibrated = true))
        val tone = Tonal.fit(FrequencyResponse(freqs, t.arr("average_db")), t.arr("target_raw_db"), modalFilters, modal, settings)!!
        assertClose(t.arr("measured_db"), tone.measured.db, 1e-6, "tone input")
        assertClose(t.arr("target_db"), tone.targetDb, 1e-6, "aligned target")
        val py = t.obj("metrics"); val m = tone.metrics
        println("tone kotlin=$m\ntone python=$py\nfilters=${tone.filters.filters}")
        assertEquals("tone_correction", tone.filters.name)
        assertTrue("tone error after (${m["rms_after_db"]}) within 0.3 dB of Python", m.getValue("rms_after_db") <= py.num("rms_after_db") + 0.3)
        assertTrue("worst residual peak", m.getValue("max_peak_after_db") <= py.num("max_peak_after_db") + 1.0)
        assertTrue("boost cap holds", m.getValue("max_correction_boost_db") <= c.maxBoostDb + 1e-9)
        assertTrue("filter budget", tone.filters.filters.size <= c.maxFilters)
        tone.filters.filters.forEach { f ->
            assertTrue("inside tone band: $f", f.fc >= c.fMin - 1e-6 && f.fc <= c.fMax + 1e-6)
            assertTrue("broad: $f", f.q in (c.qMin - 1e-9)..(c.qMax + 1e-9))
            if (f.gainDb > 0) assertTrue("boosts stay broad: $f", f.q <= c.maxBoostQ + 1e-9)
        }
        // Verification maths, on Python's own tone result so only verifyTone is under test.
        val pyTone = dev.ambience.acoustics.fit.ToneCorrection(
            Documents.json.decodeFromJsonElement(FilterSet.serializer(), t.getValue("filters")), c,
            FrequencyResponse(freqs, t.arr("measured_db")), t.arr("target_db"), FrequencyResponse(freqs, t.arr("predicted_db")), emptyMap())
        val v = t.obj("verify")
        val kv = dev.ambience.acoustics.session.Verification.verifyTone(pyTone, FrequencyResponse(freqs, v.arr("corrected_db")))!!
        assertEquals(v.num("rms_before_db"), kv.rmsBeforeDb, 1e-6)
        assertEquals(v.num("rms_after_db"), kv.rmsAfterDb, 1e-6)
        assertEquals(v.num("prediction_error_rms_db"), kv.predictionErrorRmsDb, 1e-6)
    }

    @Test fun profileDocumentRoundTrip() {
        val s = session()
        val profile = s.buildProfile("Golden room")
        val text = profile.toDocument()
        File("build/kotlin_room_profile.json").apply { parentFile.mkdirs() }.writeText(text)
        val doc = Documents.roomProfile(text)
        assertEquals("Golden room", doc.name)
        assertEquals(3, doc.positions)
        assertEquals(profile.correction.filters.size, doc.correction.filters.size)
        assertTrue(doc.fitMetrics.getValue("peak_rms_after_db") < doc.fitMetrics.getValue("peak_rms_before_db") / 3)
    }

    private fun session() = MeasurementSession(SessionConfig(excitation = sweep)).also { s ->
        recordings.forEach { s.addRecording(it, sweep.fs) }
    }

    @Suppress("unused") private fun ctx(avg: FrequencyResponse) = AnalysisContext(avg)
    @Suppress("unused") private val power = PowerAverage

    private fun JsonObject.obj(k: String) = getValue(k).jsonObject
    private fun JsonObject.list(k: String): JsonArray = getValue(k).jsonArray
    private fun JsonObject.arr(k: String) = getValue(k).jsonArray.map { it.jsonPrimitive.double }.toDoubleArray()
    private fun JsonObject.num(k: String) = getValue(k).jsonPrimitive.double
    private fun JsonObject.int(k: String) = getValue(k).jsonPrimitive.int

    private fun assertClose(want: DoubleArray, got: DoubleArray, tol: Double, what: String) {
        assertEquals("$what length", want.size, got.size)
        var worst = 0.0; var at = -1
        for (i in want.indices) { val d = abs(want[i] - got[i]); if (d > worst) { worst = d; at = i } }
        assertTrue("$what: max diff $worst at $at (tol $tol)", worst <= tol)
    }
}
