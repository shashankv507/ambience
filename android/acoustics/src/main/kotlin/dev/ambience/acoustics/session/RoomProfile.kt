package dev.ambience.acoustics.session

import dev.ambience.acoustics.analysis.AnalysisReport
import dev.ambience.acoustics.analysis.Finding
import dev.ambience.acoustics.analysis.ModeInfo
import dev.ambience.acoustics.analysis.RoomInfo
import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.fit.FitConstraints
import dev.ambience.acoustics.fit.FitMetrics
import dev.ambience.acoustics.fit.ToneCorrection
import dev.ambience.acoustics.measure.LogSweep
import dev.ambience.acoustics.response.FractionalOctave
import dev.ambience.acoustics.response.Mean
import dev.ambience.acoustics.response.RoomEqSmoothing
import dev.ambience.acoustics.target.TargetCurve
import dev.ambience.dsp.Documents
import dev.ambience.dsp.FilterSet
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The result of measuring a speaker in a room; serialises to the Python `RoomProfile` document. */
class RoomProfile(
    val name: String,
    val createdUtc: String,
    val measured: FrequencyResponse,
    val targetDb: DoubleArray,
    val target: TargetCurve,
    val correction: FilterSet,
    val constraints: FitConstraints,
    val report: AnalysisReport,
    val fitMetrics: Map<String, Double>,
    val predicted: FrequencyResponse,
    val positions: Int,
    val excitation: LogSweep,
    val device: Map<String, String>,
    val room: RoomInfo?,
    val calibrationId: String?,
    /** Broad correction above the room-mode region (ADR_006); null when there is no tone band. */
    val tone: ToneCorrection? = null,
    /** 1-σ of the room average at each region's resolution (ADR_011); null without noise models. */
    val measuredUncertaintyDb: DoubleArray? = null,
    /** Its measurement-noise part, for before/after comparisons at the same positions. */
    val measuredNoiseUncertaintyDb: DoubleArray? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        val j = Documents.json
        put("name", name); put("created_utc", createdUtc)
        put("measured", measured.toJson()); put("target_db", toJsonValue(targetDb.toList()))
        put("target", target.toJson())
        put("correction", j.encodeToJsonElement(FilterSet.serializer(), correction))
        put("constraints", j.encodeToJsonElement(FitConstraints.serializer(), constraints))
        put("report", buildJsonObject {
            put("findings", JsonArray(report.findings.map { it.toJson() }))
            put("metrics", JsonObject(report.metrics.mapValues { (_, v) -> toJsonValue(v) }))
        })
        put("fit_metrics", toJsonValue(fitMetrics)); put("predicted", predicted.toJson()); put("positions", positions)
        put("excitation", j.encodeToJsonElement(LogSweep.serializer(), excitation))
        put("device", toJsonValue(device))
        put("room", room?.let { j.encodeToJsonElement(RoomInfo.serializer(), it) } ?: JsonNull)
        put("calibration_id", calibrationId)
        put("tone", tone?.let { t ->
            buildJsonObject {
                put("filters", j.encodeToJsonElement(FilterSet.serializer(), t.filters))
                put("constraints", j.encodeToJsonElement(FitConstraints.serializer(), t.constraints))
                put("measured", t.measured.toJson()); put("target_db", toJsonValue(t.targetDb.toList()))
                put("predicted", t.predicted.toJson()); put("metrics", toJsonValue(t.metrics))
            }
        } ?: JsonNull)
        put("measured_uncertainty_db", measuredUncertaintyDb?.let { toJsonValue(it) } ?: JsonNull)
        put("measured_noise_uncertainty_db", measuredNoiseUncertaintyDb?.let { toJsonValue(it) } ?: JsonNull)
    }

    /** Versioned envelope (`kind = room_profile`), importable by the app and the Python tools. */
    fun toDocument(): String = Documents.encode(KIND, JsonElement.serializer(), toJson())

    companion object { const val KIND = "room_profile" }
}

private fun FrequencyResponse.toJson() = buildJsonObject {
    put("freqs", toJsonValue(freqs.toList())); put("magnitude_db", toJsonValue(db.toList()))
    put("phase_rad", JsonNull); put("meta", toJsonValue(meta))
}

private fun Finding.toJson() = buildJsonObject {
    put("kind", kind); put("title", title); put("detail", detail); put("severity", severity.id)
    put("frequency_hz", frequencyHz); put("value", value); put("suggestion", suggestion)
    put("data", toJsonValue(data))
}

