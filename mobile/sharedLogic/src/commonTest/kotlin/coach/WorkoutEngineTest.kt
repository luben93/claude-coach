package coach

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Replays a made-up workout one second at a time. */
private class Athlete(sport: Sport, vararg steps: Step) {
    val engine = WorkoutEngine(sport, steps.toList(), 0.0)
    val cues = engine.start().toMutableList()
    var time = 0.0
    private var metres = 0.0
    private var altitude = 100.0

    fun go(seconds: Int, speed: Double, bpm: Int? = null, slope: Double = 0.0, gps: Boolean = true) = repeat(seconds) {
        time += 1
        metres += speed
        altitude += speed * slope
        if (gps) cues += engine.onFix(Fix(time, metres / 111_194.93, 18.0, altitude, speed, 5.0))
        if (bpm != null) cues += engine.onHeartRate(time, bpm)
        cues += engine.onTick(time)
    }

    fun stand(seconds: Int, bpm: Int? = null) = go(seconds, 0.0, bpm)
    fun of(kind: CueKind) = cues.filter { it.kind == kind }
}

class WorkoutEngineTest {
    private fun metres(value: Int) = Measure(MeasureType.Distance, value.toDouble())
    private fun seconds(value: Int) = Measure(MeasureType.Time, value.toDouble())
    private val threshold = Step("Threshold", metres(5_000), hr = Target(150.0, 160.0))

    @Test
    fun speaksEveryKilometreWithTheSplit() {
        val a = Athlete(Sport.Run)
        a.go(1_050, 2.5, 140)
        val laps = a.of(CueKind.Lap)
        assertEquals(2, laps.size)
        assertEquals(400.0, laps[0].lap!!.paceSKm!!, 2.0)
        assertEquals("1 km, 6:41.", Phrases(false).text(laps[0], Sport.Run).substringBefore(" Heart"))
        assertEquals(2_625.0, a.engine.state().distanceM, 5.0)
    }

    @Test
    fun aStopIsNeitherMovingTimeNorOnTarget() {
        val a = Athlete(Sport.Run, threshold)
        a.go(200, 3.0, 170)
        assertEquals(Verdict.Ease, a.engine.state().verdict)
        a.stand(60, 155) // heart rate falls into the target range at a road crossing
        assertTrue(a.engine.state().stopped)
        assertNull(a.engine.state().verdict)
        a.go(50, 3.0, 155)
        assertNull(a.engine.state().verdict, "the first minute after a stop doesn't count")
        a.go(40, 3.0, 155)
        assertEquals(Verdict.Keep, a.engine.state().verdict)
        assertEquals(290.0, a.engine.state().movingS, 3.0)
    }

    @Test
    fun theNextSessionIsTheFirstOneNotDoneYet() {
        fun session(date: String) = Session(date, date, Sport.Run, "Run")
        val plan = listOf(session("2027-01-05"), session("2027-01-03"), session("2027-01-01"))
        assertEquals("2027-01-03", plan.upNext("2027-01-02", emptySet())?.id)
        assertEquals("2027-01-05", plan.upNext("2027-01-02", setOf("2027-01-03"))?.id)
        assertNull(plan.upNext("2027-01-06", emptySet()))
    }

    @Test
    fun saysWhenACorrectionWorked() {
        val a = Athlete(Sport.Run, threshold)
        a.go(150, 3.0, 163)
        assertEquals(Verdict.Ease, a.of(CueKind.OffTarget).single().verdict)
        a.go(150, 3.0, 155)
        val said = Phrases(false).text(a.of(CueKind.BackOnTarget).single(), Sport.Run)
        assertTrue(said.matches(Regex("Heart rate 15\\d\\. Back on plan, hold it there\\.")), said)
    }

    @Test
    fun speaksUpSoonerWhenFarAboveTheTarget() {
        fun firstEase(bpm: Int) = Athlete(Sport.Run, threshold).run { go(200, 3.0, bpm); of(CueKind.OffTarget).first().time }
        assertEquals(20.0, firstEase(162) - firstEase(175), 1.0)
    }

    @Test
    fun saysThatItCantHearTheHeartRate() {
        val a = Athlete(Sport.Run, threshold)
        a.go(300, 3.0)
        assertEquals(1, a.of(CueKind.NoHeartRate).size)
        assertTrue(a.of(CueKind.NoHeartRate).single().time in 30.0..35.0)
        val standing = Athlete(Sport.Run, threshold)
        standing.stand(60)
        assertEquals(1, standing.of(CueKind.NoHeartRate).size, "also before setting off")
        val free = Athlete(Sport.Run)
        free.go(300, 3.0)
        assertTrue(free.of(CueKind.NoHeartRate).isEmpty(), "nothing to judge without a plan")
    }

