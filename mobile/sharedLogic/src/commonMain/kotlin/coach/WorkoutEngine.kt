package coach

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** One GPS reading. [time] is seconds on a clock that never jumps; [speed] is negative when unknown. */
data class Fix(
    val time: Double,
    val latitude: Double,
    val longitude: Double,
    val altitude: Double,
    val speed: Double,
    val accuracy: Double,
)

enum class CueKind { Step, Lap, OffTarget, BackOnTarget, NoHeartRate, Finished }

/** Something to say now. [verdict] is null when there is nothing to judge by, such as right after a stop. */
data class Cue(
    val time: Double,
    val kind: CueKind,
    val verdict: Verdict?,
    val heartRate: Int? = null,
    val pace: Int? = null,
    val lap: Lap? = null,
    val step: Step? = null,
    val next: Step? = null,
    val remaining: Measure? = null,
    val totalM: Double = 0.0,
)

data class LiveState(
    val distanceM: Double = 0.0,
    val movingS: Double = 0.0,
    val stopped: Boolean = false,
    val paused: Boolean = false,
    val heartRate: Int? = null,
    val pace: Int? = null,
    val lap: Int = 1,
    val step: Step? = null,
    val stepNumber: Int = 0,
    val stepCount: Int = 0,
    val next: Step? = null,
    val remaining: Measure? = null,
    val verdict: Verdict? = null,
)

/**
 * Follows a workout and decides what to say and when. Everything it needs is on the phone, so it works
 * without signal, and the AI only ever words what was decided here.
 *
 * Stops: they count as neither moving time nor "on target". Heart rate is ignored while standing still
 * and for a minute afterwards, because it drops then whatever the session is.
 */
class WorkoutEngine(private val sport: Sport, private val steps: List<Step>, private val startTime: Double) {
    private class Counter {
        var distance = 0.0
        var moving = 0.0
        var stopped = 0.0
        val elapsed get() = moving + stopped
    }

    private val total = Counter()
    private var lap = Counter()
    private var part = Counter() // the current step
    private var lapAscent = 0.0
    private var climbFrom: Double? = null // altitude that the next climb is measured from
    private val lapBeats = mutableListOf<Int>()
    private val finishedLaps = mutableListOf<Lap>()

    private var now = startTime
    private var paused = false
    private var stopped = false
    private var slowSince: Double? = null
    private var lastFix: Fix? = null

    private var stepIndex = 0
    private var heartRate: Int? = null
    private var heartRateAt = Double.NEGATIVE_INFINITY
    private var heartRateCountsFrom = startTime + SETTLE_HEART_RATE
    private val beats = ArrayDeque<Pair<Double, Int>>()

    private class Point(val time: Double, val distance: Double, val altitude: Double)
    private val track = ArrayDeque<Point>()

    private var offTarget: Verdict? = null
    private var offTargetSince = 0.0
    private var correctedAt = Double.NEGATIVE_INFINITY
    /** A correction was spoken and the athlete hasn't heard yet that it worked. */
    private var correcting = false
    private var onTargetSince: Double? = null
    private var missingSince = startTime
    private var saidMissingAt = Double.NEGATIVE_INFINITY
    private var spokeAt = Double.NEGATIVE_INFINITY

    private val step get() = steps.getOrNull(stepIndex)
    val laps: List<Lap> get() = finishedLaps

    /** Announces the first section. */
    fun start(): List<Cue> = if (step == null) emptyList() else listOf(said(cue(CueKind.Step, sectionVerdict())))

    fun onFix(fix: Fix): List<Cue> {
        if (paused || fix.accuracy !in 0.0..MAX_ACCURACY) return emptyList()
        val last = lastFix
        if (last != null && fix.time <= last.time) return emptyList()
        val gap = if (last == null) 0.0 else fix.time - last.time
        val moved = if (last == null) 0.0 else metresBetween(last, fix)
        // Faster than anyone goes: the position was corrected, which happens just after the start.
        val travelled = if (moved > topSpeed * gap + fix.accuracy) 0.0 else moved
        // Without a speed, a poor position that jumps around looks like movement.
        if (last != null && fix.speed < 0 && (gap <= GPS_LOST || travelled < 2 * fix.accuracy)) return emptyList()
        lastFix = fix
        val speed = when {
            gap > GPS_LOST -> travelled / gap // the reading says nothing about the time without GPS
            fix.speed >= 0 -> fix.speed
            gap > 0 -> travelled / gap
            else -> 0.0
        }
        noticeStops(speed < stopSpeed, fix.time)
        advance(fix.time)
        if (!stopped) {
            for (counter in listOf(total, lap, part)) counter.distance += travelled
            addClimb(fix.altitude)
            track.addLast(Point(fix.time, total.distance, fix.altitude))
            while (fix.time - track.first().time > WINDOW) track.removeFirst()
        }
        return decide()
    }

