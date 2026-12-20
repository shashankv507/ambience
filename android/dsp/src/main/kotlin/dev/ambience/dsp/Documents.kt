package dev.ambience.dsp

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Versioned envelope shared with Python (`ambience_dsp.core.serialization`):
 * `{"format": "ambience", "schema_version": 1, "kind": ..., "data": {...}}`.
 */
object Documents {
    const val FORMAT = "ambience"
    const val SCHEMA_VERSION = 1

    val json = Json {
        ignoreUnknownKeys = true
        classDiscriminator = "type"
        encodeDefaults = true
        explicitNulls = false
    }

    fun <T> encode(kind: String, serializer: KSerializer<T>, value: T): String = json.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            put("format", FORMAT)
            put("schema_version", SCHEMA_VERSION)
            put("kind", kind)
            put("data", json.encodeToJsonElement(serializer, value))
        },
    )

    /** Returns (kind, data) after validating the envelope. */
    fun open(text: String): Pair<String, JsonElement> {
        val obj = json.parseToJsonElement(text).jsonObject
        require(obj["format"]?.jsonPrimitive?.content == FORMAT) { "not an Ambience document" }
        val version = obj["schema_version"]?.jsonPrimitive?.int ?: error("missing schema_version")
        require(version <= SCHEMA_VERSION) { "unsupported schema_version $version (max $SCHEMA_VERSION)" }
        return obj.getValue("kind").jsonPrimitive.content to obj.getValue("data")
    }

    fun <T> decode(text: String, kind: String, serializer: KSerializer<T>): T {
        val (k, data) = open(text)
        require(k == kind) { "expected '$kind' document, got '$k'" }
        return json.decodeFromJsonElement(serializer, data)
    }

    fun filterSet(text: String) = decode(text, "filter_set", FilterSet.serializer())
    fun chainConfig(text: String) = decode(text, "chain_config", ChainConfig.serializer())
    fun bandEqConfig(text: String) = decode(text, "band_eq_config", BandEqConfig.serializer())
    fun roomProfile(text: String) = decode(text, "room_profile", RoomProfileDoc.serializer())
}

@Serializable
data class ResponseDoc(
    val freqs: List<Double>,
    @SerialName("magnitude_db") val magnitudeDb: List<Double>,
)

@Serializable
data class FindingDoc(
    val kind: String,
    val title: String,
    val detail: String,
    val severity: String = "info",
    @SerialName("frequency_hz") val frequencyHz: Double? = null,
    val value: Double? = null,
    val suggestion: String? = null,
)

@Serializable
data class ReportDoc(val findings: List<FindingDoc> = emptyList(), val metrics: JsonObject = JsonObject(emptyMap()))

/** The parts of a Python `RoomProfile` the app uses (unknown fields are ignored). */
@Serializable
data class RoomProfileDoc(
    val name: String,
    @SerialName("created_utc") val createdUtc: String,
    val correction: FilterSet,
    val measured: ResponseDoc,
    @SerialName("target_db") val targetDb: List<Double>,
    val predicted: ResponseDoc,
    val report: ReportDoc = ReportDoc(),
    @SerialName("fit_metrics") val fitMetrics: Map<String, Double> = emptyMap(),
    val positions: Int = 0,
    /** Broad tone correction above the room-mode region (ADR_006); absent in older profiles. */
    val tone: ToneDoc? = null,
)

@Serializable
data class ToneDoc(
    val filters: FilterSet,
    val measured: ResponseDoc,
    @SerialName("target_db") val targetDb: List<Double>,
    val predicted: ResponseDoc,
    val metrics: Map<String, Double> = emptyMap(),
)
