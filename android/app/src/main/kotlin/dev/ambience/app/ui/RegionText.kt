package dev.ambience.app.ui

import dev.ambience.acoustics.measure.RegionQuality
import dev.ambience.app.measure.NoiseSummary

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

private fun fmtSmall(v: Double) = if (v < 0.05) "<0.1" else "%.1f".format(v)
