package loquilis.views

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Duration
import java.time.Instant
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import loquilis.agents.PermissionAsk
import loquilis.agents.RunnerState
import loquilis.model.Conversation
import loquilis.model.Decision
import loquilis.store.AgentReadiness
import loquilis.agents.ModelMemory
import loquilis.store.ChatStatus
import loquilis.store.DataGoes
import loquilis.store.modelInUse
import plusauri.ui.ActionKind
import plusauri.ui.ActionPill
import plusauri.ui.ActionPillDensity
import plusauri.ui.DialogConfirmButton
import plusauri.ui.DialogDismissButton
import plusauri.ui.DialogFooter
import plusauri.ui.FadingScrollColumn
import plusauri.ui.HoverDetailPopup
import plusauri.ui.HoverFlightState
import plusauri.ui.HoverTooltip
import plusauri.ui.LabeledSlideToggle
import plusauri.ui.LocalHoverFlight
import plusauri.ui.OverflowTooltipText
import plusauri.ui.PanelSide
import plusauri.ui.ResizableDialog
import plusauri.ui.SlideToggleDefaults
import plusauri.ui.TableRowCardOptions
import plusauri.ui.bleedEnd

/** How often a growing conversation is read again. */
private const val REFRESH_MILLIS = 100L
private const val CLOCK_MILLIS = 1000L

/**
 * A library you can talk to: its conversations down the side, the one showing, and a box to write in.
 * [onNewConversation] asks the host where the agent should work. [brand] names the console at the top of
 * the list, and [keys] says which keys ask for which actions.
 */
@Composable
public fun LibraryWindow(
    state: LibraryState,
    brand: Brand? = null,
    keys: KeyBindings = DefaultKeys,
    /** Asks where to save an export, offering a file name; null saves nothing. The console asks with a save dialog. */
    chooseExportFile: (suggested: String) -> Path? = { null },
    onNewConversation: (agent: String, model: String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    // Leaves the New conversation page and starts with [agent], through its setup when it has one.
    val create: (String) -> Unit = { agent ->
        state.chosen(agent)
        scope.launch { if (state.prepare(agent)) onNewConversation(agent, "") }
    }
    val keyFocus = remember { FocusRequester() }
    // Whenever the New conversation page is not showing: its Name box held the keys, and with it gone nothing
    // would, so the window's own keys would no longer reach it.
    val pageShowing = state.composing || state.current == null
    LaunchedEffect(pageShowing) { if (!pageShowing) keyFocus.requestFocus() }
    Box(
        Modifier.fillMaxSize()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val action = keys.actionFor(event)
                when {
                    action != null -> true.also { state.perform(action, AskedBy.Key) }
                    else -> false
                }
            }
            .focusRequester(keyFocus)
            .focusable(),
    ) {
        LaunchedEffect(state.newConversationAsked) { if (state.newConversationAsked > 0) state.startChoosing() }
        LaunchedEffect(state.copyAsked) { if (state.copyAsked > 0) state.copyAsMarkdown() }
        LaunchedEffect(state.exportAsked) { if (state.exportAsked > 0) chooseExportFile(state.exportName())?.let { state.exportTo(it) } }
        // What a copy or export did shows for a moment, then goes.
        LaunchedEffect(state.shared) { if (state.shared != null) delay(SHARED_MILLIS).also { state.shared = null } }
        Library(state, brand, onStart = create) { state.startChoosing() }
        state.setup?.let { setup ->
            SetupPanel(setup, onClose = { state.setup = null }, onBack = state::backToChoosing) { model ->
                state.setup = null
                onNewConversation(setup.agent, model)
            }
        }
        if (state.showingSettings) SettingsCard(state) { state.showingSettings = false }
        state.renaming?.let { conversation ->
            RenameDialog(conversation, state, onCancel = state::cancelRename) { scope.launch { state.rename() } }
        }
        state.deleting?.let { conversation ->
            ConfirmDelete(conversation, onCancel = { state.deleting = null }) { scope.launch { state.confirmDelete() } }
        }
    }
}

/**
 * Every dialog the console shows: the kit's resizable dialog (title, close, a grip to size it), with a body that
 * scrolls once it stops growing and a [footer] of dialog buttons. [keys] hears the keys pressed inside it, for a
 * dialog whose Return has an answer; Escape and a click outside already call [onDismiss].
 */
