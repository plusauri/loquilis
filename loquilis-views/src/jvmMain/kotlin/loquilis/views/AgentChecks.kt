package loquilis.views

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import loquilis.agents.CommandPath
import loquilis.agents.OllamaSetup
import loquilis.agents.RunnerState
import loquilis.store.Agent
import loquilis.store.AgentReadiness

/**
 * What each agent needs before it can start on this computer, looked at when asked, and the sign-ins under way.
 * The getting-started cards show it, and a conversation is not started with an agent that is not ready.
 */
public class AgentChecks internal constructor(
    private val agents: Map<String, Agent>,
    private val setups: Map<String, OllamaSetup>,
) {
    /** Each agent's readiness when last looked at. An agent not looked at yet is missing. */
    public var readiness: Map<String, AgentReadiness> by mutableStateOf<Map<String, AgentReadiness>>(emptyMap())
        private set

    /** Ollama's state, for the agents that run on a model here, when last looked at. Null before then, or with none. */
    public var runner: RunnerState? by mutableStateOf<RunnerState?>(null)
        private set

    /** Sign-ins started from a card and not yet seen through, by agent. */
    public val signingIn: SnapshotStateMap<String, SignIn> = mutableStateMapOf()

    /** Whether [agent] runs on a model set up here, which its setup chooses. */
    public fun runsHere(agent: String): Boolean = agent in setups

    /** Looks at every agent and the runner again. A sign-in whose agent is now ready is ended. */
    public suspend fun check() {
        val looked = withContext(Dispatchers.IO) { agents.mapValues { (_, agent) -> look(agent) } }
        runner = setups.values.firstOrNull()?.let { withContext(Dispatchers.IO) { it.check() } }
        readiness = looked
        looked.filterValues { it is AgentReadiness.Ready }.keys.forEach { signingIn.remove(it)?.stop() }
    }

    /** Looks at [agent] alone, for a conversation about to start. */
    public suspend fun check(agent: String): AgentReadiness {
        val looked = agents[agent]?.let { withContext(Dispatchers.IO) { look(it) } } ?: AgentReadiness.Ready()
        readiness = readiness + (agent to looked)
        return looked
    }

    /** Starts [agent]'s own sign-in, which opens the browser, when it is signed out. */
    public fun signIn(agent: String) {
        val signedOut = readiness[agent] as? AgentReadiness.SignedOut ?: return
        signingIn.remove(agent)?.stop()
        signingIn[agent] = SignIn.start(signedOut.signIn)
    }

    /** Gives up the sign-in under way for [agent]. */
    public fun cancelSignIn(agent: String) {
        signingIn.remove(agent)?.stop()
    }

    internal fun close() {
        signingIn.values.forEach(SignIn::stop)
        signingIn.clear()
    }

    // A tool that fails to say is taken as ready: the conversation then says what went wrong, in the tool's words.
    private fun look(agent: Agent): AgentReadiness = runCatching { agent.readiness() }.getOrElse { AgentReadiness.Ready() }
}

/**
 * A sign-in command running: the browser is open on the maker's page, and the command ends when the person has
 * signed in. What it prints is kept, last lines only, since some print a link to open by hand.
 */
public class SignIn private constructor(private val process: Process?, failed: String?) {
    /** The last lines the command printed, or why it could not start. */
    public var said: List<String> by mutableStateOf<List<String>>(listOfNotNull(failed))
        private set

    /** Whether the command is still waiting for the person. */
    public val running: Boolean get() = process?.isAlive == true

    internal fun stop() {
        process?.descendants()?.forEach(ProcessHandle::destroy)
        process?.destroy()
    }

    internal companion object {
        private const val KEPT = 6

        fun start(command: List<String>): SignIn {
            val process = runCatching { CommandPath.process(command).redirectErrorStream(true).start() }
            val signIn = SignIn(process.getOrNull(), process.exceptionOrNull()?.let { "Could not start ${command.first()}: ${it.message}" })
            process.getOrNull()?.let { running ->
                // The command waits on the browser, not on its input, so nothing is ever written to it.
                running.outputStream.close()
                thread(isDaemon = true, name = "loquilis-sign-in") {
                    running.inputStream.bufferedReader().useLines { lines ->
                        lines.filter(String::isNotBlank).forEach { line -> signIn.said = (signIn.said + line.trim()).takeLast(KEPT) }
                    }
                }
            }
            return signIn
        }
    }
}
