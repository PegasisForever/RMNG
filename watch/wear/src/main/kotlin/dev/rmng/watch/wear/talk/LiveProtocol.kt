package dev.rmng.watch.wear.talk

import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The Gemini Live API's WebSocket messages, as `aistudio.google.com/api-reference/live`
 * names them (read 2026-12-03). Pure Kotlin: builds the client's JSON and parses the server's.
 *
 * The token the server mints locks the model, the generation config, the system instruction
 * and the tools. The watch's own setup message carries the rest: session resumption, context
 * window compression, transcription and voice activity detection.
 */
object LiveProtocol {
    /** Input audio: 16-bit little-endian PCM at 16 kHz, mono, the rate Gemini takes natively. */
    const val INPUT_RATE = 16_000
    /** Output audio is always 24 kHz. */
    const val OUTPUT_RATE = 24_000
    const val INPUT_MIME = "audio/pcm;rate=16000"
    /** Bytes of input audio per millisecond. */
    const val INPUT_BYTES_PER_MS = INPUT_RATE * 2 / 1000

    private val json = Json { ignoreUnknownKeys = true }

    /** Voice activity detection settings. Both are tuning values for the device pass. */
    data class Vad(val silenceDurationMs: Int = 700, val prefixPaddingMs: Int = 300)

    /**
     * The first message on a connection. [handle] resumes a session, null starts one.
     * [vocabulary] biases input transcription, from the server.
     */
    fun setup(model: String, handle: String?, vocabulary: List<String>, vad: Vad = Vad()): String =
        buildJsonObject {
            putJsonObject("setup") {
                put("model", model)
                putJsonObject("sessionResumption") { if (handle != null) put("handle", handle) }
                // Lifts the 15-minute limit on audio sessions.
                putJsonObject("contextWindowCompression") { putJsonObject("slidingWindow") {} }
                putJsonObject("inputAudioTranscription") {
                    if (vocabulary.isNotEmpty()) putJsonArray("customVocabulary") { vocabulary.forEach { add(JsonPrimitive(it)) } }
                }
                putJsonObject("outputAudioTranscription") {}
                putJsonObject("realtimeInputConfig") {
                    putJsonObject("automaticActivityDetection") {
                        put("silenceDurationMs", vad.silenceDurationMs)
                        put("prefixPaddingMs", vad.prefixPaddingMs)
                    }
                }
            }
        }.toString()

    /** Marks a pause in the audio stream of more than a second, which flushes cached audio. */
    fun audioStreamEnd(): String = """{"realtimeInput":{"audioStreamEnd":true}}"""

    /**
     * A user turn of text. With [turnComplete] false the model reads it as context and does
     * not answer (session-management, "append background context").
     */
    fun clientContent(text: String, turnComplete: Boolean): String = buildJsonObject {
        putJsonObject("clientContent") {
            putJsonArray("turns") {
                add(buildJsonObject {
                    put("role", "user")
                    putJsonArray("parts") { add(buildJsonObject { put("text", text) }) }
                })
            }
            put("turnComplete", turnComplete)
        }
    }.toString()

    /** Answers to tool calls, matched by id. */
    fun toolResponse(responses: List<FunctionResponse>): String = buildJsonObject {
        putJsonObject("toolResponse") {
            put("functionResponses", buildJsonArray {
                responses.forEach { r ->
                    add(buildJsonObject {
                        put("id", r.id)
                        put("name", r.name)
                        put("response", r.response)
                    })
                }
            })
        }
    }.toString()

    /** Every event in one server message. One message can carry several. Throws on bad JSON. */
    fun parse(text: String): List<LiveEvent> {
        val root = json.parseToJsonElement(text).jsonObject
        val out = ArrayList<LiveEvent>(4)
        if (root.containsKey("setupComplete")) out += LiveEvent.SetupComplete
        root.obj("serverContent")?.let { sc ->
            sc.obj("inputTranscription")?.str("text")?.takeIf { it.isNotEmpty() }?.let { out += LiveEvent.InputTranscript(it, interim = false) }
            sc.obj("interimInputTranscription")?.str("text")?.takeIf { it.isNotEmpty() }?.let { out += LiveEvent.InputTranscript(it, interim = true) }
            sc.obj("modelTurn")?.arr("parts")?.forEach { part ->
                val p = part as? JsonObject ?: return@forEach
                p.obj("inlineData")?.let { d ->
                    val data = d.str("data")
                    if (data != null && d.str("mimeType")?.startsWith("audio/") != false) out += LiveEvent.Audio(Base64.getDecoder().decode(data))
                }
                p.str("text")?.takeIf { it.isNotEmpty() && p["thought"]?.bool() != true }?.let { out += LiveEvent.ModelText(it) }
            }
            sc.obj("outputTranscription")?.str("text")?.takeIf { it.isNotEmpty() }?.let { out += LiveEvent.OutputTranscript(it) }
            if (sc["interrupted"]?.bool() == true) out += LiveEvent.Interrupted
            if (sc["generationComplete"]?.bool() == true) out += LiveEvent.GenerationComplete
            if (sc["turnComplete"]?.bool() == true) out += LiveEvent.TurnComplete
            if (sc["waitingForInput"]?.bool() == true) out += LiveEvent.WaitingForInput
        }
        root.obj("toolCall")?.arr("functionCalls")?.let { calls ->
            out += LiveEvent.ToolCall(calls.mapNotNull { c ->
                val o = c as? JsonObject ?: return@mapNotNull null
                FunctionCall(o.str("id") ?: "", o.str("name") ?: return@mapNotNull null, o.obj("args") ?: JsonObject(emptyMap()))
            })
        }
        root.obj("toolCallCancellation")?.arr("ids")?.let { ids ->
            out += LiveEvent.ToolCallCancellation(ids.mapNotNull { (it as? JsonPrimitive)?.contentOrNull })
        }
        root.obj("goAway")?.let { out += LiveEvent.GoAway(durationMs(it["timeLeft"])) }
        root.obj("sessionResumptionUpdate")?.let { u ->
            out += LiveEvent.ResumptionUpdate(u.str("newHandle")?.takeIf { it.isNotEmpty() }, u["resumable"]?.bool() == true)
        }
        root.obj("usageMetadata")?.let { u -> out += LiveEvent.Usage((u["totalTokenCount"] as? JsonPrimitive)?.intOrNull ?: 0) }
        return out
    }