@Composable
internal fun ConsoleDialog(
    title: String,
    onDismiss: () -> Unit,
    width: Dp = 420.dp,
    keys: (Key) -> Boolean = { false },
    footer: (@Composable RowScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    ResizableDialog(
        title = title,
        onDismiss = onDismiss,
        closeLabel = "Close (Esc)",
        defaultWidth = width,
        modifier = Modifier.onPreviewKeyEvent { it.type == KeyEventType.KeyDown && keys(it.key) },
    ) {
        FadingScrollColumn(
            Modifier.weight(1f, fill = false).bleedEnd(14.dp),
            fadeColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            scrollbar = true,
            scrollbarGutter = 14.dp,
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
        footer?.let { DialogFooter(content = it) }
    }
}

/** A new name for [conversation]. Return renames; a blank name cannot be given, so Rename waits for one. */
@Composable
private fun RenameDialog(conversation: Conversation, state: LibraryState, onCancel: () -> Unit, onRename: () -> Unit) {
    val named = state.newTitle.isNotBlank()
    ConsoleDialog(
        "Rename “${conversation.shownTitle}”",
        onDismiss = onCancel,
        keys = { key -> (key == Key.Enter && named).also { if (it) onRename() } },
        footer = {
            DialogDismissButton("Cancel", onClick = onCancel)
            DialogConfirmButton("Rename", onClick = onRename, enabled = named)
        },
    ) {
        NameField(state.newTitle, { state.newTitle = it })
    }
}

/** Says what will go and what will stay, because this one cannot be taken back. */
@Composable
private fun ConfirmDelete(conversation: Conversation, onCancel: () -> Unit, onDelete: () -> Unit) {
    val palette = LocalPalette.current
    ConsoleDialog(
        "Delete “${conversation.shownTitle}”?",
        onDismiss = onCancel,
        keys = { key -> (key == Key.Enter).also { if (it) onDelete() } },
        footer = {
            DialogDismissButton("Cancel", onClick = onCancel)
            DialogConfirmButton("Delete", onClick = onDelete, destructive = true)
        },
    ) {
        Text(
            "This removes the conversation and everything recorded for it from this library. It cannot be undone. " +
                "The agent's own session history stays where the agent keeps it.",
            color = palette.muted,
            style = type.body,
        )
    }
}

@Composable
private fun Library(state: LibraryState, brand: Brand?, onStart: (agent: String) -> Unit, onNewConversation: () -> Unit) {
    val palette = LocalPalette.current
    Row(Modifier.fillMaxSize().background(palette.page)) {
        if (state.listPanel.shown) {
            ConversationList(state, brand, onNewConversation, Modifier.width(state.listPanel.width).fillMaxHeight().background(palette.panel))
        }
        PanelSeam(state.listPanel, PanelSide.Leading, "conversation list")
        val showing = state.current
        val id = state.currentId
        if (state.composing || showing == null || id == null) {
            // The New conversation page, which is also what shows with no conversation, so a newcomer starts on it. It
            // steps aside while a dialog is open, so the dialog's choices are the only ones on screen and the cards stop
            // looking meanwhile.
            if (!state.dialogOpen) {
                FadingScrollColumn(Modifier.fillMaxSize().padding(28.dp), fadeColor = palette.page, scrollbar = true) {
                    NewConversationPage(state, canCancel = showing != null, onStart, notice = brand?.notice)
                }
            }
        } else {
            key(id) { Follow(state, showing, id) }
            val reading = remember(state.replyProcessors, state.settings.editor) {
                ReplyReading(state.replyProcessors, SystemOpener(Editor.forTemplate(state.settings.editor)))
            }
            CompositionLocalProvider(LocalReplyReading provides reading) {
                ConversationWindow(
                    showing,
                    state.inspectorPanel,
                    titleActions = {
                        state.shared?.let {
                            Text(it, color = palette.muted, style = type.caption, modifier = Modifier.align(Alignment.CenterVertically))
                        }
                        ActionPill(
                            "Copy as Markdown",
                            ActionKind.Go,
                            onClick = { state.perform(ConsoleAction.CopyConversationAsMarkdown) },
                            density = ActionPillDensity.Thin,
                        )
                        ActionPill(
                            "Export…",
                            ActionKind.Go,
                            onClick = { state.perform(ConsoleAction.ExportConversation) },
                            density = ActionPillDensity.Thin,
                        )
                        ActionPill(
                            "Rename",
                            ActionKind.Go,
                            onClick = { state.perform(ConsoleAction.RenameConversation) },
                            density = ActionPillDensity.Thin,
                        )
                    },
                ) { key(id) { Composer(state, id, onStart) } }
            }
        }
    }
}

/** Shows what a chat writes as it writes it, reading at most ten times a second. */
@OptIn(FlowPreview::class)
@Composable
private fun Follow(state: LibraryState, showing: ConversationState, id: String) {
    LaunchedEffect(id) {
        state.chat(id).written.sample(REFRESH_MILLIS).collect {
            val writing = state.chat(id).writing.value
            // A conversation deleted just now can no longer be read, and what replaced it is already showing.
            val refreshed = withContext(Dispatchers.IO) { runCatching { showing.pager.refreshed() }.getOrNull() }
            showing.show(refreshed ?: return@collect)
            // Set with the entries read after it, so a finished reply never leaves the screen for a moment.
            showing.writing = writing
            state.refreshList()
        }
    }
}

@Composable
private fun ConversationList(state: LibraryState, brand: Brand?, onNewConversation: () -> Unit, modifier: Modifier) {
    val palette = LocalPalette.current
    Column(modifier) {
        brand?.let { BrandLine(it, state) }
        // One button however many agents there are. It opens the New conversation page, where it is named too.
        ActionPill(
            "$NEW_CONVERSATION…",
            ActionKind.Add,
            onClick = onNewConversation,
            modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 4.dp),
        )
        OfflineOnlySwitch(state)
        Box(Modifier.fillMaxWidth().weight(1f)) {
            val list = rememberLazyListState()
            // The table-row cards' flight state: a card reached for across other lines is not taken by them.
            val flight = remember { HoverFlightState() }
            CompositionLocalProvider(LocalHoverFlight provides flight) {
                LazyColumn(Modifier.fillMaxSize(), state = list) {
                    items(state.conversations, key = { it.id }) { conversation ->
                        val asks by state.chat(conversation.id).asks.collectAsState()
                        val showing = conversation.id == state.currentId
                        val goes = remember(conversation) { state.dataGoes(conversation.id) }
                        HoverDetailPopup(
                            detail = { ConversationFactsCard(state, conversation) },
                            // No onClick: a click on the card is the reader copying from it, not choosing the conversation.
                            // The kit's table-row card: beside the line, latching when the pointer rests so it can be reached,
                            // copied and resized from its corner grip.
                            options = TableRowCardOptions,
                        ) {
                            ConversationLine(conversation, showing, asks.isNotEmpty(), goes, { state.perform(ConsoleAction.DeleteConversation) }) {
                                state.select(conversation.id)
                            }
                        }
                    }
                }
            }
            VerticalScrollbar(rememberScrollbarAdapter(list), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(palette.line))
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionPill("Settings", ActionKind.Go, onClick = { state.showingSettings = true })
        }
    }
}

/**
 * The console's mark and name. Hovering over them shows what the host says of itself ([Brand.about]), then what the
 * console finds on this computer, looked at again as the card opens: each agent and whether it can start, the open
 * models, and where agents work.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BrandLine(brand: Brand, state: LibraryState) {
    val palette = LocalPalette.current
    HoverTooltip(
        maxWidth = 420.dp,
        placeBelow = true,
        tooltip = {
            LaunchedEffect(Unit) { state.checks.check() }
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val rows = brand.about + listOfNotNull(loquilisVersion?.let { "Loquilis" to it })
                rows.forEach { (label, value) -> AboutRow(label, value) }
                Text(
                    "On this computer",
                    color = palette.muted,
                    style = type.detail,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = if (rows.isEmpty()) 0.dp else 8.dp),
                )
                computerRows(state).forEach { (label, value) -> AboutRow(label, value) }
            }
        },
    ) {
        Row(
            Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Image(brand.mark, contentDescription = null, Modifier.size(24.dp))
            Text(brand.name, color = palette.ink, style = type.reading, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun AboutRow(label: String, value: String) {
    val palette = LocalPalette.current
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, color = palette.muted, style = type.detail, modifier = Modifier.width(96.dp))
        Text(value, color = palette.ink, style = type.detail)
    }
}

/** [path] with the home folder written as `~`, as the console shows a folder. */
internal fun homeShort(path: String): String {
    val home = System.getProperty("user.home")
    return if (home != null && path.startsWith(home)) "~" + path.removePrefix(home) else path
}

/** What the hover card says of this computer: each shown agent's state, then where agents work. */
internal fun computerRows(state: LibraryState): List<Pair<String, String>> {
    val agents = state.agentNames.map { agent ->
        val readiness = state.checks.readiness[agent]
        val words = if (state.checks.runsHere(agent) && readiness is AgentReadiness.Ready) {
            runnerStatus(state.checks.runner)
        } else {
            statusWord(readiness)
        }
        agentName(agent) to words
    }
    val folder = state.workFolder?.toString()?.let(::homeShort)
    return agents + ("Work folder" to (folder ?: "asked for as an agent starts"))
}

/** An open-model agent's state in a word or two, with its models once it has some. */
internal fun runnerStatus(runner: RunnerState?): String = when (runner) {
    null -> "Checking"
    RunnerState.NotInstalled -> "Ollama not installed"
    RunnerState.NotRunning -> "Ollama not running"
    RunnerState.NoModels -> "Ollama running, no model yet"
    is RunnerState.Ready -> "Ready · " + runner.models.joinToString(", ")
}

@Composable
private fun ConversationLine(
    conversation: Conversation,
    selected: Boolean,
    asking: Boolean,
    goes: DataGoes,
    onDelete: () -> Unit,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    Row(
        Modifier.fillMaxWidth()
            .background(if (selected) palette.selection else palette.panel)
            .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 8.dp)) {
            Text(conversation.shownTitle, color = palette.ink, style = type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (asking) {
                Text("Waiting for your answer", color = palette.accent, style = type.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                DataGoesLine(goes, place(conversation))
            }
        }
        if (selected) {
            ActionPill("Delete", ActionKind.Remove, onClick = onDelete, density = ActionPillDensity.Thin, modifier = Modifier.padding(start = 6.dp, end = 12.dp))
        }
    }
}

/** The mark for where data goes. */
internal val DataGoes.mark: String
    get() = when (this) {
        is DataGoes.ToCompany -> "☁️"
        DataGoes.StaysHere -> "🔒"
        DataGoes.ModelHere -> "🔧"
        DataGoes.Unknown -> "❔"
    }

/**
 * [text] after where data goes, as a mark on a colored disc so it shows on any background: blue for sent
 * away, green for staying here, gray for not known. The one way the console shows it, wherever it does.
 */
@Composable
internal fun DataGoesLine(goes: DataGoes, text: String) {
    val palette = LocalPalette.current
    val disc = when (goes) {
        is DataGoes.ToCompany -> palette.accent
        DataGoes.StaysHere, DataGoes.ModelHere -> palette.local
        DataGoes.Unknown -> palette.line
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(Modifier.size(16.dp).clip(CircleShape).background(disc), contentAlignment = Alignment.Center) {
            // A glyph sized to its 16 dp disc, not text, so it stays out of the console's type.
            Text(goes.mark, fontSize = 8.sp, lineHeight = 8.sp)
        }
        // One line wherever it sits, and when that cuts it short a hover shows the rest.
        OverflowTooltipText(text, style = type.caption, color = palette.muted)
    }
}

/** Where data goes, in words a newcomer can act on. Says only what is known. */
internal val DataGoes.words: String
    get() = when (this) {
        is DataGoes.ToCompany -> "Sent to $company"
        DataGoes.StaysHere -> "Stays on this computer"
        DataGoes.ModelHere -> "Model on this computer; its tools can reach the network"
        DataGoes.Unknown -> "Not known where this goes"
    }

internal fun agentLabel(cli: String) = when (cli) {
    "opencode" -> "OpenCode"
    else -> cli.replaceFirstChar(Char::uppercase)
}

/** Where a conversation's agent worked, and which agent it was. */
private fun place(conversation: Conversation) = listOf(
    conversation.workspace_path.substringAfterLast('/'),
    agentLabel(conversation.agent?.cli.orEmpty()),
    conversation.modelInUse.orEmpty(),
).filter { it.isNotEmpty() }.joinToString(" · ")

/** The agent's oldest question, with what it wants to do spelled out and every answer one click away. */
@Composable
private fun AskCard(ask: PermissionAsk, more: Int, onAnswer: (Decision) -> Unit) {
    val palette = LocalPalette.current
    Column(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 12.dp)
            .clip(RoundedCornerShape(10.dp))
            .border(1.dp, palette.accent, RoundedCornerShape(10.dp))
            .background(palette.page)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val title = "May the agent use ${ask.tool}?" + if (more > 0) " ($more more after this)" else ""
        Text(title, color = palette.ink, style = type.body, fontWeight = FontWeight.SemiBold)
        if (ask.description.isNotBlank()) Text(ask.description, color = palette.muted, style = type.detail)
        if (ask.detail.isNotBlank()) {
            Text(
                ask.detail,
                color = palette.ink,
                style = type.code,
                maxLines = 6,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().background(palette.panel).padding(8.dp),
            )
        }
        // A question with answers, so the dialog buttons: the answer filled, the others dismiss-weight.
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            DialogConfirmButton("Allow", onClick = { onAnswer(Decision.DECISION_ALLOW_ONCE) })
            DialogDismissButton("Deny", onClick = { onAnswer(Decision.DECISION_DENY) })
            ask.remember?.let { rule ->
                DialogDismissButton("Always allow $rule in this folder", onClick = { onAnswer(Decision.DECISION_ALLOW_ALWAYS) }, modifier = Modifier.weight(1f, fill = false))
            }
        }
    }
}

