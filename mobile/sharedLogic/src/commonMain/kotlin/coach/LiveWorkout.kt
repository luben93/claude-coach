package coach

import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The phone's sensors and voice. Implemented in Swift; everything happens on the main thread. */
interface WorkoutDevice {
    /** Feeds [workout] until [stop], and records the raw readings under its id. Asks for [record] after this. */
    fun start(workout: LiveWorkout)
    fun stop()
    fun say(text: String, language: String)

    /** Reads [text] in the language it is written in. Calls [done] on the main thread when it ends or is stopped. */
    fun read(text: String, done: () -> Unit)
    fun stopReading()

    /**
     * Connects to the heart rate sensor while the app is open, so the athlete sees before the start that it works.
     * Calls [onChange] with the heart rate, or null and what is going on.
     */
    fun watchHeartRate(onChange: (Int?, String) -> Unit)

    /** Adds a line to the recording, also after [stop]. */
    fun record(id: String, line: String)
    fun deleteRecording(id: String)
    /** Uploads the recording to [url]. Calls [done] on the main thread with what went wrong, or null. */
    fun sendRecording(id: String, url: String, done: (String?) -> Unit)
}

data class LiveScreen(
    val live: LiveState = LiveState(),
    val lastLine: String = "",
    val sensor: String = "",
    val problem: String? = null,
)

