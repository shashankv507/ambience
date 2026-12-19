package dev.ambience.acoustics.analysis

import dev.ambience.acoustics.math.Peaks
import dev.ambience.acoustics.math.Signal
import dev.ambience.acoustics.response.FractionalOctave
import dev.ambience.acoustics.response.Mean
import dev.ambience.acoustics.response.spreadDb
import dev.ambience.dsp.Biquad
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

data class ModeInfo(val freq: Double, val heightDb: Double, val q: Double)

/** Indices of [f] inside [lo, hi]; detection runs on this slice so prominences stay local. */
private fun bandRange(f: DoubleArray, lo: Double, hi: Double): IntRange? {
    val first = f.indexOfFirst { it >= lo && it <= hi }
    val last = f.indexOfLast { it >= lo && it <= hi }
    return if (first < 0 || last - first + 1 < 3) null else first..last
}

/** Room modes: peaks standing out from the local trend. */
class ModesPass(private val maxReported: Int = 8) : AnalysisPass {
    override fun run(ctx: AnalysisContext): List<Finding> {
        val s = ctx.settings
        val f = ctx.average.freqs
        val (_, dev) = localDeviation(ctx.average)
        val range = bandRange(f, max(20.0, ctx.lowCutoffHz * 0.9), ctx.modalUpperHz) ?: return emptyList()
        val off = range.first
        val peaks = Peaks.find(dev.copyOfRange(range.first, range.last + 1), s.modeProminenceDb)
        if (peaks.isEmpty()) return emptyList()
        val modes = mutableListOf<ModeInfo>()
        val out = peaks.sortedByDescending { it.prominence }.take(maxReported).map { p ->
            val freq = f[p.index + off]
            val height = p.prominence
            val q = Biquad.octaveBandwidthToQ(max(widthOctaves(f, p.leftIp + off, p.rightIp + off), 1e-3))
            val match = ctx.room?.match(freq, c = s.speedOfSound)
            val cause = match?.let { fmt(" It matches the room's %s (%.0f Hz).", it.description, it.freq) } ?: ""
            modes += ModeInfo(freq, height, q)
            Finding("room_mode", fmt("Boom at %.0f Hz", freq), fmt("The room exaggerates %.0f Hz by about %.1f dB.", freq, height) + cause,
                if (height >= 6) Severity.WARNING else Severity.NOTICE, freq, height, "Room correction can reduce this.",
                mapOf("q" to q, "predicted" to match?.freq))
        }
        ctx.metrics["modes"] = modes.sortedBy { it.freq }
        return out
    }
}

/** Cancellation nulls: narrow dips EQ must not try to fill; they become protected bands. */
class NullsPass(private val padOct: Double = 1.0 / 12) : AnalysisPass {
    override fun run(ctx: AnalysisContext): List<Finding> {
        val s = ctx.settings
        val f = ctx.average.freqs
        val (_, dev) = localDeviation(ctx.average)
        ctx.metrics["protected_bands"] = emptyList<Pair<Double, Double>>()
        val range = bandRange(f, max(20.0, ctx.lowCutoffHz), ctx.modalUpperHz) ?: return emptyList()
        val off = range.first
        val neg = DoubleArray(range.last - range.first + 1) { -dev[range.first + it] }
        val dips = Peaks.find(neg, s.nullDepthDb)
        if (dips.isEmpty()) return emptyList()
        @Suppress("UNCHECKED_CAST")
        val modeFreqs = (ctx.metrics["modes"] as List<ModeInfo>?)?.map { it.freq } ?: emptyList()
        val spread = if (ctx.positions.size >= 2) spreadDb(ctx.positions.map { FractionalOctave(12.0, Mean.POWER).apply(it) }) else null
        val bands = mutableListOf<Pair<Double, Double>>()
        val out = mutableListOf<Finding>()
        for (d in dips) {
            val bw = widthOctaves(f, d.leftIp + off, d.rightIp + off)
            if (bw > s.nullMaxWidthOct) continue
            val freq = f[d.index + off]; val depth = d.prominence
            val band = excludeModes(freq * 2.0.pow(-bw / 2 - padOct) to freq * 2.0.pow(bw / 2 + padOct), freq, modeFreqs)
            bands += band
            val localSpread = spread?.let { Signal.interp(freq, it.freqs, it.db) }
            val (why, tip) = if (localSpread != null && localSpread > s.spreadWarnDb) {
                "It changes between positions, so it comes from where you are standing in the room's pattern." to
                    "Moving your listening or playing position slightly will change it."
            } else {
                val dist = s.speedOfSound / (4 * freq)
                fmt("It is similar at every position, which suggests either a reflection from a wall about %.2f m ", dist) +
                    "from the speaker cancelling the direct sound, or two neighbouring room resonances cancelling." to
                    fmt("Moving the speaker closer to or further from that wall (not about %.2f m away) can fix it.", dist)
            }
            out += Finding("null", fmt("Dip at %.0f Hz", freq), fmt("There is a %.0f dB dip at %.0f Hz. ", depth, freq) + why +
                " EQ cannot fill dips like this, so correction leaves it alone.", Severity.NOTICE, freq, -depth, tip,
                mapOf("band" to listOf(band.first, band.second), "position_spread_db" to localSpread))
        }
        ctx.metrics["protected_bands"] = bands
        return out
    }

    companion object {
        /** Shrink a protected band so it never covers a detected mode (modes must stay correctable). */
        fun excludeModes(band: Pair<Double, Double>, nullHz: Double, modeFreqs: List<Double>): Pair<Double, Double> {
            var (lo, hi) = band
            for (m in modeFreqs) {
                if (nullHz < m && m < hi) hi = minOf(hi, sqrt(nullHz * m))
                else if (lo < m && m < nullHz) lo = maxOf(lo, sqrt(nullHz * m))
            }
            return lo to hi
        }
    }
}
