package coach

import kotlin.math.roundToInt

fun Gear.spoken(swedish: Boolean): String = when (this) {
    Gear.DoublePoling -> if (swedish) "Stakning" else "Double poling"
    Gear.KickDoublePoling -> if (swedish) "Stakning med frånskjut" else "Kick double poling"
    Gear.Diagonal -> if (swedish) "Diagonalåkning" else "Diagonal stride"
    Gear.Herringbone -> if (swedish) "Saxning" else "Herringbone"
    Gear.Glide -> if (swedish) "Glid" else "Glide"
}

/** The whole session, when every section is measured the same way. */
fun total(steps: List<Step>): Measure? {
    val type = steps.firstOrNull()?.end?.type ?: return null
    if (type == MeasureType.Lap || steps.any { it.end.type != type || it.end.value == null }) return null
    return Measure(type, steps.sumOf { it.end.value ?: 0.0 })
}

/** Built-in wording, used when the AI is late or out of reach. Never suggests stopping. */
class Phrases(private val swedish: Boolean) {
    private fun t(english: String, inSwedish: String) = if (swedish) inSwedish else english

    fun text(cue: Cue, sport: Sport): String {
        val parts = mutableListOf<String>()
        parts += split(cue, sport)
        when (cue.kind) {
            CueKind.Step -> cue.step?.let { parts += section(it) }
            CueKind.Finished -> parts += t("That was the last section. Well done.", "Det var sista delen. Bra jobbat.")
            CueKind.BackOnTarget -> parts += listOfNotNull(
                cue.heartRate?.let { t("Heart rate $it.", "Puls $it.") },
                t("Back on plan, hold it there.", "Tillbaka på planen, håll det där."),
            )
            CueKind.NoHeartRate -> parts += t(
                "I'm not getting your heart rate, so I can't judge your effort. Check that the watch is broadcasting.",
                "Jag får ingen puls, så jag kan inte bedöma din ansträngning. Kolla att klockan sänder puls.",
            )
            CueKind.Lap, CueKind.OffTarget -> {
                parts += advice(cue, sport)
                cue.remaining?.let { parts += t("${amount(it)} left.", "${amount(it)} kvar.") }
            }
        }
        return parts.filter { it.isNotEmpty() }.joinToString(" ")
    }

    /** Reads out the plan at the start, so nobody has to look at the phone. The first section follows by itself. */
    fun overview(session: Session): String {
        val steps = session.steps
        if (steps.size < 2) return ""
        val total = total(steps)?.let { ", ${amount(it)}" }.orEmpty()
        val parts = if (steps.size > 5) t("${steps.size} parts.", "${steps.size} delar.")
        else steps.mapIndexed { index, step ->
            val length = step.end.value?.let { " ${amount(step.end)}" }.orEmpty()
            (if (index == 0) t("First ", "Först ") else t("then ", "sedan ")) + step.name.replaceFirstChar(Char::lowercase) + length
        }.joinToString(", ") + "."
        return "${session.title}$total. $parts"
    }

    fun heartRateFound(bpm: Int) = t("I have your heart rate, $bpm.", "Jag har din puls, $bpm.")

    /** The facts behind the verdict, for the AI. */
    fun reason(cue: Cue): String {
        val step = cue.step
        return listOfNotNull(
            cue.heartRate?.let { "heart rate $it" + (step?.hr?.let { t -> ", target ${range(t) { v -> "${v.roundToInt()}" }}" } ?: "") },
            cue.pace?.let { "pace ${formatPace(it)}" + (step?.pace?.let { t -> ", target ${range(t) { v -> formatPace(v.roundToInt()) }}" } ?: "") },
        ).joinToString("; ").ifEmpty {
            if (cue.kind == CueKind.Finished) "the last section is done" else "the next section starts"
        }
    }

    /** "4 km, 5:42.", or nothing when no lap ended. */
    fun split(cue: Cue, sport: Sport): String {
        val lap = cue.lap ?: return ""
        val km = cue.totalM / 1000
        val whole = km.roundToInt()
        val automatic = lap.distanceM == 1_000.0 || lap.distanceM == 5_000.0
        val place = if (automatic && whole > 0) "$whole km" else t("Lap ${lap.index}", "Varv ${lap.index}")
        val pace = lap.paceSKm ?: return "$place."
        return if (sport == Sport.Ride) "$place, ${(3600 / pace).roundToInt()} km/h." else "$place, ${formatPace(pace.roundToInt())}."
    }

    private fun advice(cue: Cue, sport: Sport): String {
        val bpm = cue.heartRate
        val max = cue.step?.hr?.max
        val min = cue.step?.hr?.min
        val fact = when {
            bpm == null -> ""
            max != null && (bpm > max || cue.verdict == Verdict.Ease && bpm >= max) -> t("Heart rate $bpm, a bit high.", "Puls $bpm, lite högt.")
            cue.verdict == Verdict.Push && min != null && bpm < min -> t("Heart rate $bpm, a bit low.", "Puls $bpm, lite lågt.")
            else -> t("Heart rate $bpm.", "Puls $bpm.")
        }
        val action = when (cue.verdict) {
            Verdict.Keep -> t("Right on plan, keep going like this.", "Precis enligt plan, fortsätt så här.")
            Verdict.Ease -> if (sport == Sport.ClassicSki) t("Ease off, with an easier technique and the same rhythm.", "Lätta lite, välj en lättare teknik i samma rytm.")
            else t("Ease off a little.", "Lätta lite.")
            Verdict.Push -> t("Push a little more.", "Öka lite.")
            Verdict.Rest, Verdict.Next, null -> ""
        }
        return "$fact $action".trim()
    }

    private fun section(step: Step): String {
        val end = step.end.value?.let { ", ${amount(step.end)}" } ?: t(", until you press lap", ", tills du trycker på varv")
        val target = when {
            step.rest -> ""
            step.hr != null -> t(", heart rate ", ", puls ") + range(step.hr) { "${it.roundToInt()}" }
            step.pace != null -> t(", pace ", ", tempo ") + range(step.pace) { formatPace(it.roundToInt()) }
            else -> ""
        }
        val gear = step.gear?.spoken(swedish)?.takeIf { it != step.name }?.let { " $it." }.orEmpty()
        return "${step.name}$end$target.$gear ${step.cue}".trim()
    }

    private fun range(target: Target, show: (Double) -> String): String = when {
        target.min != null && target.max != null -> "${show(target.min)} ${t("to", "till")} ${show(target.max)}"
        target.max != null -> t("at most ", "högst ") + show(target.max)
        target.min != null -> t("at least ", "minst ") + show(target.min)
        else -> ""
    }

    private fun amount(measure: Measure): String {
        val value = measure.value ?: return ""
        if (measure.type == MeasureType.Distance) {
            if (value < 1_000) return "${((value / 50).roundToInt() * 50).coerceAtLeast(50)} ${t("metres", "meter")}"
            val tenths = (value / 100).roundToInt()
            val number = if (tenths % 10 == 0) "${tenths / 10}" else "${tenths / 10}${t(".", ",")}${tenths % 10}"
            return "$number ${t(if (tenths == 10) "kilometre" else "kilometres", "kilometer")}"
        }
        if (value < 90) return "${((value / 5).roundToInt() * 5).coerceAtLeast(5)} ${t("seconds", "sekunder")}"
        val minutes = (value / 60).roundToInt()
        return "$minutes ${t(if (minutes == 1) "minute" else "minutes", if (minutes == 1) "minut" else "minuter")}"
    }
}
