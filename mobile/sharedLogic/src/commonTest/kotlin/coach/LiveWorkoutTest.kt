package coach

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

private class FakeDevice : WorkoutDevice {
    val said = mutableListOf<String>()
    var running = false
    override fun start(workout: LiveWorkout) { running = true }
    override fun stop() { running = false }
    override fun say(text: String, language: String) { said += text }
    override fun read(text: String, done: () -> Unit) = done()
    override fun stopReading() = Unit
    val recorded = mutableListOf<String>()
    override fun record(id: String, line: String) { recorded += line }
    override fun watchHeartRate(onChange: (Int?, String) -> Unit) = Unit
    override fun deleteRecording(id: String) = Unit
    override fun sendRecording(id: String, url: String, done: (String?) -> Unit) = done(null)
}

private class MemorySettings : Settings {
    private val values = mutableMapOf<String, String>()
    override fun get(key: String) = values[key]
    override fun set(key: String, value: String) { values[key] = value }
}

@OptIn(ExperimentalCoroutinesApi::class)
class LiveWorkoutTest {
    private val device = FakeDevice()
    private val step = Step("Threshold", Measure(MeasureType.Distance, 5_000.0), hr = Target(150.0, 160.0))

    private fun CoroutineScope.workout(steps: List<Step> = listOf(step), word: suspend (CueRequest) -> String?) =
        LiveWorkout(Session("s1", "2027-01-02", Sport.Run, "Threshold", steps = steps), Sport.Run, false, device, this, word)

    private fun LiveWorkout.run(seconds: IntRange, bpm: Int) {
        val start = Clock.System.now().toEpochMilliseconds().toDouble()
        for (second in seconds) {
            val time = start + second * 1000
            onFix(time, second * 3.0 / 111_194.93, 18.0, 100.0, 3.0, 5.0)
            onHeartRate(time, bpm)
        }
    }

    @Test
    fun aNewSectionIsAnnouncedWithoutAskingTheAi() = runTest {
        workout { error("must not be asked") }.start()
        assertEquals(listOf("Threshold, 5 kilometres, heart rate 150 to 160."), device.said)
    }

    @Test
    fun readsOutThePlanAndTellsThatItHearsTheHeartRate() = runTest {
        val minutes = { value: Int -> Measure(MeasureType.Time, value * 60.0) }
        val live = workout(listOf(Step("Warm up", minutes(15), hr = Target(115.0, 145.0)), Step("Steady", minutes(50)))) { null }
        live.start()
        live.run(1..5, 97)
        assertEquals(
            listOf(
                "Threshold, 65 minutes. First warm up 15 minutes, then steady 50 minutes.",
                "Warm up, 15 minutes, heart rate 115 to 145.",
                "I have your heart rate, 97.",
            ),
            device.said,
        )
    }

    @Test
    fun theAiWordsTheAdviceAndThePhoneTheSplit() = runTest {
        val asked = mutableListOf<CueRequest>()
        val live = workout { asked += it; "Nice and steady." }
        live.start()
        live.run(1..340, 155)
        advanceUntilIdle()
        assertEquals(Verdict.Keep, asked.single().verdict)
        assertEquals("s1", asked.single().sessionId)
        assertTrue(device.said.last().matches(Regex("1 km, 5:3\\d\\. Nice and steady\\.")), device.said.last())
    }

    @Test
    fun theBuiltInPhraseIsUsedWithoutAnAnswer() = runTest {
        val live = workout { null }
        live.start()
        live.run(1..340, 155)
        advanceUntilIdle()
        assertTrue(device.said.last().endsWith("Right on plan, keep going like this. 4 kilometres left."), device.said.last())
    }

    @Test
    fun finishingStopsTheSensorsAndKeepsWhatWasSaid() = runTest {
        val live = workout { awaitCancellation() }
        live.start()
        live.run(1..340, 155)
        val saidBefore = device.said.toList()
        val result = live.finish()
        assertFalse(device.running)
        assertEquals(result, live.finish(), "pressing twice changes nothing")
        assertEquals(1, result.cues.size)
        assertEquals(1_000.0, result.laps.first().distanceM)
        advanceUntilIdle()
        assertEquals(saidBefore, device.said, "nothing is said after the finish")
    }

    @Test
    fun oldPositionsAreIgnored() = runTest {
        val live = workout(emptyList()) { null }
        live.start()
        live.onFix(1_000.0, 50.0, 10.0, 0.0, 3.0, 5.0)
        live.run(1..10, 100)
        assertTrue(live.state.value.live.distanceM < 40)
    }

    @Test
    fun workoutsWaitUntilTheServerHasThem() = runTest {
        val settings = MemorySettings()
        val workout = WorkoutUpload(null, Sport.Run, "a", "b", 1.0, 2.0, emptyList(), emptyList())
        Outbox(settings).add("one", workout)
        Outbox(settings).add("two", workout)
        val afterRestart = Outbox(settings)
        assertTrue(afterRestart.send { id, _ -> if (id == "one") throw ApiException("offline") } is ApiException)
        assertEquals(setOf("one"), afterRestart.waiting)
        assertNull(afterRestart.send { _, sent -> assertEquals(workout, sent) })
        assertTrue(afterRestart.waiting.isEmpty())
    }

    @Test
    fun aWorkoutThatWasCutOffIsSentLater() = runTest {
        val settings = MemorySettings()
        val outbox = Outbox(settings)
        val live = LiveWorkout(null, Sport.Run, false, device, this, { null }, outbox::saveRunning)
        live.start()
        live.run(1..40, 150)
        live.onTick(Clock.System.now().toEpochMilliseconds() + 41_000.0)
        assertTrue(outbox.waiting.isEmpty())
        val sent = mutableListOf<WorkoutUpload>()
        assertNull(Outbox(settings).send { _, workout -> sent += workout }) // the app starts again
        assertEquals(117.0, sent.single().laps.single().distanceM, 3.0)
    }

