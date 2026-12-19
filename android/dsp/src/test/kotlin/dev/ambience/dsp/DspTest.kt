package dev.ambience.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DspTest {
    private val freqs = Grid.DEFAULT.freqs()
    private val corr = FilterSet(listOf(FilterSpec(FilterKinds.PEAKING, 63.0, -9.0, 10.0)))

    @Test
    fun envelopeRoundTripAndValidation() {
        val fs = FilterSet(listOf(FilterSpec(FilterKinds.LOW_SHELF, 100.0, 4.0, 0.7)), -2.0, "bass")
        val text = Documents.encode("filter_set", FilterSet.serializer(), fs)
        assertEquals(fs, Documents.filterSet(text))
        val future = text.replace("\"schema_version\":1", "\"schema_version\":99")
        assertThrows(IllegalArgumentException::class.java) { Documents.filterSet(future) }
        assertThrows(IllegalArgumentException::class.java) { Documents.chainConfig(text) }
    }

    @Test
    fun chainRoundTripKeepsLayerTypes() {
        val chain = ChainConfig(listOf(Layers.correction(corr, 0.5), CurveLayer("goal", listOf(20.0, 20000.0), listOf(0.0, 1.0))))
        val back = Documents.chainConfig(Documents.encode("chain_config", ChainConfig.serializer(), chain))
        assertEquals(chain, back)
    }

    @Test
    fun strengthZeroLeavesStyleOnly() {
        val style = Layers.style(GraphicEq.of(doubleArrayOf(3.0, 2.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)))
        val a = Chain.combine(ChainConfig(listOf(Layers.correction(corr, 0.0), style)), freqs)
        val b = Chain.combine(ChainConfig(listOf(style)), freqs)
        for (i in a.totalDb.indices) assertEquals(b.totalDb[i], a.totalDb[i], 1e-12)
    }

    @Test
    fun boostIsCappedAndHeadroomApplied() {
        val loud = FilterSet(listOf(FilterSpec(FilterKinds.LOW_SHELF, 150.0, 12.0, 0.7)))
        val c = Chain.combine(ChainConfig(listOf(Layers.style(loud))), freqs)
        assertTrue(c.maxBoostDb < 6.0)
        assertTrue(c.finalDb.max() <= -0.5 + 1e-9)
        assertTrue(c.warnings.single().contains("limited"))
    }

    @Test
    fun rendererAccurateAt128Bands() {
        val chain = ChainConfig(listOf(Layers.protection(35.0), Layers.correction(corr, 0.8)))
        val cfg = DynamicsProcessingRenderer().render(Chain.combine(chain, freqs))
        assertEquals(128, cfg.cutoffsHz.size)
        assertTrue("rms ${cfg.rmsErrorDb}", cfg.rmsErrorDb < 0.5)
        assertEquals(24000.0, cfg.cutoffsHz.last(), 0.0)
    }

    @Test
    fun invalidSpecsRejected() {
        assertThrows(IllegalArgumentException::class.java) { FilterSpec(FilterKinds.HIGH_PASS, 100.0, gainDb = 3.0) }
        assertThrows(IllegalArgumentException::class.java) { FilterSpec("nope", 100.0) }
        assertThrows(IllegalArgumentException::class.java) { Layers.correction(corr, 1.5) }
        assertFalse(FilterSpec(FilterKinds.HIGH_PASS, 40.0).scaled(0.0).enabled)
    }
}
