package loquilis.store

import loquilis.agents.CommandPath

import loquilis.agents.ChatMessage
import loquilis.agents.HttpChatSession
import loquilis.agents.Ollama
import loquilis.agents.OpenAiChatParser
import loquilis.model.TextRole
import com.squareup.wire.Instant
import java.io.File
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import loquilis.agents.AgentParser
import loquilis.agents.AgentSession
import loquilis.agents.ClaudeLiveSession
import loquilis.agents.ClaudeStreamParser
import loquilis.agents.AcpParser
import loquilis.agents.GrokLiveSession
import loquilis.agents.OpenCodeLiveSession
import loquilis.agents.MemoryCheck
import loquilis.agents.ModelMemory
import loquilis.agents.ParseOutput
import loquilis.agents.PermissionAsk
import loquilis.agents.SessionEvent
import loquilis.core.BlobSink
import loquilis.core.ContentFactory
import loquilis.core.Ulid
import loquilis.model.AgentBinding
import loquilis.model.Conversation
import loquilis.model.Decision
import loquilis.model.Outcome
import loquilis.model.OutcomeStatus
import loquilis.model.Transport

/** What a [LiveChat] is doing. */
public sealed interface ChatStatus {
    /** Nothing running. A message starts or carries on the agent. */
    public data object Idle : ChatStatus

    /**
     * Nothing running, and the model is being loaded ahead of the first message ([LiveChat.prepare]), which on a
     * cold start can take a minute. A message sent meanwhile goes as usual and waits for the load.
     */
    public data object Loading : ChatStatus

    /** The agent is on a turn, with [waiting] more messages to go when it ends. */
    public data class Working(val waiting: Int, val since: Instant) : ChatStatus

    /** The agent could not start or stopped early. [unsent] never reached it. */
    public data class Failed(val reason: String, val unsent: List<String>) : ChatStatus
}

/** One kind of agent: how to read it, and how to start it for a conversation. */
public interface Agent {
    public fun parser(conversationId: String, blobs: BlobSink, newId: () -> String = Ulid::next): AgentParser

    /** Starts the agent. [firstRawSeq] follows the raw lines the conversation already has. */
    public fun start(conversation: Conversation, parser: AgentParser, firstRawSeq: Long): AgentSession

    /** Whether this one works on a folder of files, which the host then has to ask for. */
    public val needsFolder: Boolean get() = true

    /**
     * Whether it can open the files in its conversation's folder. The window holds a question about them for one
     * that cannot, and offers one that can, rather than trust a small model to say it cannot and stop there.
     */
    public val readsFiles: Boolean get() = true

    /**
     * What this agent is, in a sentence or two a newcomer can choose by, shown where a conversation is started.
     * Each agent says it of itself, so a new one needs no change to the views.
     */
    public val description: String get() = ""

    /** Where what is written in [conversation] goes. Unknown unless the agent can say from what it uses. */
    public fun dataGoes(conversation: Conversation?): DataGoes = DataGoes.Unknown

    /** Whether its model has to call tools, which only some local models can. */
    public val modelNeedsTools: Boolean get() = false

    /**
     * Whether it can start here, or the one thing missing, such as its tool or a sign-in. It may run the tool's own
     * status command, so call it off the UI thread. The default is ready: an agent that needs nothing says nothing.
     * A model to run on is not part of this; that is the setup a host hands the console beside the agent.
     */
    public fun readiness(): AgentReadiness = AgentReadiness.Ready()

    /**
     * Gets [conversation]'s model ready before its first message, such as loading a local model, so the wait falls
     * while the person types. It may take as long as a load does, so call it off the UI thread. Best effort: what
     * fails here shows again, and is reported, when a message starts the agent. The default has nothing to do.
     */
    public fun prepare(conversation: Conversation) {}

    /**
     * Whether [prepare] has a model to load. Only then does a chat call it, and [turnEnded], and say it is loading.
     */
    public val loadsModel: Boolean get() = false

    /**
     * What loading [conversation]'s model would take of this computer's memory, or null when it is loaded already or
     * there is nothing to say. It asks the runner, so call it off the UI thread.
     */
    public fun memoryToLoad(conversation: Conversation): ModelMemory? = null

    /** A turn ended with nothing waiting: the time to say how long the model stays in memory. Called off the UI thread. */
    public fun turnEnded(conversation: Conversation) {}

