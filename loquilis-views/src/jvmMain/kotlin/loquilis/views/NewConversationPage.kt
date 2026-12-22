package loquilis.views

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.awt.Desktop
import java.net.URI
import java.nio.file.Path
import kotlinx.coroutines.delay
import loquilis.agents.RunnerState
import loquilis.store.AgentReadiness
import loquilis.store.terminalName
import loquilis.store.DataGoes
import plusauri.ui.ActionKind
import plusauri.ui.ActionPill
import plusauri.ui.CopyIconButton
import plusauri.ui.LabeledField

/**
 * The New conversation page, in place of the conversation: a name for it, where agents work, then the agents, the
 * featured ones side by side and the others under "More agents". Each card says whether its agent can start here and,
 * if not, the one thing it needs with a way to do it; it looks again every few seconds while anything is missing, so
 * installing a tool or signing in elsewhere turns its card ready without a click. The same page greets a newcomer.
 * Return starts [LibraryState.defaultAgent]; Escape and Cancel go back when [canCancel]. [onStart] starts a
 * conversation with an agent, through its setup when it has one.
 */
@Composable
internal fun NewConversationPage(
    state: LibraryState,
    canCancel: Boolean,
    onStart: (agent: String) -> Unit,
    modifier: Modifier = Modifier,
    notice: BrandNotice? = null,
) {
    val palette = LocalPalette.current
    WatchAgents(state, state.featuredAgents + state.moreAgents)
    val default = state.defaultAgent
    Column(
        modifier.widthIn(max = 980.dp).onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            when (event.key) {
                Key.Enter -> true.also { onStart(default) }
                Key.Escape -> canCancel.also { if (it) state.cancelChoosing() }
                else -> false
            }
        },
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(NEW_CONVERSATION, color = palette.ink, style = type.title, modifier = Modifier.weight(1f))
            if (canCancel) ActionPill("Cancel", ActionKind.Go, onClick = state::cancelChoosing)
        }
        notice?.let { NoticeLine(it) }
        Column(Modifier.widthIn(max = 560.dp)) {
            NameField(state.newName, { state.newName = it }, placeholder = NAME_PLACEHOLDER, focusKey = state.choosingAsked)
        }
        Text(folderWords(state.workFolder), color = palette.muted, style = type.detail)
        Text(
            "Open models run on this computer, free and with no account. The others work through an account with their maker.",
            color = palette.muted,
            style = type.body,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            state.featuredAgents.forEach { agent -> AgentCard(state, agent, onStart, Modifier.weight(1f), isDefault = agent == default) }
        }
        if (state.moreAgents.isNotEmpty()) {
            Text("More agents", color = palette.muted, style = type.detail, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                state.moreAgents.forEach { agent -> AgentCard(state, agent, onStart, Modifier.weight(1f), isDefault = agent == default) }
                // Keeps a lone card the width of a featured one.
                repeat((state.featuredAgents.size - state.moreAgents.size).coerceAtLeast(0)) { Column(Modifier.weight(1f)) {} }
            }
        }
    }
}

/** The host's line, such as what its license adds, on a tinted band with its button at the end. */
@Composable
private fun NoticeLine(notice: BrandNotice) {
    val palette = LocalPalette.current
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(palette.accent.copy(alpha = NOTICE_TINT))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(notice.text, color = palette.ink, style = type.body, modifier = Modifier.weight(1f))
        notice.action?.let { ActionPill(it, ActionKind.Go, onClick = notice.onAction) }
    }
}

private const val NOTICE_TINT = 0.10f

/** Where the agents that work on files will work: the host's folder, or a folder asked for as one starts. */
internal fun folderWords(folder: Path?): String {
    val home = System.getProperty("user.home")
    val shown = folder?.toString()?.let { if (home != null && it.startsWith(home)) "~" + it.removePrefix(home) else it }
    return if (shown == null) "Agents that work on files ask for a folder as they start." else "Agents that work on files work in $shown."
}

/**
 * A conversation's name, in the box the New conversation page and the rename dialog share. It takes the keys as it
 * opens, and again whenever [focusKey] changes, so a person can type and press Return, and it keeps to one line.
 */
@Composable
internal fun NameField(value: String, onValueChange: (String) -> Unit, placeholder: String = "", focusKey: Any? = Unit) {
    val palette = LocalPalette.current
    val focus = remember { FocusRequester() }
    LaunchedEffect(focusKey) { focus.requestFocus() }
    LabeledField("Name") {
        BasicTextField(
            value = value,
            onValueChange = { onValueChange(it.replace("\n", " ")) },
            singleLine = true,
            textStyle = type.body.copy(color = palette.ink),
            cursorBrush = SolidColor(palette.ink),
            modifier = Modifier.fillMaxWidth()
                .focusRequester(focus)
                .clip(RoundedCornerShape(8.dp))
                .border(1.dp, palette.line, RoundedCornerShape(8.dp))
                .background(palette.page)
                .padding(horizontal = 10.dp, vertical = 7.dp),
            decorationBox = { field ->
                Box {
                    if (value.isEmpty()) Text(placeholder, color = palette.muted, style = type.body)
                    field()
                }
            },
        )
    }
}

/**
 * One agent: what it is, where its data goes, whether it can start here, and the next step. An agent on an open model
 * here sits in an open, rounder field of the local color; one that works through an account keeps a closed outline.
 * The card says which in a tag, so the difference never rests on color alone. [isDefault] marks the one Return starts.
 */
