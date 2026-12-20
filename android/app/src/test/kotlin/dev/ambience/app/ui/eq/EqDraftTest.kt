package dev.ambience.app.ui.eq

import dev.ambience.dsp.FilterKinds
import dev.ambience.dsp.FilterSpec
import dev.ambience.dsp.GraphicEq
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class EqDraftTest {
    private val freqs = DoubleArray(200) { 20.0 * Math.pow(1000.0, it / 199.0) }
    private val shaped = EqDraft("Mine", listOf(4.0, 3.0, 0.0, 0.0, -2.0, 0.0, 0.0, 1.0, 2.0, 2.0))

    private fun maxDiff(a: EqDraft, b: EqDraft, at: DoubleArray = freqs): Double {
        val x = a.filterSet().responseDb(at, includePreamp = false)
        val y = b.filterSet().responseDb(at, includePreamp = false)
        return x.indices.maxOf { abs(x[it] - y[it]) }
    }

    @Test
    fun simpleToAdvancedKeepsTheSoundExactly() {
        val adv = shaped.toAdvanced()
        assertFalse(adv.isSimple)
        assertEquals(6, adv.bands.size) // zero bands are dropped
        assertEquals(0.0, maxDiff(shaped, adv), 1e-9)
    }

    @Test
    fun bandCountChangeKeepsTheShapeAtTheNewCentres() {
        for (n in GraphicEq.BAND_COUNTS) {
            val d = shaped.withBandCount(n)
            assertEquals(n, d.gains!!.size)
            assertTrue("n=$n", maxDiff(shaped, d, GraphicEq.layout(n)) < 0.3)
        }
    }

    @Test
    fun advancedToSimpleApproximatesTheBands() {
        val adv = EqDraft("P", null, listOf(FilterSpec(FilterKinds.LOW_SHELF, 100.0, 4.0, 0.7), FilterSpec(FilterKinds.PEAKING, 3000.0, -3.0, 1.0)))
        val simple = adv.toSimple(31)
        assertTrue(simple.isSimple)
        assertTrue(maxDiff(adv, simple, GraphicEq.layout(31)) < 0.3)
    }

    @Test
    fun gainsSnapToHalfDecibelsAndClip() {
        assertEquals(3.5, shaped.withGain(0, 3.4).gains!![0], 0.0)
        assertEquals(12.0, shaped.withGain(0, 30.0).gains!![0], 0.0)
        assertEquals(-12.0, EqDraft.snapGain(-99.0), 0.0)
    }

    @Test
    fun frequenciesSnapToThreeFiguresInRange() {
        assertEquals(1230.0, EqDraft.snapFreq(1234.0), 1e-9)
        assertEquals(63.4, EqDraft.snapFreq(63.42), 1e-9)
        assertEquals(20.0, EqDraft.snapFreq(3.0), 1e-9)
        assertEquals(20000.0, EqDraft.snapFreq(25000.0), 1e-9)
    }

    @Test
    fun switchingToACutDropsGain() {
        val bell = FilterSpec(FilterKinds.PEAKING, 80.0, 5.0, 2.0)
        val cut = BandKind.LOW_CUT.applyTo(bell)
        assertEquals(FilterKinds.HIGH_PASS, cut.kind)
        assertEquals(0.0, cut.gainDb, 0.0)
        assertEquals(BandKind.BELL, BandKind.of(BandKind.BELL.applyTo(cut)))
    }

    @Test
    fun newBandGoesIntoTheWidestGap() {
        val empty = EqDraft("A", null)
        assertEquals(632.0, nextBandHz(empty), 1.0)
        val withMid = empty.addBand(632.0)
        val next = nextBandHz(withMid)
        assertTrue(next < 200 || next > 2000)
    }

    @Test
    fun resetFlattensBothModes() {
        assertTrue(shaped.reset().gains!!.all { it == 0.0 })
        assertTrue(shaped.toAdvanced().reset().bands.isEmpty())
    }
}
