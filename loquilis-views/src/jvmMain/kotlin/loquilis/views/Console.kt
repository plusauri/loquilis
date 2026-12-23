package loquilis.views

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.FrameWindowScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.rememberWindowState
import java.awt.FileDialog
import java.nio.file.Path
import java.util.prefs.Preferences
import loquilis.agents.OllamaSetup
import loquilis.store.Agent
import loquilis.store.ClaudeAgent
import loquilis.store.GrokAgent
import loquilis.store.LocalChatAgent
import loquilis.store.OpenCodeAgent
import loquilis.store.Store

/**
 * A console ready to show: a library, the agents Loquilis ships, their setups, and the settings kept between runs.
 * The Loquilis app opens one, and so does an app that embeds the console in a window of its own ([ConsoleWindow]).
 *
 * The console does nothing to the process: it sets no system property, touches no Dock or taskbar, and adds no
 * shutdown hook. Its host decides when it ends and calls [close].
 *
 * [kept] is where the settings live between runs. The default is the Loquilis app's own node, so a person's
 * settings follow them into an embedding app; a host passes its own node to keep them apart. [agents] defaults to
 * [standardAgents]; a host can offer fewer, or add its own.
 */
public class Console(
    public val store: Store,
    first: String? = null,
    private val kept: Preferences = Preferences.userRoot().node(PREFERENCES_NODE),
    agents: Map<String, Agent> = standardAgents(store, keepAlive = { "${ConsoleSettings.readFrom(kept).keepModelMinutes}m" }),
    setups: Map<String, OllamaSetup> = standardSetups(),
) : AutoCloseable {
    public val state: LibraryState = LibraryState(
        store,
        agents,
        first,
        setups = setups.filterKeys(agents::containsKey),
        settings = ConsoleSettings.readFrom(kept),
        onSettings = { it.writeTo(kept) },
    )

    /** Stops every agent and waits for what they produced to reach the disk. The library stays open for whoever opened it. */
    override fun close(): Unit = state.close()

    public companion object {
        /** The Java preferences node the Loquilis app keeps its settings in. */
        public const val PREFERENCES_NODE: String = "loquilis"
    }
}

/**
 * The agents Loquilis ships, by the name a conversation records: Claude Code, Grok, OpenCode with a local model,
 * and plain chat with a local model. [keepAlive] is read at each message, so a change in settings applies to the
 * next one.
 */
public fun standardAgents(store: Store, keepAlive: () -> String = { "${ConsoleSettings().keepModelMinutes}m" }): Map<String, Agent> =
    mapOf(
        "claude" to ClaudeAgent(),
        "grok" to GrokAgent(),
        "local" to LocalChatAgent(store, keepAlive = keepAlive),
        "opencode" to OpenCodeAgent(keepAlive = keepAlive),
    )

/** What the local-model agents need set up first: a runner and a model. */
public fun standardSetups(): Map<String, OllamaSetup> = mapOf("local" to OllamaSetup(), "opencode" to OllamaSetup())

/**
 * The console in a window of its own, for a host that already runs a Compose application. [onCloseRequest] is the
 * host's: the Loquilis app ends there, and an embedding app only hides the window, leaving the console and its
 * agents running until it calls [Console.close].
 *
 * A new conversation with an agent that needs a folder starts in [LibraryState.workFolder] when the host set one.
 * Otherwise [chooseFolder] runs: by default a folder dialog over this window. A host can do something else there,
 * such as offer to set up its workspace, and return null to start nothing yet: the conversation then waits, and
 * [LibraryState.folderReady] starts it once the host has the folder.
 *
 * Each change of [raise] brings the window forward, out of the Dock if it was minimized: a host that opens the
 * console from a button counts the presses, so pressing it again while the console is open shows the console.
 */
@Composable
public fun ConsoleWindow(
    state: LibraryState,
    onCloseRequest: () -> Unit,
    brand: Brand? = null,
    title: String = brand?.name ?: "Loquilis",
    icon: Painter? = brand?.mark,
    windowState: WindowState = rememberWindowState(width = 1320.dp, height = 880.dp),
    keys: KeyBindings = DefaultKeys,
    theme: @Composable (content: @Composable () -> Unit) -> Unit = { ConsoleTheme(content = it) },
    chooseFolder: FrameWindowScope.() -> Path? = { askForFolder() },
    raise: Int = 0,
    /** Where an export goes: by default a save dialog over this window, offering [suggested] as the name. */
    chooseExportFile: FrameWindowScope.(suggested: String) -> Path? = { askWhereToSave(it) },
) {
    Window(onCloseRequest = onCloseRequest, state = windowState, title = title, icon = icon) {
        LaunchedEffect(raise) {
            if (raise == 0) return@LaunchedEffect
            windowState.isMinimized = false
            window.toFront()
            window.requestFocus()
        }
        ConsoleMenuBar(state, keys)
        theme {
            LibraryWindow(state, brand, keys, chooseExportFile = { chooseExportFile(it) }) { agent, model ->
                val folder = if (state.needsFolder(agent)) state.workFolder ?: chooseFolder() else Path.of("")
                if (folder != null) state.newConversation(folder, agent, model) else state.awaitFolder(agent, model)
            }
        }
    }
}

