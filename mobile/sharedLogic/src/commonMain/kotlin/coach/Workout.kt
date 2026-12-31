package coach

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Same shapes as app/models.py on the server. Metres, seconds, seconds per km, beats per minute.

@Serializable
enum class Sport {
    @SerialName("run") Run,
    @SerialName("classic_ski") ClassicSki,
    @SerialName("ride") Ride,
}

@Serializable
enum class Gear {
    @SerialName("double_poling") DoublePoling,
    @SerialName("kick_double_poling") KickDoublePoling,
    @SerialName("diagonal") Diagonal,
    @SerialName("herringbone") Herringbone,
    @SerialName("glide") Glide,
}

@Serializable
enum class MeasureType {
    @SerialName("distance") Distance,
    @SerialName("time") Time,
    @SerialName("lap") Lap,
}

@Serializable
enum class Verdict {
    @SerialName("keep") Keep,
    @SerialName("ease") Ease,
    @SerialName("push") Push,
    @SerialName("next") Next,
    @SerialName("rest") Rest,
}

@Serializable
data class Measure(val type: MeasureType, val value: Double? = null)

/** For pace, [min] is the fastest allowed and [max] the slowest. */
@Serializable
data class Target(val min: Double? = null, val max: Double? = null)

@Serializable
data class Step(
    val name: String,
    val end: Measure,
    val hr: Target? = null,
    val pace: Target? = null,
    val gear: Gear? = null,
    val rest: Boolean = false,
    /** Written by the coach beforehand, so cues sound like a coach without signal too. */
    val cue: String = "",
)

@Serializable
data class Session(
    val id: String? = null,
    val date: String,
    val sport: Sport,
    val title: String,
    val notes: String? = null,
    val steps: List<Step> = emptyList(),
)

/** What to train next: the first planned session that isn't in the past and hasn't been [done]. */
fun List<Session>.upNext(today: String, done: Set<String>): Session? =
    filter { it.date.take(10) >= today && it.id !in done }.minByOrNull { it.date }

/** Asks the coach for a session to do right now. The coach saves it on the server, where the app finds it. */
fun sessionRequest(sport: Sport?, today: String, planned: Session?): String {
    val what = when (sport) {
        Sport.Run -> "a run"
        Sport.ClassicSki -> "a classic ski session"
        Sport.Ride -> "a ride"
        null -> "my next session"
    }
    val now = if (sport == null) "" else " I want to train now, $today, so give it today's date and a new id."
    val rest = planned?.let { " The next one planned is \"${it.title}\" on ${it.date}: move or change it if this affects it." }.orEmpty()
    return "Plan $what.$now Look at my latest activities and workouts first, and adapt it to how tired I am and where I'm lacking the most." +
        "$rest Save it as a session with steps and heart rate targets, so the app can coach me through it. Tell me briefly why you chose it."
}

@Serializable
data class Lap(
    val index: Int,
    @SerialName("distance_m") val distanceM: Double,
    @SerialName("moving_s") val movingS: Double,
    @SerialName("stopped_s") val stoppedS: Double,
    @SerialName("avg_hr") val avgHr: Double? = null,
    @SerialName("max_hr") val maxHr: Double? = null,
    @SerialName("pace_s_km") val paceSKm: Double? = null,
    @SerialName("ascent_m") val ascentM: Double? = null,
)

@Serializable
enum class ToPlan {
    @SerialName("yes") Yes,
    @SerialName("partly") Partly,
    @SerialName("no") No,
    @SerialName("unplanned") Unplanned,
}

@Serializable
data class TechniquePart(
    val gear: Gear? = null,
    @SerialName("moving_s") val movingS: Double = 0.0,
    @SerialName("distance_m") val distanceM: Double = 0.0,
)

/** What the coach made of a workout. While a new one is made, the old text stays. */
@Serializable
data class Analysis(
    val status: String = "",
    @SerialName("to_plan") val toPlan: ToPlan? = null,
    val headline: String = "",
    /** Written to be read aloud. Not part of the list. */
    val spoken: String = "",
    val text: String = "",
    val techniques: List<TechniquePart> = emptyList(),
    /** The share of the distance where technique could be judged, 0 to 1. */
    @SerialName("technique_covers") val techniqueCovers: Double? = null,
    val error: String? = null,
) {
    val running get() = status == "running"
    val failed get() = status == "failed"
}

/** A workout as the server lists it. */
@Serializable
data class ServerWorkout(
    val id: String,
    val sport: Sport = Sport.Run,
    @SerialName("started_at") val startedAt: String = "",
    @SerialName("distance_m") val distanceM: Double = 0.0,
    @SerialName("moving_s") val movingS: Double = 0.0,
    val laps: List<Lap> = emptyList(),
    val analysis: Analysis? = null,
)

@Serializable
data class CueRequest(
    @SerialName("workout_id") val workoutId: String,
    @SerialName("session_id") val sessionId: String? = null,
    val sport: Sport,
    val language: String,
    val verdict: Verdict,
    val reason: String,
    val step: Step? = null,
    @SerialName("next_step") val nextStep: Step? = null,
    val remaining: Measure? = null,
    val lap: Lap,
)

@Serializable
data class SpokenCue(@SerialName("at_s") val atS: Double, val verdict: Verdict?, val text: String)

@Serializable
data class WorkoutUpload(
    @SerialName("session_id") val sessionId: String? = null,
    val sport: Sport,
    @SerialName("started_at") val startedAt: String,
    @SerialName("ended_at") val endedAt: String,
    @SerialName("distance_m") val distanceM: Double,
    @SerialName("moving_s") val movingS: Double,
    val laps: List<Lap>,
    val cues: List<SpokenCue>,
    /** How hard it felt, 1 to 10. */
    val effort: Int? = null,
    val note: String? = null,
)