    @Test
    fun staysQuietWhileStandingStill() {
        val a = Athlete(Sport.Run, threshold)
        a.go(100, 3.0, 155)
        val before = a.cues.size
        a.stand(300, 90)
        assertEquals(before, a.cues.size)
    }

    @Test
    fun aRoadCrossingDoesNotUseUpAnInterval() {
        val a = Athlete(Sport.Run, Step("Fast", seconds(120)), Step("Easy", seconds(60)))
        a.go(60, 4.0)
        a.stand(90)
        assertEquals("Fast", a.engine.state().step?.name)
        a.go(65, 4.0)
        assertEquals("Easy", a.engine.state().step?.name)
    }

    @Test
    fun aPlannedRestIsSpentStandingStill() {
        val a = Athlete(Sport.Run, Step("Rest", seconds(60), rest = true), Step("Fast", metres(400)))
        assertEquals(Verdict.Rest, a.cues.single().verdict)
        a.stand(62, 120)
        assertEquals("Fast", a.engine.state().step?.name)
        assertEquals(Verdict.Next, a.cues.last().verdict)
    }

    @Test
    fun correctsAfterAWhileOffTargetButDoesNotNag() {
        val a = Athlete(Sport.ClassicSki, threshold)
        a.go(100, 3.0, 163)
        assertEquals(0, a.of(CueKind.OffTarget).size)
        a.go(20, 3.0, 163)
        assertEquals(listOf<Verdict?>(Verdict.Ease), a.of(CueKind.OffTarget).map { it.verdict })
        a.go(100, 3.0, 163)
        assertEquals(1, a.of(CueKind.OffTarget).size)
    }

    @Test
    fun doesNotAskForMoreDownhill() {
        val a = Athlete(Sport.ClassicSki, threshold)
        a.go(200, 6.0, 120, slope = -0.06)
        assertNull(a.engine.state().verdict)
        assertEquals(0, a.of(CueKind.OffTarget).size)
        a.go(60, 3.0, 120)
        assertEquals(Verdict.Push, a.engine.state().verdict)
    }

    @Test
    fun paceLeadsWhenRunningUnlessHeartRateIsTooHigh() {
        val step = Step("Tempo", metres(5_000), hr = Target(max = 165.0), pace = Target(290.0, 310.0))
        val slow = 1000 / 330.0
        assertEquals(Verdict.Push, Athlete(Sport.Run, step).apply { go(120, slow, 150) }.engine.state().verdict)
        assertEquals(Verdict.Keep, Athlete(Sport.Run, step).apply { go(120, slow, 164) }.engine.state().verdict)
        assertEquals(Verdict.Ease, Athlete(Sport.Run, step).apply { go(120, slow, 170) }.engine.state().verdict)
        assertEquals(Verdict.Ease, Athlete(Sport.Run, step).apply { go(120, 1000 / 270.0, 150) }.engine.state().verdict)
    }

    @Test
    fun paceIsIgnoredOnSkisWhenThereIsAHeartRateTarget() {
        val step = threshold.copy(pace = Target(200.0, 220.0))
        assertEquals(Verdict.Keep, Athlete(Sport.ClassicSki, step).apply { go(120, 2.0, 155) }.engine.state().verdict)
    }

    @Test
    fun hasNoOpinionWithoutHeartRate() {
        val a = Athlete(Sport.ClassicSki, threshold)
        a.go(200, 3.0, 155)
        assertEquals(Verdict.Keep, a.engine.state().verdict)
        a.go(140, 3.0)
        assertNull(a.engine.state().verdict)
        assertNull(a.engine.state().heartRate)
        val lap = a.of(CueKind.Lap).single()
        assertNull(lap.verdict)
        assertEquals("1 km, 5:34. 4 kilometres left.", Phrases(false).text(lap, Sport.ClassicSki))
    }

    @Test
    fun keepsTheDistanceAcrossLostGps() {
        val a = Athlete(Sport.Run)
        a.go(100, 3.0)
        a.go(60, 3.0, gps = false)
        a.go(10, 3.0)
        val state = a.engine.state()
        assertEquals(507.0, state.distanceM, 5.0)
        assertEquals(170.0, state.movingS, 2.0)
        assertFalse(state.stopped)
    }