    @Test
    fun aFinishedWorkoutIsSentOnceOnly() = runTest {
        val settings = MemorySettings()
        val workout = WorkoutUpload(null, Sport.Run, "a", "b", 1.0, 2.0, emptyList(), emptyList())
        Outbox(settings).run { saveRunning("one", workout); add("one", workout) }
        assertEquals(setOf("one"), Outbox(settings).waiting)
        assertNull(Outbox(settings).send { _, _ -> })
        assertTrue(Outbox(settings).waiting.isEmpty())
    }

    @Test
    fun anUnreadableEntryIsNotLost() = runTest {
        val settings = MemorySettings()
        settings.set("outbox", """{"old":{"other":"shape"}}""")
        val outbox = Outbox(settings)
        outbox.add("new", WorkoutUpload(null, Sport.Run, "a", "b", 1.0, 2.0, emptyList(), emptyList()))
        assertTrue(outbox.send { _, _ -> } != null)
        assertEquals(setOf("old"), outbox.waiting)
    }

    @Test
    fun aWorkoutAddedDuringAnUploadIsSentToo() = runTest {
        val outbox = Outbox(MemorySettings())
        val workout = WorkoutUpload(null, Sport.Run, "a", "b", 1.0, 2.0, emptyList(), emptyList())
        outbox.add("one", workout)
        assertNull(outbox.send { id, _ -> if (id == "one") outbox.add("two", workout) })
        assertTrue(outbox.waiting.isEmpty())
    }

    @Test
    fun theAiCannotTellTheAthleteToStop() = runTest {
        val live = workout { "Stop for a moment and breathe." }
        live.start()
        live.run(1..340, 170)
        advanceUntilIdle()
        assertTrue(device.said.none { "Stop" in it }, device.said.toString())
        assertTrue(device.said.last().contains("Ease off a little."), device.said.last())
    }

    @Test
    fun aDoubleTapIsOneLap() = runTest {
        val live = workout(emptyList()) { null }
        live.start()
        live.lap()
        live.lap()
        assertEquals(2, live.state.value.live.lap)
    }

    @Test
    fun theRecordingTellsWhatHappenedWhen() = runTest {
        val live = workout { null }
        live.start()
        live.run(1..340, 155)
        advanceUntilIdle()
        live.pauseOrResume()
        live.pauseOrResume()
        live.lap()
        live.finish()
        val events = device.recorded.map { line -> line.split(",").let { listOf(it[0]) + it.drop(2) } }
        assertEquals(listOf("start", "Run", "s1"), events.first())
        assertEquals(1, events.count { it.first() == "step" })
        assertTrue(events.any { it.take(3) == listOf("say", "Lap", "Keep") }, events.toString())
        assertEquals(listOf("pause", "resume", "lap"), events.map { it.first() }.filter { it in setOf("pause", "resume", "lap") })
        assertEquals("finish", events.last().first())
    }

    @Test
    fun calibrationLabelsEveryTechniqueTwice() = runTest {
        val session = skiCalibration("2027-01-02", false)
        val live = LiveWorkout(session, session.sport, false, device, this, { error("must not be asked") })
        live.start()
        val start = Clock.System.now().toEpochMilliseconds().toDouble()
        for (second in 1..1_100) {
            live.onFix(start + second * 1000, second * 2.0 / 111_194.93, 18.0, 100.0, 2.0, 5.0)
            live.onTick(start + second * 1000)
        }
        val labels = device.recorded.filter { it.startsWith("step,") }.map { it.split(",")[3] }.filter { it.isNotEmpty() }
        assertEquals(Gear.entries.map { it.name } + Gear.entries.map { it.name }, labels)
        assertEquals("Get ready for double poling, 60 seconds. Find a flat stretch.", device.said[1])
        assertTrue("Double poling, 60 seconds." in device.said, device.said.toString())
    }

    @Test
    fun howItFeltIsSentEvenDuringAnUpload() = runTest {
        val outbox = Outbox(MemorySettings())
        val workout = WorkoutUpload(null, Sport.Run, "a", "b", 1.0, 2.0, emptyList(), emptyList())
        outbox.add("one", workout)
        val sent = mutableListOf<Int?>()
        assertNull(outbox.send { id, it ->
            if (sent.isEmpty()) outbox.add(id, workout.copy(effort = 7))
            sent += it.effort
        })
        assertEquals(listOf(null, 7), sent)
        assertTrue(outbox.waiting.isEmpty())
    }

    @Test
    fun sentWorkoutsStayOnThePhone() = runTest {
        val settings = MemorySettings()
        val workout = WorkoutUpload(null, Sport.Run, "2027-01-02T10:00:00Z", "b", 1.0, 2.0, emptyList(), emptyList())
        val outbox = Outbox(settings)
        outbox.add("old", workout)
        assertNull(outbox.send { _, _ -> })
        outbox.add("new", workout.copy(startedAt = "2027-01-03T10:00:00Z"))
        assertEquals(listOf("new" to false, "old" to true), Outbox(settings).saved().map { it.id to it.uploaded })
        outbox.add("old", workout.copy(effort = 5)) // sent again
        assertEquals(listOf(false, false), outbox.saved().map { it.uploaded })
        assertEquals(5, outbox.saved().last().workout.effort)
    }
}
