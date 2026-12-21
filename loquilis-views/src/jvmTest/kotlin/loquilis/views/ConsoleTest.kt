package loquilis.views

import java.nio.file.Path
import java.util.prefs.Preferences
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import loquilis.agents.OllamaSetup
import loquilis.store.ClaudeAgent
import loquilis.store.SqliteStore
import org.junit.jupiter.api.io.TempDir

class ConsoleTest {
    @TempDir
    lateinit var dir: Path

    /** A node of its own, so the test never reads or writes a person's real settings. */
    private val kept: Preferences = Preferences.userRoot().node("loquilis-test-${System.nanoTime()}")

    @AfterTest
    fun forget() = kept.removeNode()

    @Test
    fun settingsComeBackAsTheyWereKept() {
        val settings = ConsoleSettings(
            offlineOnly = true,
            hiddenAgents = setOf("grok", "local"),
            keepModelMinutes = 5,
            listShown = false,
            listWidth = 300,
            inspectorShown = false,
            inspectorWidth = 500,
            editor = "",
        )
        settings.writeTo(kept)
        assertEquals(settings, ConsoleSettings.readFrom(kept))
    }

    @Test
    fun nothingKeptReadsAsTheDefaults() = assertEquals(ConsoleSettings(), ConsoleSettings.readFrom(kept))

    @Test
    fun aChangeInTheConsoleIsKept() {
        SqliteStore.open(dir.resolve("library.sqlite")).use { store ->
            val console = Console(store, kept = kept)
            console.state.changeOfflineOnly(true)
            assertEquals(true, ConsoleSettings.readFrom(kept).offlineOnly)
            console.close()
        }
    }

    @Test
    fun closingTheConsoleLeavesTheLibraryOpenForItsHost() {
        SqliteStore.open(dir.resolve("library.sqlite")).use { store ->
            Console(store, kept = kept, agents = mapOf("claude" to ClaudeAgent()), setups = mapOf("local" to OllamaSetup())).close()
            assertEquals(emptyList(), store.conversations(limit = 1))
        }
    }

    @Test
    fun theStandardAgentsAreTheOnesLoquilisShips() {
        SqliteStore.open(dir.resolve("library.sqlite")).use { store ->
            assertEquals(setOf("claude", "grok", "local", "opencode"), standardAgents(store).keys)
        }
        assertEquals(setOf("local", "opencode"), standardSetups().keys)
    }

    @Test
    fun theDefaultLibraryLivesInEachSystemsAppData() {
        val home = Path.of("/home/someone")
        assertEquals(home.resolve("Library/Application Support/plusauri/loquilis/library.sqlite"), defaultLibraryPath(home, "Mac OS X", null))
        assertEquals(home.resolve(".local/share/plusauri/loquilis/library.sqlite"), defaultLibraryPath(home, "Linux", null))
        assertEquals(Path.of("/data/plusauri/loquilis/library.sqlite"), defaultLibraryPath(home, "Windows 11", "/data"))
    }
}