    @Test
    fun timedSectionsEndWithoutGps() {
        val a = Athlete(Sport.Run, Step("Warm up", seconds(60)), threshold)
        a.go(61, 0.0, gps = false)
        assertEquals("Threshold", a.engine.state().step?.name)
    }

    @Test
    fun aLapEndingWithTheSectionIsOneCue() {
        val a = Athlete(Sport.Run, Step("Warm up", metres(1_000)), threshold)
        a.go(340, 3.0, 130)
        val cue = a.cues.drop(1).single()
        assertEquals(CueKind.Step, cue.kind)
        assertNotNull(cue.lap)
        assertEquals("1 km, 5:34. Threshold, 5 kilometres, heart rate 150 to 160.", Phrases(false).text(cue, Sport.Run))
    }

    @Test
    fun theLapButtonEndsAnOpenSection() {
        val a = Athlete(Sport.Run, Step("Warm up", Measure(MeasureType.Lap)), Step("Fast", metres(200)))
        a.go(100, 3.0)
        a.cues += a.engine.onLapButton(a.time)
        assertEquals("Fast", a.engine.state().step?.name)
        a.go(70, 3.0)
        assertEquals(CueKind.Finished, a.cues.last().kind)
        assertNull(a.engine.state().step)
    }

    @Test
    fun aPauseCountsForNothing() {
        val a = Athlete(Sport.Run)
        a.go(100, 3.0)
        a.engine.pause(a.time)
        a.go(300, 3.0, 100) // riding home on the bus
        a.engine.resume(a.time)
        a.go(100, 3.0)
        assertEquals(597.0, a.engine.state().distanceM, 8.0)
        assertEquals(200.0, a.engine.state().movingS, 2.0)
    }

    @Test
    fun finishKeepsTheLastPartOfALap() {
        val a = Athlete(Sport.Run)
        a.go(500, 3.0, 150)
        val laps = a.engine.finish(a.time)
        assertEquals(2, laps.size)
        assertEquals(497.0, laps[1].distanceM, 5.0)
        assertEquals(150.0, laps[1].avgHr!!, 0.1)
    }

    @Test
    fun speaksSwedish() {
        val cue = Cue(0.0, CueKind.OffTarget, Verdict.Ease, heartRate = 168, step = threshold, remaining = metres(1_500))
        assertEquals(
            "Puls 168, lite högt. Lätta lite, välj en lättare teknik i samma rytm. 1,5 kilometer kvar.",
            Phrases(true).text(cue, Sport.ClassicSki),
        )
    }

    @Test
    fun lostGpsNeverCountsAsOnTarget() {
        val a = Athlete(Sport.Run, threshold)
        a.go(100, 3.0, 155)
        assertEquals(Verdict.Keep, a.engine.state().verdict)
        a.go(60, 0.0, 155, gps = false) // could be standing still in a tunnel
        assertNull(a.engine.state().verdict)
        assertEquals(0, a.of(CueKind.OffTarget).size)
    }

    @Test
    fun aJumpyPositionWithoutSpeedIsNotMovement() {
        val engine = WorkoutEngine(Sport.Run, listOf(threshold), 0.0)
        for (second in 1..120) {
            engine.onFix(Fix(second.toDouble(), (second % 2) * 12 / 111_194.93, 18.0, 100.0, -1.0, 20.0))
            engine.onHeartRate(second.toDouble(), 155)
        }
        assertEquals(0.0, engine.state().distanceM)
        assertNull(engine.state().verdict)
    }

    @Test
    fun aJumpInPositionIsNotDistance() {
        val engine = WorkoutEngine(Sport.Run, emptyList(), 0.0)
        engine.onFix(Fix(1.0, 0.0, 18.0, 100.0, 3.0, 20.0))
        val cues = (2..11).flatMap { engine.onFix(Fix(it.toDouble(), (900 + it * 3) / 111_194.93, 18.0, 100.0, 3.0, 5.0)) }
        assertEquals(27.0, engine.state().distanceM, 1.0)
        assertTrue(cues.isEmpty())
    }

    @Test
    fun wobblingAltitudeIsNotClimbing() {
        val flat = Athlete(Sport.Run)
        repeat(200) { flat.go(1, 3.0, slope = 0.3); flat.go(1, 3.0, slope = -0.3) }
        assertEquals(0.0, flat.of(CueKind.Lap).first().lap!!.ascentM)

        val hill = Athlete(Sport.Run)
        hill.go(400, 3.0, slope = 0.05)
        assertEquals(50.0, hill.of(CueKind.Lap).first().lap!!.ascentM!!, 3.5)
    }
}
