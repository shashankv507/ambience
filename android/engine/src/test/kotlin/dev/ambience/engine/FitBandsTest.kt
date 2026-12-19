package dev.ambience.engine

import dev.ambience.dsp.BandEqConfig
import dev.ambience.dsp.LimiterConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FitBandsTest {
    private val limiter = LimiterConfig(-1.0, 1.0, 60.0)

    @Test
    fun bypassExpandsToFlatBands() {
        val (cutoffs, gains) = DynamicsProcessingEngine.fitBands(BandEqConfig.bypass(limiter), 128)
        assertEquals(128, cutoffs.size)
        assertTrue(gains.all { it == 0f })
        assertTrue((1 until 128).all { cutoffs[it] > cutoffs[it - 1] })
    }

    @Test
    fun matchingBandCountPassesThrough() {
        val cfg = BandEqConfig(-2.0, listOf(100.0, 1000.0, 24000.0), listOf(-3.0, 0.0, 1.0), limiter)
        val (c, g) = DynamicsProcessingEngine.fitBands(cfg, 3)
        assertEquals(100f, c[0]); assertEquals(-3f, g[0])
    }
}
