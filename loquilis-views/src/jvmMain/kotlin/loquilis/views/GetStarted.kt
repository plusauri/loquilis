package loquilis.views

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.awt.Desktop
import java.net.URI
import kotlinx.coroutines.delay
import loquilis.agents.RunnerState
import loquilis.store.AgentReadiness
import loquilis.store.DataGoes
import plusauri.ui.ActionKind
import plusauri.ui.ActionPill
import plusauri.ui.CopyIconButton
import plusauri.ui.DialogDismissButton

/**
 * Getting started: the featured agents side by side, each saying whether it can start here and, if not, the one
 * thing it needs with a way to do it; the others under "More agents". Looks again every few seconds while anything
 * is missing, so installing a tool or signing in elsewhere turns its card ready without a click. [onStart] starts a
 * conversation with an agent, through its setup when it has one.
 */
@Composable
internal fun GetStarted(state: LibraryState, onStart: (agent: String) -> Unit, modifier: Modifier = Modifier) {
    val palette = LocalPalette.current
    WatchAgents(state, state.featuredAgents + state.moreAgents)
    Column(modifier.widthIn(max = 980.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Choose an agent to start", color = palette.ink, style = type.title)
        Text(
            "Claude works through your Anthropic account. Local chat and OpenCode are free and run on a model on this computer.",
            color = palette.muted,
            style = type.body,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            state.featuredAgents.forEach { agent -> AgentCard(state, agent, onStart, Modifier.weight(1f)) }
        }
        if (state.moreAgents.isNotEmpty()) {
            Text("More agents", color = palette.muted, style = type.detail, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                state.moreAgents.forEach { agent -> AgentCard(state, agent, onStart, Modifier.weight(1f)) }
                // Keeps a lone card the width of a featured one.
                repeat((state.featuredAgents.size - state.moreAgents.size).coerceAtLeast(0)) { Column(Modifier.weight(1f)) {} }
            }
        }
    }
}

/** Every agent and what it still needs, from the list's Agents button. */
@Composable
internal fun AgentsDialog(state: LibraryState, onClose: () -> Unit, onStart: (agent: String) -> Unit) {
    ConsoleDialog("Agents", onDismiss = onClose, width = 900.dp, footer = { DialogDismissButton("Close", onClick = onClose) }) {
        GetStarted(state, onStart)
    }
}

/** The card of an agent a conversation was asked of before it was ready: what it needs, and Start once it has it. */
@Composable
internal fun NotReadyDialog(state: LibraryState, agent: String, onClose: () -> Unit, onStart: (agent: String) -> Unit) {
    WatchAgents(state, listOf(agent))
    ConsoleDialog(
        "${agentName(agent)} is not ready yet",
        onDismiss = onClose,
        width = 440.dp,
        footer = { DialogDismissButton("Cancel", onClick = onClose) },
    ) {
        AgentCard(state, agent, onStart)
    }
}

/** One agent: what it is, where its data goes, whether it can start here, and the next step. */
@Composable
internal fun AgentCard(state: LibraryState, agent: String, onStart: (agent: String) -> Unit, modifier: Modifier = Modifier) {
    val palette = LocalPalette.current
    val readiness = state.checks.readiness[agent]
    val goes = state.agentDataGoes(agent)
    val ready = readiness is AgentReadiness.Ready
    Column(
        modifier
            .clip(RoundedCornerShape(10.dp))
            .border(1.dp, if (ready) palette.accent else palette.line, RoundedCornerShape(10.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(agentName(agent), color = palette.ink, style = type.body, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Text(
                statusWord(readiness),
                color = if (ready) palette.accent else palette.muted,
                style = type.caption,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Text(state.describe(agent), color = palette.muted, style = type.detail)
        DataGoesLine(goes, costWords(goes))
        val online = goes is DataGoes.ToCompany || readiness is AgentReadiness.NotInstalled
        when (readiness) {
            null -> Note("Checking this computer…")
            is AgentReadiness.NotInstalled ->
                if (state.offlineOnly && online) Note("${readiness.tool} is not on this computer yet. Installing it needs the internet: turn off Offline only first.")
                else NotInstalledStep(readiness)
            is AgentReadiness.SignedOut ->
                if (state.offlineOnly) Note("${readiness.detail.ifEmpty { "Not signed in" }}. Signing in needs the internet: turn off Offline only first.")
                else SignInStep(state, agent, readiness)
            is AgentReadiness.Ready -> ReadyStep(state, agent, readiness, onStart)
        }
    }
}

@Composable
private fun NotInstalledStep(missing: AgentReadiness.NotInstalled) {
    Note(
        "${missing.tool} is not on this computer yet. Install it from its maker's page" +
            (if (missing.installLine != null) ", or paste this line into Terminal" else "") +
            ". This card notices when it is there.",
    )
    missing.installLine?.let { CommandLine(it) }
    Buttons { ActionPill("Open install page", ActionKind.Go, onClick = { openInBrowser(missing.page) }, selected = true) }
}

@Composable
private fun SignInStep(state: LibraryState, agent: String, signedOut: AgentReadiness.SignedOut) {
    val palette = LocalPalette.current
    val signIn = state.checks.signingIn[agent]
    if (signIn == null) {
        Note("${signedOut.detail.ifEmpty { "Not signed in" }}. Signing in opens your browser on the maker's own page.")
        Buttons { ActionPill("Sign in", ActionKind.Run, onClick = { state.checks.signIn(agent) }, selected = true) }
    } else {
        Note(if (signIn.running) "Finish signing in in your browser. This card notices when you have." else "The sign-in ended. If the browser did not open, try again.")
        // What the tool printed, which may hold a link to open by hand.
        if (signIn.said.isNotEmpty()) {
            SelectionContainer { Text(signIn.said.joinToString("\n"), color = palette.muted, style = type.caption, fontFamily = FontFamily.Monospace) }
        }
        Buttons {
            if (signIn.running) ActionPill("Cancel", ActionKind.Go, onClick = { state.checks.cancelSignIn(agent) })
            else ActionPill("Sign in again", ActionKind.Run, onClick = { state.checks.signIn(agent) }, selected = true)
        }
    }
}

@Composable
private fun ReadyStep(state: LibraryState, agent: String, ready: AgentReadiness.Ready, onStart: (agent: String) -> Unit) {
    val runsHere = state.checks.runsHere(agent)
    val runner = state.checks.runner
    val detail = if (runsHere) runnerWords(runner) else ready.detail
    if (detail.isNotEmpty()) Note(detail)
    val modelReady = !runsHere || runner is RunnerState.Ready
    Buttons { ActionPill(if (modelReady) "Start" else "Set up a model", ActionKind.Run, onClick = { onStart(agent) }, selected = true) }
}

/** A line to paste into a terminal, selectable, with the kit's copy button. */
@Composable
private fun CommandLine(line: String) {
    val palette = LocalPalette.current
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).border(1.dp, palette.line, RoundedCornerShape(6.dp)).padding(start = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SelectionContainer(Modifier.weight(1f)) { Text(line, color = palette.ink, style = type.caption, fontFamily = FontFamily.Monospace) }
        CopyIconButton(textToCopy = { line })
    }
}

/** Looks at [agents] when shown, and again every few seconds while any of them still needs something. */
@Composable
private fun WatchAgents(state: LibraryState, agents: List<String>) {
    LaunchedEffect(agents) {
        while (true) {
            state.checks.check()
            val waiting = agents.any { state.checks.readiness[it] !is AgentReadiness.Ready } ||
                agents.any { state.checks.runsHere(it) && state.checks.runner !is RunnerState.Ready }
            if (!waiting) break
            delay(WATCH_MILLIS)
        }
    }
}

@Composable
private fun Note(text: String) {
    Text(text, color = LocalPalette.current.muted, style = type.detail)
}

@Composable
private fun Buttons(content: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) { content() }
}

/** An agent's name on its card, where `local` reads as what it is. */
internal fun agentName(agent: String): String = if (agent == "local") "Local chat" else agentLabel(agent)

internal fun statusWord(readiness: AgentReadiness?): String = when (readiness) {
    null -> "Checking"
    is AgentReadiness.Ready -> "Ready"
    is AgentReadiness.NotInstalled -> "Not installed"
    is AgentReadiness.SignedOut -> "Not signed in"
}

/** What using the agent takes, from where its data goes: an account with the company, or nothing at all. */
internal fun costWords(goes: DataGoes): String = when (goes) {
    is DataGoes.ToCompany -> "Needs an account with ${goes.company}; your words go to them"
    DataGoes.StaysHere -> "Free; your words stay on this computer"
    DataGoes.ModelHere -> "Free; the model runs on this computer"
    DataGoes.Unknown -> goes.words
}

internal fun runnerWords(runner: RunnerState?): String = when (runner) {
    null -> "Checking for Ollama…"
    RunnerState.NotInstalled -> "Runs inside Ollama, a free app, which is not here yet. Set up walks you through it."
    RunnerState.NotRunning -> "Ollama is installed but not running. Set up starts it."
    RunnerState.NoModels -> "Ollama is running, with no model yet. Set up suggests one for this computer."
    is RunnerState.Ready -> "Ollama is running, with ${plural(runner.models.size, "model", "models")} here."
}

private fun openInBrowser(url: String) {
    runCatching { Desktop.getDesktop().browse(URI(url)) }
}

private const val WATCH_MILLIS = 3_000L
