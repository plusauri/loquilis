package loquilis.views

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyShortcut
import java.nio.file.Path
import java.util.prefs.Preferences
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import loquilis.store.SqliteStore
import org.junit.jupiter.api.io.TempDir

class ConsoleMenuTest {
    @TempDir
    lateinit var dir: Path

    /** A node of its own, so the test never reads or writes a person's real settings. */
    private val kept: Preferences = Preferences.userRoot().node("loquilis-menu-test-${System.nanoTime()}")

    @AfterTest
    fun forget() = kept.removeNode()

    private fun withState(test: (LibraryState) -> Unit) = SqliteStore.open(dir.resolve("library.sqlite")).use { store ->
        val console = Console(store, kept = kept)
        try { test(console.state) } finally { console.close() }
    }

    @Test fun everyActionHasOneLineInTheMenus() {
        val lines = ConsoleMenus.flatMap { it.items }.map { it.action }
        assertEquals(ConsoleAction.entries.toSet(), lines.toSet(), "a new action needs a menu line")
        assertEquals(lines.size, lines.toSet().size, "no action twice")
        assertEquals(listOf("File", "View"), ConsoleMenus.map { it.title })
    }

    @Test fun theCommandKeyIsCommandOnAMacAndControlElsewhere() {
        val n = KeyChord(Key.N, command = true)
        assertEquals(KeyShortcut(Key.N, meta = true), n.shortcut(mac = true))
        assertEquals(KeyShortcut(Key.N, ctrl = true), n.shortcut(mac = false))
        val delete = KeyChord(Key.Backspace, command = true, shift = true)
        assertEquals(KeyShortcut(Key.Backspace, ctrl = true, shift = true), delete.shortcut(mac = false))
    }

    @Test fun linesAboutAConversationWaitForOne() = withState { state ->
        assertEquals(null, state.currentId)
        listOf(
            ConsoleAction.RenameConversation,
            ConsoleAction.DeleteConversation,
            ConsoleAction.CopyConversationAsMarkdown,
            ConsoleAction.ExportConversation,
        ).forEach { assertFalse(state.canPerform(it), "$it with no conversation showing") }
        listOf(ConsoleAction.NewConversation, ConsoleAction.ToggleConversationList, ConsoleAction.ToggleInspector)
            .forEach { assertTrue(state.canPerform(it), "$it always") }
    }

    @Test fun theViewLinesAreCheckedWhileTheirPanelShows() = withState { state ->
        val shown = state.inspectorPanel.shown
        assertEquals(shown, state.isOn(ConsoleAction.ToggleInspector))
        state.perform(ConsoleAction.ToggleInspector)
        assertEquals(!shown, state.isOn(ConsoleAction.ToggleInspector))
        state.perform(ConsoleAction.ToggleInspector)
    }

    @Test fun aKeyTheMenuAlsoHearsActsOnce() = withState { state ->
        val shown = state.listPanel.shown
        state.perform(ConsoleAction.ToggleConversationList, AskedBy.Key, atMillis = 1_000)
        state.perform(ConsoleAction.ToggleConversationList, AskedBy.Menu, atMillis = 1_010)
        assertEquals(!shown, state.listPanel.shown, "one press, whichever heard it first")
        state.perform(ConsoleAction.ToggleConversationList, AskedBy.Menu, atMillis = 1_020)
        assertEquals(shown, state.listPanel.shown, "the next press counts")
    }

    @Test fun twoPressesActTwice() = withState { state ->
        val shown = state.listPanel.shown
        state.perform(ConsoleAction.ToggleConversationList, AskedBy.Key, atMillis = 1_000)
        state.perform(ConsoleAction.ToggleConversationList, AskedBy.Key, atMillis = 1_050)
        assertEquals(shown, state.listPanel.shown, "the same key twice is two presses")
        state.perform(ConsoleAction.ToggleConversationList, AskedBy.Menu, atMillis = 3_000)
        assertEquals(!shown, state.listPanel.shown, "a menu click long after a key is its own")
    }
}