    /** Lets go of what the agent holds beyond its sessions, such as a model in memory, as the console closes. */
    public fun close() {}
}

/**
 * The copies of Ollama models with a longer context ([Ollama.makeContextCopy]) that an agent runs on, made once each
 * while the console is open. When Ollama will not make one, the model itself is used, as before there were copies:
 * on a computer whose Ollama gives it a long enough context anyway that still works.
 */
internal class ContextCopies(
    private val baseUrl: String,
    private val make: (baseUrl: String, model: String) -> String,
    private val load: (baseUrl: String, model: String, keepAlive: String) -> Unit,
    private val free: (baseUrl: String, model: String) -> Unit,
) {
    private val made = java.util.concurrent.ConcurrentHashMap<String, String>()

    @Volatile private var closed = false

    /** The models it has handed out, which [Agent.close] lets go of. */
    val used: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** The model to run in place of [model], a local Ollama model's name with no provider before it. */
    fun runOn(model: String): String {
        val running = if (Ollama.isCloudModel(model) || !Ollama.isLoopback(baseUrl)) model
        else made[model] ?: runCatching { make(baseUrl, model) }.getOrNull()?.also { made[model] = it } ?: model
        used += running
        return running
    }

    /** Makes [model]'s copy if need be and loads it for [keepAlive]. Throws when Ollama cannot. */
    fun prepare(model: String, keepAlive: String) {
        if (Ollama.isCloudModel(model) || !Ollama.isLoopback(baseUrl)) return
        if (closed) return
        val running = runOn(model)
        load(baseUrl, running, keepAlive)
        // The console closed while it loaded: nothing else would let go of it now.
        if (closed) free(baseUrl, running)
    }

    /** Lets go of every model handed out, and loads no more. */
    fun close() {
        closed = true
        used.forEach { free(baseUrl, it) }
    }
}

/**
 * Where a conversation's words go, from the addresses and settings actually in use, never from a name.
 * Doubt reads as [Unknown], never as the safe answer.
 */
public sealed interface DataGoes {
    /** To [company]'s servers, which run the model. */
    public data class ToCompany(val company: String) : DataGoes

    /** To a runner on this computer, with no tools that could reach further. */
    public data object StaysHere : DataGoes

    /**
     * To a model on this computer, through an agent whose tools (a shell, a web fetch) can reach the network
     * when a person allows them. True of the model, not a promise about the tools.
     */
    public data object ModelHere : DataGoes

    public data object Unknown : DataGoes
}

/** `claude`, in its one-process-per-conversation form. A conversation carries on through `--resume`. */
public class ClaudeAgent(
    private val extraArgs: List<String> = emptyList(),
    private val command: List<String> = listOf("claude"),
    private val env: Map<String, String> = System.getenv(),
) : Agent {
    override val description: String =
        "Claude Code, Anthropic's coding agent. It works in a folder you choose: it reads and changes files there and runs commands, asking first when it needs to."

    /**
     * Anthropic, unless `claude` was pointed elsewhere: another address, or a cloud that resells the model.
     * Even pointed at this computer it may still report to Anthropic, so anything else is unknown.
     */
    override fun dataGoes(conversation: Conversation?): DataGoes =
        if (REDIRECTS.any { !env[it].isNullOrBlank() }) DataGoes.Unknown else DataGoes.ToCompany("Anthropic")

    override fun parser(conversationId: String, blobs: BlobSink, newId: () -> String): AgentParser =
        ClaudeStreamParser(conversationId, ContentFactory(blobs), newId)

    override fun start(conversation: Conversation, parser: AgentParser, firstRawSeq: Long): AgentSession =
        ClaudeLiveSession(
            parser,
            File(conversation.workspace_path),
            model = conversation.agent?.model?.ifEmpty { null },
            extraArgs = extraArgs,
            resume = conversation.agent?.agent_session_id?.ifEmpty { null },
            firstRawSeq = firstRawSeq,
            command = command,
        )

    /** Installed, then signed in: an API key in the environment, or what `claude auth status` reports. */
    override fun readiness(): AgentReadiness {
        val found = CommandPath.find(command.first())
            ?: return AgentReadiness.NotInstalled("Claude Code", CLAUDE_PAGE, installLine(CLAUDE_UNIX, CLAUDE_WINDOWS))
        if (!env["ANTHROPIC_API_KEY"].isNullOrBlank()) return AgentReadiness.Ready("Uses the API key in ANTHROPIC_API_KEY")
        if (REDIRECTS.any { !env[it].isNullOrBlank() }) return AgentReadiness.Ready("Set up to use another provider")
        val status = CommandPath.output(listOf(found.path, "auth", "status")) ?: return AgentReadiness.Ready("Installed")
        return claudeReadiness(status, listOf(found.path, "auth", "login"))
    }

    private companion object {
        val REDIRECTS = listOf("ANTHROPIC_BASE_URL", "CLAUDE_CODE_USE_BEDROCK", "CLAUDE_CODE_USE_VERTEX")
        const val CLAUDE_PAGE = "https://code.claude.com/docs/en/setup"
        const val CLAUDE_UNIX = "curl -fsSL https://claude.ai/install.sh | bash"
        const val CLAUDE_WINDOWS = "irm https://claude.ai/install.ps1 | iex"
    }
}

