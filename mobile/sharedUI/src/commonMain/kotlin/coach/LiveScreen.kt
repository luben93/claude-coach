package coach

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

internal val Sport.title get() = when (this) {
    Sport.Run -> "Run"
    Sport.ClassicSki -> "Classic ski"
    Sport.Ride -> "Ride"
}

/** One tap starts the coach's next session. The voice explains the rest, so the phone can be put away. */
@Composable
fun NextSession(model: AppModel, onAsk: () -> Unit) {
    val next = model.next
    if (next == null) {
        if (model.server != null) Panel("No session planned yet") {
            Button({ model.askForSession(null); onAsk() }, Modifier.fillMaxWidth().heightIn(min = 72.dp)) { Text("Plan my next session") }
        }
        return
    }
    val length = total(next.steps)?.let { " · ${amount(it)}" }.orEmpty()
    Panel(next.title) {
        Text(model.whenPlanned(next).replaceFirstChar(Char::uppercase) + length, style = MaterialTheme.typography.bodyMedium)
        Button({ model.startWorkout(next, next.sport) }, Modifier.fillMaxWidth().heightIn(min = 96.dp)) {
            Text("START", style = MaterialTheme.typography.headlineMedium)
        }
        Text(
            "Heart rate: " + (model.heartRate?.let { "$it bpm" } ?: model.sensor.ifEmpty { "searching" }),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OtherWorkouts(model: AppModel, onAsk: () -> Unit) {
    if (model.server != null) {
        Panel("Training something else now?") {
            Text("The coach plans it for how tired you are and what you need most.", style = MaterialTheme.typography.bodyMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Sport.entries.forEach { sport ->
                    OutlinedButton({ model.askForSession(sport); onAsk() }) { Text("Plan: ${sport.title}") }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
    Panel("Without a plan") {
        Text("Only reads out your laps, without advice on effort.", style = MaterialTheme.typography.bodyMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Sport.entries.forEach { sport ->
                TextButton({ model.startWorkout(null, sport) }) { Text(sport.title) }
            }
        }
        TextButton(model::startCalibration) { Text("Teach it my ski technique") }
    }
}

@Composable
fun LiveScreen(workout: LiveWorkout, onFinish: () -> Unit, onDiscard: () -> Unit) {
    val screen by workout.state.collectAsState()
    val live = screen.live
    var confirming by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp), Arrangement.spacedBy(8.dp)) {
        // The buttons always stay on screen; with large text the numbers scroll instead.
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) { Numbers(workout, screen) }
        }
        Button(workout::lap, Modifier.fillMaxWidth().heightIn(min = 64.dp), enabled = !live.paused) { Text("LAP") }
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
            OutlinedButton(workout::pauseOrResume, Modifier.weight(1f).heightIn(min = 56.dp)) { Text(if (live.paused) "RESUME" else "PAUSE", maxLines = 1) }
            OutlinedButton({ confirming = true }, Modifier.weight(1f).heightIn(min = 56.dp)) { Text("FINISH", maxLines = 1) }
        }
    }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("Finish the workout?") },
            text = { Text("Save sends it to your coach. Discard throws it away.") },
            confirmButton = { TextButton({ confirming = false; onFinish() }) { Text("Save") } },
            dismissButton = {
                Row {
                    TextButton({ confirming = false; onDiscard() }) { Text("Discard", color = MaterialTheme.colorScheme.error) }
                    TextButton({ confirming = false }) { Text("Keep going") }
                }
            },
        )
    }
}

@Composable
private fun Numbers(workout: LiveWorkout, screen: LiveScreen) {
    val live = screen.live
    val step = live.step
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val huge = with(LocalDensity.current) { 104.dp.toSp() } // already large, so it doesn't follow the text size

    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Text(step?.name ?: workout.session?.title ?: workout.sport.title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            if (step != null) Text("${live.stepNumber} of ${live.stepCount}", color = quiet)
        }
        screen.problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(live.heartRate?.toString() ?: "–", fontSize = huge, lineHeight = huge)
        Text(
            if (live.heartRate == null) "Heart rate: ${screen.sensor.ifEmpty { "searching" }}"
            else step?.hr?.let { "target ${range(it) { v -> "${v.roundToInt()}" }}" } ?: "bpm",
            color = quiet,
            textAlign = TextAlign.Center,
        )
        Text(
            when {
                live.paused -> "PAUSED"
                live.stopped && step?.rest != true -> "STOPPED"
                else -> when (live.verdict) {
                    Verdict.Keep -> "KEEP GOING"
                    Verdict.Ease -> "EASE OFF"
                    Verdict.Push -> "PUSH"
                    Verdict.Rest -> "REST"
                    Verdict.Next, null -> ""
                }
            },
            Modifier.padding(top = 12.dp),
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.primary,
        )
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth()) {
            Number(kilometres(live.distanceM), "km", Modifier.weight(1f))
            Number(clock(live.movingS), "moving", Modifier.weight(1f))
            if (workout.sport == Sport.Ride) {
                Number(live.pace?.let { "${(3600.0 / it).roundToInt()}" } ?: "–", "km/h", Modifier.weight(1f))
            } else {
                Number(live.pace?.let(::formatPace) ?: "–", "min/km", Modifier.weight(1f))
            }
        }
        live.remaining?.let { Text("${amount(it)} left") }
        live.next?.let { Text("Next: ${describe(it)}", color = quiet, textAlign = TextAlign.Center) }
        if (screen.lastLine.isNotEmpty()) Text("“${screen.lastLine}”", color = quiet, textAlign = TextAlign.Center)
    }
}

