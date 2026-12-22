package loquilis.store

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * Whether an agent can start a conversation on this computer, and if not, the one thing missing. A newcomer is
 * shown that thing and a way to do it; the console never installs a tool itself, since a tool fetched from the
 * internet should run only where the person can see it.
 */
public sealed interface AgentReadiness {
    /** It can start. [detail] says how it will run, for instance which account it is signed in to. */
    public data class Ready(val detail: String = "") : AgentReadiness

    /**
     * Its command-line tool, [tool], is not on this computer. [page] is the maker's own install page, and
     * [installLine] the one line their instructions give for this system's terminal, when they give one. With
     * [installed], a version is here but too old for Loquilis, and [installLine] replaces it.
     */
    public data class NotInstalled(val tool: String, val page: String, val installLine: String? = null, val installed: String? = null) : AgentReadiness

    /** Installed but not signed in. [signIn] is the tool's own sign-in command, which opens the browser. */
    public data class SignedOut(val signIn: List<String>, val detail: String = "") : AgentReadiness
}

/** Where [installLine] is pasted on [os]: PowerShell on Windows, Terminal elsewhere. */
public fun terminalName(os: String = System.getProperty("os.name")): String = if (os.startsWith("Windows")) "PowerShell" else "Terminal"

/** The one-line install for this system's terminal: [unix] on macOS and Linux, [windows] in PowerShell. */
internal fun installLine(unix: String?, windows: String?, os: String = System.getProperty("os.name")): String? =
    if (os.startsWith("Windows")) windows else unix

/**
 * Claude Code's sign-in, from what `claude auth status` prints: JSON with `loggedIn` and `authMethod`. Anything
 * unreadable is taken as signed in, so a change in its wording never stops a person who can in fact start.
 */
internal fun claudeReadiness(status: String, signIn: List<String>): AgentReadiness {
    val json = runCatching { Json.parseToJsonElement(status.trim()) as? JsonObject }.getOrNull()
        ?: return AgentReadiness.Ready("Installed")
    val loggedIn = (json["loggedIn"] as? JsonPrimitive)?.booleanOrNull ?: return AgentReadiness.Ready("Installed")
    if (!loggedIn) return AgentReadiness.SignedOut(signIn, "Not signed in to an Anthropic account")
    return when ((json["authMethod"] as? JsonPrimitive)?.content) {
        "claude.ai" -> AgentReadiness.Ready("Signed in with a Claude subscription")
        "console", "apiKey", "api_key" -> AgentReadiness.Ready("Signed in to the Anthropic Console (billed by use)")
        else -> AgentReadiness.Ready("Signed in")
    }
}