/**
 * Holds a question about the person's files in a chat that cannot open them, which a small model may answer anyway
 * by making something up. It names [chat], says what it cannot open in the host's [words] (or as the files in
 * [folder]), and offers [offer], which can open them, when the console has one, and sending it here.
 */
@Composable
private fun FilesCard(chat: String, offer: String?, folder: String?, words: FolderWords, onAsk: () -> Unit, onSendAnyway: () -> Unit) {
    ChoiceCard(filesCardTitle(chat, words), filesCardWords(chat, offer?.let(::agentLabel), folder, words)) {
        if (offer != null) DialogConfirmButton("Ask ${agentLabel(offer)}", onClick = onAsk)
        DialogDismissButton("Send here anyway", onClick = onSendAnyway)
    }
}

/** A choice to make before going on, above the box to write in: what it is, why, and its [buttons]. */
@Composable
private fun ChoiceCard(title: String, words: String, buttons: @Composable RowScope.() -> Unit) {
    val palette = LocalPalette.current
    Column(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 12.dp)
            .clip(RoundedCornerShape(10.dp))
            .border(1.dp, palette.accent, RoundedCornerShape(10.dp))
            .background(palette.page)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title, color = palette.ink, style = type.body, fontWeight = FontWeight.SemiBold)
        Text(words, color = palette.muted, style = type.detail)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, content = buttons)
    }
}