/** One running workout: passes readings to the engine and speaks its cues. */
@OptIn(ExperimentalUuidApi::class)
class LiveWorkout(
    val session: Session?,
    val sport: Sport,
    swedish: Boolean,
    private val device: WorkoutDevice,
    private val scope: CoroutineScope,
    /** Words the advice, or returns null when it can't in time. */
    private val word: suspend (CueRequest) -> String?,
    /** Gets the workout so far now and then, in case iOS closes the app before the finish. */
    private val save: (String, WorkoutUpload) -> Unit = { _, _ -> },
) {
    val id = Uuid.random().toString()
    private val language = if (swedish) "sv" else "en"
    private val phrases = Phrases(swedish)
    private val engine = WorkoutEngine(sport, session?.steps.orEmpty(), 0.0)
    private val startedAt = Clock.System.now()
    private val spoken = mutableListOf<SpokenCue>()
    private var wording: Job? = null
    private var lapPressedAt = Double.NEGATIVE_INFINITY
    private var savedAt = 0.0
    private var finished: WorkoutUpload? = null
    private var recordedStep = 0
    private var heartRateFound = false

    private val screen = MutableStateFlow(LiveScreen(engine.state()))
    val state: StateFlow<LiveScreen> = screen.asStateFlow()

    fun start() {
        device.start(this)
        record("start", sport.name, session?.id)
        session?.let(phrases::overview)?.takeIf { it.isNotEmpty() }?.let(::tell)
        speak(engine.start())
        show()
    }

    // --- called by the device, with times in milliseconds since 1970 ---

    fun onFix(timeMs: Double, latitude: Double, longitude: Double, altitude: Double, speed: Double, accuracy: Double) {
        val time = seconds(timeMs)
        if (time < 0 || finished != null) return // iOS starts with an old, cached position
        speak(engine.onFix(Fix(time, latitude, longitude, altitude, speed, accuracy)))
        show()
    }

    fun onHeartRate(timeMs: Double, bpm: Int) {
        if (finished != null) return
        if (!heartRateFound) {
            heartRateFound = true
            // Tells the athlete with the phone put away that the coach can follow along.
            if (session?.steps?.any { it.hr != null } == true) tell(phrases.heartRateFound(bpm))
        }
        speak(engine.onHeartRate(seconds(timeMs), bpm))
    }

    fun onTick(timeMs: Double) {
        if (finished != null) return
        val time = seconds(timeMs)
        speak(engine.onTick(time))
        show()
        if (time - savedAt >= SAVE_EVERY) {
            savedAt = time
            save(id, soFar(engine.laps + engine.currentLap()))
        }
    }

    fun onSensor(status: String) {
        if (finished != null || status == screen.value.sensor) return
        screen.update { it.copy(sensor = status) }
        record("sensor", status)
    }
    fun onProblem(text: String?) = screen.update { it.copy(problem = text) }

    // --- called by the screen ---

    fun lap() {
        val time = now()
        if (time - lapPressedAt < 2) return // a double tap
        lapPressedAt = time
        record("lap")
        speak(engine.onLapButton(time))
        show()
    }

    fun pauseOrResume() {
        val paused = engine.state().paused
        record(if (paused) "resume" else "pause")
        if (paused) engine.resume(now()) else engine.pause(now())
        show()
    }

    fun finish(): WorkoutUpload = finished ?: run {
        wording?.cancel()
        val laps = engine.finish(now())
        record("finish")
        device.stop()
        soFar(laps).also { finished = it }
    }

    private fun soFar(laps: List<Lap>): WorkoutUpload {
        val total = engine.state()
        return WorkoutUpload(
            session?.id, sport, startedAt.toString(), Clock.System.now().toString(),
            total.distanceM, total.movingS, laps, spoken.toList(),
        )
    }

    private fun speak(cues: List<Cue>) = cues.forEach { cue ->
        wording?.cancel() // advice about the past is worse than none
        if (cue.kind == CueKind.Step || cue.kind == CueKind.Finished || cue.kind == CueKind.BackOnTarget || cue.verdict == null) {
            say(cue, phrases.text(cue, sport))
        } else {
            val lap = cue.lap ?: engine.currentLap()
            wording = scope.launch {
                val advice = word(
                    CueRequest(id, session?.id, sport, language, cue.verdict, phrases.reason(cue), cue.step, cue.next, cue.remaining, lap),
                )
                val split = phrases.split(cue, sport)
                val text = when {
                    // It took a few seconds: advice for a moving athlete is wrong by now.
                    engine.state().run { stopped || paused } -> split
                    advice == null || adviseStopping.containsMatchIn(advice) -> phrases.text(cue, sport)
                    // The phone states the numbers itself, so the AI can't get those wrong.
                    else -> "$split $advice".trim()
                }
                if (text.isNotEmpty()) say(cue, text)
            }
        }
    }

    private fun say(cue: Cue, text: String) {
        spoken += SpokenCue(cue.time, cue.verdict, text)
        screen.update { it.copy(lastLine = text) }
        device.say(text, language)
        record("say", cue.kind.name, cue.verdict?.name, text)
    }

    /** Something that isn't advice, so it isn't kept with the cues. */
    private fun tell(text: String) {
        device.say(text, language)
        record("tell", text)
    }

    /** Events go in the recording with the sensor readings, so advice can be compared with what happened next. */
    private fun record(event: String, vararg details: String?) = device.record(id, recordingLine(event, *details))

    private companion object {
        const val SAVE_EVERY = 30.0
        val adviseStopping = Regex("\\b(stop|stopping|stand still|stanna|stannar|stå still)\\b", RegexOption.IGNORE_CASE)
    }

    private fun show() {
        val live = engine.state()
        screen.update { it.copy(live = live) }
        if (live.stepNumber != recordedStep) {
            recordedStep = live.stepNumber
            record("step", "${live.stepNumber}", live.step?.gear?.name, live.step?.name)
        }
    }
    private fun now() = seconds(Clock.System.now().toEpochMilliseconds().toDouble())
    private fun seconds(timeMs: Double) = (timeMs - startedAt.toEpochMilliseconds()) / 1000
}

/** `event,ms,details…`. Only the last detail may contain commas. */
fun recordingLine(event: String, vararg details: String?): String =
    (listOf(event, "${Clock.System.now().toEpochMilliseconds()}") + details.map { it.orEmpty().replace('\n', ' ') }).joinToString(",")
