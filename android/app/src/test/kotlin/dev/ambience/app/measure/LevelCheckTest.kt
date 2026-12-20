package dev.ambience.app.measure

import dev.ambience.acoustics.measure.QualityReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LevelCheckTest {
    private val centers = listOf("31.5", "63.0", "125.0", "250.0", "500.0", "1000.0", "2000.0", "4000.0", "8000.0", "16000.0")

    private fun report(peak: Double, vararg snr: Double, clip: Double = 0.0) = QualityReport(
        peakDbfs = peak, clipFraction = clip, irSnrDb = 50.0,
        bandSnrDb = centers.zip(snr.toList()).toMap(),
    )

    /** Phone speaker: nothing below ~250 Hz at any volume, midrange rises with volume. */
    private fun phone(gain: Double) = report(-30.0 + gain, 2.0, 1.0, 3.0, 15.0 + gain, 22.0 + gain, 28.0 + gain, 30.0 + gain, 26.0 + gain, 18.0 + gain, 5.0)

    @Test fun `phone speaker reaches good before clipping`() {
        assertEquals(LevelVerdict.TOO_QUIET, LevelCheck.judge(phone(0.0), phoneSpeaker = true).verdict)
        val good = LevelCheck.judge(phone(12.0), phoneSpeaker = true)
        assertEquals(LevelVerdict.GOOD, good.verdict)
        assertEquals(250.0, good.lowestBandHz!!, 0.0)
        assertNotNull(good.rangeNote)
        assertEquals(LevelVerdict.TOO_LOUD, LevelCheck.judge(phone(30.0), phoneSpeaker = true).verdict)
    }

    @Test fun `full-range speaker is still judged on the bass`() {
        val quiet = LevelCheck.judge(report(-20.0, 10.0, 18.0, 24.0, 30.0, 34.0, 35.0, 34.0, 30.0, 25.0, 10.0))
        assertEquals(LevelVerdict.TOO_QUIET, quiet.verdict)
        assertEquals(63.0, quiet.lowestBandHz!!, 0.0)
        val good = LevelCheck.judge(report(-8.0, 20.0, 30.0, 36.0, 42.0, 46.0, 47.0, 46.0, 42.0, 37.0, 20.0))
        assertEquals(LevelVerdict.GOOD, good.verdict)
        assertNull(good.rangeNote)
    }

    /** Loudest resonance far above the lowest band in a noisy hall: no volume gives 25 dB bass SNR. */
    @Test fun `noisy room gets a usable verdict instead of flipping`() {
        fun go3(gain: Double) = report(-14.0 + gain, 0.0, 2.0, 6.0 + gain, 12.0 + gain, 20.0 + gain, 24.0 + gain, 26.0 + gain, 22.0 + gain, 14.0 + gain, 2.0)
        val verdicts = (0..14).map { LevelCheck.judge(go3(it.toDouble())).verdict }
        assertEquals(LevelVerdict.TOO_QUIET, verdicts.first())
        assertEquals(LevelVerdict.TOO_LOUD, verdicts.last())
        // Every step from quiet to loud passes through a usable level.
        verdicts.zipWithNext().forEach { (a, b) -> assertTrue("$a -> $b", !(a == LevelVerdict.TOO_QUIET && b == LevelVerdict.TOO_LOUD)) }
        val usable = verdicts.indices.filter { verdicts[it] == LevelVerdict.LIMITED || verdicts[it] == LevelVerdict.GOOD }
        assertTrue("usable window spans >= 3 dB steps: $verdicts", usable.size >= 3)
        assertNotNull(LevelCheck.judge(go3(8.0)).detail)
    }

    @Test fun `start-up clicks before the sweep do not count as too loud`() {
        val sweep = Sweeps.LEVEL_CHECK; val fs = 48000
        val rec = DoubleArray(((sweep.preSilenceS + sweep.durationS + 2.0) * fs).toInt()) { i -> if (i in 100..110) 1.0 else 0.0 }
        val start = ((sweep.preSilenceS + 0.2) * fs).toInt()
        for (i in start until start + (sweep.durationS * fs).toInt()) rec[i] = 0.1 * kotlin.math.sin(i * 0.05)
        val p = LevelCheck.playback(rec, fs, sweep, 0.2)
        assertEquals(-20.0, p.peakDbfs, 0.1)
        assertEquals(0.0, p.clipFraction, 0.0)
    }

    @Test fun `clipping and silence win over band levels`() {
        assertEquals(LevelVerdict.TOO_LOUD, LevelCheck.judge(phone(12.0).copy(clipFraction = 1e-3)).verdict)
        assertEquals(LevelVerdict.NO_SIGNAL, LevelCheck.judge(phone(12.0).copy(irSnrDb = 5.0)).verdict)
    }
}