/** Asks where to save an export, over this window, offering [suggested] as its name. */
public fun FrameWindowScope.askWhereToSave(suggested: String): Path? {
    val dialog = FileDialog(window, "Export conversation", FileDialog.SAVE)
    dialog.file = suggested
    dialog.isVisible = true
    val name = dialog.file ?: return null
    return Path.of(dialog.directory, if (name.endsWith(".zip", ignoreCase = true)) name else "$name.zip")
}

/** Asks where an agent should work, over this window. A Mac's file dialog picks folders only while the property is set. */
public fun FrameWindowScope.askForFolder(): Path? {
    System.setProperty("apple.awt.fileDialogForDirectories", "true")
    try {
        val dialog = FileDialog(window, "Where should the agent work?", FileDialog.LOAD)
        dialog.isVisible = true
        return dialog.file?.let { Path.of(dialog.directory, it) }
    } finally {
        System.clearProperty("apple.awt.fileDialogForDirectories")
    }
}

/**
 * Where a person's conversations live by default: their own app data, never a checkout. An embedding app that
 * passes this shares the library with the Loquilis app.
 */
public fun defaultLibraryPath(
    home: Path = Path.of(System.getProperty("user.home")),
    os: String = System.getProperty("os.name"),
    appData: String? = System.getenv("APPDATA"),
): Path = when {
    os.startsWith("Mac") -> home.resolve("Library/Application Support/plusauri/loquilis")
    os.startsWith("Windows") -> (appData?.let(Path::of) ?: home).resolve("plusauri/loquilis")
    else -> home.resolve(".local/share/plusauri/loquilis")
}.resolve("library.sqlite")

/** The settings as kept in [kept], the Java preferences a desktop app keeps such things in. */
public fun ConsoleSettings.Companion.readFrom(kept: Preferences): ConsoleSettings = ConsoleSettings(
    offlineOnly = kept.getBoolean(OFFLINE_ONLY, false),
    hiddenAgents = kept.get(HIDDEN_AGENTS, "").split(',').filter(String::isNotBlank).toSet(),
    keepModelMinutes = kept.getInt(KEEP_MODEL_MINUTES, ConsoleSettings().keepModelMinutes),
    listShown = kept.getBoolean(LIST_SHOWN, true),
    listWidth = kept.getInt(LIST_WIDTH_KEY, ConsoleSettings.LIST_WIDTH),
    inspectorShown = kept.getBoolean(INSPECTOR_SHOWN, true),
    inspectorWidth = kept.getInt(INSPECTOR_WIDTH_KEY, ConsoleSettings.INSPECTOR_WIDTH),
    editor = kept.get(EDITOR, Editor.standard.template),
)

/** Keeps these settings in [kept], where [ConsoleSettings.Companion.readFrom] finds them. */
public fun ConsoleSettings.writeTo(kept: Preferences) {
    kept.putBoolean(OFFLINE_ONLY, offlineOnly)
    kept.put(HIDDEN_AGENTS, hiddenAgents.sorted().joinToString(","))
    kept.putInt(KEEP_MODEL_MINUTES, keepModelMinutes)
    kept.putBoolean(LIST_SHOWN, listShown)
    kept.putInt(LIST_WIDTH_KEY, listWidth)
    kept.putBoolean(INSPECTOR_SHOWN, inspectorShown)
    kept.putInt(INSPECTOR_WIDTH_KEY, inspectorWidth)
    kept.put(EDITOR, editor)
}

private const val OFFLINE_ONLY = "offline_only"
private const val HIDDEN_AGENTS = "hidden_agents"
private const val KEEP_MODEL_MINUTES = "keep_model_minutes"
private const val LIST_SHOWN = "list_shown"
private const val LIST_WIDTH_KEY = "list_width"
private const val INSPECTOR_SHOWN = "inspector_shown"
private const val INSPECTOR_WIDTH_KEY = "inspector_width"
private const val EDITOR = "editor"
