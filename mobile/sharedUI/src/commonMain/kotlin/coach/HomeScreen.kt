package coach

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlin.time.Clock
import kotlin.time.Instant

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(model: AppModel, onConnect: () -> Unit, onAsk: () -> Unit) {
    val snapshot = model.snapshot
    val plan = model.plan
    val health = model.health

    PullToRefreshBox(model.refreshing, model::refresh, Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Column {
                    Text("Training", style = MaterialTheme.typography.headlineMedium)
                    Text(
                        snapshot?.syncedAt?.let { "Synced ${ago(it)}" } ?: "Not synced yet",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (model.server == null) {
                item {
                    Panel("Add your server") {
                        Text("Your training, your plan and the coach live there. You can still record a workout without it.")
                        TextButton(onConnect) { Text("Add server") }
                    }
                }
            }
            model.problem?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
            item { NextSession(model, onAsk) }
            if (health != null && !health.onboarded) {
                item {
                    Panel("Meet your coach") {
                        Text("Your coach doesn't know you yet. A short chat sets up your goal and profile.")
                        TextButton(onAsk) { Text("Start") }
                    }
                }
            }
            if (model.server != null) item {
                Panel {
                    Row(Modifier.fillMaxWidth()) {
                        Stat(snapshot?.kmThisWeek?.roundToInt(), "km this week", Modifier.weight(1f))
                        Stat(snapshot?.count14d, "sessions, 14 days", Modifier.weight(1f))
                        Stat(snapshot?.climb14d?.roundToInt(), "m climb, 14 days", Modifier.weight(1f))
                    }
                }
            }
            if (model.reports.isNotEmpty()) item { Reports(model) }
            item {
                if (model.loaded) Panel("Week ahead") {
                    val text = plan?.text
                    if (text != null) {
                        CoachText(text)
                    } else {
                        Text("No plan yet. Ask your coach to plan your week.")
                        TextButton(onAsk) { Text("Ask your coach") }
                    }
                }
            }
            item { OtherWorkouts(model, onAsk) }
            val activities = snapshot?.activities.orEmpty()
            if (activities.isNotEmpty()) {
                item { Text("Recent activities", style = MaterialTheme.typography.titleMedium) }
                items(activities) { ActivityRow(it) }
            }
        }
    }
}

@Composable
private fun Stat(value: Int?, label: String, modifier: Modifier) {
    Column(modifier) {
        Text(value?.toString() ?: "–", style = MaterialTheme.typography.headlineSmall)
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ActivityRow(activity: Activity) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(activity.name ?: "Activity", style = MaterialTheme.typography.titleSmall)
        Text(
            listOfNotNull(activity.sport?.let(::sportName), activity.date, activity.tag).joinToString(" · "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            listOfNotNull(
                activity.distanceKm?.let { "${(it * 10).roundToInt() / 10.0} km" },
                activity.elevationM?.let { "${it.roundToInt()} m climb" },
                activity.avgHr?.let { "${it.roundToInt()} bpm" },
                activity.avgWatts?.let { "${it.roundToInt()} W" },
            ).joinToString("   "),
            style = MaterialTheme.typography.bodyMedium,
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

/** "GravelRide" becomes "Gravel ride". */
private fun sportName(type: String): String =
    type.replace(Regex("(?<=[a-z])(?=[A-Z])"), " ").lowercase().replaceFirstChar { it.uppercase() }

internal fun ago(time: String): String {
    val minutes = runCatching { (Clock.System.now() - Instant.parse(time)).inWholeMinutes }.getOrNull() ?: return ""
    return when {
        minutes < 1 -> "just now"
        minutes < 60 -> "$minutes min ago"
        minutes < 48 * 60 -> "${minutes / 60} h ago"
        else -> "${minutes / (24 * 60)} days ago"
    }
}
