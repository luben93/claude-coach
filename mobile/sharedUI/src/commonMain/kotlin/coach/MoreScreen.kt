package coach

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

@Composable
fun MoreScreen(model: AppModel) {
    val server = model.server
    val health = model.health
    var address by remember(server) { mutableStateOf(server?.address.orEmpty()) }
    val focus = LocalFocusManager.current
    val browser = LocalUriHandler.current
    val save = { focus.clearFocus(); model.connect(address) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("More", style = MaterialTheme.typography.headlineMedium)
        Panel("Server") {
            OutlinedTextField(
                address, { address = it },
                Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Address") },
                placeholder = { Text("name.tailnet.ts.net:8443") },
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { save() }),
            )
            Button(save, enabled = normalizeServerAddress(address) != server?.address.orEmpty()) { Text("Connect") }
            when {
                server == null -> Unit
                model.problem != null -> Text(model.problem.orEmpty(), color = MaterialTheme.colorScheme.error)
                health != null -> Text(if (health.authenticated) "Connected" else "Connected, but the server isn't signed in to Claude")
                else -> Text("Connecting…")
            }
        }
        RecordedWorkouts(model)
        if (server != null && health != null) {
            Panel("Training data") {
                val source = health.stravaSource
                Service(if (source == null) "Strava" else "Strava API", health.stravaConfigured, health.stravaConnected, source == "rest") {
                    browser.openUri("${server.address}/api/strava/connect")
                }
                if (source != null) {
                    Service("Strava MCP", true, health.stravaMcpConnected, source == "mcp") {
                        browser.openUri("${server.address}/api/strava/mcp/connect")
                    }
                    val other = if (source == "mcp") "rest" else "mcp"
                    if (if (other == "mcp") health.stravaMcpConnected else health.stravaConnected) {
                        TextButton({ model.setStravaSource(other) }, enabled = !model.refreshing) {
                            Text(if (other == "mcp") "Use Strava MCP" else "Use Strava API")
                        }
                    }
                }
                Service("Wahoo", health.wahooConfigured, health.wahooConnected) {
                    browser.openUri("${server.address}/api/wahoo/connect")
                }
                TextButton(model::sync, enabled = !model.refreshing) { Text(if (model.refreshing) "Working…" else "Sync now") }
                model.syncResult?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
        Panel("Voice") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Switch(model.swedish, model::speakSwedish)
                Text("Speak Swedish during workouts")
            }
        }
    }
}

@Composable
private fun Service(name: String, configured: Boolean, connected: Boolean, inUse: Boolean = false, connect: () -> Unit) {
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        Column {
            Text(name)
            Text(
                if (!configured) "No app keys on the server" else if (!connected) "Not connected" else if (inUse) "Connected, in use" else "Connected",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (configured) TextButton(connect) { Text(if (connected) "Reconnect" else "Connect") }
    }
}
