package dev.ambience.app.ui

import dev.ambience.acoustics.measure.RegionQuality
import dev.ambience.app.measure.NoiseSummary
import dev.ambience.app.measure.RegionCheck

/** Plain names for the measurement regions (PLAN_002). */
internal fun regionLabel(name: String) = when (name) {
    "bass" -> "Bass"; "low_mid" -> "Low mids"; "mid" -> "Mids"; "treble" -> "Treble"; else -> name
}

/** "± Bass 0.2 · Low mids 0.1 · Mids 0.3 · Treble 0.5 dB": how far each region's curve can be trusted. */
internal fun uncertaintyLine(regions: List<RegionQuality>): String? = regions.takeIf { it.isNotEmpty() }?.joinToString(
    " · ", prefix = "Accuracy ± ", postfix = " dB") { "${regionLabel(it.name)} ${fmtSmall(it.uncertaintyDb)}" }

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

private fun fmtSmall(v: Double) = if (v < 0.05) "<0.1" else "%.1f".format(v)
