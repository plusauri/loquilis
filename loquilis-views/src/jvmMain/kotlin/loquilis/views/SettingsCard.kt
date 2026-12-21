package loquilis.views

import plusauri.ui.ActionKind
import plusauri.ui.ActionPill
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import plusauri.ui.EnumSelect
import plusauri.ui.LabeledField
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** The console's settings, each kept as soon as it changes. Escape or a click outside closes it. */
@Composable
internal fun SettingsCard(state: LibraryState, onClose: () -> Unit) {
    val palette = LocalPalette.current
    val settings = state.settings
    ConsoleDialog("Settings", onDismiss = onClose, width = 440.dp) {

        Section("Where data goes")
        OfflineOnlySwitch(state, Modifier)
        Hint("Nothing is sent while this computer is on a network, and only to a model on this computer.")

        Section("Agents in the list")
        for (agent in state.allAgentNames) {
            Toggle(agentLabel(agent), agent !in settings.hiddenAgents) { state.showAgent(agent, it) }
        }
        Hint("A hidden agent's conversations still open and go on. One agent always stays.")

        Section("Local models")
        Text("Keep a model in memory after it answers", color = palette.ink, style = type.body)
        PickOne(ConsoleSettings.KEEP_MINUTES, settings.keepModelMinutes, label = { "$it min" }) {
            state.change(settings.copy(keepModelMinutes = it))
        }
        Hint("For Local conversations: longer answers the next message sooner, shorter gives the memory back sooner. OpenCode leaves its model to Ollama, which keeps it five minutes. Quitting frees both.")

        Section("Files in replies")
        EditorChoice(state)

    }
}

@Composable
private fun Section(title: String) {
    Text(title, color = LocalPalette.current.muted, style = type.detail, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp))
}

@Composable
private fun Hint(text: String) {
    Text(text, color = LocalPalette.current.muted, style = type.detail)
}

/** What a file in a reply opens in at its line: a known editor, the file's own app, or a link a person writes. */
@Composable
private fun EditorChoice(state: LibraryState) {
    val palette = LocalPalette.current
    val template = state.settings.editor
    var custom by remember { mutableStateOf(Editor.forTemplate(template)?.name == CUSTOM) }
    var written by remember { mutableStateOf(template) }
    val choices = Editor.known.map { it.name } + listOf(DEFAULT_APP, CUSTOM)
    val chosen = when {
        custom -> CUSTOM
        template.isBlank() -> DEFAULT_APP
        else -> Editor.forTemplate(template)?.name ?: CUSTOM
    }
    LabeledField("Open a file at its line in") {
        EnumSelect(choices, chosen, onValueChange = { choice ->
            custom = choice == CUSTOM
            when (choice) {
                CUSTOM -> written = template.ifBlank { Editor.standard.template }
                DEFAULT_APP -> state.change(state.settings.copy(editor = ""))
                else -> state.change(state.settings.copy(editor = Editor.known.first { it.name == choice }.template))
            }
        })
    }
    if (custom) {
        LabeledField("Link") {
            BasicTextField(
                value = written,
                onValueChange = { changed ->
                    written = changed.replace("\n", "")
                    if (written.isNotBlank()) state.change(state.settings.copy(editor = written))
                },
                singleLine = true,
                textStyle = type.code.copy(color = palette.ink),
                cursorBrush = SolidColor(palette.ink),
                modifier = Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .border(1.dp, palette.line, RoundedCornerShape(8.dp))
                    .background(palette.page)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
            )
        }
        Hint("{path}, {line} and {column} are filled in, as in ${Editor.standard.template}.")
    }
    Hint("A click on a file in a reply opens it: at the line in this editor when the reply names one, in the file's own app otherwise. A right-click offers the rest.")
}

private const val DEFAULT_APP = "Default app"
private const val CUSTOM = "Custom"
