package dev.ambience.acoustics

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.session.EngineCheck
import dev.ambience.dsp.BandEqConfig
import dev.ambience.dsp.Documents
import java.io.File
import kotlin.math.abs
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Engine check (ADR_008): test pattern, step/linear models and analysis match Python (golden/engine_check.json). */
class EngineCheckGoldenTest {
    private val g: JsonObject = Documents.json.parseToJsonElement(
        File(System.getProperty("golden.dir"), "engine_check.json").readText(),
    ).jsonObject
    private val cfg = Documents.json.decodeFromJsonElement(BandEqConfig.serializer(), g.getValue("config"))
    private val f = arr(g, "freqs")

    private fun arr(o: JsonObject, k: String) = o.getValue(k).jsonArray.map { it.jsonPrimitive.double }.toDoubleArray()
    private fun close(e: DoubleArray, a: DoubleArray, tol: Double, label: String) {
        assertEquals(label, e.size, a.size)
        e.indices.forEach { assertTrue("$label[$it] ${e[it]} vs ${a[it]}", abs(e[it] - a[it]) <= tol) }
    }

    @Test fun testPatternMatchesPython() {
        val k = EngineCheck.testConfig(cfg.limiter)
        close(cfg.cutoffsHz.toDoubleArray(), k.cutoffsHz.toDoubleArray(), 1e-9, "cutoffs")
        close(cfg.gainsDb.toDoubleArray(), k.gainsDb.toDoubleArray(), 0.0, "gains")
    }

    @Test fun stepAndLinearReconstructionMatchPython() {
        close(arr(g, "centres"), BandEqConfig.bandCentres(cfg.cutoffsHz.toDoubleArray()), 1e-9, "centres")
        close(arr(g, "step_db"), cfg.reconstructDb(f, "step"), 1e-12, "step")
        close(arr(g, "linear_db"), cfg.reconstructDb(f, "linear"), 1e-9, "linear")
    }

    @Test fun analysisMatchesPython() {
        val r = EngineCheck.analyze(FrequencyResponse(f, arr(g, "bypass_db")), FrequencyResponse(f, arr(g, "processed_db")), cfg)
        val e = g.getValue("result").jsonObject
        assertEquals(e.getValue("verdict").jsonPrimitive.content, r.verdict)
        assertEquals("step", r.verdict)
        close(arr(e, "measured_db"), r.measuredDb, 1e-6, "measured")
        for (key in listOf("rms_db", "fit_rms_db", "offset_db")) {
            val m = e.getValue(key).jsonObject
            val actual = when (key) { "rms_db" -> r.rmsDb; "fit_rms_db" -> r.fitRmsDb; else -> r.offsetDb }
            EngineCheck.MODELS.forEach { assertEquals("$key/$it", m.getValue(it).jsonPrimitive.double, actual.getValue(it), 1e-6) }
        }
    }
}
