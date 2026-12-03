package dev.rmng.watch.wear.talk

import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveProtocolTest {
    private fun obj(s: String) = Json.parseToJsonElement(s).jsonObject

    @Test
    fun theSetupCarriesTheWatchsOwnFieldsAndNoLockedOnes() {
        val fresh = obj(LiveProtocol.setup("models/gemini-4-live", null, listOf("Postgres", "WE-150")))["setup"]!!.jsonObject
        assertEquals("models/gemini-4-live", fresh["model"]!!.jsonPrimitive.content)
        assertEquals(JsonObject(emptyMap()), fresh["sessionResumption"])
        assertEquals("""{"slidingWindow":{}}""", fresh["contextWindowCompression"].toString())
        assertEquals("""{"customVocabulary":["Postgres","WE-150"]}""", fresh["inputAudioTranscription"].toString())
        assertEquals("{}", fresh["outputAudioTranscription"].toString())
        assertEquals(
            """{"automaticActivityDetection":{"silenceDurationMs":700,"prefixPaddingMs":300}}""",
            fresh["realtimeInputConfig"].toString(),
        )
        // The token locks these. Sending them would only be overridden.
        for (locked in listOf("systemInstruction", "tools", "generationConfig")) assertFalse(locked, fresh.containsKey(locked))

        val resumed = obj(LiveProtocol.setup("m", "h-7", emptyList()))["setup"]!!.jsonObject
        assertEquals("""{"handle":"h-7"}""", resumed["sessionResumption"].toString())
        assertEquals("{}", resumed["inputAudioTranscription"].toString())
    }

    @Test
    fun clientMessagesUseTheReferenceNames() {
        assertEquals("""{"realtimeInput":{"audioStreamEnd":true}}""", LiveProtocol.audioStreamEnd())
        assertEquals(
            """{"clientContent":{"turns":[{"role":"user","parts":[{"text":"[update] x"}]}],"turnComplete":false}}""",
            LiveProtocol.clientContent("[update] x", turnComplete = false),
        )
        assertEquals(
            """{"toolResponse":{"functionResponses":[{"id":"c1","name":"get_session","response":{"result":"ok"}}]}}""",
            LiveProtocol.toolResponse(listOf(FunctionResponse("c1", "get_session", buildJsonObject { put("result", "ok") }))),
        )
    }

    @Test
    fun anAudioFrameIsBase64InsideTheRealtimeInputMessage() {
        val pcm = ByteArray(1280) { it.toByte() }
        val enc = AudioFrameEncoder(maxFrameBytes = 3200)
        val msg = obj(enc.encode(pcm))
        val audio = msg["realtimeInput"]!!.jsonObject["audio"]!!.jsonObject
        assertEquals("audio/pcm;rate=16000", audio["mimeType"]!!.jsonPrimitive.content)
        assertArrayEquals(pcm, Base64.getDecoder().decode(audio["data"]!!.jsonPrimitive.content))
        // The buffer is reused: a shorter frame after a longer one carries no leftovers.
        val short = ByteArray(10) { 7 }
        val again = obj(enc.encode(short))["realtimeInput"]!!.jsonObject["audio"]!!.jsonObject
        assertArrayEquals(short, Base64.getDecoder().decode(again["data"]!!.jsonPrimitive.content))
    }

    @Test
    fun oneServerMessageCanCarrySeveralEvents() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val b64 = Base64.getEncoder().encodeToString(pcm)
        val events = LiveProtocol.parse(
            """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$b64"}},
                {"text":"thinking","thought":true}]},
              "inputTranscription":{"text":"yes do that"},"outputTranscription":{"text":"Okay."},
              "interrupted":true,"turnComplete":true},
              "usageMetadata":{"totalTokenCount":812}}""",
        )
        assertEquals(LiveEvent.InputTranscript("yes do that", interim = false), events[0])
        assertArrayEquals(pcm, (events[1] as LiveEvent.Audio).pcm)
        assertEquals(
            listOf(LiveEvent.OutputTranscript("Okay."), LiveEvent.Interrupted, LiveEvent.TurnComplete, LiveEvent.Usage(812)),
            events.drop(2),
        )
        assertEquals(
            listOf(LiveEvent.InputTranscript("ye", interim = true)),
            LiveProtocol.parse("""{"serverContent":{"interimInputTranscription":{"text":"ye"}}}"""),
        )
        assertEquals(listOf(LiveEvent.SetupComplete), LiveProtocol.parse("""{"setupComplete":{}}"""))
    }

    @Test
    fun toolCallsCancellationsGoAwayAndResumptionParse() {
        val call = LiveProtocol.parse("""{"toolCall":{"functionCalls":[{"id":"f1","name":"propose_answer","args":{"option":2,"label":"SQLite"}}]}}""")
            .single() as LiveEvent.ToolCall
        assertEquals("f1", call.calls.single().id)
        assertEquals("2", call.calls.single().args["option"]!!.jsonPrimitive.content)
        assertEquals(
            listOf(LiveEvent.ToolCallCancellation(listOf("f1", "f2"))),
            LiveProtocol.parse("""{"toolCallCancellation":{"ids":["f1","f2"]}}"""),
        )
        assertEquals(listOf(LiveEvent.GoAway(12_500)), LiveProtocol.parse("""{"goAway":{"timeLeft":"12.500s"}}"""))
        assertEquals(listOf(LiveEvent.GoAway(null)), LiveProtocol.parse("""{"goAway":{}}"""))
        assertEquals(
            listOf(LiveEvent.ResumptionUpdate(null, resumable = false)),
            LiveProtocol.parse("""{"sessionResumptionUpdate":{"newHandle":"","resumable":false}}"""),
        )
        assertEquals(
            listOf(LiveEvent.ResumptionUpdate("h2", resumable = true)),
            LiveProtocol.parse("""{"sessionResumptionUpdate":{"newHandle":"h2","resumable":true}}"""),
        )
        assertTrue(LiveProtocol.parse("""{"somethingNew":{}}""").isEmpty())
        assertEquals(2, obj("""{"a":[1,2]}""")["a"]!!.jsonArray.size)
    }
}
