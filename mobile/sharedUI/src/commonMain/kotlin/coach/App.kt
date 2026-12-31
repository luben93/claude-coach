package coach

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

private val dark = darkColorScheme(
    primary = Color(0xFFE8923A), onPrimary = Color(0xFF14181F),
    primaryContainer = Color(0xFF4A3018), onPrimaryContainer = Color(0xFFFFDCBD),
    secondaryContainer = Color(0xFF4A3018), onSecondaryContainer = Color(0xFFFFDCBD),
    background = Color(0xFF14181F), onBackground = Color(0xFFE6E9EE),
    surface = Color(0xFF14181F), onSurface = Color(0xFFE6E9EE),
    surfaceContainer = Color(0xFF1B212B), surfaceContainerHigh = Color(0xFF222A36),
    surfaceVariant = Color(0xFF222A36), onSurfaceVariant = Color(0xFF9AA8B8),
    outline = Color(0xFF6B7888), outlineVariant = Color(0xFF2D3744), error = Color(0xFFE58080),
)

private val light = lightColorScheme(
    primary = Color(0xFF9A5209), onPrimary = Color.White,
    primaryContainer = Color(0xFFFFE3CC), onPrimaryContainer = Color(0xFF3A1D00),
    secondaryContainer = Color(0xFFFFE3CC), onSecondaryContainer = Color(0xFF3A1D00),
    background = Color(0xFFF7F8FA), onBackground = Color(0xFF1A1F27),
    surface = Color(0xFFF7F8FA), onSurface = Color(0xFF1A1F27),
    surfaceContainer = Color.White, surfaceContainerHigh = Color(0xFFEBEEF2),
    surfaceVariant = Color(0xFFEBEEF2), onSurfaceVariant = Color(0xFF55606E),
    outline = Color(0xFF7A8594), outlineVariant = Color(0xFFD8DDE4), error = Color(0xFFB03A3A),
)

private enum class Tab(val title: String, val symbol: String) {
    Home("Home", "◎"), Coach("Coach", "✎"), More("More", "⋯")
}

@Composable
fun App(model: AppModel, startAt: String?) {
    var tab by rememberSaveable { mutableStateOf(Tab.entries.find { it.name == startAt } ?: if (model.server == null) Tab.More else Tab.Home) }

    MaterialTheme(if (isSystemInDarkTheme()) dark else light) {
        Scaffold(
            bottomBar = {
                if (model.workout == null) NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                    Tab.entries.forEach {
                        NavigationBarItem(
                            selected = tab == it,
                            onClick = { tab = it },
                            icon = { Text(it.symbol, style = MaterialTheme.typography.titleLarge) },
                            label = { Text(it.title) },
                        )
                    }
                }
            },
        ) { insets ->
            Box(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets)) {
                val workout = model.workout
                val finished = model.finished
                val report = model.report
                when {
                    workout != null -> LiveScreen(workout, model::finishWorkout, model::discardWorkout)
                    finished != null -> SummaryScreen(finished, model.uploadStatus, model::uploadAgain, model::closeSummary)
                    tab == Tab.Home && report != null -> ReportScreen(report, model)
                    tab == Tab.Home -> HomeScreen(model, onConnect = { tab = Tab.More }, onAsk = { tab = Tab.Coach })
                    tab == Tab.Coach -> CoachScreen(model, onConnect = { tab = Tab.More })
                    else -> MoreScreen(model)
                }
            }
        }
    }
}
