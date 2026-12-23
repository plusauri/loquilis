package loquilis.views

import androidx.compose.ui.unit.dp
import androidx.compose.runtime.snapshots.SnapshotStateMap
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.squareup.wire.Instant
import java.nio.file.Path
import loquilis.agents.Ollama
import loquilis.agents.OllamaSetup
import loquilis.agents.RunnerState
import loquilis.model.AgentBinding
import loquilis.model.Conversation
import loquilis.store.Agent
import loquilis.store.AgentReadiness
import loquilis.store.DataGoes
import loquilis.store.LiveChat
import loquilis.store.modelInUse
import loquilis.store.Store
import loquilis.store.newConversation
import loquilis.store.OfflineOnly
import loquilis.store.joinedNetworks
import loquilis.store.conversationMarkdown
import loquilis.store.exportConversationZip

/**
 * A library in a window: its conversations, the one showing, and the chats running. A chat keeps
 * recording when another conversation is showing.
 */
public class LibraryState(
    public val store: Store,
    private val agents: Map<String, Agent>,
    first: String? = null,
    private val now: () -> Instant = { java.time.Instant.now() },
    /** What an agent needs set up first, such as a runner and a model, by agent name. */
    private val setups: Map<String, OllamaSetup> = emptyMap(),
    /** The settings to start with, and where a change to them is kept. */
    settings: ConsoleSettings = ConsoleSettings(),
    private val onSettings: (ConsoleSettings) -> Unit = {},
    /** The networks this computer is joined to, read before every send while offline only is on. */
    private val networks: () -> List<String> = ::joinedNetworks,
    /** This computer's memory and free disk, which decide the models a setup suggests. */
    private val memoryGb: () -> Double = OllamaSetup::installedMemoryGb,
    private val freeDiskGb: () -> Double = OllamaSetup::freeDiskGb,
    /** The agents a newcomer is offered first, side by side; the rest show under "More agents". */
    private val featured: List<String> = FEATURED_AGENTS,
    /** Where Copy as Markdown puts its text: the system clipboard, unless a test or a host says otherwise. */
    private val copyText: (String) -> Unit = ::toSystemClipboard,
) {
    /** One agent, under the name `claude`: a shorthand for tests, which a console never needs. */
    internal constructor(store: Store, agent: Agent, first: String? = null, now: () -> Instant = { java.time.Instant.now() }) :
        this(store, mapOf(DEFAULT_AGENT to agent), first, now)

    /** Offline only: nothing is sent while this computer is on a network, nor anywhere but this computer. */
    public var settings: ConsoleSettings by mutableStateOf(settings)
        private set

    public fun change(changed: ConsoleSettings) {
        settings = changed
        onSettings(changed)
    }

    /** What each agent needs before it can start here, and the sign-ins under way. */
    public val checks: AgentChecks = AgentChecks(agents, setups)

    /** The agents offered first, in [featured]'s order, of those this console offers and shows. */
    public val featuredAgents: List<String> get() = featured.filter { it in agentNames }

    /** The other agents this console shows, offered under "More agents". */
    public val moreAgents: List<String> get() = agentNames.filter { it !in featured }

    /** Whether any of the console's dialogs is showing. */
    public val dialogOpen: Boolean
        get() = setup != null || showingSettings || renaming != null || deleting != null

    /** Whether the settings card is showing. */
    public var showingSettings: Boolean by mutableStateOf(false)

    public val offlineOnly: Boolean get() = settings.offlineOnly

    public fun changeOfflineOnly(on: Boolean): Unit = change(settings.copy(offlineOnly = on))

    /** The conversation list down the left. Its fold and width are kept with the settings. */
    public val listPanel: PanelState = PanelState(settings.listShown, settings.listWidth.dp, LIST_MIN, LIST_MAX) {
        change(this.settings.copy(listShown = it.shown, listWidth = it.width.value.roundToInt()))
    }

    /** The inspector down the right. Its fold and width are kept with the settings. */
    public val inspectorPanel: PanelState = PanelState(settings.inspectorShown, settings.inspectorWidth.dp, INSPECTOR_MIN, INSPECTOR_MAX) {
        change(this.settings.copy(inspectorShown = it.shown, inspectorWidth = it.width.value.roundToInt()))
    }

    /**
     * Whether the New conversation page shows in place of the conversation. With no conversation showing, the page
     * shows anyway: it is what a newcomer sees first, and the same page every time after.
     */
    public var composing: Boolean by mutableStateOf(false)

    /** What is typed in the New conversation page's Name box. Blank lets the first message name it. */
    public var newName: String by mutableStateOf("")

    /** The name given at Start, held until the host has chosen a folder and [newConversation] runs. */
    private var namedAtCreate = ""

    /** The agent Return starts on the New conversation page: the latest conversation's, or the first offered. */
    public val defaultAgent: String
        get() = conversations.firstNotNullOfOrNull { c -> c.agent?.cli?.takeIf { it in agentNames } }
            ?: (featuredAgents + agentNames).first()

    /** How many times the New conversation page was asked for, so its Name box takes the keys each time. */
    public var choosingAsked: Int by mutableStateOf(0)
        private set

    /** Opens the New conversation page, blank, with the keys in its Name box. */
    public fun startChoosing() {
        newName = ""
        waitingForFolder = null
        composing = true
        choosingAsked++
    }

    /** Leaves the New conversation page for the conversation showing before it. */
    public fun cancelChoosing() {
        composing = false
        carried = null
        waitingForFolder = null
    }

    /** Back to the New conversation page, with the name typed before, from a setup or an agent found not ready. */
    public fun backToChoosing() {
        setup = null
        newName = namedAtCreate
        composing = true
    }

    /**
     * Keeps the page's name for the conversation about to start. Returns the agent chosen. The page stays until the
     * conversation shows ([select]), so nothing else shows for the moment the agent is looked at.
     */
    public fun chosen(agent: String): String {
        namedAtCreate = newName.trim()
        return agent
    }

    /** What [agent] says it is, for choosing between agents. */
    public fun describe(agent: String): String = agents[agent]?.description.orEmpty()

    /** Where a new conversation with [agent] would send what is written in it. */
    public fun agentDataGoes(agent: String): DataGoes {
        // An agent on a model set up here is asked about the model its setup would offer first, one on this computer
        // (Ollama also forwards some models to their makers, which the setup shows for itself). With none, it says
        // what it can without one.
        val model = (checks.runner as? RunnerState.Ready)?.models
            ?.firstOrNull { !Ollama.isCloudModel(it) }
            ?.takeIf { checks.runsHere(agent) }
        val starting = model?.let { Conversation(agent = AgentBinding(cli = agent, model = it)) }
        return agents[agent]?.dataGoes(starting) ?: DataGoes.Unknown
    }

    /**
     * Whether [agent] runs on an open model on this computer, which is free and needs no account: those the host
     * hands a model setup. The New conversation page sets their cards apart from the ones that work through an account.
     */
    public fun onOpenModel(agent: String): Boolean = checks.runsHere(agent)

    /** Every agent this console can start, shown in the list or not. */
    public val allAgentNames: List<String> get() = agents.keys.toList()

    /** Shows or hides [agent]'s new-conversation link. The last one shown stays, so a conversation can always start. */
    public fun showAgent(agent: String, shown: Boolean) {
        val hidden = if (shown) settings.hiddenAgents - agent else settings.hiddenAgents + agent
        if (agents.keys.all { it in hidden }) return
        change(settings.copy(hiddenAgents = hidden))
    }

    /** The networks joined when last looked, for showing. A send looks again. */
    public var joined: List<String> by mutableStateOf<List<String>>(emptyList())
        private set

    public suspend fun lookAtNetworks() {
        joined = withContext(Dispatchers.IO) { networks() }
    }

    /** Why a message in [conversationId] cannot be sent now, or null when it can. */
    public fun refusal(conversationId: String): String? =
        missingAgent(conversationId)?.let { "This conversation was with $it, which this console does not offer, so it cannot go on here." }
            ?: if (!offlineOnly) null else OfflineOnly.refusal(dataGoes(conversationId), networks().also { joined = it })

    /**
     * The agent [conversationId] was held with, when this console does not offer it. Such a conversation can be
     * read but not continued: handing it to another agent would send its history somewhere it never went.
     */
    private fun missingAgent(conversationId: String): String? =
        store.conversation(conversationId)?.agent?.cli?.takeIf { it.isNotEmpty() && it !in agents }

    /** The agents a new conversation can start with, by their command-line tool's name. */
    public val agentNames: List<String> get() = agents.keys.filter { it !in settings.hiddenAgents }.ifEmpty { agents.keys.toList() }

    /** Whether a new conversation with [agent] needs a folder to work on. */
    public fun needsFolder(agent: String): Boolean = agents[agent]?.needsFolder ?: true

    /**
     * The folder a new conversation works in without asking, when the host has one: an embedding app's own
     * workspace, set and kept current by the host. Null, the default, asks each time.
     */
    public var workFolder: Path? by mutableStateOf<Path?>(null)

    /**
     * What every reply is read with, in order: [standardReplyProcessors] unless the host adds its own, such as links
     * to its own documents. Decision: `doc/decisions/0004-reply-processors.md`.
     */
    public var replyProcessors: List<ReplyProcessor> by mutableStateOf(standardReplyProcessors)

    public var conversations: List<Conversation> by mutableStateOf(store.conversations(LISTED))
        private set
    public var current: ConversationState? by mutableStateOf(first?.let { ConversationState(store, it) })
        private set

    private val chats = HashMap<String, LiveChat>()

    /** The setup showing, for an agent that is not ready to start. */
    public var setup: SetupState? by mutableStateOf<SetupState?>(null)

    /**
     * Whether [agent] can start a conversation now. One that is not ready (its tool missing, or signed out) goes back
     * to the New conversation page, where its card says what it needs, and says no. One with a setup always shows it, which is also where its model is chosen, and
     * says no.
     */
    public suspend fun prepare(agent: String): Boolean {
        if (checks.check(agent) !is AgentReadiness.Ready) {
            // Its card on the page now says what it needs.
            backToChoosing()
            return false
        }
        val needed = setups[agent] ?: return true
        val shown = SetupState(agent, needed, memoryGb = memoryGb(), freeDiskGb = freeDiskGb, lastUsed = lastModel(agent), offlineOnly = offlineOnly, toolsOnly = agents[agent]?.modelNeedsTools == true)
        setup = shown
        shown.refresh()
        return false
    }

    /** The model [agent]'s latest conversation used, so it can be offered first. */
    private fun lastModel(agent: String): String? = conversations
        .filter { it.agent?.cli == agent }
        .firstNotNullOfOrNull { it.modelInUse }

    /** Counts asks to copy the conversation showing, for the window to answer off the UI thread. */
    public var copyAsked: Int by mutableStateOf(0)
        private set

    /** Counts asks to export the conversation showing, for the window to answer with a place to save it. */
    public var exportAsked: Int by mutableStateOf(0)
        private set

    /** What the last copy or export did, in a few words, shown beside the conversation's title for a moment. */
    public var shared: String? by mutableStateOf<String?>(null)

    /** Puts the conversation showing on the clipboard as Markdown ([conversationMarkdown]), to paste anywhere. */
    public suspend fun copyAsMarkdown() {
        val id = currentId ?: return
        val markdown = withContext(Dispatchers.IO) { conversationMarkdown(store, id, ::agentName) }
        copyText(markdown)
        shared = "Copied as Markdown"
    }

    /** The name an export of the conversation showing is offered under, safe as a file name on every system. */
    public fun exportName(): String =
        (conversations.firstOrNull { it.id == currentId }?.title?.ifBlank { null } ?: "Conversation")
            .replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), " ").replace(Regex("\\s+"), " ").trim().take(80) + ".zip"

    /**
     * Writes the conversation showing to [zip]: its Markdown beside an export that [loquilis.store.importConversation]
     * reads back ([exportConversationZip]). Thinking stays out, as in every export unless asked for.
     */
    public suspend fun exportTo(zip: Path) {
        val id = currentId ?: return
        shared = runCatching {
            withContext(Dispatchers.IO) { exportConversationZip(store, id, zip, now(), ::agentName) }
            "Exported to ${zip.fileName}"
        }.getOrElse { "The export failed: ${it.message ?: it::class.simpleName}" }
    }

    /** Counts asks for a new conversation that came by action rather than by the button, for the window to answer. */
    public var newConversationAsked: Int by mutableStateOf(0)
        private set

    /** The conversation being renamed while the rename dialog shows, or null when it does not. */
    public var renaming: Conversation? by mutableStateOf<Conversation?>(null)
        private set

    /** What is typed in the rename dialog. */
    public var newTitle: String by mutableStateOf("")

    /** Opens the rename dialog on [conversation], with its name as it reads now. */
    public fun startRenaming(conversation: Conversation) {
        newTitle = conversation.title
        renaming = conversation
    }

    public fun cancelRename() {
        renaming = null
    }

    /**
     * Names the conversation being renamed [newTitle]. A blank name changes nothing: the first message has already
     * named it, so there is nothing left to fall back to.
     */
    public suspend fun rename() {
        val conversation = renaming ?: return
        val title = newTitle.trim()
        renaming = null
        if (title.isEmpty() || title == conversation.title) return
        val showing = current?.takeIf { it.pager.conversationId == conversation.id }
        val refreshed = withContext(Dispatchers.IO) {
            store.renameConversation(conversation.id, title)
            showing?.let { runCatching { it.pager.refreshed() }.getOrNull() }
        }
        refreshed?.let { showing?.show(it) }
        refreshList()
    }

    /** The conversation waiting on the user to confirm its deletion. */
    public var deleting: Conversation? by mutableStateOf<Conversation?>(null)

    /** What is typed and not sent, by conversation. */
    public val drafts: SnapshotStateMap<String, String> = mutableStateMapOf<String, String>()

    /** The id of the conversation showing, which a search hit can change. */
    public val currentId: String? get() = current?.pager?.conversationId

    public fun chat(conversationId: String): LiveChat =
        synchronized(chats) { chats.getOrPut(conversationId) { LiveChat(store, conversationId, agentOf(conversationId), now) } }

    /**
     * The agent a stored conversation goes on with. When that agent is not offered here, the first one stands in
     * only so the conversation can be shown; [refusal] keeps anything from being sent through it.
     */
    private fun agentOf(conversationId: String): Agent =
        agents[store.conversation(conversationId)?.agent?.cli] ?: agents.values.first()

    /** Where what is written in [conversationId] goes, as its agent can tell from what it uses. */
    public fun dataGoes(conversationId: String): DataGoes =
        if (missingAgent(conversationId) != null) DataGoes.Unknown
        else agentOf(conversationId).dataGoes(store.conversation(conversationId))

    /** What [conversationId] says beside where its data goes: the model, once one is known. */
    public fun goesLine(conversationId: String): String =
        listOfNotNull(dataGoes(conversationId).words, store.conversation(conversationId)?.modelInUse).joinToString(" · ")

    public fun select(conversationId: String) {
        composing = false
        val showing = current
        if (showing == null) current = ConversationState(store, conversationId).also { it.following = true } else showing.open(conversationId)
    }

    /** The agent and model of a new conversation waiting for its folder, which the host is still making. */
    private var waitingForFolder: Pair<String, String>? = null

    /**
     * Keeps a new conversation with [agent] and [model] waiting, when the host has no folder for it yet and has gone
     * to make one, such as by setting up its workspace. [folderReady] starts it.
     */
    public fun awaitFolder(agent: String, model: String) {
        waitingForFolder = agent to model
    }

    /**
     * Starts the conversation waiting for a folder ([awaitFolder]) in [folder], and shows it, so a person who set up a
     * folder midway comes back to the conversation they asked for. Says whether one was waiting.
     */
    public fun folderReady(folder: Path): Boolean {
        val (agent, model) = waitingForFolder ?: return false
        waitingForFolder = null
        newConversation(folder, agent, model)
        return true
    }

    /** Starts a conversation for [agent] to work on in [workspace], and shows it. */
    public fun newConversation(workspace: Path, agent: String = agentNames.first(), model: String = "") {
        val title = namedAtCreate.also { namedAtCreate = "" }
        waitingForFolder = null
        val conversation = store.newConversation(workspace, now(), cli = agent, model = model, title = title)
        carried?.let { (text, from) ->
            drafts[conversation.id] = text
            if (from != null && drafts[from] == text) drafts.remove(from)
        }
        carried = null
        refreshList()
        select(conversation.id)
    }

    /** Does what [action] names. Whatever asks, a key or a button, comes through here. */
    public fun perform(action: ConsoleAction) {
        when (action) {
            ConsoleAction.DeleteConversation -> deleting = conversations.firstOrNull { it.id == currentId }
            ConsoleAction.RenameConversation -> conversations.firstOrNull { it.id == currentId }?.let(::startRenaming)
            ConsoleAction.ToggleConversationList -> listPanel.toggle()
            ConsoleAction.ToggleInspector -> inspectorPanel.toggle()
            // Opening the page needs the host, which LibraryWindow brings; see newConversationAsked.
            ConsoleAction.NewConversation -> newConversationAsked++
            // Both need the window: the clipboard copy runs off the UI thread, the export asks where to save.
            ConsoleAction.CopyConversationAsMarkdown -> if (currentId != null) copyAsked++
            ConsoleAction.ExportConversation -> if (currentId != null) exportAsked++
        }
    }

    /**
     * Does what [action] names, once, when a key and the menu both hear one press. A menu line shows its key, and
     * on some systems the menu then acts on that key as well as the window, so the second of the two within
     * [ECHO_MILLIS] is taken as the same press.
     */
    internal fun perform(action: ConsoleAction, by: AskedBy, atMillis: Long = System.currentTimeMillis()) {
        val last = lastAsked
        if (last != null && last.action == action && last.by != by && atMillis - last.atMillis < ECHO_MILLIS) {
            lastAsked = null
            return
        }
        lastAsked = Asked(action, by, atMillis)
        perform(action)
    }

    private var lastAsked: Asked? = null

    /** Ends the agent and removes the conversation from this library. What the agent keeps itself stays. */
    public suspend fun confirmDelete() {
        val conversation = deleting ?: return
        val id = conversation.id
        deleting = null
        conversations = conversations.filter { it.id != id }
        drafts.remove(id)
        if (currentId == id) {
            val next = conversations.firstOrNull()
            if (next == null) current = null else select(next.id)
        }
        withContext(Dispatchers.IO) {
            synchronized(chats) { chats.remove(id) }?.stop()
            store.deleteConversation(id)
        }
        refreshList()
    }

    /** Conversations where the person chose to send a question about their files anyway, so they are not asked again. */
    private val sendingAnyway = HashSet<String>()

    /**
     * Whether [text] waits before it goes in [conversationId], for the person to choose where to ask it: its agent
     * cannot open files ([Agent.readsFiles]), it seems to ask about some ([asksAboutFiles]), and the person has not
     * already chosen to send such questions here anyway.
     */
    public fun holdsForFiles(conversationId: String, text: String): Boolean =
        conversationId !in sendingAnyway && missingAgent(conversationId) == null &&
            !agentOf(conversationId).readsFiles && asksAboutFiles(text)

    /** Sends [text] in the conversation showing although it was held for files, and holds nothing more there. */
    public fun sendAnyway(text: String): String? {
        currentId?.let(sendingAnyway::add)
        return send(text)
    }

    /** The host's words for what a conversation's folder holds, for the files card. */
    public var folderWords: FolderWords by mutableStateOf(FolderWords())

    /**
     * The agent offered for a question held for files: one that can open them and runs on a model on this computer,
     * so the question goes no further than where it was asked. Null when this console has none.
     */
    public val filesAgent: String?
        get() = (agentNames + allAgentNames).firstOrNull { agents[it]?.readsFiles == true && checks.runsHere(it) }

    /** A message to be the draft of the next conversation started, and the conversation it leaves once that starts. */
    private var carried: Pair<String, String?>? = null

    /** Makes [text] the draft of the next conversation started, as a question taken to [filesAgent] is. */
    public fun carryToNewConversation(text: String) {
        carried = text to currentId
    }

    /** Sends [text] in the conversation showing, or says why it cannot go. */
    public fun send(text: String): String? {
        val showing = current ?: return null
        refusal(showing.pager.conversationId)?.let { return it }
        showing.following = true
        chat(showing.pager.conversationId).send(text)
        refreshList()
        return null
    }

    public fun refreshList() {
        conversations = store.conversations(LISTED)
    }

    /** Stops every agent and waits for what they produced to reach the disk. */
    public fun close() {
        checks.close()
        synchronized(chats) { chats.values.toList() }.forEach(LiveChat::stop)
        agents.values.forEach(Agent::close)
    }

    private companion object {
        const val LISTED = 500
    }
}

internal const val NEW_CONVERSATION = "New conversation"
private const val DEFAULT_AGENT = "claude"

/** Claude and the two that run free on a model on this computer, side by side (owner, 2026-12-16). */
public val FEATURED_AGENTS: List<String> = listOf("claude", "local", "opencode")

internal val Conversation.shownTitle: String get() = title.ifEmpty { NEW_CONVERSATION }

/** Puts [text] on the system clipboard. */
internal fun toSystemClipboard(text: String) {
    java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(text), null)
}

/** What asked for an action: a key the window heard, or a line of the menu bar. */
internal enum class AskedBy { Key, Menu }

private data class Asked(val action: ConsoleAction, val by: AskedBy, val atMillis: Long)

/** How close a key and a menu line must come to be one press. A person cannot ask twice this fast. */
internal const val ECHO_MILLIS: Long = 400