/** `grok`, in its one-process-per-conversation form. A conversation carries on through its session id. */
public class GrokAgent(
    private val command: List<String> = listOf("grok"),
    private val env: Map<String, String> = System.getenv(),
    /** Where Grok keeps its sign-in; present once someone has signed in. */
    private val credentials: java.io.File = java.io.File(System.getProperty("user.home"), ".grok/auth.json"),
) : Agent {
    override val description: String =
        "Grok, xAI's coding agent, run from its own command line. It works in a folder you choose, reading and changing files there."

    override fun dataGoes(conversation: Conversation?): DataGoes = DataGoes.ToCompany("xAI")

    /** Installed, then signed in: Grok has no status command, so its saved sign-in or an API key stands for one. */
    override fun readiness(): AgentReadiness {
        val found = CommandPath.find(command.first())
            ?: return AgentReadiness.NotInstalled("Grok Build", "https://x.ai/cli", installLine("curl -fsSL https://x.ai/cli/install.sh | bash", null))
        return if (credentials.isFile || !env["XAI_API_KEY"].isNullOrBlank()) AgentReadiness.Ready("Signed in")
        else AgentReadiness.SignedOut(listOf(found.path, "login", "--oauth"), "Not signed in to xAI")
    }

    override fun parser(conversationId: String, blobs: BlobSink, newId: () -> String): AgentParser =
        AcpParser(conversationId, ContentFactory(blobs), newId)

    override fun start(conversation: Conversation, parser: AgentParser, firstRawSeq: Long): AgentSession =
        GrokLiveSession(
            parser,
            File(conversation.workspace_path),
            model = conversation.agent?.model?.ifEmpty { null },
            resume = conversation.agent?.agent_session_id?.ifEmpty { null },
            firstRawSeq = firstRawSeq,
            command = command,
        )
}

/**
 * OpenCode, an open agent, on a model in Ollama on this computer. A conversation names the Ollama model it chose
 * (`gemma4:e2b`), and OpenCode reports it back with its provider (`ollama/gemma4:e2b`).
 */
