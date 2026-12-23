@file:OptIn(ExperimentalTestApi::class)

package loquilis.views

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import java.io.File
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import loquilis.agents.OllamaSetup
import loquilis.store.ClaudeAgent
import loquilis.store.LocalChatAgent
import loquilis.store.OpenCodeAgent
import loquilis.store.SqliteStore
import loquilis.store.Store
import loquilis.store.newConversation

/** A question about the person's files, asked in Local chat, which cannot open them. */
class FilesOfferTest {
    private val dir: Path = tempDir()
    private val store: Store = SqliteStore.open(dir.resolve("library.sqlite"))
    // Nothing listens here: these tests never reach a model.
    private val url = "http://127.0.0.1:9"

    private fun state(withOpenCode: Boolean = true) = LibraryState(
        store,
        buildMap {
            put("local", LocalChatAgent(store, url))
            if (withOpenCode) put("opencode", ready(OpenCodeAgent(ollamaUrl = url)))
            put("claude", ready(ClaudeAgent(env = emptyMap())))
        },
        setups = buildMap {
            put("local", OllamaSetup(url, emptyList()))
            if (withOpenCode) put("opencode", OllamaSetup(url, emptyList()))
        },
        networks = { emptyList() },
    )

    @Test fun questionsAboutTheirFilesAreTold() {
        listOf(
            "What age does my plan retire at?",
            "Summarize the files in here",
            "What is in budget.xlsx?",
            "Read the notes in ~/Documents/plans/ please",
            "Look in C:\\Users\\me\\Cogilis",
            "What does the attached document say?",
            "Which file has the pension in it?",
        ).forEach { assertTrue(asksAboutFiles(it), it) }
    }

    @Test fun otherQuestionsAreNot() {
        listOf(
            "When should I file for Social Security?",
            "Should we file jointly?",
            "What is a Roth conversion?",
            "Help me plan a trip to Lisbon",
            "",
            // Long enough to carry the text it asks about.
            "Here is my plan: " + "Retire at 67, spend 60k a year. ".repeat(40) + "What do you think?",
        ).forEach { assertFalse(asksAboutFiles(it), it) }
    }

    /** Only a conversation whose agent cannot open files holds such a question, and OpenCode is what it offers. */
    @Test fun localChatHoldsAQuestionAboutFilesAndOffersOpenCode() {
        val state = state()
        val local = store.newConversation(dir, java.time.Instant.now(), cli = "local").id
        val open = store.newConversation(dir, java.time.Instant.now(), cli = "opencode").id
        assertTrue(state.holdsForFiles(local, "What age does my plan retire at?"))
        assertFalse(state.holdsForFiles(local, "What is a Roth conversion?"))
        assertFalse(state.holdsForFiles(open, "What age does my plan retire at?"))
        // Claude can open files too, but it would take the question off this computer.
        assertEquals("opencode", state.filesAgent)
        assertNull(state(withOpenCode = false).filesAgent)
        assertTrue(filesCardWords("Local chat", "OpenCode", "~/Cogilis").contains("OpenCode can read them"))
        assertTrue(filesCardWords("Local chat", null, null).contains("Paste the part you mean"))
    }

    /** The question becomes the first draft of the conversation started for it, and leaves the one it was asked in. */
    @Test fun theQuestionGoesWithItToTheNewConversation() {
        val state = state()
        val local = store.newConversation(dir, java.time.Instant.now(), cli = "local").id
        state.select(local)
        val question = "What age does my plan retire at?"
        state.drafts[local] = question
        state.carryToNewConversation(question)
        state.newConversation(dir, "opencode", "gemma3:4b")
        val started = checkNotNull(state.currentId)
        assertEquals(question, state.drafts[started])
        assertNull(state.drafts[local])
        // Carried once: the next conversation starts blank.
        state.newConversation(dir, "opencode", "gemma3:4b")
        assertNull(state.drafts[state.currentId])
    }

    /**
     * A conversation asked for before its folder existed waits while the host makes one, as Tutilis sets up its
     * workspace, and starts there, named as it was, once the host says the folder is ready.
     */
    @Test fun aConversationWaitsForTheFolderTheHostIsMaking() {
        val state = state()
        assertFalse(state.folderReady(dir), "nothing waits yet")
        state.newName = "Retirement age"
        state.chosen("opencode")
        state.awaitFolder("opencode", "gemma3:4b")
        val folder = dir.resolve("Cogilis")
        assertTrue(state.folderReady(folder))
        val started = checkNotNull(store.conversation(checkNotNull(state.currentId)))
        assertEquals(folder.toString(), started.workspace_path)
        assertEquals("opencode", started.agent?.cli)
        assertEquals("Retirement age", started.title)
        assertFalse(state.folderReady(folder), "started once")
        // Opening the page again forgets what waited, so a later setup starts nothing unasked.
        state.awaitFolder("opencode", "")
        state.startChoosing()
        assertFalse(state.folderReady(folder))
    }

    /** Return holds the question with the card showing, and sends nothing; choosing to ask OpenCode opens its setup. */
    @Test fun theWindowSaysSoBeforeTheModelCanGuess() = runDesktopComposeUiTest(1100, 760) {
        val state = state()
        val local = store.newConversation(dir, java.time.Instant.now(), cli = "local").id
        state.refreshList()
        state.select(local)
        setContent { ConsoleTheme { LibraryWindow(state) { agent, model -> state.newConversation(dir, agent, model) } } }
        waitForIdle()
        onNode(hasSetTextAction()).performTextInput("What age does my plan retire at?")
        onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithText(filesCardTitle("Local chat")).assertExists()
        onNodeWithText("Send here anyway").assertExists()
        ImageIO.write(windowShot(), "png", File("build/review-shots").apply { mkdirs() }.resolve("files-offer.png"))
        assertEquals("What age does my plan retire at?", state.drafts[local])
        assertTrue(store.conversation(local)!!.title.isEmpty(), "nothing was sent, so nothing named the conversation")
        onNodeWithText("Ask OpenCode").performClick()
        waitForIdle()
        // Its card gone, and OpenCode's setup up to choose a model, after which the question is the new draft.
        assertEquals(0, onAllNodesWithText(filesCardTitle("Local chat")).fetchSemanticsNodes().size)
        assertEquals("opencode", state.setup?.agent)
    }

    /** Without the host's words the card names the conversation's folder; with them, it says what the host keeps there. */
    @Test fun theHostCanSayWhatItsFolderHolds() {
        assertEquals("Local chat cannot open your files", filesCardTitle("Local chat"))
        assertTrue(
            filesCardWords("Local chat", "OpenCode", "~/Cogilis").startsWith(
                "Local chat cannot open the files in your work folder (~/Cogilis), so it cannot answer questions about what is in them.",
            ),
        )
        val words = FolderWords(short = "your plans", holds = "your plans", cannotAnswer = "questions about your own situation")
        assertEquals("Local chat cannot open your plans", filesCardTitle("Local chat", words))
        val said = filesCardWords("Local chat", "OpenCode", "~/Cogilis", words)
        assertTrue(said.startsWith("Local chat cannot open your plans, so it cannot answer questions about your own situation."))
        assertFalse("~/Cogilis" in said, "the host's words stand in place of the folder")
    }
}