/** Everything recorded with this phone. Tap one to see it, rate it or upload it again. */
@Composable
fun RecordedWorkouts(model: AppModel) {
    var all by remember { mutableStateOf(false) }
    Panel("Recorded workouts") {
        if (model.saved.isEmpty()) Text("Finished workouts are kept here.", style = MaterialTheme.typography.bodyMedium)
        model.saved.take(if (all) Int.MAX_VALUE else 3).forEach { entry ->
            Column(Modifier.fillMaxWidth().clickable { model.openWorkout(entry) }.padding(vertical = 8.dp)) {
                Text("${entry.workout.sport.title} · ${kilometres(entry.workout.distanceM)} km · ${clock(entry.workout.movingS)}")
                val status = when {
                    !entry.uploaded -> "not uploaded"
                    entry.id in model.recordings -> "full recording not uploaded"
                    else -> "uploaded"
                }
                Text(
                    "${ago(entry.workout.startedAt)} · $status", style = MaterialTheme.typography.bodySmall,
                    color = if (status == "uploaded") MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        if (!all && model.saved.size > 3) TextButton({ all = true }) { Text("Show all ${model.saved.size}") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SummaryScreen(workout: WorkoutUpload, uploadStatus: String, onUpload: () -> Unit, onClose: (effort: Int?, note: String) -> Unit) {
    var effort by remember { mutableStateOf(workout.effort) }
    var note by remember { mutableStateOf(workout.note.orEmpty()) }
    val focus = LocalFocusManager.current
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(workout.sport.title, style = MaterialTheme.typography.headlineMedium)
            Text(ago(workout.startedAt), style = MaterialTheme.typography.bodySmall)
            Panel {
                Row(Modifier.fillMaxWidth()) {
                    Number(kilometres(workout.distanceM), "km", Modifier.weight(1f))
                    Number(clock(workout.movingS), "moving", Modifier.weight(1f))
                }
                Text(uploadStatus, style = MaterialTheme.typography.bodySmall)
                if ("Uploading" !in uploadStatus) TextButton(onUpload) { Text(if ("yet" in uploadStatus) "Try again" else "Upload again") }
            }
            Panel("How did it feel?") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    (1..10).forEach { FilterChip(effort == it, { effort = if (effort == it) null else it }, { Text("$it") }) }
                }
                Text("1 is very easy, 10 is all you had", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    note, { note = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Note") },
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
                )
            }
            Laps(workout.laps, workout.sport)
        }
        Button({ onClose(effort, note) }, Modifier.fillMaxWidth().padding(vertical = 8.dp)) { Text("Close") }
    }
}

@Composable
internal fun Laps(laps: List<Lap>, sport: Sport) {
    if (laps.isEmpty()) return
    Panel("Laps") {
        laps.forEach { lap ->
            Row(Modifier.fillMaxWidth()) {
                Text("${lap.index}", Modifier.weight(0.5f))
                Text("${kilometres(lap.distanceM)} km", Modifier.weight(1f))
                Text(
                    lap.paceSKm?.let {
                        if (sport == Sport.Ride) "${(3600 / it).roundToInt()} km/h" else "${formatPace(it.roundToInt())} /km"
                    } ?: "–",
                    Modifier.weight(1f),
                )
                Text(lap.avgHr?.let { "${it.roundToInt()} bpm" } ?: "–", Modifier.weight(1f))
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
private fun Number(value: String, label: String, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.headlineMedium)
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun describe(step: Step): String = listOfNotNull(
    step.name,
    amount(step.end).ifEmpty { "until lap" },
    step.hr?.let { "${range(it) { v -> "${v.roundToInt()}" }} bpm" },
    step.pace?.let { "${range(it) { v -> formatPace(v.roundToInt()) }} /km" },
).joinToString(" · ")

private fun range(target: Target, show: (Double) -> String): String {
    val min = target.min
    val max = target.max
    return when {
        min != null && max != null -> "${show(min)}–${show(max)}"
        max != null -> "max ${show(max)}"
        min != null -> "min ${show(min)}"
        else -> ""
    }
}

private fun amount(measure: Measure): String {
    val value = measure.value ?: return ""
    return if (measure.type == MeasureType.Time) clock(value) else if (value < 1_000) "${value.roundToInt()} m" else "${kilometres(value)} km"
}

internal fun kilometres(metres: Double): String {
    val hundredths = (metres / 10).toInt()
    return "${hundredths / 100}.${(hundredths % 100).toString().padStart(2, '0')}"
}

internal fun clock(seconds: Double): String {
    val total = seconds.toInt()
    val rest = "${(total / 60 % 60).toString().padStart(if (total >= 3600) 2 else 1, '0')}:${(total % 60).toString().padStart(2, '0')}"
    return if (total >= 3600) "${total / 3600}:$rest" else rest
}
