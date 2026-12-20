package dev.ambience.acoustics.session

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.core.Region
import dev.ambience.acoustics.core.Regions
import dev.ambience.acoustics.fit.PeqFitter
import dev.ambience.acoustics.math.Signal
import dev.ambience.acoustics.response.FractionalOctave
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Before/after deviation from target in one region, with the uncertainty of the change (ADR_011;
 * Python `RegionVerification`). [peaksOnly]: modal regions are judged on peaks above target, since dips
 * are left alone by design.
 */
data class RegionVerification(
    val name: String,
    val fLo: Double,
    val fHi: Double,
    val rmsBeforeDb: Double,
    val rmsAfterDb: Double,
    val uncertaintyDb: Double,
    val peaksOnly: Boolean = false,
) {
    val improvementDb get() = rmsBeforeDb - rmsAfterDb

    /** improved / worse beyond 2σ of the change; otherwise no reliable change. */
    val verdict get() = when {
        improvementDb > 2 * uncertaintyDb -> "improved"
        improvementDb < -2 * uncertaintyDb -> "worse"
        else -> "unchanged"
    }
}

object RegionVerifier {
    /**
     * Deviation from target before (profile) and after ([corrected]), each smoothed at the region's
     * resolution and level-aligned as in [Verification.verify]. Only regions the correction covers.
     * [before]: the uncorrected response at the same position as [corrected]; without it the profile's
     * room average is the reference (right only when [corrected] is a room average too).
     */
    fun verify(profile: RoomProfile, corrected: FrequencyResponse, correctedUncertaintyDb: DoubleArray? = null,
               includeTone: Boolean = false, regions: List<Region> = Regions.DEFAULT,
               before: FrequencyResponse? = null, beforeUncertaintyDb: DoubleArray? = null): List<RegionVerification> {
        val f = profile.measured.freqs
        val after = corrected.interpolate(f)
        val ref = before?.interpolate(f)?.db ?: profile.measured.db
        val toneFilters = profile.tone?.filters?.takeIf { includeTone && it.filters.isNotEmpty() }
        val tone = toneFilters?.responseDb(f, profile.constraints.fs.toDouble()) ?: DoubleArray(f.size)
        val diffs = f.indices.filter { f[it] >= 300 && f[it] <= 3000 }.map { after.db[it] - ref[it] - tone[it] }
        val offset = Signal.median(diffs.toDoubleArray())
        val tc = profile.tone?.constraints
        val fHi = max(profile.constraints.fMax, if (includeTone && tc != null) tc.fMax else 0.0)
        val fLo = max(profile.constraints.fMin, profile.constraints.lowLimitHz ?: 0.0)
        // Same positions before and after: spatial sampling cancels, only measurement noise counts.
        val ub = when {
            before != null -> beforeUncertaintyDb?.let { u -> DoubleArray(f.size) { PeqFitter.interp(f[it], before.freqs, u) } } ?: DoubleArray(f.size)
            else -> profile.measuredNoiseUncertaintyDb ?: DoubleArray(f.size)
        }
        val ua = correctedUncertaintyDb?.let { u -> DoubleArray(f.size) { PeqFitter.interp(f[it], corrected.freqs, u) } } ?: DoubleArray(f.size)
        return regions.mapNotNull { r ->
            val sel = f.indices.filter { f[it] >= max(r.fLo, fLo) && f[it] < min(r.fHi, fHi) }
            if (sel.size < 3) return@mapNotNull null
            val sm = { db: DoubleArray -> FractionalOctave(r.fraction).apply(FrequencyResponse(f, db)).db }
            val beforeSm = sm(ref)
            val afterSm = sm(DoubleArray(f.size) { after.db[it] - offset })
            val peaks = sqrt(r.fLo * r.fHi) <= profile.constraints.fMax
            val rms = { e: (Int) -> Double -> sqrt(sel.sumOf { val v = e(it); val x = if (peaks) max(v, 0.0) else v; x * x } / sel.size) }
            val medSq = { u: DoubleArray -> Signal.median(DoubleArray(sel.size) { u[sel[it]] * u[sel[it]] }) }
            RegionVerification(r.name, r.fLo, r.fHi, rms { beforeSm[it] - profile.targetDb[it] }, rms { afterSm[it] - profile.targetDb[it] },
                sqrt(medSq(ub) + medSq(ua)), peaks)
        }
    }
}