public class OpenCodeAgent(
    private val command: List<String> = listOf("opencode"),
    private val ollamaUrl: String = "http://localhost:11434",
    unload: (baseUrl: String, model: String) -> Unit = Ollama::unload,
    /** How long Ollama keeps the model after it is used, as Ollama reads it (`"5m"`). */
    private val keepAlive: () -> String = { "5m" },
    makeCopy: (baseUrl: String, model: String) -> String = { url, model -> Ollama.makeContextCopy(url, model) },
    load: (baseUrl: String, model: String, keepAlive: String) -> Unit = { url, model, alive -> Ollama.load(url, model, alive) },
) : Agent {
    override val description: String =
        "OpenCode, an open-source coding agent, with a model that runs on this computer through Ollama. It works in a folder you choose, and its tools reach the network only when you allow them."

    override val modelNeedsTools: Boolean = true

    /**
     * Installed, as OpenCode 2, is enough here: its model is the Ollama setup's, and it needs no account to use one.
     * OpenCode 1 (npm's `opencode-ai`) starts but cannot use the model: it said "model not found" and offered its own
     * cloud model, so it reads as not installed, with the line that replaces it.
     */
    override fun readiness(): AgentReadiness {
        val found = CommandPath.find(command.first()) ?: return AgentReadiness.NotInstalled("OpenCode", PAGE, installLine(UNIX_INSTALL, WINDOWS_INSTALL))
        val version = versionOf(found)
        return if (version != null && !isOpenCode2(version)) AgentReadiness.NotInstalled("OpenCode 2", PAGE, installLine(UNIX_INSTALL, WINDOWS_REPLACE), installed = version)
        else AgentReadiness.Ready(version?.let { "OpenCode $it" } ?: "Installed")
    }

    private val versions = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** What `opencode --version` says, once a file's version (by its path and time), or null when it says nothing readable. */
    private fun versionOf(found: File): String? {
        val key = "${found.path}@${found.lastModified()}"
        versions[key]?.let { return it }
        return CommandPath.output(listOf(found.path) + command.drop(1) + "--version", seconds = 10)?.let(::readVersion)?.also { versions[key] = it }
    }

    private val copies = ContextCopies(ollamaUrl, makeCopy, load, unload)

    override fun dataGoes(conversation: Conversation?): DataGoes {
        val model = conversation?.modelInUse ?: return DataGoes.Unknown
        val local = ollamaModel(model)
        return if (local != null && !Ollama.isCloudModel(local) && Ollama.isLoopback(ollamaUrl)) DataGoes.ModelHere else DataGoes.Unknown
    }

    override fun parser(conversationId: String, blobs: BlobSink, newId: () -> String): AgentParser =
        AcpParser(conversationId, ContentFactory(blobs), newId, adapter = "opencode-acp")

    /**
     * Runs on the chosen model's copy with a 32k context ([Ollama.makeContextCopy]), declared to OpenCode so it is
     * there at once. OpenCode reaches Ollama through its OpenAI-style address, which ignores a context asked for per
     * request, and on a GPU under 24 GB Ollama's own 4096 is shorter than OpenCode's first prompt.
     */
    override fun start(conversation: Conversation, parser: AgentParser, firstRawSeq: Long): AgentSession {
        // Checked again here, for a conversation carried on after OpenCode changed: version 1 would sit at "Working…".
        CommandPath.find(command.first())?.let(::versionOf)?.takeIf { !isOpenCode2(it) }?.let { version ->
            throw java.io.IOException(
                "This computer has OpenCode $version, and Loquilis needs OpenCode 2. To replace it, paste this line into ${terminalName()}: " +
                    installLine(UNIX_INSTALL, WINDOWS_REPLACE),
            )
        }
        val chosen = conversation.modelInUse?.let { if ('/' in it) it else "ollama/$it" }
        val local = chosen?.let(::ollamaModel)?.let(copies::runOn)
        return OpenCodeLiveSession(
            parser,
            File(conversation.workspace_path),
            model = local?.let { "ollama/$it" } ?: chosen,
            resume = conversation.agent?.agent_session_id?.ifEmpty { null },
            firstRawSeq = firstRawSeq,
            command = command,
            environment = OpenCodeLiveSession.environment(ollamaUrl, listOfNotNull(local?.takeIf(Ollama::isContextCopy))),
        )
    }

    override fun prepare(conversation: Conversation) {
        conversation.modelInUse?.let(::ollamaModel)?.let { copies.prepare(it, keepAlive()) }
    }

    override val loadsModel: Boolean = true

    override fun memoryToLoad(conversation: Conversation): ModelMemory? =
        conversation.modelInUse?.let(::ollamaModel)?.let { MemoryCheck.toLoad(ollamaUrl, it) }

    /**
     * OpenCode's requests name no time, so a model let go of between two messages came back for Ollama's own five
     * minutes, whatever the settings say. Said again after each turn, while it is still loaded, the time holds, and a
     * change in settings applies from the next turn on.
     */
    override fun turnEnded(conversation: Conversation): Unit = prepare(conversation)

    /** OpenCode leaves the model to Ollama, which would hold it five minutes after Loquilis closes. */
    override fun close() {
        copies.close()
    }

    /** The Ollama model in [model], with or without OpenCode's `ollama/`, or null for another provider's. */
    private fun ollamaModel(model: String): String? = when {
        model.startsWith("ollama/") -> model.removePrefix("ollama/")
        '/' in model -> null
        else -> model
    }

    public companion object {
        public const val PAGE: String = "https://opencode.ai/docs"

        /** OpenCode's own install script, which also replaces an OpenCode 1 it finds. */
        public const val UNIX_INSTALL: String = "curl -fsSL https://opencode.ai/v2/install | bash"

        /**
         * OpenCode 2 from npm, as its docs give it for Windows (which has no install script), with its install step
         * allowed: that step fetches `opencode.exe`. Needs Node.js. Checked on Windows 11 with 2.6.6.
         */
        public const val WINDOWS_INSTALL: String = "npm install -g @opencode/cli --allow-scripts=@opencode/cli"

        /** [WINDOWS_INSTALL] after removing npm's OpenCode 1, `opencode-ai`, which has the same command name. */
        public const val WINDOWS_REPLACE: String = "npm uninstall -g opencode-ai; $WINDOWS_INSTALL"

        /** The version in what `opencode --version` prints: its last word, without a `v` (`opencode v2.3.2`, `1.19.6`). */
        public fun readVersion(said: String): String? =
            said.trim().lines().lastOrNull { it.isNotBlank() }?.trim()?.substringAfterLast(' ')?.removePrefix("v")
                ?.takeIf { it.firstOrNull()?.isDigit() == true }

        /** Whether [version] is OpenCode 2 or later, which Loquilis needs. Unreadable counts as yes. */
        public fun isOpenCode2(version: String): Boolean = (version.substringBefore('.').toIntOrNull() ?: 2) >= 2
    }
}

