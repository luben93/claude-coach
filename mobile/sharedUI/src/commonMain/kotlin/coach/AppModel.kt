package coach

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.coroutines.resume

/** Everything that belongs to one server address. */
class Server(http: HttpClient, val address: String, scope: CoroutineScope, onReplyFinished: () -> Unit) {
    val api = CoachApi(http, address)
    val chat = Chat(api, scope, onReplyFinished)
}

class AppModel(
    private val http: HttpClient,
    private val settings: Settings,
    private val device: WorkoutDevice,
    /** The local date as YYYY-MM-DD, this many days from now. */
    private val day: (Int) -> String,
) {
    private val scope = MainScope()

    var server by mutableStateOf<Server?>(null)
        private set
    var health by mutableStateOf<Health?>(null)
        private set
    var snapshot by mutableStateOf<Snapshot?>(null)
        private set
    var plan by mutableStateOf<WeekPlan?>(null)
        private set
    /** What the server knows has been read at least once, so "nothing there" can be trusted. */
    var loaded by mutableStateOf(false)
        private set
    /** The unsent chat text. Kept here so it survives switching tabs. */
    var draft by mutableStateOf("")
    var refreshing by mutableStateOf(false)
        private set
    var problem by mutableStateOf<String?>(null)
        private set
    var syncResult by mutableStateOf<String?>(null)
        private set

    /** The coach's next session, whichever day it's planned for. Kept on the phone, so it can start without signal. */
    var next by mutableStateOf<Session?>(null)
        private set
    var workout by mutableStateOf<LiveWorkout?>(null)
        private set
    var finished by mutableStateOf<WorkoutUpload?>(null)
        private set
    private var finishedId = ""
    /** The summary is shown right after the workout, so how it felt may still be filled in. */
    private var justFinished = false
    var saved by mutableStateOf<List<SavedWorkout>>(emptyList())
        private set
    /** Finished workouts whose raw recording isn't on the server yet. */
    var recordings by mutableStateOf(
        settings.get(RECORDINGS)?.let { runCatching { json.decodeFromString<List<String>>(it) }.getOrNull() }.orEmpty(),
    )
        private set
    /** From the sensor before a workout starts. */
    var heartRate by mutableStateOf<Int?>(null)
        private set
    var sensor by mutableStateOf("")
        private set
    var uploadStatus by mutableStateOf("")
        private set
    var swedish by mutableStateOf(settings.get(SWEDISH) == "yes")
        private set

    /** Workouts on the server with the coach's analysis in short, newest first. Kept on the phone. */
    var reports by mutableStateOf(
        settings.get(REPORTS)?.let { runCatching { json.decodeFromString<List<ServerWorkout>>(it) }.getOrNull() }.orEmpty(),
    )
        private set
    /** The one that is open. */
    var report by mutableStateOf<ServerWorkout?>(null)
        private set
    var reportProblem by mutableStateOf<String?>(null)
        private set
    var reading by mutableStateOf(false)
        private set
    private var following: Job? = null
    private var watching: Job? = null

    private val outbox = Outbox(settings)
    private var uploading: Job? = null
    private var refresh: Job? = null
    private var syncing = false

    init {
        saved = outbox.saved()
        readSessions()
        settings.get(SERVER)?.let(::connect)
        device.watchHeartRate { bpm, status -> heartRate = bpm; sensor = status }
    }

    fun connect(input: String) {
        val address = normalizeServerAddress(input)
        settings.set(SERVER, address)
        server?.chat?.close()
        syncing = false
        closeReport()
        watching?.cancel()
        if (server != null) keepReports(emptyList()) // they belong to the server before
        loaded = false; health = null; snapshot = null; plan = null; problem = null; syncResult = null
        server = if (address.isEmpty()) null else Server(http, address, scope, ::refresh).also { it.chat.load() }
        load()
    }

    fun refresh() {
        if (syncing) return // the sync reads the new numbers itself
        load()
    }

    private fun load() = run {
        val api = it.api
        health = api.health()
        snapshot = api.snapshot()
        plan = api.weekPlan()
        loaded = true
        upload()
        try {
            settings.set(SESSIONS, json.encodeToString(api.sessions(day(0), day(14))))
            readSessions()
        } catch (_: ApiException) {
            // This server doesn't store sessions yet.
        }
        watchReports()
    }

    /** Reads the list, and again while the coach is working on one of them. */
    private fun watchReports() {
        val api = server?.api ?: return
        watching?.cancel()
        watching = scope.launch {
            try {
                do {
                    keepReports(api.workouts())
                    val busy = reports.any { it.analysis?.running == true }
                    if (busy) delay(15_000)
                } while (busy)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The list from last time stays. Opening the app reads it again.
            }
        }
    }

    private fun keepReports(list: List<ServerWorkout>) {
        reports = list
        settings.set(REPORTS, json.encodeToString(list))
    }

    fun openReport(workout: ServerWorkout) {
        report = workout
        follow()
    }

    /** Reads the open analysis, and keeps doing it until the coach is done. */
    private fun follow(restart: Boolean = false) {
        val id = report?.id ?: return
        val api = server?.api ?: return
        following?.cancel()
        reportProblem = null
        following = scope.launch {
            try {
                if (restart) api.analyse(id)
                while (true) {
                    val analysis = api.analysis(id)
                    report = report?.copy(analysis = analysis)
                    if (analysis?.running != true) break
                    delay(5_000)
                }
                watchReports()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportProblem = explain(e)
            }
        }
    }

    fun analyseAgain() {
        stopReading()
        follow(restart = true)
    }

    fun closeReport() {
        stopReading()
        following?.cancel()
        report = null
        reportProblem = null
    }

    /** Starts or stops reading the open analysis aloud. */
    fun readReport() {
        if (reading) return stopReading()
        val text = report?.analysis?.spoken?.ifBlank { null } ?: return
        reading = true
        device.read(text) { reading = false }
    }

    private fun stopReading() {
        if (reading) device.stopReading()
        reading = false
    }

    private fun readSessions() {
        next = settings.get(SESSIONS)
            ?.let { runCatching { json.decodeFromString<List<Session>>(it) }.getOrNull() }.orEmpty()
            .upNext(day(0), done = saved.mapNotNull { it.workout.sessionId }.toSet())
    }

    /** "today", "tomorrow" or the date. */
    fun whenPlanned(session: Session) = when (session.date.take(10)) {
        day(0) -> "today"
        day(1) -> "tomorrow"
        else -> session.date
    }

    fun speakSwedish(on: Boolean) {
        swedish = on
        settings.set(SWEDISH, if (on) "yes" else "no")
    }

    fun startWorkout(session: Session?, sport: Sport) {
        if (workout != null) return
        val api = server?.api
        closeReport()
        finished = null
        workout = LiveWorkout(session, sport, swedish, device, scope, { api?.cue(it) }, outbox::saveRunning).also { it.start() }
    }

    /** Asks for a session in [sport] to do now, or for the next one. It shows up when the reply is finished. */
    fun askForSession(sport: Sport?) {
        server?.chat?.send(sessionRequest(sport, day(0), next))
    }

    fun startCalibration() = startWorkout(skiCalibration(day(0), swedish), Sport.ClassicSki)

    fun finishWorkout() {
        val done = workout ?: return
        val result = done.finish()
        outbox.add(done.id, result)
        finished = result
        finishedId = done.id
        justFinished = true
        saved = outbox.saved()
        readSessions()
        workout = null
        upload()
    }

    /** Ends the workout without saving or uploading it. */
    fun discardWorkout() {
        workout?.let {
            it.finish()
            device.deleteRecording(it.id)
        }
        workout = null
        outbox.forgetRunning()
    }

    fun openWorkout(entry: SavedWorkout) {
        finished = entry.workout
        finishedId = entry.id
        justFinished = false
        uploadStatus = when {
            !entry.uploaded -> "Saved on the phone, not uploaded yet."
            entry.id in recordings -> "Uploaded, but not the full recording yet."
            else -> "Uploaded to your coach"
        }
    }

    /** Sends the opened workout and its recording, also when the server already has them. */
    fun uploadAgain() {
        val workout = finished ?: return
        outbox.add(finishedId, workout)
        if (!justFinished && finishedId !in recordings) keepRecordings(recordings + finishedId)
        saved = outbox.saved()
        upload()
    }

    fun closeSummary(effort: Int?, note: String) {
        val done = finished ?: return
        finished = null
        justFinished = false
        if (effort != done.effort || note.trim() != done.note.orEmpty()) {
            // Also in the recording, which is stored as it is by every server version.
            device.record(finishedId, recordingLine("felt", effort?.toString(), note.trim()))
            outbox.add(finishedId, done.copy(effort = effort, note = note.trim().ifEmpty { null }))
            saved = outbox.saved()
        }
        upload()
    }

    fun upload() {
        if (uploading?.isActive == true) return
        if (outbox.waiting.isEmpty() && recordings.isEmpty()) return
        val api = server?.api
        if (api == null) {
            uploadStatus = "Saved on the phone. Add a server to upload it."
            return
        }
        if (outbox.waiting.isNotEmpty()) uploadStatus = "Uploading…"
        uploading = scope.launch {
            val failed = mutableSetOf<String>()
            var problem: String? = null
            while (true) {
                val error = outbox.send { id, workout ->
                    api.uploadWorkout(id, workout, if (swedish) "sv" else "en")
                    if (id !in recordings) keepRecordings(recordings + id)
                }
                saved = outbox.saved()
                uploadStatus = when {
                    error != null -> "Saved on the phone, not uploaded yet. ${explain(error)}"
                    problem != null -> "Uploaded, but not the full recording yet. $problem"
                    else -> "Uploaded to your coach"
                }
                // The recording is megabytes, so not during a workout. It waits for how it felt, too.
                if (error != null || workout != null || justFinished) break
                val id = recordings.firstOrNull { it !in failed } ?: break
                uploadStatus = "Uploading the full recording…"
                val result = suspendCancellableCoroutine { sent -> device.sendRecording(id, api.recordingUrl(id)) { sent.resume(it) } }
                if (result == null) {
                    keepRecordings(recordings - id)
                } else {
                    failed += id
                    problem = result
                }
            }
            watchReports()
        }
    }

    private fun keepRecordings(ids: List<String>) {
        recordings = ids
        settings.set(RECORDINGS, json.encodeToString(ids))
    }

    fun sync() = run {
        syncResult = null
        syncing = true
        val result = try {
            it.api.sync()
        } finally {
            syncing = false
        }
        syncResult = if (result.synced) "Synced ${result.rides ?: 0} activities" else "Not synced: ${result.reason ?: "unknown reason"}"
        snapshot = it.api.snapshot()
    }

    fun setStravaSource(source: String) = run {
        val now = it.api.setStravaSource(source)
        health = health?.copy(stravaSource = now)
    }

    fun onForeground() {
        val current = server ?: return
        current.chat.reconnect()
        refresh()
    }

    private fun run(block: suspend (Server) -> Unit) {
        val current = server ?: return
        refresh?.cancel()
        refresh = scope.launch {
            refreshing = true
            try {
                block(current)
                problem = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = "Can't reach your coach. ${explain(e)}"
            }
            refreshing = false
        }
    }

    private companion object {
        const val SERVER = "server"
        const val SESSIONS = "sessions"
        const val REPORTS = "reports"
        const val RECORDINGS = "recordings"
        const val SWEDISH = "swedish"
        val json = Json { ignoreUnknownKeys = true }
    }
}
