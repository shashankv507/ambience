package dev.ambience.app.measure

import dev.ambience.acoustics.measure.QualityReport
import java.util.Locale

/**
 * Judges the playback level against the bands the speaker actually reproduces.
 *
 * A fixed bass requirement (63/125 Hz) can never be met by a small speaker: those bands
 * stay at the noise floor at any volume while the midrange climbs into clipping. So the
 * speaker's range is read from the sweep first. Band SNR differences within one recording
 * barely change with volume, so "within [RANGE_DB] of the best band" is a stable test.
 */
object LevelCheck {
    const val RANGE_DB = 20.0
    const val MIN_LOW_SNR_DB = 25.0
    const val MIN_IR_SNR_DB = 15.0
    const val MAX_PEAK_DBFS = -1.0
    const val MIN_PEAK_DBFS = -40.0
    const val MAX_CLIP_FRACTION = 1e-4
    /** Bands to judge: 31.5 Hz is mostly noise on phone mics, 16 kHz is unreliable. */
    private const val LOWEST_JUDGED_HZ = 63.0
    private const val HIGHEST_JUDGED_HZ = 8000.0
    /** Above this the room's booming region is out of the speaker's reach. */
    private const val FULL_RANGE_HZ = 125.0

    /** Lowest band within [RANGE_DB] of the strongest one, with the SNR of it and the band above. */
    fun speakerRange(bandSnrDb: Map<String, Double>): Pair<Double, Double>? {
        val bands = bandSnrDb.mapNotNull { (k, v) -> k.toDoubleOrNull()?.let { it to v } }
            .filter { it.first in LOWEST_JUDGED_HZ..HIGHEST_JUDGED_HZ }
            .sortedBy { it.first }
        val best = bands.maxOfOrNull { it.second } ?: return null
        val playable = bands.filter { it.second >= best - RANGE_DB }
        val lowest = playable.first()
        return lowest.first to playable.take(2).minOf { it.second }
    }

    fun judge(q: QualityReport, phoneSpeaker: Boolean = false): LevelResult {
        val range = speakerRange(q.bandSnrDb)
        val lowest = range?.first
        val low = range?.second
        fun result(v: LevelVerdict, detail: String) =
            LevelResult(v, q.peakDbfs, lowest, low, detail, rangeNote(lowest, phoneSpeaker, v))
        return when {
            q.irSnrDb < MIN_IR_SNR_DB -> result(LevelVerdict.NO_SIGNAL,
                "The microphone didn't pick up the test sound. Check the phone is connected to the speaker and the volume is up.")
            q.clipFraction > MAX_CLIP_FRACTION || q.peakDbfs > MAX_PEAK_DBFS -> result(LevelVerdict.TOO_LOUD,
                "Too loud for the microphone. Lower the phone or speaker volume a little and test again.")
            (low != null && low < MIN_LOW_SNR_DB) || q.peakDbfs < MIN_PEAK_DBFS -> result(LevelVerdict.TOO_QUIET,
                "Too quiet compared to the room's background noise. Raise the volume (about normal listening level) and test again.")
            else -> result(LevelVerdict.GOOD, "Level is good. Keep the volume where it is for every position.")
        }
    }

    private fun rangeNote(lowest: Double?, phoneSpeaker: Boolean, v: LevelVerdict): String? {
        if (v == LevelVerdict.NO_SIGNAL) return null
        val parts = mutableListOf<String>()
        if (lowest != null && lowest > FULL_RANGE_HZ) parts += String.format(Locale.US,
            "This speaker produces little sound below about %.0f Hz, so that range can't be measured or corrected.", lowest)
        if (phoneSpeaker) parts += "The microphone is right next to the phone's speaker, so this mostly measures the phone " +
            "itself rather than the room. That is still useful for evening out the speaker's tone."
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }
}
