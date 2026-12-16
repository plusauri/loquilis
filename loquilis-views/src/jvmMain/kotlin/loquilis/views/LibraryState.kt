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
import loquilis.agents.OllamaSetup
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

    /** The agent whose card shows because a conversation was asked of it before it was ready, or null. */
    public var notReady: String? by mutableStateOf<String?>(null)

    /** Whether the agents card, every agent and what it still needs, is showing. */
    public var showingAgents: Boolean by mutableStateOf(false)

    /** Whether any of the console's dialogs is showing. */
    public val dialogOpen: Boolean
        get() = choosingAgent != null || setup != null || notReady != null || showingAgents || showingSettings || renaming != null || deleting != null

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

    /** The agent chosen in the new-conversation card while it shows, or null when it does not. */
    public var choosingAgent: String? by mutableStateOf<String?>(null)

    /** What is typed in the new-conversation card's Name box. Blank lets the first message name it. */
    public var newName: String by mutableStateOf("")

    /** The name given at Create, held until the host has chosen a folder and [newConversation] runs. */
    private var namedAtCreate = ""

    /** Opens the new-conversation card, blank, on the agent of the latest conversation, or the first. */
    public fun startChoosing() {
        val names = agentNames
        newName = ""
        choosingAgent = conversations.firstNotNullOfOrNull { c -> c.agent?.cli?.takeIf { it in names } } ?: names.first()
    }

    /** From a setup dialog back to the new-conversation card, on [agent] and with the name typed before. */
    public fun backToChoosing(agent: String) {
        setup = null
        newName = namedAtCreate
        choosingAgent = agent
    }

    /** Closes the card and keeps its name for the conversation about to start. Returns the agent chosen. */
    public fun chosen(agent: String): String {
        namedAtCreate = newName.trim()
        choosingAgent = null
        return agent
    }

    /** What [agent] says it is, for choosing between agents. */
    public fun describe(agent: String): String = agents[agent]?.description.orEmpty()

    /** Where a new conversation with [agent] would send what is written in it. */
    public fun agentDataGoes(agent: String): DataGoes = agents[agent]?.dataGoes(null) ?: DataGoes.Unknown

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

    public var conversations: List<Conversation> by mutableStateOf(store.conversations(LISTED))
        private set
    public var current: ConversationState? by mutableStateOf(first?.let { ConversationState(store, it) })
        private set

    private val chats = HashMap<String, LiveChat>()

    /** The setup showing, for an agent that is not ready to start. */
    public var setup: SetupState? by mutableStateOf<SetupState?>(null)

    /**
     * Whether [agent] can start a conversation now. One that is not ready (its tool missing, or signed out) shows
     * what it needs and says no. One with a setup always shows it, which is also where its model is chosen, and
     * says no.
     */
    public suspend fun prepare(agent: String): Boolean {
        if (checks.check(agent) !is AgentReadiness.Ready) {
            notReady = agent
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
        val showing = current
        if (showing == null) current = ConversationState(store, conversationId).also { it.following = true } else showing.open(conversationId)
    }

    /** Starts a conversation for [agent] to work on in [workspace], and shows it. */
    public fun newConversation(workspace: Path, agent: String = agentNames.first(), model: String = "") {
        val title = namedAtCreate.also { namedAtCreate = "" }
        val conversation = store.newConversation(workspace, now(), cli = agent, model = model, title = title)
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
            // Opening the card needs the host, which LibraryWindow brings; see newConversationAsked.
            ConsoleAction.NewConversation -> newConversationAsked++
        }
    }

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
