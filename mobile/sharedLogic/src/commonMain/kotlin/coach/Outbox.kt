package coach

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/** Small values that survive a restart. */
interface Settings {
    fun get(key: String): String?
    fun set(key: String, value: String)
}

class SavedWorkout(val id: String, val workout: WorkoutUpload, val uploaded: Boolean)

/**
 * Every finished workout. New ones wait until the server has them and then stay on the phone, so they can be
 * opened or sent again. The id makes sending one twice harmless.
 */
class Outbox(private val settings: Settings) {
    private val json = Json { ignoreUnknownKeys = true }

    /** Kept as raw JSON, so an entry that a newer version can't read isn't thrown away. */
    private var entries: Map<String, JsonElement>
        get() = read(WAITING)
        set(value) = settings.set(WAITING, json.encodeToString(value))

    private var sent: Map<String, JsonElement>
        get() = read(SENT)
        set(value) = settings.set(SENT, json.encodeToString(value))

    val waiting: Set<String> get() = entries.keys

    /** Newest first. */
    fun saved(): List<SavedWorkout> {
        val waiting = entries
        return (sent + waiting).mapNotNull { (id, entry) ->
            runCatching { SavedWorkout(id, json.decodeFromJsonElement(entry), id !in waiting) }.getOrNull()
        }.sortedByDescending { it.workout.startedAt }
    }

    init {
        // Still here means that the app was closed in the middle of a workout.
        val unfinished = read(RUNNING)
        if (unfinished.isNotEmpty()) {
            entries = entries + unfinished
            forgetRunning()
        }
    }

    fun saveRunning(id: String, workout: WorkoutUpload) =
        settings.set(RUNNING, json.encodeToString(mapOf(id to json.encodeToJsonElement(workout))))

    fun forgetRunning() = settings.set(RUNNING, "{}")

    fun add(id: String, workout: WorkoutUpload) {
        entries = entries + (id to json.encodeToJsonElement(workout))
        forgetRunning()
    }

    /** Returns the last error, or null when everything has been sent. */
    suspend fun send(upload: suspend (String, WorkoutUpload) -> Unit): Exception? {
        val failed = mutableSetOf<String>()
        var problem: Exception? = null
        while (true) {
            // Looked up every time, because a workout can be added while another one is being sent.
            val (id, entry) = entries.entries.firstOrNull { it.key !in failed } ?: return problem
            try {
                upload(id, json.decodeFromJsonElement(entry))
                // Changed while it was being sent, such as with how it felt: goes round again.
                sent = sent + (id to entry)
                if (entries[id] == entry) entries = entries - id
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed += id
                problem = e
            }
        }
    }

    private fun read(key: String): Map<String, JsonElement> =
        settings.get(key)?.let { runCatching { json.decodeFromString<Map<String, JsonElement>>(it) }.getOrNull() }.orEmpty()

    private companion object {
        const val WAITING = "outbox"
        const val SENT = "sent"
        const val RUNNING = "running"
    }
}