/** The files card's title: what [chat] cannot open, in the host's [words]. */
internal fun filesCardTitle(chat: String, words: FolderWords = FolderWords()): String = "$chat cannot open ${words.short}"

/**
 * What the files card says: what [chat] cannot open and so cannot answer, what it answers from instead, and [offer] by
 * name when there is an agent to offer. [folder] is shown when the host has not named what the folder holds.
 */
internal fun filesCardWords(chat: String, offer: String?, folder: String?, words: FolderWords = FolderWords()): String {
    val holds = words.holds ?: ("the files in your work folder" + folder?.let { " ($it)" }.orEmpty())
    val why = "$chat cannot open $holds, so it cannot answer ${words.cannotAnswer}. It answers only from what is typed " +
        "in this conversation and what the model already knows."
    return if (offer != null) "$why $offer can read them, with a model on this computer: Ask $offer starts a new conversation there with your question."
    else "$why Paste the part you mean into your message, or send it as it is."
}

/** A model held back from loading because it would take most of the free memory: load it, or choose another. */
@Composable
private fun MemoryCard(load: ModelMemory, onLoad: () -> Unit, onOther: (() -> Unit)?) {
    ChoiceCard(MEMORY_TITLE, memoryWords(load)) {
        DialogConfirmButton("Load it", onClick = onLoad)
        if (onOther != null) DialogDismissButton("Choose another model", onClick = onOther)
    }
}