/** Converts analysis metric values (numbers, maps, pairs, modes, curves) to JSON like Python's `jsonable`. */
internal fun toJsonValue(v: Any?): JsonElement = when (v) {
    null -> JsonNull
    is JsonElement -> v
    is Double -> if (v.isFinite()) JsonPrimitive(v) else JsonNull
    is Number -> JsonPrimitive(v)
    is Boolean -> JsonPrimitive(v)
    is String -> JsonPrimitive(v)
    is Pair<*, *> -> JsonArray(listOf(toJsonValue(v.first), toJsonValue(v.second)))
    is ModeInfo -> buildJsonObject { put("freq", v.freq); put("height_db", v.heightDb); put("q", v.q) }
    is FrequencyResponse -> v.toJson()
    is DoubleArray -> JsonArray(v.map { toJsonValue(it) })
    is Map<*, *> -> JsonObject(v.entries.associate { (k, x) -> k.toString() to toJsonValue(x) })
    is Iterable<*> -> JsonArray(v.map { toJsonValue(it) })
    else -> JsonPrimitive(v.toString())
}

/** Comparison of a measurement taken *with* correction against the prediction. */
data class VerificationResult(
    val peakRmsBeforeDb: Double,
    val peakRmsAfterDb: Double,
    val maxPeakAfterDb: Double,
    val predictionErrorRmsDb: Double,
) {
    val improved get() = peakRmsAfterDb < peakRmsBeforeDb
    val matchesPrediction get() = predictionErrorRmsDb <= 2.0
}

/** Broad-balance check of the tone layer (RMS over the tone band, 1/3-octave smoothing). */
data class ToneVerificationResult(val rmsBeforeDb: Double, val rmsAfterDb: Double, val predictionErrorRmsDb: Double) {
    val improved get() = rmsAfterDb < rmsBeforeDb
    val matchesPrediction get() = predictionErrorRmsDb <= 2.0
}

object Verification {
    /**
     * [corrected]: averaged response measured with the correction active. [includeTone]: the tone
     * layer was active too, so it is part of the expected response (it shapes the alignment band).
     */
    fun verify(profile: RoomProfile, corrected: FrequencyResponse, includeTone: Boolean = false): VerificationResult {
        val f = profile.measured.freqs
        val after = RoomEqSmoothing().apply(corrected.interpolate(f))
        val w = FitMetrics.evaluationWeights(f, profile.constraints)
        val toneFilters = profile.tone?.filters?.takeIf { includeTone && it.filters.isNotEmpty() }
        val tone = toneFilters?.responseDb(f, profile.constraints.fs.toDouble()) ?: DoubleArray(f.size)
        // Level may shift with headroom gain: align on the reference band before comparing.
        val diffs = f.indices.filter { f[it] >= 300 && f[it] <= 3000 }.map { after.db[it] - profile.measured.db[it] - tone[it] }.toDoubleArray()
        val offset = dev.ambience.acoustics.math.Signal.median(diffs)
        val errAfter = DoubleArray(f.size) { after.db[it] - offset - profile.targetDb[it] }
        val errBefore = DoubleArray(f.size) { profile.measured.db[it] - profile.targetDb[it] }
        val pred = DoubleArray(f.size) { after.db[it] - offset - profile.predicted.db[it] - tone[it] }
        return VerificationResult(FitMetrics.peakRmsDb(errBefore, w), FitMetrics.peakRmsDb(errAfter, w),
            FitMetrics.maxPeakDb(errAfter, w), FitMetrics.rmsDb(pred, w))
    }

    /** [corrected] was measured with room and tone correction active; level aligned by the tone-band mean. */
    fun verifyTone(tone: ToneCorrection, corrected: FrequencyResponse): ToneVerificationResult? {
        val f = tone.measured.freqs
        val after = FractionalOctave(3.0, Mean.POWER).apply(corrected.interpolate(f)).db
        val w = FitMetrics.evaluationWeights(f, tone.constraints)
        val ws = w.sum()
        if (ws == 0.0) return null
        var acc = 0.0
        for (i in f.indices) acc += w[i] * (after[i] - tone.predicted.db[i])
        val offset = acc / ws
        val before = DoubleArray(f.size) { tone.measured.db[it] - tone.targetDb[it] }
        val afterErr = DoubleArray(f.size) { after[it] - offset - tone.targetDb[it] }
        val pred = DoubleArray(f.size) { after[it] - offset - tone.predicted.db[it] }
        return ToneVerificationResult(FitMetrics.rmsDb(before, w), FitMetrics.rmsDb(afterErr, w), FitMetrics.rmsDb(pred, w))
    }
}
