package dev.ambience.app.ui

import dev.ambience.acoustics.measure.QualityReport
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

/** "Bluetooth clock drift 0.21 % corrected": the recorder and player clocks differ (ADR_012). */
internal fun driftLine(q: QualityReport): String? {
    val ppm = q.driftPpm ?: return null
    val method = q.driftMethod ?: return null
    val how = if (method == "sequence") "from sweep timing" else "from the sweep's arrival pattern"
    return "Clock drift ${"%.2f".format(ppm / 1e4)} % corrected ($how)"
}

private fun fmtSmall(v: Double) = if (v < 0.05) "<0.1" else "%.1f".format(v)