internal const val MEMORY_TITLE: String = "This model would take most of the free memory"

/** What the memory card says: the model's size, what is free, and what a tight load feels like. */
internal fun memoryWords(load: ModelMemory): String =
    "${load.model} holds about ${gb(load.needsGb)} while it answers, and about ${gb(load.freeGb)} is free now. The computer may stop " +
        "responding for a few seconds while it loads. Closing other apps frees memory, and a smaller model needs less. Sending a message loads it too."

/** Send and Stop: the chat's own buttons, bigger than the kit's pills because writing is what the window is for. */
@Composable
private fun ComposerButton(
    label: String,
    background: Color,
    ink: Color,
    enabled: Boolean = true,
    leading: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .clip(RoundedCornerShape(18.dp))
            .background(background)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        leading?.invoke()
        Text(label, color = ink, style = type.body)
    }
}

/** A stop square, the sign media players use, so Stop stands out from Send while the agent works. */
@Composable
private fun StopSquare(ink: Color) {
    Box(Modifier.size(9.dp).clip(RoundedCornerShape(1.5.dp)).background(ink))
}

/**
 * Return sends and Shift-Return starts a new line. What the agent never got comes back here. A question about the
 * person's files waits, when this conversation's agent cannot open them, with [onStart] offering one that can.
 */
