@file:OptIn(ExperimentalTestApi::class)

package loquilis.views

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import java.io.File
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import loquilis.agents.RunnerState
import loquilis.store.ClaudeAgent
import loquilis.store.GrokAgent
import loquilis.store.SqliteStore

/**
 * One button starts every conversation. It opens the New conversation page, in place of the conversation, whose
 * cards say what each agent is and where its data goes; the two side panels fold and keep how they were left.
 */
class NewConversationPageTest {
    private val dir: Path = tempDir()
    private val store = SqliteStore.open(dir.resolve("library.sqlite"))
    private val kept = mutableListOf<ConsoleSettings>()
    private val started = mutableListOf<String>()

    private fun ComposeUiTest.open(): LibraryState {
        val state = LibraryState(store, mapOf("claude" to ready(ClaudeAgent(env = emptyMap())), "grok" to ready(GrokAgent())), onSettings = { kept += it }, networks = { emptyList() })
        setContent { ConsoleTheme { LibraryWindow(state) { agent, _ -> started += agent } } }
        waitForIdle()
        return state
    }

    private fun ComposeUiTest.showing(text: String) {
        waitUntil(timeoutMillis = 30_000) { count(text) > 0 }
    }

    private fun ComposeUiTest.count(text: String) = onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size

    private fun ComposeUiTest.shot(name: String) {
        val folder = File("build/review-shots").apply { mkdirs() }
        ImageIO.write(windowShot(), "png", File(folder, "$name.png"))
    }

    @Test fun thePageSaysWhatEachAgentIsAndStartsTheOneChosen() = runDesktopComposeUiTest(1300, 800) {
        val state = open()
        showing(NAME_PLACEHOLDER)
        assertEquals(1, count("Anthropic's coding agent"))
        assertEquals(1, count("xAI's coding agent"))
        assertEquals(1, count("Your words go to Anthropic"))
        assertEquals(2, count("Your account"), "both work through an account")
        shot("new-conversation")

        // Claude is featured and Grok is under More agents, so Grok's Start is the second.
        onAllNodesWithText("Start")[1].performClick()
        waitUntil(timeoutMillis = 30_000) { started.isNotEmpty() }
        assertEquals(listOf("grok"), started)
    }

    @Test fun theHostsNoticeHeadsThePageAndItsButtonCallsBack() = runDesktopComposeUiTest(1300, 800) {
        var upgrades = 0
        val notice = BrandNotice("Your own plans open with Cogilis.", "Upgrade…") { upgrades++ }
        val state = LibraryState(store, mapOf("claude" to ready(ClaudeAgent(env = emptyMap()))), onSettings = { kept += it }, networks = { emptyList() })
        setContent { ConsoleTheme { LibraryWindow(state, Brand("Cogilis", ColorPainter(Color.Red), notice = notice)) { agent, _ -> started += agent } } }
        showing("Your own plans open with Cogilis.")
        onNodeWithText("Upgrade…").performClick()
        waitForIdle()
        assertEquals(1, upgrades)
        shot("new-conversation-notice")
    }

    @Test fun theBrandCardSaysEachAgentsStateAndWhereAgentsWork() {
        val state = LibraryState(store, mapOf("claude" to ready(ClaudeAgent(env = emptyMap()))), onSettings = { kept += it }, networks = { emptyList() })
        state.workFolder = Path.of(System.getProperty("user.home"), "cogilis")
        val rows = computerRows(state).toMap()
        assertEquals("Checking", rows["Claude"], "not looked at yet")
        assertEquals("~" + File.separator + "cogilis", rows["Work folder"])
        assertEquals("Ready · gemma3:1b, qwen3:4b", runnerStatus(RunnerState.Ready(listOf("gemma3:1b", "qwen3:4b"))))
        assertEquals("Ollama not running", runnerStatus(RunnerState.NotRunning))
    }

    @Test fun returnStartsEscapeGoesBackAndCommandNOpens() = runDesktopComposeUiTest(1300, 800) {
        val state = open()
        state.newConversation(dir, "grok")
        waitForIdle()
        assertEquals(0, count(NAME_PLACEHOLDER), "a conversation shows in place of the page")

        topRoot().performKeyInput { withKeyDown(commandKey) { pressKey(Key.N) } }
        showing(NAME_PLACEHOLDER)
        assertTrue(state.composing)
        assertEquals("grok", state.defaultAgent, "Return starts the agent of the latest conversation")

        onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertFalse(state.composing)
        assertEquals(0, count(NAME_PLACEHOLDER))
        assertTrue(started.isEmpty())

        onNodeWithText("New conversation…").performClick()
        showing(NAME_PLACEHOLDER)
        onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Enter) }
        waitUntil(timeoutMillis = 30_000) { started.isNotEmpty() }
        assertEquals(listOf("grok"), started)
    }

    @Test fun aNewcomerStartsOnThePageWithNothingToGoBackTo() = runDesktopComposeUiTest(1300, 800) {
        open()
        showing(NAME_PLACEHOLDER)
        assertEquals(0, count("Cancel"), "with no conversation there is nothing to go back to")
    }

    @Test fun theSidePanelsFoldAndKeepHowTheyWereLeft() = runDesktopComposeUiTest(1100, 700) {
        val state = open()
        state.newConversation(dir, "claude")
        waitForIdle()

        onNodeWithContentDescription("Hide the conversation list").performClick()
        onNodeWithContentDescription("Hide the inspector").performClick()
        waitForIdle()
        assertEquals(0, count("New conversation…"))
        assertEquals(0, count("Select anything in the conversation"))
        assertEquals(false, kept.last().listShown)
        assertEquals(false, kept.last().inspectorShown)
        shot("panels-folded")

        onNodeWithContentDescription("Show the conversation list").performClick()
        onNodeWithContentDescription("Show the inspector").performClick()
        waitForIdle()
        assertEquals(1, count("New conversation…"))
        assertEquals(true, kept.last().listShown && kept.last().inspectorShown)
    }

    @Test fun aNameGivenAtCreationIsKeptAndABlankOneWaitsForTheFirstMessage() = runDesktopComposeUiTest(1100, 760) {
        val state = LibraryState(store, mapOf("claude" to ready(ClaudeAgent(env = emptyMap())), "grok" to ready(GrokAgent())), networks = { emptyList() })
        setContent { ConsoleTheme { LibraryWindow(state) { agent, model -> state.newConversation(dir, agent, model) } } }
        waitForIdle()

        showing(NAME_PLACEHOLDER)
        onNode(hasSetTextAction()).performTextInput("Plover notes")
        shot("new-conversation-named")
        onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Enter) }
        waitUntil(timeoutMillis = 30_000) { state.currentId != null }
        assertEquals("Plover notes", store.conversation(state.currentId!!)!!.title)

        onNodeWithText("New conversation…").performClick()
        showing(NAME_PLACEHOLDER)
        assertEquals("", state.newName, "the page opens blank")
        val first = state.currentId
        onAllNodesWithText("Start")[0].performClick()
        waitUntil(timeoutMillis = 30_000) { state.currentId != first }
        assertEquals("", store.conversation(state.currentId!!)!!.title, "left for the first message to name")
    }
}
