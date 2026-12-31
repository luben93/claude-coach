package coach

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class ChatLine(val fromAthlete: Boolean, val text: String, val error: String? = null)

/** The reply being written right now. */
data class LiveReply(val text: String = "", val reconnecting: Boolean = false)

data class ChatState(
    val lines: List<ChatLine> = emptyList(),
    val reply: LiveReply? = null,
    val loaded: Boolean = false,
    val loadError: String? = null,
    /** Text of a message that never reached the server, to put back in the input field. */
    val unsent: String? = null,
)

/**
 * The reply is produced on the server and this only views it, so a dropped connection never loses
 * one: it reconnects at the offset the server last reported. Same protocol as web/index.html.
 */
class Chat(
    private val api: CoachApi,
    private val scope: CoroutineScope,
    /** The coach may have changed the plan or finished the first interview. */
    private val onReplyFinished: () -> Unit = {},
) {
    private val mutable = MutableStateFlow(ChatState())
    val state: StateFlow<ChatState> = mutable.asStateFlow()

    private var work: Job? = null
    private var connection: Job? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)

    fun load() = begin {
        try {
            show(api.history())
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            mutable.update { it.copy(loadError = "Couldn't load the conversation. ${explain(e)}") }
        }
    }

    fun send(text: String) {
        val message = text.trim()
        if (message.isEmpty() || state.value.reply != null) return
        begin {
            mutable.update {
                it.copy(lines = it.lines + ChatLine(true, message), reply = LiveReply(), unsent = null)
            }
            deliver(message)
        }
    }

    fun clear() = begin {
        try {
            api.clearChat()
            mutable.value = ChatState(loaded = true)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            mutable.update { it.copy(loadError = "Couldn't clear the chat. ${explain(e)}") }
        }
    }

    /** Call when the app returns to the foreground: its old connection is often dead without knowing it. */
    fun reconnect() {
        if (state.value.reply == null) {
            load()
        } else {
            wake.trySend(Unit)
            connection?.cancel()
        }
    }

    fun close() {
        work?.cancel()
    }

    private fun begin(block: suspend () -> Unit) {
        work?.cancel()
        work = scope.launch { block() }
    }

    private suspend fun show(history: ChatHistory, unsent: String? = null) {
        val turn = history.turn?.takeIf { it.running }
        mutable.value = ChatState(
            lines = history.messages.map { ChatLine(it.role == "user", it.content) },
            reply = turn?.let { LiveReply(it.text) },
            loaded = true,
            unsent = unsent,
        )
        if (turn != null) follow(turn)
    }

    private suspend fun deliver(message: String) {
        val asked = state.value.lines.count { it.fromAthlete }
        repeat(3) { attempt ->
            try {
                val result = api.send(message)
                val turn = result.turn
                when {
                    result.ok && turn != null -> follow(turn)
                    // Another device is mid-conversation. Show that reply and hand the text back.
                    turn?.running == true -> show(api.history(), unsent = message)
                    else -> notSent(message, result.error ?: "The coach couldn't start a reply.")
                }
                return
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
            }
            mutable.update { it.copy(reply = LiveReply(reconnecting = true)) }
            pause(1_500L * (attempt + 1))
            // The message may have arrived although the answer got lost; sending again would ask twice.
            val history = historyOrNull()
            if (history != null) {
                val questions = history.messages.filter { it.role == "user" }
                if (questions.size >= asked && questions.lastOrNull()?.content == message) {
                    show(history)
                    return
                }
            }
        }
        notSent(message, "Couldn't reach the server, so the message wasn't sent.")
    }

    private fun notSent(message: String, reason: String) = mutable.update {
        it.copy(lines = it.lines.dropLast(1) + ChatLine(false, "", reason), reply = null, unsent = message)
    }

    private suspend fun follow(turn: Turn) {
        var offset = turn.length
        var text = turn.text
        var attempt = 0
        while (true) {
            var finished = false
            var gone = false
            var error: String? = null
            whileConnected {
                api.stream(turn.id, offset) { event ->
                    attempt = 0
                    when (event.type) {
                        "text" -> {
                            text += event.text
                            offset = event.offset
                        }
                        "error" -> error = event.text
                        "done" -> finished = true
                        "gone" -> gone = true
                    }
                    mutable.update { it.copy(reply = LiveReply(text)) }
                }
            }
            if (finished) return finish(text, error)

            // Dropped, or the server restarted: ask what happened before trying again.
            val history = historyOrNull()
            if (history != null) {
                val now = history.turn?.takeIf { it.id == turn.id }
                if (now?.running != true) {
                    val last = history.messages.lastOrNull()
                    val saved = last?.takeIf { it.role == "assistant" }?.content
                    val lost = "The reply was interrupted by a server restart. Ask again.".takeIf { saved == null && now == null }
                    return finish(saved ?: text, now?.error ?: lost)
                }
            }
            attempt++
            mutable.update { it.copy(reply = LiveReply(text, reconnecting = true)) }
            pause(minOf(1_000L shl minOf(attempt, 3), 8_000L))
        }
    }

    private fun finish(text: String, error: String?) {
        val shown = error ?: "The coach didn't reply. Try again.".takeIf { text.isBlank() }
        mutable.update { it.copy(lines = it.lines + ChatLine(false, text, shown), reply = null) }
        onReplyFinished()
    }

    /** Runs one connection. Failing or being cancelled by [reconnect] both just end it. */
    private suspend fun whileConnected(block: suspend () -> Unit) = coroutineScope {
        val job = launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        connection = job
        job.join()
        connection = null
    }

    private suspend fun historyOrNull(): ChatHistory? = try {
        api.history()
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    private suspend fun pause(millis: Long) {
        withTimeoutOrNull(millis) { wake.receive() }
    }
}
