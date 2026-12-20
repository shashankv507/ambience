package dev.ambience.app.measure

import dev.ambience.acoustics.measure.LogSweep
import dev.ambience.acoustics.measure.Quality
import dev.ambience.acoustics.measure.QualityReport
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Judges the playback level against the bands the speaker actually reproduces.
 *
 * A fixed bass requirement (63/125 Hz) can never be met by a small speaker: those bands
 * stay at the noise floor at any volume while the midrange climbs into clipping. So the
 * speaker's range is read from the sweep first. Band SNR differences within one recording
 * barely change with volume, so "within [RANGE_DB] of the best band" is a stable test.
 *
 * "Too loud" and "too quiet" must never be adjacent: a speaker whose loudest resonance is far
 * above its lowest band, in a noisy room, can need more bass SNR than the mic's range allows.
 * Once the peak is within [LIMITED_PEAK_DBFS] of full scale, more volume can't help, so the
 * verdict is [LevelVerdict.LIMITED] (continue, bass less precise), leaving a 9 dB window
 * before [LevelVerdict.TOO_LOUD].
 */
object LevelCheck {
    const val RANGE_DB = 20.0
    const val MIN_LOW_SNR_DB = 25.0
    const val MIN_IR_SNR_DB = 15.0
    const val MAX_PEAK_DBFS = -1.0
    const val MIN_PEAK_DBFS = -40.0
    const val MAX_CLIP_FRACTION = 1e-4
    const val LIMITED_PEAK_DBFS = -10.0
    /** Room decay kept after the sweep when judging playback level. */
    private const val TAIL_S = 0.5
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

    /** Level of the sweep itself: startup transients and handling noise before it arrives don't count. */
    data class Playback(val peakDbfs: Double, val clipFraction: Double)

    fun playback(recording: DoubleArray, fs: Int, sweep: LogSweep, delayS: Double?): Playback {
        val start = ((sweep.preSilenceS + (delayS ?: 0.0)) * fs).toInt().coerceIn(0, recording.size)
        val end = min(recording.size, start + ((sweep.durationS + TAIL_S) * fs).toInt())
        if (end - start < fs / 10) return Playback(Quality.peakDbfs(recording), Quality.clipFraction(recording))
        val seg = recording.copyOfRange(start, end)
        return Playback(Quality.peakDbfs(seg), Quality.clipFraction(seg))
    }

    fun judge(q: QualityReport, phoneSpeaker: Boolean = false, playback: Playback = Playback(q.peakDbfs, q.clipFraction)): LevelResult {
        val range = speakerRange(q.bandSnrDb)
        val lowest = range?.first
        val low = range?.second
        val peak = playback.peakDbfs
        fun result(v: LevelVerdict, detail: String) =
            LevelResult(v, peak, lowest, low, detail, rangeNote(lowest, phoneSpeaker, v))
        val bassShort = low != null && low < MIN_LOW_SNR_DB
        return when {
            q.irSnrDb < MIN_IR_SNR_DB -> result(LevelVerdict.NO_SIGNAL,
                "The microphone didn't pick up the test sound. Check the phone is connected to the speaker and the volume is up.")
            playback.clipFraction > MAX_CLIP_FRACTION || peak > MAX_PEAK_DBFS -> result(LevelVerdict.TOO_LOUD,
                "Too loud for the microphone. Lower the phone or speaker volume a step and test again.")
            peak < MIN_PEAK_DBFS -> result(LevelVerdict.TOO_QUIET,
                "Too quiet. Raise the volume (about normal listening level) and test again.")
            bassShort && peak >= LIMITED_PEAK_DBFS -> result(LevelVerdict.LIMITED, String.format(Locale.US,
                "This is the best level for this room: the microphone is near its maximum, but background noise still " +
                    "covers the speaker's lowest notes (%.0f dB clear of it from %.0f Hz; 25 is ideal). Louder won't help. " +
                    "You can continue; the lowest notes will be a little less precise. Turning off fans or AC helps.", low, lowest))
            bassShort -> result(LevelVerdict.TOO_QUIET,
                "Too quiet compared to the room's background noise. Raise the volume a step or two and test again.")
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
