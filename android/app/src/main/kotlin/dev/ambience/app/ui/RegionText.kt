package dev.ambience.app.ui

import dev.ambience.acoustics.measure.QualityReport
import dev.ambience.acoustics.measure.RegionQuality
import dev.ambience.app.measure.NoiseSummary
import dev.ambience.app.measure.RegionCheck
import dev.ambience.app.measure.TopUpOffer
import dev.ambience.acoustics.session.SweepPlan
import dev.ambience.acoustics.measure.Quality

/** Plain names for the measurement regions (PLAN_002). */
internal fun regionLabel(name: String) = when (name) {
    "bass" -> "Bass"; "low_mid" -> "Low mids"; "mid" -> "Mids"; "treble" -> "Treble"; else -> name
}

/** "± Bass 0.2 · Low mids 0.1 · Mids 0.3 · Treble 0.5 dB": how far each region's curve can be trusted. */
internal fun uncertaintyLine(regions: List<RegionQuality>): String? = regions.takeIf { it.isNotEmpty() }?.joinToString(
    " · ", prefix = "Accuracy ± ", postfix = " dB") { "${regionLabel(it.name)} ${fmtSmall(it.uncertaintyDb)}" }

/** "Distortion ≤ Bass 2 % · Mids 0.6 %": harmonic distortion during the sweep; "≤" where it is at the noise floor (P5). */
internal fun distortionLine(regions: List<RegionQuality>): String? {
    val known = regions.filter { it.distortionPct != null }
    if (known.isEmpty()) return null
    return "Speaker distortion: " + known.joinToString(" · ") {
        "${regionLabel(it.name)} ${if (it.distortionLimited) "≤" else ""}${pct(it.distortionPct!!)}"
    }
}

internal fun pct(v: Double) = if (v < 1) "${"%.1f".format(v)} %" else "${"%.0f".format(v)} %"

internal fun noiseLines(n: NoiseSummary): List<String> = buildList {
    add("Room noise: " + n.regionLevelDbfs.joinToString(" · ") { (r, v) -> "${regionLabel(r)} ${"%.0f".format(v)} dBFS" })
    if (n.burstyBandsHz.isNotEmpty()) add(
        "Noise came and went around " + n.burstyBandsHz.joinToString { if (it >= 1000) "${"%.1f".format(it / 1000)} kHz" else "${it.toInt()} Hz" } +
            ". Something in the room is making sound on and off; measure when it stops.")
}

/** "Bass: peaks 2.1 → 0.4 dB (±0.2), improved" — one line per corrected region. */
internal fun regionCheckLine(r: RegionCheck): String {
    val what = if (r.peaksOnly) "peaks above target" else "distance from target"
    val verdict = when (r.verdict) {
        "improved" -> "better"
        "worse" -> "worse"
        else -> "no reliable change"
    }
    return "${regionLabel(r.name)}: $what ${"%.1f".format(r.beforeDb)} → ${"%.1f".format(r.afterDb)} dB " +
        "(±${fmtSmall(2 * r.uncertaintyDb)}), $verdict"
}

/** "Bluetooth clock drift 0.21 % corrected": the recorder and player clocks differ (ADR_012). */
internal fun driftLine(q: QualityReport): String? {
    val ppm = q.driftPpm ?: return null
    val method = q.driftMethod ?: return null
    val how = if (method == "sequence") "from sweep timing" else "from the sweep's arrival pattern"
    return "Clock drift ${"%.2f".format(ppm / 1e4)} % corrected ($how)"
}

/** "Test sound: sweep up to 7.9 kHz, slower through 63–250 Hz where the room is noisy." (ADR_013) */
internal fun planLine(plan: SweepPlan): String {
    val top = "sweep up to ${"%.1f".format(plan.sweep.fEnd / 1000)} kHz"
    val base = if (!plan.shaped) "Test sound: $top. The room is quiet enough that no band needs extra time."
    else {
        val seg = plan.sweep.segments()
        val slow = seg.rate.indices.filter { seg.rate[it] >= 1.25 * plan.sweep.rate }
        val range = if (slow.isEmpty()) "" else ", slower through ${bandHz(seg.f0[slow.first()])}–${bandHz(seg.f1[slow.last()])} where the room is noisy"
        "Test sound: $top$range."
    }
    val short = plan.regionUDb.filter { (k, v) -> k in Quality.CORRECTED_REGIONS && v > plan.targetDb }.keys
    return if (short.isEmpty()) base else base + " Room noise may still limit " +
        short.joinToString(" and ") { regionLabel(it).lowercase() } + "; a follow-up will be offered if needed."
}

/** Button text for a follow-up playback: "Improve bass (+18 s)". */
internal fun topUpButton(t: TopUpOffer) = "Improve " + t.regions.joinToString(" and ") { regionLabel(it).lowercase() } +
    " (+${"%.0f".format(t.durationS)} s)"

/** Why a follow-up is offered and what it should achieve. */
internal fun topUpLine(t: TopUpOffer): String {
    val what = t.regions.joinToString(" and ") { regionLabel(it) }
    val goal = t.regions.joinToString(" · ") { "${regionLabel(it)} ±${fmtSmall(t.predictedDb[it] ?: 0.0)} dB" }
    return if (t.cause == "noise") "$what limited by room noise: a follow-up playback slower through that range should reach $goal."
    else "$what changed between sweeps: one more playback averages that and should reach $goal."
}

private fun bandHz(f: Double) = if (f >= 1000) "${"%.1f".format(f / 1000)} kHz" else "${"%.0f".format(f)} Hz"

private fun fmtSmall(v: Double) = if (v < 0.05) "<0.1" else "%.1f".format(v)