    fun onHeartRate(time: Double, bpm: Int): List<Cue> {
        if (bpm !in 30..240) return emptyList()
        advance(time)
        heartRate = bpm
        heartRateAt = now
        if (paused || stopped) return emptyList()
        lapBeats += bpm
        if (now >= heartRateCountsFrom) beats.addLast(now to bpm)
        return decide()
    }

    /** Call about once a second, so time-based sections also end without GPS. */
    fun onTick(time: Double): List<Cue> {
        advance(time)
        return if (paused) emptyList() else decide()
    }

    fun onLapButton(time: Double): List<Cue> {
        if (paused) return emptyList()
        advance(time)
        val done = closeLap(lap.distance)
        return if (step?.end?.type == MeasureType.Lap) nextStep(done) else listOf(lapCue(done))
    }

    fun pause(time: Double) {
        advance(time)
        paused = true
        forgetTrend()
    }

    fun resume(time: Double) {
        now = maxOf(now, time)
        paused = false
        lastFix = null // whatever was travelled during the pause doesn't count
        slowSince = null
        stopped = false
        heartRateCountsFrom = now + SETTLE_HEART_RATE
    }

    /** All laps, including the unfinished one. */
    fun finish(time: Double): List<Lap> {
        if (!paused) advance(time)
        if (lap.distance >= 10 || lap.moving >= 10) closeLap(lap.distance)
        return laps
    }

    fun state() = LiveState(
        distanceM = total.distance,
        movingS = total.moving,
        stopped = stopped,
        paused = paused,
        heartRate = heartRate.takeIf { now - heartRateAt <= HEART_RATE_LOST },
        pace = recentPace()?.toInt(),
        lap = finishedLaps.size + 1,
        step = step,
        stepNumber = if (step == null) 0 else stepIndex + 1,
        stepCount = steps.size,
        next = steps.getOrNull(stepIndex + 1),
        remaining = remaining(),
        verdict = judge(),
    )

    // --- time, stops ---------------------------------------------------------------------------------

    private fun advance(time: Double) {
        val passed = time - now
        if (passed <= 0) return
        now = time
        if (paused) return
        for (counter in listOf(total, lap, part)) {
            if (stopped) counter.stopped += passed else counter.moving += passed
        }
        while (beats.isNotEmpty() && now - beats.first().first > WINDOW) beats.removeFirst()
    }

    private fun noticeStops(slow: Boolean, time: Double) {
        if (!slow) {
            slowSince = null
            if (stopped) {
                stopped = false
                advanceStopped(time)
                heartRateCountsFrom = time + SETTLE_HEART_RATE
            }
            return
        }
        val since = slowSince ?: time.also { slowSince = it }
        if (!stopped && time - since >= STOP_AFTER) {
            advance(time)
            stopped = true
            // The seconds it took to be sure were part of the stop.
            for (counter in listOf(total, lap, part)) {
                val moved = minOf(time - since, counter.moving)
                counter.moving -= moved
                counter.stopped += moved
            }
            forgetTrend()
        }
    }

    /** The time up to the first moving fix still belongs to the stop. */
    private fun advanceStopped(time: Double) {
        val passed = time - now
        if (passed <= 0) return
        now = time
        for (counter in listOf(total, lap, part)) counter.stopped += passed
    }

    private fun forgetTrend() {
        beats.clear()
        track.clear()
        offTarget = null
        onTargetSince = null
    }

    // --- deciding ------------------------------------------------------------------------------------

    private fun decide(): List<Cue> {
        val done = if (lap.distance >= lapLength) closeLap(lapLength) else null
        if (stepIsOver()) return nextStep(done)
        if (done != null) return listOf(lapCue(done))
        return listOfNotNull(correction() ?: praise() ?: missingHeartRate())
    }

    private fun stepIsOver(): Boolean {
        val current = step ?: return false
        val goal = current.end.value ?: return false
        return when (current.end.type) {
            MeasureType.Distance -> part.distance >= goal
            MeasureType.Time -> stepTime(current) >= goal
            MeasureType.Lap -> false
        }
    }

    /** Waiting at a road crossing must not use up an interval, but a rest is spent standing still. */
    private fun stepTime(step: Step) = if (step.rest) part.elapsed else part.moving

