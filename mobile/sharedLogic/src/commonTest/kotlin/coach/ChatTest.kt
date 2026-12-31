package coach

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class ChatTest {
    private val calls = mutableListOf<String>()

    private fun TestScope.chat(
        answer: suspend MockRequestHandleScope.(path: String, request: HttpRequestData) -> HttpResponseData,
    ): Chat {
        val engine = MockEngine.create {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { request ->
                val path = request.url.encodedPath.substringAfterLast('/')
                calls += path + (request.url.parameters["offset"]?.let { "@$it" } ?: "")
                answer(path, request)
            }
        }
        return Chat(CoachApi(HttpClient(engine), "http://coach"), this)
    }

    private fun sse(vararg events: String) = events.joinToString("") { "data: $it\n\n" }
    private val started = """{"ok":true,"turn":{"id":"t1","status":"running","text":"","length":0}}"""

    @Test
    fun showsAFullReply() = runTest {
        val chat = chat { path, _ ->
            if (path == "send") respond(started)
            else respond(sse("""{"type":"text","text":"Hej ","offset":4}""", """{"type":"ping"}""",
                """{"type":"text","text":"där","offset":7}""", """{"type":"done"}""", "[DONE]"))
        }
        chat.send(" Hi ")
        advanceUntilIdle()
        assertEquals(listOf(ChatLine(true, "Hi"), ChatLine(false, "Hej där")), chat.state.value.lines)
        assertNull(chat.state.value.reply)
    }

    @Test
    fun resumesAtTheServersOffsetAfterADroppedConnection() = runTest {
        var streams = 0
        val chat = chat { path, _ ->
            when (path) {
                "send" -> respond(started)
                "history" -> respond("""{"messages":[],"turn":{"id":"t1","status":"running"}}""")
                else -> if (streams++ == 0) respond(sse("""{"type":"text","text":"🎿 one","offset":5}"""))
                else respond(sse("""{"type":"text","text":" two","offset":9}""", """{"type":"done"}"""))
            }
        }
        chat.send("Hi")
        advanceUntilIdle()
        assertEquals(listOf("send", "stream@0", "history", "stream@5"), calls)
        assertEquals("🎿 one two", chat.state.value.lines.last().text)
    }

    @Test
    fun takesTheSavedReplyWhenItFinishedWhileDisconnected() = runTest {
        val chat = chat { path, _ ->
            when (path) {
                "send" -> respond(started)
                "history" -> respond("""{"messages":[{"role":"user","content":"Hi"},{"role":"assistant","content":"Whole reply"}],"turn":{"id":"t1","status":"done"}}""")
                else -> respond(sse("""{"type":"text","text":"Whole","offset":5}"""))
            }
        }
        chat.send("Hi")
        advanceUntilIdle()
        assertEquals(ChatLine(false, "Whole reply"), chat.state.value.lines.last())
    }

    @Test
    fun saysSoWhenAServerRestartLostTheReply() = runTest {
        val chat = chat { path, _ ->
            when (path) {
                "send" -> respond(started)
                "history" -> respond("""{"messages":[{"role":"user","content":"Hi"}],"turn":null}""")
                else -> respond(sse("""{"type":"gone"}"""))
            }
        }
        chat.send("Hi")
        advanceUntilIdle()
        assertEquals("The reply was interrupted by a server restart. Ask again.", chat.state.value.lines.last().error)
    }

    @Test
    fun doesNotAskTwiceWhenOnlyTheAnswerToSendWasLost() = runTest {
        val chat = chat { path, _ ->
            when (path) {
                "send" -> throw IllegalStateException("connection lost")
                else -> respond("""{"messages":[{"role":"user","content":"Hi"},{"role":"assistant","content":"Hello"}],"turn":{"id":"t1","status":"done"}}""")
            }
        }
        chat.send("Hi")
        advanceUntilIdle()
        assertEquals(1, calls.count { it == "send" })
        assertEquals(listOf(ChatLine(true, "Hi"), ChatLine(false, "Hello")), chat.state.value.lines)
    }

    @Test
    fun handsTheTextBackWhenTheServerIsUnreachable() = runTest {
        val chat = chat { _, _ -> throw IllegalStateException("offline") }
        chat.send("Hi")
        advanceUntilIdle()
        assertEquals("Hi", chat.state.value.unsent)
        assertNull(chat.state.value.reply)
        assertEquals(3, calls.count { it == "send" })
    }

    @Test
    fun handsTheTextBackWhenAnotherDeviceIsMidReply() = runTest {
        val running = """{"id":"t9","status":"running","text":"Else","length":4}"""
        val chat = chat { path, _ ->
            when (path) {
                "send" -> respond("""{"ok":false,"error":"busy","turn":$running}""", HttpStatusCode.Conflict)
                "history" -> respond("""{"messages":[{"role":"user","content":"Other"}],"turn":$running}""")
                else -> respond(sse("""{"type":"text","text":"where","offset":9}""", """{"type":"done"}"""))
            }
        }
        chat.send("Hi")
        advanceUntilIdle()
        assertEquals("Hi", chat.state.value.unsent)
        assertEquals(listOf(ChatLine(true, "Other"), ChatLine(false, "Elsewhere")), chat.state.value.lines)
    }

    @Test
    fun showsAFailedReplyAsAnError() = runTest {
        val chat = chat { path, _ ->
            if (path == "send") respond(started)
            else respond(sse("""{"type":"error","text":"not logged in"}""", """{"type":"done"}"""))
        }
        chat.send("Hi")
        advanceUntilIdle()
        assertEquals(ChatLine(false, "", "not logged in"), chat.state.value.lines.last())
    }

    @Test
    fun loadErrorsAreReadable() = runTest {
        val chat = chat { _, _ -> throw IllegalStateException("NSURLErrorDomain Code=-1004") }
        chat.load()
        advanceUntilIdle()
        assertEquals(
            "Couldn't load the conversation. Check that Tailscale is on and the server address is right.",
            chat.state.value.loadError,
        )
    }

    @Test
    fun normalizesServerAddresses() {
        assertEquals("https://box.example:8443", normalizeServerAddress(" box.example:8443/ "))
        assertEquals("http://box.local:8080", normalizeServerAddress("http://box.local:8080"))
        assertEquals("http://100.64.0.1:8080", normalizeServerAddress("100.64.0.1:8080"))
        assertEquals("http://box.local:8080", normalizeServerAddress("box.local:8080"))
        assertEquals("http://box:8080", normalizeServerAddress("box:8080"))
        assertEquals("", normalizeServerAddress("  "))
    }
}
