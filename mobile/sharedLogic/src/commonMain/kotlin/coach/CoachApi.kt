package coach

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.readLine
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class Health(
    val authenticated: Boolean = false,
    val onboarded: Boolean = false,
    val snapshot: Boolean = false,
    @SerialName("strava_configured") val stravaConfigured: Boolean = false,
    @SerialName("strava_connected") val stravaConnected: Boolean = false,
    /** "mcp" or "rest": where the coach reads Strava. Null on servers that can't switch. */
    @SerialName("strava_source") val stravaSource: String? = null,
    @SerialName("strava_mcp_connected") val stravaMcpConnected: Boolean = false,
    @SerialName("wahoo_configured") val wahooConfigured: Boolean = false,
    @SerialName("wahoo_connected") val wahooConnected: Boolean = false,
)

@Serializable
data class Snapshot(
    @SerialName("synced_at") val syncedAt: String? = null,
    @SerialName("km_this_week") val kmThisWeek: Double? = null,
    @SerialName("ride_count_14d") val count14d: Int? = null,
    @SerialName("climb_14d") val climb14d: Double? = null,
    @SerialName("rides") val activities: List<Activity> = emptyList(),
)

@Serializable
data class Activity(
    val id: String = "",
    val name: String? = null,
    val date: String? = null,
    val sport: String? = null,
    val tag: String? = null,
    @SerialName("distance_km") val distanceKm: Double? = null,
    @SerialName("elevation_m") val elevationM: Double? = null,
    @SerialName("avg_hr") val avgHr: Double? = null,
    @SerialName("avg_watts") val avgWatts: Double? = null,
)

@Serializable
data class WeekPlan(val text: String? = null, @SerialName("updated_at") val updatedAt: String? = null)

@Serializable
data class SyncResult(val synced: Boolean = false, val rides: Int? = null, val reason: String? = null)

@Serializable
data class ChatMessage(val role: String, val content: String)

@Serializable
data class Turn(
    val id: String,
    val status: String,
    val text: String = "",
    /** Counted by the server. Send it back as is; never compute it from [text]. */
    val length: Int = 0,
    val error: String? = null,
) {
    val running get() = status == "running"
}

@Serializable
data class ChatHistory(
    val messages: List<ChatMessage> = emptyList(),
    val turn: Turn? = null,
    val onboarded: Boolean = false,
)

@Serializable
data class SendResult(val ok: Boolean = false, val error: String? = null, val turn: Turn? = null)

@Serializable
data class StreamEvent(
    val type: String,
    val text: String = "",
    val offset: Int = 0,
    val onboarded: Boolean = false,
)

@Serializable
private data class SendBody(val message: String)

@Serializable
private data class SourceBody(val source: String)

@Serializable
private data class Sessions(val sessions: List<Session> = emptyList())

@Serializable
private data class Workouts(val workouts: List<ServerWorkout> = emptyList())

@Serializable
private data class CueText(val text: String)

class ApiException(message: String) : Exception(message)

/** What to tell the athlete. System network errors are long and unreadable, so they are left out. */
fun explain(error: Exception): String =
    if (error is ApiException) "${error.message}." else "Check that Tailscale is on and the server address is right."

class CoachApi(http: HttpClient, private val baseUrl: String) {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    private val http = http.config {
        expectSuccess = false
        install(HttpTimeout) {
            requestTimeoutMillis = 15_000
            connectTimeoutMillis = 8_000
        }
    }

    suspend fun health(): Health = decode(http.get("$baseUrl/api/health"))

    /** Null until the server has synced once. */
    suspend fun snapshot(): Snapshot? = decodeOrNull(http.get("$baseUrl/api/snapshot"))

    /** Null until the coach has written a plan. */
    suspend fun weekPlan(): WeekPlan? =
        decodeOrNull<WeekPlan>(http.get("$baseUrl/api/week-plan"))?.takeUnless { it.text.isNullOrBlank() }

    suspend fun sync(): SyncResult = decode(
        http.post("$baseUrl/api/sync") { timeout { requestTimeoutMillis = 120_000 } },
    )