/**
 * Plain chat with a model on a runner at [baseUrl], such as Ollama, with no agent and so no tools. Ollama
 * listens on this address by default. A runner keeps no conversation, so each one comes from [store].
 */
public class LocalChatAgent(
    private val store: Store,
    private val baseUrl: String = "http://localhost:11434",
    /**
     * How long the runner keeps a model in memory after it answers. Ollama keeps one five minutes, and a model
     * holds gigabytes, so less, but long enough that a reply read and answered does not wait for it to load again.
     */
    private val keepAlive: () -> String = { "2m" },
    unload: (baseUrl: String, model: String) -> Unit = Ollama::unload,
    /**
     * What the model is told first, each turn. The default says it has no tools, so it says so when asked about a
     * file rather than asking for the file's text, and names the agent that can open one. A host may say more.
     */
    private val instructions: String = NO_TOOLS_INSTRUCTIONS,
    makeCopy: (baseUrl: String, model: String) -> String = { url, model -> Ollama.makeContextCopy(url, model) },
    load: (baseUrl: String, model: String, keepAlive: String) -> Unit = { url, model, alive -> Ollama.load(url, model, alive) },
) : Agent {
    override val description: String =
        "A plain chat with an open model that runs on this computer through Ollama. What you write stays here. " +
            "It cannot open files or run commands, so it cannot read what is in your work folder: for that, use OpenCode with a model that can use tools."

    override val needsFolder: Boolean = false

    override val readsFiles: Boolean = false

    /** The models this agent has run on, which it lets go of when the console closes. */
    private val copies = ContextCopies(baseUrl, makeCopy, load, unload)

    /**
     * On this computer when the runner is, and the model is not one the runner forwards to its maker's cloud.
     * Plain chat has no tools, so nothing else can send it on.
     */
    override fun dataGoes(conversation: Conversation?): DataGoes {
        val model = conversation?.modelInUse
        return when {
            !Ollama.isLoopback(baseUrl) -> DataGoes.Unknown
            model != null && Ollama.isCloudModel(model) -> DataGoes.ToCompany("Ollama")
            else -> DataGoes.StaysHere
        }
    }

    override fun parser(conversationId: String, blobs: BlobSink, newId: () -> String): AgentParser =
        OpenAiChatParser(conversationId, ContentFactory(blobs), newId)

    /** Runs on the chosen model's copy with a 32k context, as OpenCode does, so a long conversation still fits. */
    override fun start(conversation: Conversation, parser: AgentParser, firstRawSeq: Long): AgentSession {
        return HttpChatSession(
            parser,
            baseUrl,
            model = conversation.modelInUse?.let(copies::runOn),
            workspace = conversation.workspace_path,
            history = historyOf(conversation.id),
            firstRawSeq = firstRawSeq,
            keepAlive = keepAlive(),
            instructions = instructions.ifBlank { null },
        )
    }

    override fun prepare(conversation: Conversation) {
        conversation.modelInUse?.let { copies.prepare(it, keepAlive()) }
    }

    override val loadsModel: Boolean = true

    override fun memoryToLoad(conversation: Conversation): ModelMemory? =
        conversation.modelInUse?.let { MemoryCheck.toLoad(baseUrl, it) }

    /** Frees the memory of every model it used, at once, without waiting out [keepAlive]. */
    override fun close() {
        copies.close()
    }

    public companion object {
        /** What plain chat tells its model by default: it has no tools, and what to say when that matters. */
        public const val NO_TOOLS_INSTRUCTIONS: String =
            "You are a plain chat with no tools. You cannot open, read or list files, folders or documents, " +
                "and you cannot run commands. If someone asks about a file, a folder, a plan or a document they have " +
                "not pasted here, say plainly that this chat cannot open files, and that they can either paste the " +
                "text into the chat or start a new conversation with OpenCode and a model that can use tools, which " +
                "works on the files in their work folder. Do not pretend to have read anything you were not given."

        /** Enough to hold a conversation together, without outgrowing what a small model can read. */
        private const val RESENT_MESSAGES = 40
    }

    private fun historyOf(conversationId: String): List<ChatMessage> = buildList {
        store.forEachEntry(conversationId) { entry ->
            val body = entry.body
            body?.user_message?.let { add(ChatMessage("user", store.text(it.text))) }
            body?.agent_text?.takeIf { it.role == TextRole.TEXT_ROLE_REPLY }?.let { add(ChatMessage("assistant", store.text(it.text))) }
        }
    }.takeLast(RESENT_MESSAGES)

}

