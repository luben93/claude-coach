package coach

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownTable
import com.mikepenz.markdown.compose.elements.MarkdownTableHeader
import com.mikepenz.markdown.compose.elements.MarkdownTableRow
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.markdownDimens
import com.mikepenz.markdown.model.rememberMarkdownState
import org.intellij.markdown.ast.ASTNode

@Composable
fun Panel(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (title != null) Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

/** Coach text. Keeps the old content on screen while a growing reply is parsed again. */
@Composable
fun CoachText(text: String) {
    val type = MaterialTheme.typography
    Markdown(
        rememberMarkdownState(text, retainState = true),
        typography = markdownTypography(
            h1 = type.titleLarge, h2 = type.titleMedium, h3 = type.titleSmall,
            h4 = type.titleSmall, h5 = type.titleSmall, h6 = type.titleSmall,
            text = type.bodyMedium, paragraph = type.bodyMedium, table = type.bodySmall,
            ordered = type.bodyMedium, bullet = type.bodyMedium, list = type.bodyMedium,
        ),
        // Three columns fit on a phone, and long cells wrap instead of being cut off.
        dimens = markdownDimens(tableCellWidth = 106.dp, tableCellPadding = 8.dp),
        components = markdownComponents(table = { WrappingTable(it.content, it.node, it.typography.table) }),
    )
}

@Composable
private fun WrappingTable(content: String, node: ASTNode, style: TextStyle) = MarkdownTable(
    content, node, style,
    headerBlock = { text, header, width, cellStyle ->
        MarkdownTableHeader(text, header, width, cellStyle, maxLines = Int.MAX_VALUE)
    },
    rowBlock = { text, row, width, cellStyle ->
        MarkdownTableRow(text, row, width, cellStyle, maxLines = Int.MAX_VALUE)
    },
)

@Composable
fun NotConnected(onConnect: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Add your server's address to see your training and talk to your coach.")
        Button(onConnect) { Text("Add server") }
    }
}