    private fun nextStep(done: Lap?): List<Cue> {
        val over = step
        val goal = over?.end?.value
        val extra = if (over?.end?.type == MeasureType.Distance && goal != null) part.distance - goal else 0.0
        part = Counter().also { it.distance = extra }
        stepIndex++
        correcting = false
        forgetTrend()
        heartRateCountsFrom = maxOf(heartRateCountsFrom, now + SETTLE_HEART_RATE)
        val kind = if (step == null) CueKind.Finished else CueKind.Step
        return listOf(said(cue(kind, sectionVerdict(), done)))
    }

    private fun sectionVerdict() = if (step?.rest == true) Verdict.Rest else Verdict.Next

    private fun lapCue(done: Lap): Cue {
        val verdict = judge()
        if (verdict == Verdict.Ease || verdict == Verdict.Push) correctedAt = now
        if (verdict != null) correcting = verdict != Verdict.Keep
        return said(cue(CueKind.Lap, verdict, done))
    }

    /** Speaks up between laps only after a while off target, and not again too soon. */
    private fun correction(): Cue? {
        val verdict = judge()?.takeIf { it == Verdict.Ease || it == Verdict.Push }
        if (verdict != offTarget) {
            offTarget = verdict
            offTargetSince = now
        }
        if (verdict == null || now - offTargetSince < (if (farAbove()) FAR_ABOVE_FOR else OFF_TARGET_FOR)) return null
        if (now - correctedAt < REPEAT_AFTER || now - spokeAt < QUIET_AFTER_CUE) return null
        correctedAt = now
        correcting = true
        return said(cue(CueKind.OffTarget, verdict))
    }

    /** Says once that a correction worked, so the athlete knows when to stop adjusting. */
    private fun praise(): Cue? {
        if (judge() != Verdict.Keep) {
            onTargetSince = null
            return null
        }
        val since = onTargetSince ?: now.also { onTargetSince = it }
        if (!correcting || now - since < ENOUGH || now - spokeAt < QUIET_AFTER_CUE) return null
        correcting = false
        return said(cue(CueKind.BackOnTarget, Verdict.Keep))
    }

    /** Without this, a coach that can't judge the effort sounds just like one that is satisfied. */
    private fun missingHeartRate(): Cue? {
        // At the start it's said sooner and also while standing still, because then it's easy to fix.
        val neverHeard = heartRateAt == Double.NEGATIVE_INFINITY
        if (step?.hr == null || step?.rest == true || (stopped && !neverHeard) || now - heartRateAt <= HEART_RATE_LOST) {
            missingSince = now
            return null
        }
        if (now - missingSince < (if (neverHeard) NEVER_HEARD_FOR else MISSING_FOR) || now - saidMissingAt < REPEAT_MISSING || now - spokeAt < QUIET_AFTER_CUE) return null
        saidMissingAt = now
        return said(cue(CueKind.NoHeartRate, null))
    }

    /** Heart rate lags behind the effort, so well above the target there's no point in waiting to be sure. */
    private fun farAbove(): Boolean {
        val max = step?.hr?.max ?: return false
        return (recentHeartRate() ?: return false) >= max + FAR_ABOVE
    }

    private fun judge(): Verdict? {
        val current = step ?: return null
        if (current.rest) return Verdict.Rest
        if (stopped || paused) return null
        // Without GPS there's no telling whether the athlete is standing still.
        if (track.isEmpty() || now - track.last().time > GPS_LOST) return null
        val bpm = recentHeartRate()
        val pace = recentPace()
        val hrTarget = current.hr
        // Snow and hills make pace a poor guide on skis, so there it only counts without a heart rate target.
        val paceTarget = current.pace.takeIf { sport != Sport.ClassicSki || hrTarget == null }

        val hrMax = hrTarget?.max
        if (bpm != null && hrMax != null && bpm > hrMax) return Verdict.Ease
        if (paceTarget != null && pace != null) {
            val nearMax = bpm != null && hrMax != null && bpm > hrMax - 3
            return when {
                paceTarget.min != null && pace < paceTarget.min -> Verdict.Ease
                paceTarget.max != null && pace > paceTarget.max && !nearMax && !climbing() -> Verdict.Push
                else -> Verdict.Keep
            }
        }
        if (bpm == null || hrTarget == null) return null
        if (hrTarget.min == null || bpm >= hrTarget.min) return Verdict.Keep
        return if (descending()) null else Verdict.Push // heart rate always drops downhill
    }

