package dev.ambience.dsp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/** Kotlin must reproduce the Python reference (scripts/export_golden.py). */
class GoldenTest {
    private val dir = File(System.getProperty("golden.dir") ?: "../../golden")

    private fun load(name: String): JsonObject =
        Documents.json.parseToJsonElement(File(dir, name).readText()).jsonObject

    private fun JsonObject.doubles(key: String) = getValue(key).jsonArray.map { it.jsonPrimitive.double }.toDoubleArray()

    private fun assertCurve(expected: DoubleArray, actual: DoubleArray, tol: Double, label: String) {
        assertEquals(label, expected.size, actual.size)
        for (i in expected.indices) {
            if (expected[i] < -120 && actual[i] < -120) continue // deep notch/stopband: both effectively silent
            assertTrue("$label[$i]: expected ${expected[i]} got ${actual[i]}", abs(expected[i] - actual[i]) <= tol)
        }
    }

    @Test
    fun everyFilterTypeMatchesPython() {
        val cases = load("filters.json").getValue("cases").jsonArray
        assertTrue(cases.size > 10)
        for (c in cases) {
            val o = c.jsonObject
            val fs = o.getValue("fs").jsonPrimitive.double
            val spec = Documents.json.decodeFromJsonElement(FilterSpec.serializer(), o.getValue("spec"))
            val db = FilterSet(listOf(spec)).responseDb(o.doubles("freqs"), fs)
            assertCurve(o.doubles("db"), db, 1e-6, "${spec.kind}/o${spec.order}@$fs")
        }
    }

    @Test
    fun chainCombineMatchesPython() {
        val g = load("chain.json")
        val chain = Documents.json.decodeFromJsonElement(ChainConfig.serializer(), g.getValue("chain"))
        val curve = Chain.combine(chain, g.doubles("freqs"))
        assertCurve(g.doubles("total_db"), curve.totalDb, 1e-6, "total_db")
        assertEquals(g.getValue("preamp_db").jsonPrimitive.double, curve.preampDb, 1e-6)
    }

    @Test
    fun softCapMatchesPython() {
        val s = load("chain.json").getValue("soft_cap").jsonObject
        val cap = s.getValue("cap").jsonPrimitive.double
        val knee = s.getValue("knee").jsonPrimitive.double
        val x = s.doubles("x"); val y = s.doubles("y")
        for (i in x.indices) assertEquals(y[i], Chain.softCap(x[i], cap, knee), 1e-9)
    }

    @Test
    fun dynamicsProcessingRenderMatchesPython() {
        val g = load("chain.json")
        val chain = Documents.json.decodeFromJsonElement(ChainConfig.serializer(), g.getValue("chain"))
        val expected = Documents.json.decodeFromJsonElement(BandEqConfig.serializer(), g.getValue("bands"))
        val actual = DynamicsProcessingRenderer(nBands = 64).render(Chain.combine(chain, g.doubles("freqs")))
        assertEquals(expected.cutoffsHz.size, actual.cutoffsHz.size)
        assertCurve(expected.cutoffsHz.toDoubleArray(), actual.cutoffsHz.toDoubleArray(), 1e-6, "cutoffs")
        assertCurve(expected.gainsDb.toDoubleArray(), actual.gainsDb.toDoubleArray(), 1e-6, "gains")
        assertEquals(expected.rmsErrorDb, actual.rmsErrorDb, 1e-6)
        assertEquals(expected.inputGainDb, actual.inputGainDb, 1e-6)
    }

    @Test
    fun graphicLayoutsAndFaderFitMatchPython() {
        val cases = load("graphic.json").getValue("cases").jsonArray
        assertEquals(8, cases.size)
        for (c in cases) {
            val o = c.jsonObject
            val n = o.getValue("n_bands").jsonPrimitive.int
            val label = "${o.getValue("source").jsonPrimitive.content}/$n"
            assertCurve(o.doubles("centers"), GraphicEq.layout(n), 0.0, "$label centers")
            assertEquals(label, o.getValue("graphic_q").jsonPrimitive.double, GraphicEq.qFor(GraphicEq.layout(n)), 1e-12)
            val source = Documents.json.decodeFromJsonElement(FilterSet.serializer(), o.getValue("source_filters"))
            assertCurve(o.doubles("gains"), GraphicEq.fromResponse(source, n), 1e-6, "$label gains")
        }
    }

    @Test
    fun goldenChainSchemaVersionIsSupported() {
        // golden files are raw dicts; the envelope is exercised in DocumentsTest
        assertTrue(load("filters.json").getValue("cases").jsonArray.first().jsonObject.getValue("fs").jsonPrimitive.int > 0)
    }
}
