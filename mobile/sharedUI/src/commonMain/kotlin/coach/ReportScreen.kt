package coach

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** Every workout the coach has, with one line on how it went. Tap one for the whole analysis. */
@Composable
fun Reports(model: AppModel) {
    if (model.reports.isEmpty()) return
    var all by remember { mutableStateOf(false) }
    Panel("How it went") {
        model.reports.take(if (all) Int.MAX_VALUE else 3).forEach { workout ->
            Column(Modifier.fillMaxWidth().clickable { model.openReport(workout) }.padding(vertical = 8.dp)) {
                Text(workout.analysis?.headline?.ifEmpty { null } ?: verdict(workout.analysis))
                Text(
                    "${workout.sport.title} · ${kilometres(workout.distanceM)} km · ${ago(workout.startedAt)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        if (!all && model.reports.size > 3) TextButton({ all = true }) { Text("Show all ${model.reports.size} workouts") }
    }
}

private fun verdict(analysis: Analysis?): String = when {
    analysis == null -> "Not analysed yet"
    analysis.running -> "Your coach is looking at it"
    analysis.failed -> "The analysis failed"
    else -> when (analysis.toPlan) {
        ToPlan.Yes -> "Went to plan"
        ToPlan.Partly -> "Partly to plan"
        ToPlan.No -> "Not to plan"
        ToPlan.Unplanned, null -> "Without a plan"
    }
}

@Composable
fun ReportScreen(workout: ServerWorkout, model: AppModel) {
    val analysis = workout.analysis
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(verdict(analysis), style = MaterialTheme.typography.headlineMedium)
            Text(
                "${workout.sport.title} · ${kilometres(workout.distanceM)} km · ${clock(workout.movingS)} · ${ago(workout.startedAt)}",
                style = MaterialTheme.typography.bodySmall,
            )
            if (!analysis?.spoken.isNullOrBlank()) {
                Button(model::readReport, Modifier.fillMaxWidth().heightIn(min = 72.dp)) {
                    Text(if (model.reading) "Stop reading" else "Read it to me", style = MaterialTheme.typography.titleLarge)
                }
            }
            model.reportProblem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (analysis?.failed == true) analysis.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (analysis?.running == true) Text("It takes a few minutes, and shows up here by itself.")
            if (!analysis?.text.isNullOrBlank()) Panel { CoachText(analysis.text) }
            if (!analysis?.techniques.isNullOrEmpty()) Techniques(analysis)
            Laps(workout.laps, workout.sport)
            if (analysis?.running != true) TextButton(model::analyseAgain) { Text(if (analysis == null) "Analyse it" else "Analyse it again") }
        }
        OutlinedButton(model::closeReport, Modifier.fillMaxWidth().padding(vertical = 8.dp)) { Text("Back") }
    }
}

@Composable
private fun Techniques(analysis: Analysis) = Panel("Ski technique") {
    analysis.techniques.forEach { part ->
        Row(Modifier.fillMaxWidth()) {
            Text(part.gear?.spoken(false) ?: "Unclear", Modifier.weight(1.6f))
            Text("${kilometres(part.distanceM)} km", Modifier.weight(1f))
            Text(clock(part.movingS), Modifier.weight(0.8f))
        }
    }
    val covered = analysis.techniqueCovers?.let { " It could be judged for ${(it * 100).roundToInt()}% of the distance." }.orEmpty()
    Text("Estimated from how the phone moved.$covered", style = MaterialTheme.typography.bodySmall)
}