    private fun recentHeartRate(): Double? {
        if (beats.isEmpty() || now - beats.last().first > HEART_RATE_LOST) return null
        if (beats.last().first - beats.first().first < ENOUGH) return null
        return beats.sumOf { it.second }.toDouble() / beats.size
    }

    private fun recentPace(): Double? {
        if (track.isEmpty() || now - track.last().time > GPS_LOST) return null
        val seconds = track.last().time - track.first().time
        val metres = track.last().distance - track.first().distance
        return if (seconds < ENOUGH || metres < 10) null else seconds / metres * 1000
    }

    /** GPS altitude wobbles all the time, so only changes of a few metres count. */
    private fun addClimb(altitude: Double) {
        val change = altitude - (climbFrom ?: altitude.also { climbFrom = it })
        if (abs(change) < CLIMB_STEP) return
        lapAscent += change.coerceAtLeast(0.0)
        climbFrom = altitude
    }

    private fun slope(): Double {
        if (track.isEmpty()) return 0.0
        val metres = track.last().distance - track.first().distance
        return if (metres < 20) 0.0 else (track.last().altitude - track.first().altitude) / metres
    }

    private fun descending() = slope() < -0.03
    private fun climbing() = slope() > 0.03

    private fun remaining(): Measure? {
        val current = step ?: return null
        val goal = current.end.value ?: return null
        return when (current.end.type) {
            MeasureType.Distance -> Measure(MeasureType.Distance, (goal - part.distance).coerceAtLeast(0.0))
            MeasureType.Time -> Measure(MeasureType.Time, (goal - stepTime(current)).coerceAtLeast(0.0))
            MeasureType.Lap -> null
        }
    }

    // --- laps and cues -------------------------------------------------------------------------------

    private fun closeLap(distance: Double): Lap {
        val done = Lap(
            index = finishedLaps.size + 1,
            distanceM = distance,
            movingS = lap.moving,
            stoppedS = lap.stopped,
            avgHr = if (lapBeats.isEmpty()) null else lapBeats.average(),
            maxHr = lapBeats.maxOrNull()?.toDouble(),
            paceSKm = if (lap.distance < 10) null else lap.moving / lap.distance * 1000,
            ascentM = lapAscent,
        )
        finishedLaps += done
        val extra = lap.distance - distance
        lap = Counter().also { it.distance = extra }
        lapAscent = 0.0
        lapBeats.clear()
        return done
    }

    private fun cue(kind: CueKind, verdict: Verdict?, done: Lap? = null) = Cue(
        now, kind, verdict,
        heartRate = recentHeartRate()?.toInt(),
        pace = recentPace()?.toInt(),
        lap = done,
        step = step,
        next = steps.getOrNull(stepIndex + 1),
        remaining = remaining(),
        totalM = total.distance,
    )

    private fun said(cue: Cue) = cue.also { spokeAt = now }

    /** The lap so far, for cues that don't end one. */
    fun currentLap() = Lap(
        finishedLaps.size + 1, lap.distance, lap.moving, lap.stopped,
        avgHr = if (lapBeats.isEmpty()) null else lapBeats.average(),
    )

    private val lapLength = if (sport == Sport.Ride) 5_000.0 else 1_000.0
    private val topSpeed = if (sport == Sport.Ride) 30.0 else 20.0
    private val stopSpeed = if (sport == Sport.Ride) 1.0 else 0.6

    private companion object {
        const val MAX_ACCURACY = 30.0
        const val GPS_LOST = 10.0
        const val HEART_RATE_LOST = 10.0
        const val STOP_AFTER = 4.0
        const val SETTLE_HEART_RATE = 60.0
        const val WINDOW = 30.0
        const val CLIMB_STEP = 3.0
        const val ENOUGH = 15.0
        const val OFF_TARGET_FOR = 30.0
        const val FAR_ABOVE = 5.0
        const val FAR_ABOVE_FOR = 10.0
        const val MISSING_FOR = 60.0
        const val NEVER_HEARD_FOR = 30.0
        const val REPEAT_MISSING = 600.0
        const val REPEAT_AFTER = 120.0
        const val QUIET_AFTER_CUE = 20.0
    }
}

internal fun metresBetween(a: Fix, b: Fix): Double {
    fun radians(degrees: Double) = degrees * PI / 180
    val h = sin(radians(b.latitude - a.latitude) / 2).pow(2) +
        cos(radians(a.latitude)) * cos(radians(b.latitude)) * sin(radians(b.longitude - a.longitude) / 2).pow(2)
    return 2 * 6_371_000.0 * asin(sqrt(h))
}