    /**
     * A protobuf Duration as its JSON form, a decimal count of seconds ending in "s" such as
     * "12.5s". Null when absent or unreadable.
     */
    internal fun durationMs(e: JsonElement?): Long? {
        val s = (e as? JsonPrimitive)?.contentOrNull?.trim() ?: return null
        val seconds = s.removeSuffix("s").toDoubleOrNull() ?: return null
        return (seconds * 1000).toLong()
    }

    private fun JsonObject.obj(k: String) = this[k] as? JsonObject
    private fun JsonObject.arr(k: String) = this[k] as? JsonArray
    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
    private fun JsonElement.bool() = (this as? JsonPrimitive)?.booleanOrNull
}

/** One tool call from the model. */
data class FunctionCall(val id: String, val name: String, val args: JsonObject)

/** The answer to one tool call. */
data class FunctionResponse(val id: String, val name: String, val response: JsonObject)

/** What the server said, one event per field. */
sealed interface LiveEvent {
    data object SetupComplete : LiveEvent
    /** 24 kHz PCM from the model. */
    class Audio(val pcm: ByteArray) : LiveEvent
    data class ModelText(val text: String) : LiveEvent
    /** What the operator said, as the server heard it. [interim] text is updated while they talk. */
    data class InputTranscript(val text: String, val interim: Boolean) : LiveEvent
    /** What the model said, for captions. */
    data class OutputTranscript(val text: String) : LiveEvent
    /** The operator talked over the model: drop the playback buffer. */
    data object Interrupted : LiveEvent
    data object GenerationComplete : LiveEvent
    data object TurnComplete : LiveEvent
    data object WaitingForInput : LiveEvent
    data class ToolCall(val calls: List<FunctionCall>) : LiveEvent
    data class ToolCallCancellation(val ids: List<String>) : LiveEvent
    /** The connection ends in [timeLeftMs]. */
    data class GoAway(val timeLeftMs: Long?) : LiveEvent
    /** [newHandle] resumes the session on a new connection. Null while not [resumable]. */
    data class ResumptionUpdate(val newHandle: String?, val resumable: Boolean) : LiveEvent
    data class Usage(val totalTokens: Int) : LiveEvent
}

/**
 * Builds `realtimeInput.audio` messages with one allocation per frame, the String OkHttp
 * sends: the JSON is written into a reused byte buffer. Not thread safe: one per audio thread.
 */
class AudioFrameEncoder(private val maxFrameBytes: Int) {
    private val prefix = """{"realtimeInput":{"audio":{"mimeType":"${LiveProtocol.INPUT_MIME}","data":"""".encodeToByteArray()
    private val suffix = "\"}}}".encodeToByteArray()
    private val buf = ByteArray(prefix.size + base64Len(maxFrameBytes) + suffix.size)
    private val scratch = ByteArray(base64Len(maxFrameBytes))
    private val encoder = Base64.getEncoder()

    init {
        prefix.copyInto(buf)
    }

    /**
     * The message for the first [length] bytes of [pcm]. A [pcm] of exactly [length] bytes
     * costs no copy, so the audio thread reads into a buffer of the frame's size.
     */
    fun encode(pcm: ByteArray, length: Int = pcm.size): String {
        require(length <= maxFrameBytes) { "frame of $length bytes is over the encoder's $maxFrameBytes" }
        val src = if (length == pcm.size) pcm else pcm.copyOf(length)
        val n = encoder.encode(src, scratch)
        scratch.copyInto(buf, prefix.size, 0, n)
        suffix.copyInto(buf, prefix.size + n)
        return String(buf, 0, prefix.size + n + suffix.size, Charsets.US_ASCII)
    }

    companion object {
        fun base64Len(bytes: Int) = (bytes + 2) / 3 * 4
    }
}