    /** Takes "mcp" or "rest" and returns the source now in use. */
    suspend fun setStravaSource(source: String): String = decode<SourceBody>(
        http.put("$baseUrl/api/debug/strava/source") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SourceBody(source)))
        },
    ).source

    suspend fun history(): ChatHistory = decode(http.get("$baseUrl/api/chat/history"))

    /** A refusal (a reply is already running) is a normal result, not an exception. */
    suspend fun send(message: String): SendResult {
        val response = http.post("$baseUrl/api/chat/send") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(SendBody(message)))
        }
        return json.decodeFromString(response.bodyAsText())
    }

    suspend fun clearChat() {
        val response = http.post("$baseUrl/api/chat/clear")
        if (!response.status.isSuccess()) throw failure(response)
    }

    /** Follows one reply until the server closes the stream or the connection drops. */
    suspend fun stream(turnId: String, offset: Int, onEvent: (StreamEvent) -> Unit) {
        http.prepareGet("$baseUrl/api/chat/stream") {
            parameter("turn_id", turnId)
            parameter("offset", offset)
            timeout {
                requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                socketTimeoutMillis = 40_000 // the server pings every 15 s
            }
        }.execute { response ->
            if (!response.status.isSuccess()) throw failure(response)
            val channel = response.bodyAsChannel()
            while (true) {
                val line = channel.readLine() ?: break
                val data = line.removePrefix("data:").trim()
                if (line.startsWith("data:") && data != "[DONE]") onEvent(json.decodeFromString(data))
            }
        }
    }

    /** Dates as YYYY-MM-DD, both included. */
    suspend fun sessions(from: String, to: String): List<Session> = decode<Sessions>(
        http.get("$baseUrl/api/sessions") {
            parameter("from", from)
            parameter("to", to)
        },
    ).sessions

    /** One spoken sentence, or null when it is too late or unreachable: the built-in phrase is used then. */
    suspend fun cue(request: CueRequest): String? = try {
        val response = http.post("$baseUrl/api/live/cue") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(request))
            timeout { requestTimeoutMillis = 5_000 }
        }
        if (response.status.value == 200) {
            json.decodeFromString<CueText>(response.bodyAsText()).text.trim().ifEmpty { null }
        } else {
            null
        }
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    /** Where the phone puts the raw recording, gzipped. */
    fun recordingUrl(id: String) = "$baseUrl/api/workouts/$id/recording"

    /** Newest first. */
    suspend fun workouts(): List<ServerWorkout> = decode<Workouts>(http.get("$baseUrl/api/workouts") { parameter("limit", 50) }).workouts

    /** Null when there is none yet. */
    suspend fun analysis(id: String): Analysis? = decodeOrNull(http.get("$baseUrl/api/workouts/$id/analysis"))

    /** Has the coach analyse a workout again. */
    suspend fun analyse(id: String) {
        val response = http.post("$baseUrl/api/workouts/$id/analysis")
        if (response.status.value in listOf(404, 405)) throw ApiException("The server needs an update before it can analyse workouts")
        if (!response.status.isSuccess()) throw failure(response)
    }

    /**
     * The phone makes the id (a UUID), so uploading again after a lost answer is safe.
     * The coach writes its analysis in [language].
     */
    suspend fun uploadWorkout(id: String, workout: WorkoutUpload, language: String) {
        val response = http.put("$baseUrl/api/workouts/$id") {
            header("Accept-Language", language)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(workout))
        }
        if (response.status.value == 404) {
            throw ApiException("The server needs an update before it can store workouts. This one is sent after that")
        }
        if (!response.status.isSuccess()) throw failure(response)
    }

    private suspend inline fun <reified T> decode(response: HttpResponse): T {
        if (!response.status.isSuccess()) throw failure(response)
        return json.decodeFromString(response.bodyAsText())
    }

    private suspend inline fun <reified T> decodeOrNull(response: HttpResponse): T? =
        if (response.status.value == 404) null else decode<T>(response)

    private fun failure(response: HttpResponse) = ApiException("The server answered ${response.status}")
}

/**
 * Accepts what people type. Without a scheme, names with a domain get https (tailscale serve), while IP
 * addresses, .local and bare names get http, because they can't have a valid certificate.
 */
fun normalizeServerAddress(input: String): String {
    val address = input.trim().trimEnd('/')
    if (address.isEmpty() || "://" in address) return address
    val host = address.substringBefore('/').substringBefore(':')
    val plain = '.' !in host || host.endsWith(".local") || host.all { it.isDigit() || it == '.' }
    return (if (plain) "http://" else "https://") + address
}