/** A new conversation. A blank [title] is filled from the first message, as [LiveChat] names one. */
public fun Store.newConversation(workspace: Path, at: Instant, cli: String = "claude", model: String = "", title: String = ""): Conversation {
    val conversation = Conversation(
        id = Ulid.next(),
        title = title.trim(),
        created_at = at,
        updated_at = at,
        main_branch_id = Ulid.next(),
        workspace_path = workspace.toString(),
        agent = AgentBinding(cli = cli, model = model, transport = Transport.TRANSPORT_LIVE),
        outcome = Outcome(OutcomeStatus.OUTCOME_STATUS_ACTIVE),
    )
    putConversation(conversation)
    return conversation
}

/**
 * A conversation with a running agent, recorded as it happens. The agent starts with the first message,
 * and again with the next message after it stops, carrying on from what is stored. One thread writes
 * what the session produces in the order it arrived, so views only ever read a recorded conversation.
 * Calls may come from any thread.
 */
public class LiveChat(
    private val store: Store,
    public val conversationId: String,
    private val agent: Agent,
    private val now: () -> Instant = { java.time.Instant.now() },
) {
    private val lock = Any()
    private var session: AgentSession? = null
    private var reader: Thread? = null
    private var turnsToGo = 0
    private var stopping = false
    private var preparing = false
    private var lastPrepared = 0L
    private var loadAccepted = false

    private val currentStatus = MutableStateFlow<ChatStatus>(ChatStatus.Idle)
    private val waitingAsks = MutableStateFlow<List<PermissionAsk>>(emptyList())
    private val writes = MutableStateFlow(0L)
    private val beingWritten = MutableStateFlow("")

    public val status: StateFlow<ChatStatus> = currentStatus.asStateFlow()

    /** What the agent is waiting to hear, oldest first. */
    public val asks: StateFlow<List<PermissionAsk>> = waitingAsks.asStateFlow()

    private val heldLoad = MutableStateFlow<ModelMemory?>(null)

    /**
     * The load [prepare] is holding back because it would take most of the free memory ([ModelMemory.tight]), for the
     * person to choose: [loadAnyway], a message, which loads it too, or another model. Null when none is held.
     */
    public val held: StateFlow<ModelMemory?> = heldLoad.asStateFlow()

    /** Moves each time something new is on disk. */
    public val written: StateFlow<Long> = writes.asStateFlow()

    /** The reply so far, held only here until its entry is stored. Empty when none is on its way. */
    public val writing: StateFlow<String> = beingWritten.asStateFlow()

    public fun send(text: String) {
        synchronized(lock) {
            val running = session ?: runCatching(::start).getOrElse { failure ->
                currentStatus.value = ChatStatus.Failed(failure.message ?: "The agent did not start.", listOf(text))
                return
            }
            loadAccepted = true
            heldLoad.value = null
            nameConversation(text)
            running.send(text)
            turnsToGo++
            val since = (currentStatus.value as? ChatStatus.Working)?.since ?: now()
            currentStatus.value = ChatStatus.Working(turnsToGo - 1, since)
        }
    }

    /**
     * Gets the model ready before the first message ([Agent.prepare]), on a thread of its own, showing
     * [ChatStatus.Loading] while it does if nothing else is under way. Called again while one is under way, or within
     * [PREPARE_AGAIN_MILLIS] of the last one that worked, it does nothing, so a view may call it as often as it likes:
     * when a conversation opens, and when the person starts typing after a pause, the agent already running or not:
     * its model may have been let go of since. A load that would take most of the free memory is [held] instead, until
     * the person has accepted it once in this chat.
     */
    public fun prepare() {
        val conversation = synchronized(lock) {
            val recent = System.currentTimeMillis() - lastPrepared < PREPARE_AGAIN_MILLIS
            if (!agent.loadsModel || preparing || recent || currentStatus.value is ChatStatus.Working) return
            preparing = true
            if (currentStatus.value == ChatStatus.Idle) currentStatus.value = ChatStatus.Loading
            store.conversation(conversationId)
        }
        thread(isDaemon = true, name = "prepare-$conversationId") {
            val heavy = conversation?.takeIf { !synchronized(lock) { loadAccepted } }
                ?.let { runCatching { agent.memoryToLoad(it) }.getOrNull() }?.takeIf(ModelMemory::tight)
            // Accepted meanwhile, by a message sent while the memory was being looked at, it is not held.
            val holding = synchronized(lock) { heavy.takeIf { !loadAccepted }.also { heldLoad.value = it } }
            val worked = holding == null && conversation != null && runCatching { agent.prepare(conversation) }.isSuccess
            synchronized(lock) {
                preparing = false
                if (worked) lastPrepared = System.currentTimeMillis()
                if (currentStatus.value == ChatStatus.Loading) currentStatus.value = ChatStatus.Idle
            }
        }
    }

    /** Loads the model [prepare] [held] back: the person has seen what it takes. */
    public fun loadAnyway() {
        synchronized(lock) {
            loadAccepted = true
            heldLoad.value = null
        }
        prepare()
    }

    public fun answer(ask: PermissionAsk, decision: Decision) {
        synchronized(lock) {
            session?.answer(ask, decision)
            waitingAsks.value -= ask
        }
    }

    /**
     * Stops the running turn. The agent stays up, and messages waiting go next. Stop always stops: an agent that has
     * not ended the turn [INTERRUPT_MILLIS] after being asked, as OpenCode 1 never did, is ended ([stop]), and the
     * next message starts it again, carrying on the conversation.
     */
    public fun interrupt() {
        val running = synchronized(lock) { session?.also { it.interrupt() } } ?: return
        thread(isDaemon = true, name = "interrupt-$conversationId") {
            Thread.sleep(INTERRUPT_MILLIS)
            val stuck = synchronized(lock) { session === running && currentStatus.value is ChatStatus.Working }
            if (stuck) stop()
        }
    }

    /**
     * Ends the agent now, and returns once what it produced is on disk. An agent that has still not gone after
     * [STOP_MILLIS] is left behind: the chat is idle again either way, and a message starts a new one.
     */
    public fun stop() {
        val (running, finishing) = synchronized(lock) {
            stopping = true
            session?.stop()
            session to reader
        }
        finishing?.join(STOP_MILLIS)
        if (running != null) synchronized(lock) { if (session === running) letGo() }
    }

    private fun start(): AgentSession {
        stopping = false
        val conversation = checkNotNull(store.conversation(conversationId)) { "no conversation $conversationId" }
        if (lastTurnUnfinished(conversation)) {
            recover(store, conversationId, now()) { newId -> agent.parser(conversationId, store, newId) }
        }
        val parser = agent.parser(conversationId, store)
        store.entries(conversationId, store.lastSeq(conversationId).let { it..it }).lastOrNull()?.let(parser::continueAfter)
        val started = agent.start(conversation, parser, store.rawCount(conversationId) + 1)
        store.putConversation(checkNotNull(store.conversation(conversationId)).copy(outcome = Outcome(OutcomeStatus.OUTCOME_STATUS_ACTIVE)))
        session = started
        reader = thread(isDaemon = true, name = "chat-$conversationId") { record(started, Recorder(store, conversationId, parser)) }
        return started
    }

    /** True after a crash, when entries stored last may not match the raw log. */
    private fun lastTurnUnfinished(conversation: Conversation): Boolean {
        val branch = conversation.main_branch_id
        val count = store.turnCount(conversationId, branch)
        return count > 0 && store.turns(conversationId, branch, count - 1, 1).single().result_entry_id.isEmpty()
    }

    private fun nameConversation(text: String) {
        val conversation = checkNotNull(store.conversation(conversationId))
        if (conversation.title.isEmpty()) {
            store.putConversation(conversation.copy(title = text.lineSequence().first().take(TITLE_LENGTH).trim()))
        }
    }

    private fun record(running: AgentSession, recorder: Recorder) {
        try {
            runBlocking {
                running.events.collect { event ->
                    when (event) {
                        is SessionEvent.Raw -> store.appendRaw(conversationId, event.line)
                        is SessionEvent.Parsed -> {
                            recorder.apply(event.output)
                            when (val output = event.output) {
                                is ParseOutput.Ask -> waitingAsks.value += output.ask
                                is ParseOutput.AskEnded -> waitingAsks.value = waitingAsks.value.filter { it.requestId != output.requestId }
                                is ParseOutput.Writing -> beingWritten.value = output.text
                                else -> if (endsATurn(event)) turnEnded()
                            }
                        }
                        is SessionEvent.Ended -> ended(running, event)
                    }
                    writes.value++
                }
            }
        } catch (failure: Exception) {
            ended(running, SessionEvent.Ended(-1, failure.message.orEmpty()))
        }
    }

    private fun endsATurn(event: SessionEvent.Parsed): Boolean =
        (event.output as? ParseOutput.Append)?.entry?.body?.turn_result != null

    private fun turnEnded() = synchronized(lock) {
        waitingAsks.value = emptyList()
        turnsToGo = (turnsToGo - 1).coerceAtLeast(0)
        currentStatus.value = if (turnsToGo > 0) ChatStatus.Working(turnsToGo - 1, now()) else ChatStatus.Idle
        if (turnsToGo == 0 && agent.loadsModel) thread(isDaemon = true, name = "turn-ended-$conversationId") {
            runCatching { store.conversation(conversationId)?.let(agent::turnEnded) }
        }
    }

    /** Forgets the session, for a new one to start with the next message. Called holding [lock]. */
    private fun letGo() {
        session = null
        reader = null
        turnsToGo = 0
        waitingAsks.value = emptyList()
        beingWritten.value = ""
        currentStatus.value = ChatStatus.Idle
    }

    /** [running] ended. Once [stop] has let go of it, a new session may be running, which this leaves alone. */
    private fun ended(running: AgentSession, end: SessionEvent.Ended) {
        synchronized(lock) {
            if (session !== running) return
            letGo()
            if (stopping || (end.exitCode == 0 && end.unsent.isEmpty())) return
            val reason = "The agent stopped with status ${end.exitCode}. ${end.errorTail}".trim()
            runCatching {
                val conversation = checkNotNull(store.conversation(conversationId))
                store.putConversation(conversation.copy(outcome = Outcome(OutcomeStatus.OUTCOME_STATUS_ERROR, reason)))
            }
            currentStatus.value = ChatStatus.Failed(reason, end.unsent)
        }
    }

    private companion object {
        const val STOP_MILLIS = 3000L
        /** How long a turn may go on after Stop before the agent is ended: OpenCode and Claude stop within a second. */
        const val INTERRUPT_MILLIS = 5000L
        /** A minute: well inside the shortest time a model is kept, so a second load is never needed sooner. */
        const val PREPARE_AGAIN_MILLIS = 60_000L
        const val TITLE_LENGTH = 60
    }
}

/**
 * The model [this] conversation uses: the one its agent reported, or else the one chosen when it began. A copy
 * Loquilis made with a longer context reads as the model it copies ([Ollama.chosenModel]), as the person chose it.
 */
public val Conversation.modelInUse: String?
    get() = listOfNotNull(agent?.reported_model, agent?.model).firstOrNull(String::isNotEmpty)?.let(Ollama::chosenModel)