@Composable
private fun Composer(state: LibraryState, id: String, onStart: (agent: String) -> Unit) {
    val palette = LocalPalette.current
    val chat = state.chat(id)
    val status by chat.status.collectAsState()
    val asks by chat.asks.collectAsState()
    val heavy by chat.held.collectAsState()
    val text = state.drafts[id].orEmpty()
    val canSend = text.isNotBlank()
    // Why the last message could not go. It stays typed, for once it can.
    var refused by remember { mutableStateOf<String?>(null) }
    // A question about the person's files, held for them to choose where to ask it. Editing it lets it go.
    var held by remember { mutableStateOf<String?>(null) }
    fun send() {
        if (!canSend) return
        if (state.holdsForFiles(id, text)) {
            held = text
            return
        }
        refused = state.send(text)
        if (refused == null) state.drafts.remove(id)
    }

    // The model loads while the person reads and types, not after they send: on opening, and on typing after a pause
    // long enough for it to have been let go of. The chat ignores the calls it does not need.
    LaunchedEffect(id) { chat.prepare() }
    LaunchedEffect(id, text.isEmpty()) { if (text.isNotEmpty()) chat.prepare() }

    LaunchedEffect(status) {
        val unsent = (status as? ChatStatus.Failed)?.unsent.orEmpty()
        if (unsent.isNotEmpty() && state.drafts[id].isNullOrEmpty()) state.drafts[id] = unsent.joinToString("\n\n")
    }

    Column(Modifier.fillMaxWidth().background(palette.panel)) {
        Box(Modifier.fillMaxWidth().background(palette.line).padding(top = 1.dp))
        asks.firstOrNull()?.let { ask -> AskCard(ask, asks.size - 1) { chat.answer(ask, it) } }
        if (held != null && held == text) {
            val other = state.filesAgent
            val conversation = state.store.conversation(id)
            FilesCard(
                chat = agentName(conversation?.agent?.cli ?: "local"),
                offer = other,
                folder = conversation?.workspace_path?.takeIf(String::isNotEmpty)?.let(::homeShort),
                words = state.folderWords,
                onAsk = {
                    state.carryToNewConversation(text)
                    held = null
                    other?.let(onStart)
                },
                onSendAnyway = {
                    held = null
                    refused = state.sendAnyway(text)
                    if (refused == null) state.drafts.remove(id)
                },
            )
        }
        heavy?.let { load ->
            val cli = state.store.conversation(id)?.agent?.cli
            MemoryCard(load, onLoad = chat::loadAnyway, onOther = cli?.let { { onStart(it) } })
        }
        val now by produceState(Instant.now(), status) {
            while (status is ChatStatus.Working) {
                value = Instant.now()
                delay(CLOCK_MILLIS)
            }
        }
        refused?.let { line ->
            Text(line, color = palette.failed, style = type.detail, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp))
        }
        statusLine(status, now)?.let { line ->
            Text(
                line,
                color = if (status is ChatStatus.Failed) palette.failed else palette.muted,
                style = type.detail,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            BasicTextField(
                value = text,
                onValueChange = { state.drafts[id] = it },
                textStyle = type.reading.copy(color = palette.ink),
                cursorBrush = SolidColor(palette.ink),
                maxLines = 8,
                modifier = Modifier.weight(1f)
                    .heightIn(min = 36.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .border(1.dp, palette.line, RoundedCornerShape(18.dp))
                    .background(palette.page)
                    .padding(horizontal = 14.dp, vertical = 9.dp)
                    .onPreviewKeyEvent { event ->
                        val isReturn = event.key == Key.Enter && !event.isShiftPressed
                        if (isReturn && event.type == KeyEventType.KeyDown) send()
                        isReturn
                    },
                decorationBox = { field ->
                    Box {
                        if (text.isEmpty()) Text("Message", color = palette.muted, style = type.reading)
                        field()
                    }
                },
            )
            if (status is ChatStatus.Working) ComposerButton("Stop", palette.failed, Color.White, leading = { StopSquare(Color.White) }) { chat.interrupt() }
            ComposerButton(
                "Send",
                if (canSend) palette.accent else palette.line,
                if (canSend) palette.userInk else palette.muted,
                enabled = canSend,
            ) { send() }
        }
        // Read again as the chat moves on, since the model in use is only known once it answers.
        val goes = remember(id, status) { state.dataGoes(id) }
        val line = remember(id, status, state.offlineOnly) { state.goesLine(id) + if (state.offlineOnly) " · offline only" else "" }
        Box(Modifier.padding(start = 24.dp, end = 16.dp, top = 5.dp, bottom = 9.dp)) { DataGoesLine(goes, line) }
    }
}

internal fun statusLine(status: ChatStatus, now: Instant): String? = when (status) {
    ChatStatus.Idle -> null
    ChatStatus.Loading -> "Loading the model…"
    is ChatStatus.Working -> {
        val working = "Working… ${wholeSeconds(Duration.between(status.since, now).seconds.coerceAtLeast(0))}"
        when (status.waiting) {
            0 -> working
            1 -> "$working · 1 message waiting"
            else -> "$working · ${status.waiting} messages waiting"
        }
    }
    is ChatStatus.Failed -> status.reason
}

/**
 * Turns offline only on and off, and while it is on says whether this computer is off the network, looking
 * again every few seconds, so a person can see sending is possible before they write.
 */
@Composable
internal fun OfflineOnlySwitch(state: LibraryState, modifier: Modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
    val palette = LocalPalette.current
    val on = state.offlineOnly
    LaunchedEffect(on) {
        while (on) {
            state.lookAtNetworks()
            delay(NETWORK_LOOK_MILLIS)
        }
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Toggle("Offline only", on) { state.changeOfflineOnly(it) }
        if (on) {
            val joined = state.joined
            if (joined.isEmpty()) {
                DataGoesLine(DataGoes.StaysHere, "Off the network. Local models only.")
            } else {
                Text("On a network (${joined.joinToString()}). Nothing is sent until it is off.", color = palette.failed, style = type.caption)
            }
        }
    }
}

private const val NETWORK_LOOK_MILLIS = 3_000L

/**
 * A setting that is on or off, as the kit's slide toggle with its label. Every on-or-off
 * choice the console offers comes through here. Plain on and off, not good and bad, so not red and green.
 */
@Composable
internal fun Toggle(label: String, on: Boolean, onChange: (Boolean) -> Unit) {
    LabeledSlideToggle(label, on, onChange, colors = SlideToggleDefaults.primaryColors())
}

/** How long what a copy or export did stays beside the title. */
private const val SHARED_MILLIS = 4_000L
