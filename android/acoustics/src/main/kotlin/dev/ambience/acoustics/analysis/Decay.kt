package dev.ambience.acoustics.analysis

import dev.ambience.acoustics.core.ImpulseResponse
import dev.ambience.acoustics.math.Signal
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

val DECAY_OCTAVES = doubleArrayOf(63.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0)

data class DecayResult(val bandHz: Double, val edtS: Double?, val t20S: Double?, val t30S: Double?) {
    val rt60S: Double? get() = t30S ?: t20S ?: edtS
}

/** Reverberation (RT60/EDT per octave) via Schroeder backward integration. */
object Decay {
    /** Schroeder integral in dB, with noise subtraction and truncation at the noise floor. */
    fun energyDecayCurve(x: DoubleArray, fs: Int, smoothMs: Double = 10.0): DoubleArray {
        val e = DoubleArray(x.size) { x[it] * x[it] }
        val tail = max(e.size / 10, 1)
        val noise = (e.size - tail until e.size).sumOf { e[it] } / tail
        val win = max((smoothMs * 1e-3 * fs).toInt(), 1)
        // np.convolve(e, ones(win)/win, "same")
        val csum = DoubleArray(e.size + 1)
        for (i in e.indices) csum[i + 1] = csum[i] + e[i]
        val shift = (win - 1) / 2
        var end = e.size
        var lastAbove = -1
        for (i in e.indices) {
            val lo = max(i - (win - 1 - shift), 0); val hi = min(i + shift, e.size - 1)
            val env = (csum[hi + 1] - csum[lo]) / win
            if (env > 2 * noise) lastAbove = i
        }
        if (lastAbove >= 0) end = lastAbove + 1
        val edc = DoubleArray(end)
        var acc = 0.0
        for (i in end - 1 downTo 0) { acc += max(e[i] - noise, 0.0); edc[i] = acc }
        if (edc[0] <= 0) return doubleArrayOf(0.0)
        val e0 = edc[0]
        return DoubleArray(end) { 10 * log10(max(edc[it] / e0, 1e-12)) }
    }

    private fun fitDecay(edc: DoubleArray, fs: Int, startDb: Double, endDb: Double): Double? {
        val idx = edc.indices.filter { edc[it] <= startDb && edc[it] >= endDb }
        if (idx.size < 4 || edc.min() > endDb) return null
        val (slope, _) = Signal.polyfit1(DoubleArray(idx.size) { idx[it].toDouble() / fs }, DoubleArray(idx.size) { edc[idx[it]] })
        return if (slope < 0) -60.0 / slope else null
    }

    fun bandDecay(ir: ImpulseResponse, bandHz: Double): DecayResult {
        val fs = ir.fs
        val lo = bandHz / sqrt(2.0); val hi = min(bandHz * sqrt(2.0), fs * 0.45)
        val sos = Signal.butterBandpass(3, lo, hi, fs.toDouble())
        val filtered = Signal.sosfiltfilt(sos, ir.samples)
        val edc = energyDecayCurve(filtered.copyOfRange(ir.peakIndex, filtered.size), fs)
        return DecayResult(bandHz, fitDecay(edc, fs, 0.0, -10.0), fitDecay(edc, fs, -5.0, -25.0), fitDecay(edc, fs, -5.0, -35.0))
    }
}

class DecayPass(private val bands: DoubleArray = DECAY_OCTAVES) : AnalysisPass {
    override fun run(ctx: AnalysisContext): List<Finding> {
        if (ctx.impulseResponses.isEmpty()) return emptyList()
        val perBand = LinkedHashMap<Double, Double>()
        for (b in bands) {
            val vals = ctx.impulseResponses.mapNotNull { Decay.bandDecay(it, b).rt60S }
            if (vals.isNotEmpty()) perBand[b] = Signal.median(vals.toDoubleArray())
        }
        ctx.metrics["rt60_s"] = perBand
        val mids = listOf(500.0, 1000.0).mapNotNull { perBand[it] }
        if (mids.isEmpty()) return emptyList()
        val mid = mids.average()
        ctx.metrics["rt60_mid_s"] = mid
        val warn = mid > ctx.settings.rt60WarnS
        val out = mutableListOf(Finding("rt60", "Reverberation", fmt("Sound takes about %.2f s to die away (RT60, mid frequencies).", mid),
            if (warn) Severity.NOTICE else Severity.INFO, value = mid,
            suggestion = if (warn) "Soft furnishings, rugs or panels will make the room less echoey." else null))
        val bass = listOf(63.0, 125.0).mapNotNull { perBand[it] }
        if (bass.isNotEmpty() && bass.max() > 1.5 * mid && bass.max() > 0.4) {
            out += Finding("bass_ringing", "Bass rings on", fmt("Bass notes keep ringing (%.2f s) much longer than mid ", bass.max()) +
                "frequencies. EQ reduces the boom but cannot shorten ringing fully.", Severity.NOTICE, value = bass.max(),
                suggestion = "Bass traps in room corners are the most effective fix for ringing bass.")
        }
        return out
    }
}

/** Upper limit of the modal region = sensible upper limit for room correction. */
class SchroederPass(private val minHz: Double = 150.0, private val maxHz: Double = 400.0) : AnalysisPass {
    override fun run(ctx: AnalysisContext): List<Finding> {
        val rt = ctx.metrics["rt60_mid_s"] as Double?
        val room = ctx.room
        if (room == null || rt == null) {
            ctx.metrics["correction_upper_hz"] = ctx.settings.defaultUpperHz
            return emptyList()
        }
        val fs = 2000.0 * sqrt(rt / room.volumeM3)
        val upper = fs.coerceIn(minHz, maxHz)
        ctx.metrics["schroeder_hz"] = fs
        ctx.metrics["correction_upper_hz"] = upper
        return listOf(Finding("schroeder", "Room-mode region", fmt("Below about %.0f Hz this room's sound is dominated by ", fs) +
            fmt("individual resonances. Correction is applied up to %.0f Hz.", upper), Severity.INFO, fs, fs))
    }
}
