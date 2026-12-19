package dev.ambience.acoustics.analysis

import dev.ambience.acoustics.math.Signal
import dev.ambience.acoustics.response.FractionalOctave
import dev.ambience.acoustics.response.Mean
import dev.ambience.acoustics.response.spreadDb

/** Surfaces per-recording quality issues and the measured output delay. */
object QualityPass : AnalysisPass {
    override fun run(ctx: AnalysisContext): List<Finding> {
        val out = mutableListOf<Finding>()
        val seen = mutableSetOf<String>()
        ctx.qualities.forEachIndexed { i, q ->
            q.issues.filter { seen.add(it) }.forEach {
                out += Finding("measurement_quality", "Measurement quality", it, Severity.WARNING, data = mapOf("position" to i))
            }
        }
        val delays = ctx.qualities.mapNotNull { it.delayS }
        if (delays.isNotEmpty()) {
            val d = Signal.median(delays.toDoubleArray())
            ctx.metrics["output_delay_ms"] = d * 1000
            if (d > 0.05) {
                out += Finding("output_delay", "Output delay", fmt("Sound reaches the microphone about %.0f ms after playback ", d * 1000) +
                    "starts (typical for Bluetooth). This does not affect the measurement.", Severity.INFO, value = d * 1000)
            }
        }
        return out
    }
}

/** The speaker's low-frequency limit (−N dB relative to the reference band). */
object BandwidthPass : AnalysisPass {
    override fun run(ctx: AnalysisContext): List<Finding> {
        val s = ctx.settings
        val sm = FractionalOctave(3.0, Mean.POWER).apply(ctx.average)
        val ref = sm.bandLevel(s.referenceBand.first, s.referenceBand.second)
        val f = sm.freqs; val m = sm.db
        var last = -1
        for (i in f.indices) { if (m[i] < ref - s.lowCutoffDropDb && f[i] <= 200) last = i else break }
        val cutoff = if (last >= 0) f[last + 1] else f[0]
        ctx.metrics["low_cutoff_hz"] = cutoff
        ctx.metrics["reference_level_db"] = ref
        val text = if (cutoff <= f[0] * 1.01) fmt("Bass extends below %.0f Hz.", f[0]) else
            fmt("Bass extends down to about %.0f Hz (-%s dB). ", cutoff, fmtG(s.lowCutoffDropDb)) +
                "Correction will not boost below this, to protect the speaker."
        return listOf(Finding("low_cutoff", "Speaker bass extension", text, Severity.INFO, cutoff, cutoff))
    }
}

/** How much the bass changes between measured positions. */
object SpreadPass : AnalysisPass {
    override fun run(ctx: AnalysisContext): List<Finding> {
        if (ctx.positions.size < 2) return emptyList()
        val sp = spreadDb(ctx.positions.map { FractionalOctave(6.0, Mean.POWER).apply(it) })
        val lo = maxOf(ctx.lowCutoffHz, 20.0); val hi = ctx.modalUpperHz
        val sel = sp.db.filterIndexed { i, _ -> sp.freqs[i] >= lo && sp.freqs[i] <= hi }
        val mean = if (sel.isNotEmpty()) sel.average() else 0.0
        ctx.metrics["bass_position_spread_db"] = mean
        ctx.metrics["position_spread"] = sp
        if (mean < ctx.settings.spreadWarnDb) {
            return listOf(Finding("position_spread", "Consistent bass", fmt("Bass varies by about +/-%.1f dB between ", mean) +
                "positions, so one correction suits the whole area.", Severity.INFO, value = mean))
        }
        return listOf(Finding("position_spread", "Bass changes a lot between positions",
            fmt("Bass varies by about +/-%.1f dB between measured positions. The correction is a compromise ", mean) +
                "for the whole area.", Severity.NOTICE, value = mean,
            suggestion = "Measure closer to where you usually sit or play, or reduce the measured area."))
    }
}

internal fun fmtG(v: Double) = if (v == Math.floor(v)) v.toLong().toString() else v.toString()
