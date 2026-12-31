package coach

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp

@Composable
fun CoachScreen(model: AppModel, onConnect: () -> Unit) {
    val chat = model.server?.chat ?: return NotConnected(onConnect)
    val state by chat.state.collectAsState()
    val focus = LocalFocusManager.current
    var typing by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    val list = rememberLazyListState()

    LaunchedEffect(state.unsent) { 
        state.unsent?.let { if (it !in model.draft) model.draft = "$it\n${model.draft}".trim() }
    }
    // The list is reversed, so item 0 is the newest and the view stays at the bottom by itself.
    LaunchedEffect(state.lines.size) { list.scrollToItem(0) }

    LaunchedEffect(list) {
        list.interactionSource.interactions.collect { if (it is DragInteraction.Start) focus.clearFocus() }
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Coach", style = MaterialTheme.typography.headlineMedium)
            if (typing) {
                TextButton({ focus.clearFocus() }) { Text("Done") } // the keyboard covers the tabs
            } else if (state.lines.isNotEmpty()) {
                TextButton({ confirmClear = true }) { Text("Clear") }
            }
        }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().pointerInput(Unit) { detectTapGestures { focus.clearFocus() } },
            state = list,
            reverseLayout = true,
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            state.loadError?.let { error ->
                item {
                    Column {
                        Text(error, color = MaterialTheme.colorScheme.error)
                        TextButton(chat::load) { Text("Try again") }
                    }
                }
            }
            state.reply?.let { item { Reply(it) } }
            items(state.lines.asReversed()) { Line(it) }
            if (state.loaded && state.lines.isEmpty() && state.reply == null) {
                item { CoachText(greeting(model.health?.onboarded ?: true)) }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            OutlinedTextField(
                model.draft, { model.draft = it },
                Modifier.weight(1f).onFocusChanged { typing = it.isFocused },
                placeholder = { Text("Ask your coach") },
                maxLines = 6,
                shape = RoundedCornerShape(20.dp),
            )
            Button(
                onClick = { chat.send(model.draft); model.draft = ""; focus.clearFocus() },
                enabled = model.draft.isNotBlank() && state.reply == null,
                modifier = Modifier.padding(bottom = 6.dp),
            ) { Text("Send") }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear the conversation?") },
            text = { Text("Your coach keeps its notes about you and your training.") },
            confirmButton = { TextButton({ confirmClear = false; chat.clear() }) { Text("Clear") } },
            dismissButton = { TextButton({ confirmClear = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Line(line: ChatLine) {
    if (line.fromAthlete) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.primaryContainer) {
                SelectionContainer {
                    Text(line.text, Modifier.widthIn(max = 300.dp).padding(horizontal = 14.dp, vertical = 10.dp))
                }
            }
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (line.text.isNotBlank()) SelectionContainer { CoachText(line.text) }
            line.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun Reply(reply: LiveReply) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (reply.text.isNotBlank()) CoachText(reply.text)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            Text(
                if (reply.reconnecting) "Reconnecting…" else "Thinking…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun greeting(onboarded: Boolean) =
    if (onboarded) "Ask about a session, your plan, or what to do next."
    else "Hej! I'm your coach, and I don't know you yet. Which sports do you train, and is there a goal or event you're training for?"
