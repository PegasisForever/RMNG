package dev.rmng.watch.shared

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceApiTest {
    private class Recorder(var reply: String) : Transport {
        val calls = mutableListOf<String>()
        val streams = mutableListOf<String>()
        override suspend fun request(method: String, path: String, body: String?): TransportResponse {
            calls.add("$method $path $body")
            return TransportResponse(200, "application/json", reply.encodeToByteArray())
        }

        override fun stream(path: String): Flow<String> {
            streams.add(path)
            return emptyFlow()
        }
    }

    private val state = """{"agent":"claude","status":"waiting","waitingFor":"input needed","pendingTool":"AskUserQuestion",
        "question":"Which database?","options":["Postgres","SQLite"],"send":"tmux","keys":true,
        "destructive":false,"tapOnly":false,"key":"00ff"}"""

    @Test
    fun aVoiceSessionPostsItsToolsAndParsesTheReply() = runBlocking {
        val t = Recorder(
            """{"token":"ya29.t1","wsUrl":"wss://us-central1-aiplatform.googleapis.com/ws/x/BidiGenerateContent",
            "model":"projects/p/locations/us-central1/publishers/google/models/gemini-4-live",
            "expiresAt":"2026-12-03T00:30:00Z",
            "setup":{"model":"projects/p/locations/us-central1/publishers/google/models/gemini-4-live",
              "generationConfig":{"responseModalities":["AUDIO"]},"systemInstruction":{"parts":[{"text":"Be brief."}]},
              "tools":[{"functionDeclarations":[{"name":"get_session"}]}]},
            "tools":["get_session","confirm_action"],"vocabulary":["Postgres"],"opening":"[watch] Start.",
            "messagePrefix":"(spoken on the watch) ","hostTaskPrefix":"About the session.\n","state":$state,"later":1}""",
        )
        val s = RmngApiClient(t).voiceSession("c 1", "s1", listOf("get_session", "confirm_action"))
        assertEquals("""POST /api/voice/session {"clone":"c 1","sid":"s1","tools":["get_session","confirm_action"]}""", t.calls.single())
        assertEquals("ya29.t1", s.token)
        assertEquals("wss://us-central1-aiplatform.googleapis.com/ws/x/BidiGenerateContent", s.wsUrl)
        assertEquals("2026-12-03T00:30:00Z", s.expiresAt)
        assertEquals(setOf("model", "generationConfig", "systemInstruction", "tools"), s.setup.keys)
        assertEquals(
            "Be brief.",
            s.setup["systemInstruction"]!!.jsonObject["parts"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content,
        )
        assertEquals("(spoken on the watch) ", s.messagePrefix)
        assertEquals(listOf("Postgres", "SQLite"), s.state.options)
        assertTrue(s.state.asksQuestion)
        assertEquals("00ff", s.state.key)
    }

    @Test
    fun aReadNamesItsKindAndLeavesOutAnUnsetCount() = runBlocking {
        val t = Recorder("""{"text":"Agent: done.","state":$state}""")
        val api = RmngApiClient(t)
        assertEquals("Agent: done.", api.voiceRead("c1", "s1", VoiceReadKind.TRANSCRIPT, 5, includeTools = true).text)
        api.voiceRead("c1", "s1", VoiceReadKind.HOST_CHAT)
        assertEquals(
            listOf(
                """POST /api/voice/read {"clone":"c1","sid":"s1","what":"transcript","count":5,"includeTools":true}""",
                """POST /api/voice/read {"clone":"c1","sid":"s1","what":"host_chat","includeTools":false}""",
            ),
            t.calls,
        )
        api.voiceEvents("a b", "s1")
        assertEquals("/api/voice/events?clone=a%20b&sid=s1", t.streams.single())
    }

    @Test
    fun voiceEventsParse() {
        assertEquals(
            VoiceEvent.Note(VoiceNote("[update] The session ended.", speak = true)),
            SseEvent("note", """{"text":"[update] The session ended.","speak":true}""").toVoiceEvent(),
        )
        assertEquals(VoiceEvent.Ping, SseEvent("ping", "{}").toVoiceEvent())
        assertEquals(VoiceEvent.Gone, SseEvent("gone", "{}").toVoiceEvent())
        assertNull(SseEvent("other", "{}").toVoiceEvent())
    }

    @Test
    fun theFullPendingInputParses() {
        val s = RmngJson.decodeFromString(
            AgentSession.serializer(),
            """{"id":"s","status":"waiting","pending":{"tool":"AskUserQuestion","input":"{\"q","full":"{\"questions\":[]}"},"send":null,"keys":true}""",
        )
        assertEquals("""{"questions":[]}""", s.pending?.full)
    }
}