@Composable
internal fun AgentCard(state: LibraryState, agent: String, onStart: (agent: String) -> Unit, modifier: Modifier = Modifier, isDefault: Boolean = false) {
    val palette = LocalPalette.current
    val readiness = state.checks.readiness[agent]
    val goes = state.agentDataGoes(agent)
    val ready = readiness is AgentReadiness.Ready
    val open = state.onOpenModel(agent)
    val shape = RoundedCornerShape(if (open) 18.dp else 10.dp)
    // Under the pointer a card lifts, and holds that until the pointer leaves: a shadow under every card, an open
    // card's edge in a deeper green (its wash stays, so it reads as raised, not recolored), an account card's line
    // thicker with a faint tint. Eased, so moving across the row is not a flicker.
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val wash by animateColorAsState(
        when {
            open -> palette.local.copy(alpha = OPEN_WASH)
            hovered -> (if (ready) palette.accent else palette.line).copy(alpha = ACCOUNT_TINT_HOVER)
            else -> Color.Transparent
        },
    )
    val edge by animateColorAsState(
        when {
            open -> if (hovered) lerp(palette.local, palette.ink, OPEN_EDGE_DEPTH) else Color.Transparent
            ready -> palette.accent
            else -> palette.line
        },
    )
    val edgeWidth by animateDpAsState(if (hovered) 2.dp else 1.dp)
    val lift by animateDpAsState(if (hovered) 8.dp else 0.dp)
    Column(
        // The page color under the wash, so the lifted shadow stays outside the card rather than showing through it.
        modifier.shadow(lift, shape, clip = false).clip(shape).hoverable(hover)
            .background(palette.page, shape).background(wash, shape)
            .border(edgeWidth, edge, shape)
            .padding(if (open) 16.dp else 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(agentName(agent), color = palette.ink, style = type.body, fontWeight = FontWeight.SemiBold)
            KindTag(open)
            Spacer(Modifier.weight(1f))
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
            is AgentReadiness.Ready -> ReadyStep(state, agent, readiness, isDefault, onStart)
        }
    }
}

/** Open model or account, in words beside the agent's name. */
@Composable
private fun KindTag(open: Boolean) {
    val palette = LocalPalette.current
    Text(
        if (open) "Open model · Free" else "Your account",
        color = if (open) palette.ink else palette.accent,
        style = type.caption,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (open) palette.page.copy(alpha = 0.75f) else palette.accent.copy(alpha = 0.1f))
            .padding(horizontal = 7.dp, vertical = 1.dp),
    )
}

@Composable
private fun NotInstalledStep(missing: AgentReadiness.NotInstalled) {
    Note(notInstalledWords(missing))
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
private fun ReadyStep(state: LibraryState, agent: String, ready: AgentReadiness.Ready, isDefault: Boolean, onStart: (agent: String) -> Unit) {
    val runsHere = state.checks.runsHere(agent)
    val runner = state.checks.runner
    val detail = if (runsHere) runnerWords(runner) else ready.detail
    if (detail.isNotEmpty()) Note(detail)
    val modelReady = !runsHere || runner is RunnerState.Ready
    Buttons {
        if (isDefault) Text("Return", color = LocalPalette.current.muted, style = type.caption, modifier = Modifier.align(Alignment.CenterVertically))
        ActionPill(if (modelReady) "Start" else "Set up a model", ActionKind.Run, onClick = { onStart(agent) }, selected = true)
    }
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
private fun Buttons(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) { content() }
}

/** An agent's name on its card, where `local` reads as what it is. */
internal fun agentName(agent: String): String = if (agent == "local") "Local chat" else agentLabel(agent)

/** What a card says when its tool is missing, or [AgentReadiness.NotInstalled.installed] but too old. */
internal fun notInstalledWords(missing: AgentReadiness.NotInstalled, os: String = System.getProperty("os.name")): String {
    val paste = if (missing.installLine != null) ", or paste this line into ${terminalName(os)}" else ""
    return if (missing.installed != null) {
        "This computer has version ${missing.installed}, and Loquilis needs ${missing.tool}. Replace it from its maker's page$paste. This card notices when it is there."
    } else {
        "${missing.tool} is not on this computer yet. Install it from its maker's page$paste. This card notices when it is there."
    }
}

internal fun statusWord(readiness: AgentReadiness?): String = when (readiness) {
    null -> "Checking"
    is AgentReadiness.Ready -> "Ready"
    is AgentReadiness.NotInstalled -> if (readiness.installed != null) "Needs updating" else "Not installed"
    is AgentReadiness.SignedOut -> "Not signed in"
}

/** Where an agent's words go, on its card. What it costs is in the card's tag beside the name. */
internal fun costWords(goes: DataGoes): String = when (goes) {
    is DataGoes.ToCompany -> "Your words go to ${goes.company}"
    DataGoes.StaysHere -> "Your words stay on this computer"
    DataGoes.ModelHere -> "The model runs on this computer"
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

/** How much of the local color an open model's card is washed in. */
private const val OPEN_WASH = 0.6f
private const val OPEN_EDGE_DEPTH = 0.45f
private const val ACCOUNT_TINT_HOVER = 0.06f

/** What the Name box says while it is empty. */
internal const val NAME_PLACEHOLDER = "Optional. Otherwise named from your first message"
