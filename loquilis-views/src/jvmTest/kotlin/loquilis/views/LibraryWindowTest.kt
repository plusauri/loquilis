@file:OptIn(ExperimentalTestApi::class)

package loquilis.views

import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.condition.DisabledOnOs
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import java.io.File
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import loquilis.model.Conversation
import loquilis.store.Agent
import loquilis.store.AgentReadiness
import loquilis.store.ClaudeAgent
import loquilis.store.DataGoes
import loquilis.store.SqliteStore
import loquilis.store.Store
import loquilis.store.newConversation

/** The window with a shell script standing in for `claude`, and a real library on disk. */
class LibraryWindowTest {
    private val dir: Path = tempDir()
    private val store: Store = SqliteStore.open(dir.resolve("library.sqlite"))

    private fun fake(body: String): Agent {
        val script = dir.resolve("fake-claude.sh")
        script.writeText("#!/bin/sh\n$body\n")
        return ClaudeAgent(command = listOf("/bin/sh", script.toString()), env = emptyMap())
    }

    private val answers: Agent get() = fake(
        """
        printf '%s\n' '{"type":"system","subtype":"init","model":"m","claude_code_version":"2","session_id":"s1","cwd":"$dir"}'
        while read -r line; do
          printf '%s\n' '{"type":"assistant","message":{"content":[{"type":"text","text":"Plovers are shorebirds."}]}}'
          printf '%s\n' '{"type":"result","is_error":false,"result":"Plovers are shorebirds.","total_cost_usd":0.1,"num_turns":1}'
        done
        """.trimIndent(),
    )

    private fun ComposeUiTest.open(agent: Agent): LibraryState {
        val state = LibraryState(store, agent)
        setContent { ConsoleTheme { LibraryWindow(state) { _, _ -> state.newConversation(dir) } } }
        waitForIdle()
        return state
    }

    /**
     * The one button opens the New conversation page, and Return starts the conversation with no name. Starting looks
     * at the agent off the UI thread first, so the conversation arrives a moment later: wait for its Send button, or
     * for the page to stay, with the card saying what is missing, when the agent is not ready.
     */
    private fun ComposeUiTest.startConversation() {
        val before = store.conversations(100).size
        onNodeWithText("New conversation…").performClick()
        waitForIdle()
        // Return goes to whatever holds the keys, and the name field takes them a moment after the page opens: pressed
        // before then, on a slow runner, it started nothing.
        waitUntil(timeoutMillis = 30_000) { onAllNodes(hasSetTextAction() and isFocused()).fetchSemanticsNodes().isNotEmpty() }
        onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Enter) }
        // The page stays while the agent is looked at; wait for the new conversation itself.
        try {
            waitUntil(timeoutMillis = 30_000) {
                (store.conversations(100).size > before && onAllNodesWithText("Send").fetchSemanticsNodes().isNotEmpty()) ||
                    onAllNodesWithText("Not installed").fetchSemanticsNodes().isNotEmpty()
            }
        } catch (timedOut: ComposeTimeoutException) {
            // Says what was showing, since a CI runner keeps no screenshot.
            val shown = onRoot().printToString(maxDepth = Int.MAX_VALUE)
            throw AssertionError("No conversation started (${store.conversations(100).size - before} new). Showing:\n$shown", timedOut)
        }
    }

    // Waits on what is shown, not on time. The limit only bounds a failure: a cold CI runner has taken longer
    // than 10 s to compose the first window.
    private fun ComposeUiTest.showing(text: String) {
        waitUntil(timeoutMillis = 30_000) { onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun ComposeUiTest.write(text: String) {
        onNode(hasSetTextAction()).performTextInput(text)
        waitForIdle()
    }

    private fun ComposeUiTest.shot(name: String) {
        val folder = File("build/review-shots").apply { mkdirs() }
        ImageIO.write(windowShot(), "png", File(folder, "$name.png"))
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun aConversationStartsSendsAndAnswersInTheWindow() = runDesktopComposeUiTest(1100, 700) {
        val state = open(answers)
        showing(NAME_PLACEHOLDER)
        startConversation()
        waitForIdle()
        write("Tell me about plovers")
        onNodeWithText("Send").performClick()

        showing("Plovers are shorebirds.")
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("Working…", substring = true).fetchSemanticsNodes().isEmpty() }
        waitUntil(timeoutMillis = 5_000) { state.current!!.pager.conversation.title == "Tell me about plovers" }
        assertEquals(1, state.current!!.pager.turnCount)
        showing("Tell me about plovers")
        showing("Sent to Anthropic · m")
        shot("chat")
        state.close()
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun returnSendsAndClearsTheBox() = runDesktopComposeUiTest(1100, 700) {
        val state = open(answers)
        startConversation()
        waitForIdle()
        write("Hello")
        onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Enter) }
        showing("Plovers are shorebirds.")
        assertNull(state.drafts[state.currentId])
        state.close()
    }

    @Test fun aFailureSaysWhyAndGivesTheMessageBack() = runDesktopComposeUiTest(1100, 700) {
        val state = open(ready(ClaudeAgent(command = listOf(dir.resolve("no-such-program").toString()))))
        startConversation()
        waitForIdle()
        write("Hello there")
        onNodeWithText("Send").performClick()
        waitUntil(timeoutMillis = 5_000) { state.drafts[state.currentId] == "Hello there" }
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("no-such-program", substring = true).fetchSemanticsNodes().isNotEmpty() }
        state.close()
    }

    private val asking: Agent get() = fake(
        """
        while read -r line; do
          printf '%s\n' '{"type":"assistant","message":{"content":[{"type":"tool_use","id":"t1","name":"Bash","input":{"command":"rm note.txt"}}]}}'
          printf '%s\n' '{"type":"control_request","request_id":"r1","request":{"subtype":"can_use_tool","tool_name":"Bash","display_name":"Bash","input":{"command":"rm note.txt"},"description":"Remove the note","tool_use_id":"t1","permission_suggestions":[{"type":"addRules","rules":[{"toolName":"Bash","ruleContent":"rm note.txt"}],"behavior":"allow","destination":"localSettings"}]}}'
          read -r answer
          case "${'$'}answer" in
            *allow*) reply="It is gone." ;;
            *) reply="I left it alone." ;;
          esac
          printf '%s\n' "{\"type\":\"result\",\"is_error\":false,\"result\":\"${'$'}reply\",\"num_turns\":1}"
        done
        """.trimIndent(),
    )

    private fun ComposeUiTest.ask(state: LibraryState) {
        startConversation()
        waitForIdle()
        write("Tidy up")
        onNodeWithText("Send").performClick()
        showing("May the agent use Bash?")
        shot("ask")
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun anAskShowsWhatItWantsAndAllowCarriesOn() = runDesktopComposeUiTest(1100, 700) {
        val state = open(asking)
        ask(state)
        showing("rm note.txt")
        showing("Always allow Bash(rm note.txt) in this folder")
        onNodeWithText("Allow").performClick()
        showing("It is gone.")
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("May the agent use Bash?").fetchSemanticsNodes().isEmpty() }
        state.close()
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun denyTellsTheAgentNo() = runDesktopComposeUiTest(1100, 700) {
        val state = open(asking)
        ask(state)
        onNodeWithText("Deny").performClick()
        showing("I left it alone.")
        state.close()
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun aConversationWaitingOnAnAnswerSaysSoInTheList() = runDesktopComposeUiTest(1100, 700) {
        val state = open(asking)
        ask(state)
        startConversation()
        showing("Waiting for your answer")
        state.close()
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun stopShowsOnlyWhileTheAgentWorks() = runDesktopComposeUiTest(1100, 700) {
        val state = open(
            fake(
                """
                read -r line
                read -r control
                printf '%s\n' '{"type":"result","is_error":true,"subtype":"error_during_execution","num_turns":1}'
                read -r never
                """.trimIndent(),
            ),
        )
        startConversation()
        waitForIdle()
        assertEquals(0, onAllNodesWithText("Stop").fetchSemanticsNodes().size)
        write("Go")
        onNodeWithText("Send").performClick()
        showing("Stop")
        onNodeWithText("Stop").performClick()
        showing("Stopped")
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Stop").fetchSemanticsNodes().isEmpty() }
        state.close()
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun aReplyIsLaidOutFromItsMarkdown() = runDesktopComposeUiTest(1100, 800) {
        val reply = dir.resolve("reply.json")
        val text = listOf(
            "## What I found", "", "The **parser** keeps a `spine`, as [the design](https://example.com/design) says.", "",
            "- first point", "- second point", "", "```kotlin", "val answer = 42", "```", "",
            "| Name | Value |", "|---|---|", "| turns | 3 |", "", "> A quoted line",
        ).joinToString("\\n")
        reply.writeText("""{"type":"result","is_error":false,"result":"$text","num_turns":1}""")
        val state = open(fake("while read -r line; do cat \"$reply\"; echo; done"))
        startConversation()
        waitForIdle()
        write("Report")
        onNodeWithText("Send").performClick()
        showing("What I found")
        showing("The parser keeps a spine, as the design says.")
        showing("val answer = 42")
        showing("turns")
        assertEquals(0, onAllNodesWithText("**", substring = true).fetchSemanticsNodes().size)
        shot("markdown")
        state.close()
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun aReplyShowsWhileItIsWrittenAndIsNotShownTwice() = runDesktopComposeUiTest(1100, 700) {
        val delta = """{"type":"stream_event","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Plovers are"}},"parent_tool_use_id":null}"""
        val state = open(
            fake(
                """
                while read -r line; do
                  printf '%s\n' '$delta'
                  sleep 0.8
                  printf '%s\n' '{"type":"assistant","message":{"content":[{"type":"text","text":"Plovers are shorebirds."}]}}'
                  printf '%s\n' '{"type":"result","is_error":false,"result":"Plovers are shorebirds.","num_turns":1}'
                done
                """.trimIndent(),
            ),
        )
        startConversation()
        waitForIdle()
        write("Plovers?")
        onNodeWithText("Send").performClick()
        showing("Plovers are")
        showing("Plovers are shorebirds.")
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Plovers are").fetchSemanticsNodes().isEmpty() }
        assertEquals(1, onAllNodesWithText("Plovers are shorebirds.").fetchSemanticsNodes().size)
        state.close()
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun aFastReplyGrowsInViewOnAShortWindow() = runDesktopComposeUiTest(900, 400) {
        val lines = dir.resolve("deltas.jsonl")
        lines.writeText(
            (1..400).joinToString("\n") { n ->
                """{"type":"stream_event","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"word$n "}},"parent_tool_use_id":null}"""
            } + "\n",
        )
        val state = open(
            fake(
                """
                while read -r line; do
                  while read -r delta; do printf '%s\n' "${'$'}delta"; sleep 0.004; done < "$lines"
                  sleep 1
                  printf '%s\n' '{"type":"assistant","message":{"content":[{"type":"text","text":"All done."}]}}'
                  printf '%s\n' '{"type":"result","is_error":false,"result":"All done.","num_turns":1}'
                done
                """.trimIndent(),
            ),
        )
        startConversation()
        waitForIdle()
        write("Go")
        onNodeWithText("Send").performClick()
        val seen = linkedMapOf<Int, Boolean>()
        waitUntil(timeoutMillis = 15_000) {
            val writing = state.current!!.writing
            if (writing.isNotEmpty()) seen[writing.length] = state.current!!.following
            onAllNodesWithText("All done.").fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(seen.size > 5, "it grew in steps, not at once: $seen")
        assertTrue(seen.values.all { it }, "it stayed on the newest text: $seen")
        state.close()
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun deletingAsksFirstAndThenMovesToAnotherConversation() = runDesktopComposeUiTest(1100, 700) {
        val state = open(answers)
        startConversation()
        waitForIdle()
        val first = state.currentId!!
        startConversation()
        waitForIdle()
        val second = state.currentId!!

        onNodeWithText("Delete").performClick()
        showing("Delete “New conversation”?")
        shot("delete-asks")
        onNodeWithText("Cancel").performClick()
        waitForIdle()
        assertEquals(2, state.conversations.size)
        assertNull(state.deleting)

        onNodeWithText("Delete").performClick()
        waitForIdle()
        onAllNodesWithText("Delete")[1].performClick()
        waitUntil(timeoutMillis = 5_000) { store.conversation(second) == null }
        waitForIdle()
        assertEquals(listOf(first), state.conversations.map { it.id })
        assertEquals(first, state.currentId)
        state.close()
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun renameGivesTheShowingConversationANewName() = runDesktopComposeUiTest(1100, 700) {
        val state = open(answers)
        startConversation()
        waitForIdle()
        val id = state.currentId!!

        onNodeWithText("Rename").performClick()
        showing("Rename “New conversation”")
        val box = onAllNodes(hasSetTextAction()).onLast()
        box.performTextInput("Release notes")
        shot("rename")
        box.performKeyInput { pressKey(Key.Enter) }
        waitUntil(timeoutMillis = 5_000) { store.conversation(id)?.title == "Release notes" }
        waitForIdle()
        assertNull(state.renaming)
        assertEquals(2, onAllNodesWithText("Release notes").fetchSemanticsNodes().size, "the list and the title both read it")

        // A blank name is not a name: Rename waits, and Cancel leaves the old one.
        state.perform(ConsoleAction.RenameConversation)
        waitForIdle()
        state.newTitle = "  "
        waitForIdle()
        onAllNodes(hasSetTextAction()).onLast().performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertTrue(state.renaming != null, "Return with no name leaves the dialog up")
        onNodeWithText("Cancel").performClick()
        waitForIdle()
        assertEquals("Release notes", store.conversation(id)?.title)
        state.close()
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun theLastConversationCanGoToo() = runDesktopComposeUiTest(1100, 700) {
        val state = open(answers)
        startConversation()
        waitForIdle()
        state.perform(ConsoleAction.DeleteConversation)
        waitForIdle()
        onAllNodesWithText("Delete")[1].performClick()
        showing(NAME_PLACEHOLDER)
        assertNull(state.currentId)
        state.close()
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun aKeyAsksForTheActionItIsBoundTo() = runDesktopComposeUiTest(1100, 700) {
        val state = open(answers)
        startConversation()
        waitForIdle()
        onNodeWithText("Message").performClick()
        waitForIdle()
        topRoot().performKeyInput {
            keyDown(commandKey)
            keyDown(Key.ShiftLeft)
            pressKey(Key.Backspace)
            keyUp(Key.ShiftLeft)
            keyUp(commandKey)
        }
        waitForIdle()
        assertEquals(state.currentId, state.deleting?.id)
        topRoot().performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertNull(state.deleting)
        state.close()
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun aSecondConversationKeepsItsOwnDraft() = runDesktopComposeUiTest(1100, 700) {
        val state = open(answers)
        startConversation()
        waitForIdle()
        val first = state.currentId!!
        write("Half a thought")
        startConversation()
        waitForIdle()
        assertEquals(2, state.conversations.size)
        assertEquals("", state.drafts[state.currentId].orEmpty())
        state.select(first)
        waitForIdle()
        assertEquals("Half a thought", state.drafts[first])
        state.close()
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun anAgentKeepsRecordingWhileAnotherConversationShows() = runDesktopComposeUiTest(1100, 700) {
        val state = open(
            fake("while read -r line; do sleep 0.3; printf '%s\\n' '{\"type\":\"result\",\"is_error\":false,\"result\":\"Done.\",\"num_turns\":1}'; done"),
        )
        startConversation()
        waitForIdle()
        val first = state.currentId!!
        write("Slow one")
        onNodeWithText("Send").performClick()
        waitForIdle()
        state.newConversation(dir)
        waitUntil(timeoutMillis = 5_000) { store.lastSeq(first) >= 3 }
        state.select(first)
        showing("Done.")
        state.close()
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun offlineOnlyHoldsAMessageWhileOnANetworkAndSendsItOnceOff() = runDesktopComposeUiTest(1100, 700) {
        var networks = listOf("en0")
        val local = object : Agent by answers {
            override fun dataGoes(conversation: Conversation?) = DataGoes.StaysHere
        }
        val state = LibraryState(store, mapOf("claude" to local), settings = ConsoleSettings(offlineOnly = true), networks = { networks })
        setContent { ConsoleTheme { LibraryWindow(state) { _, _ -> state.newConversation(dir) } } }
        startConversation()
        waitForIdle()
        showing("On a network (en0). Nothing is sent until it is off.")
        write("Tell me about plovers")
        onNodeWithText("Send").performClick()

        showing("Offline only is on, and this computer is on a network (en0). Turn off Wi-Fi and unplug network cables, then send.")
        assertEquals("Tell me about plovers", state.drafts[state.currentId], "the message stays typed")
        assertEquals(0, state.current!!.pager.turnCount)
        shot("offline-refused")

        networks = emptyList()
        onNodeWithText("Send").performClick()
        showing("Plovers are shorebirds.")
        showing("Off the network. Local models only.")
        showing("Stays on this computer · m · offline only")
        state.close()
    }

    @Test fun copyAndExportTakeTheConversationShowing() = runDesktopComposeUiTest(1100, 700) {
        val held = store.newConversation(dir, java.time.Instant.now(), cli = "local", model = "m", title = "Plovers: notes / v2")
        val copied = mutableListOf<String>()
        val offered = mutableListOf<String>()
        val saved = dir.resolve("exports").resolve("out.zip")
        val state = LibraryState(store, mapOf("claude" to answers), first = held.id, networks = { emptyList() }, copyText = { copied += it })
        setContent { ConsoleTheme { LibraryWindow(state, chooseExportFile = { offered += it; saved }) { _, _ -> } } }
        waitForIdle()

        onNodeWithText("Copy as Markdown").performClick()
        showing("Copied as Markdown")
        assertTrue(copied.single().startsWith("# Plovers: notes / v2\n\n- Agent: Local chat · m"), copied.single())

        onNodeWithText("Export…").performClick()
        showing("Exported to out.zip")
        assertEquals(listOf("Plovers notes v2.zip"), offered, "a name safe on every system")
        assertTrue(java.nio.file.Files.size(saved) > 0)
        state.close()
    }

    @Test fun aConversationWithAnAgentThisConsoleDoesNotOfferIsNeverSentElsewhere() = runDesktopComposeUiTest(1100, 700) {
        val held = store.newConversation(dir, java.time.Instant.now(), cli = "local", model = "m", title = "Kept on this computer")
        val state = LibraryState(store, mapOf("claude" to answers), first = held.id, networks = { emptyList() })
        setContent { ConsoleTheme { LibraryWindow(state) { _, _ -> state.newConversation(dir) } } }
        waitForIdle()
        assertEquals(DataGoes.Unknown, state.dataGoes(held.id), "no claim about where it would go")
        write("Tell me about plovers")
        onNodeWithText("Send").performClick()
        showing("This conversation was with local, which this console does not offer, so it cannot go on here.")
        assertEquals("Tell me about plovers", state.drafts[held.id], "the message stays typed")
        assertEquals(0, state.current!!.pager.turnCount)
        state.close()
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun offlineOnlyNeverSendsToACompanyAndIsKept() = runDesktopComposeUiTest(1100, 700) {
        val kept = mutableListOf<ConsoleSettings>()
        val state = LibraryState(store, mapOf("claude" to answers), onSettings = { kept += it }, networks = { emptyList() })
        setContent { ConsoleTheme { LibraryWindow(state) { _, _ -> state.newConversation(dir) } } }
        onNodeWithText("Offline only").performClick()
        startConversation()
        waitForIdle()
        write("Tell me about plovers")
        onNodeWithText("Send").performClick()

        showing("Offline only is on, and this conversation is sent to Anthropic.")
        assertEquals(listOf(true), kept.map { it.offlineOnly })
        state.close()
    }

    private fun waiting(readiness: AgentReadiness): Agent = object : Agent by answers {
        override fun readiness() = readiness
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun gettingStartedShowsEachAgentsNextStep() = runDesktopComposeUiTest(1300, 800) {
        val missing = AgentReadiness.NotInstalled("Claude Code", "https://example.invalid/install", "curl -fsSL https://example.invalid/install.sh | bash")
        // A sign-in that waits, as a real one waits on the browser.
        val signedOut = AgentReadiness.SignedOut(listOf("/bin/sh", "-c", "echo 'Open https://example.invalid/device'; sleep 30"), "Not signed in to xAI")
        val state = LibraryState(store, mapOf("claude" to waiting(missing), "grok" to waiting(signedOut), "local" to answers))
        setContent { ConsoleTheme { LibraryWindow(state) { _, _ -> state.newConversation(dir) } } }
        showing(NAME_PLACEHOLDER)
        showing("Not installed")
        showing("curl -fsSL https://example.invalid/install.sh | bash")
        showing("Open install page")
        showing("More agents")
        showing("Local chat")
        shot("get-started")
        onNodeWithText("Sign in").performClick()
        showing("Finish signing in in your browser. This card notices when you have.")
        showing("Open https://example.invalid/device")
        assertTrue(state.checks.signingIn["grok"]!!.running)
        state.close()
        assertTrue(state.checks.signingIn.isEmpty(), "closing the console ends a sign-in under way")
    }

    @Test fun aConversationIsNotStartedWithAnAgentThatIsNotReady() = runDesktopComposeUiTest(1100, 700) {
        val missing = AgentReadiness.NotInstalled("Claude Code", "https://example.invalid/install", null)
        val state = LibraryState(store, mapOf("claude" to waiting(missing)))
        setContent { ConsoleTheme { LibraryWindow(state) { _, _ -> state.newConversation(dir) } } }
        startConversation()
        showing("Not installed")
        assertEquals(0, store.conversations(10).size, "nothing started")
        assertTrue(state.composing, "the page stays, its card saying what is missing")
        shot("not-ready")
        state.close()
    }

    @Test fun aReadyAgentsCardStartsAConversation() = runDesktopComposeUiTest(1300, 800) {
        val state = LibraryState(store, mapOf("claude" to waiting(AgentReadiness.Ready("Signed in with a Claude subscription"))))
        setContent { ConsoleTheme { LibraryWindow(state) { _, _ -> state.newConversation(dir) } } }
        showing("Signed in with a Claude subscription")
        onNodeWithText("Start").performClick()
        waitUntil(timeoutMillis = 30_000) { state.currentId != null }
        state.close()
    }
}
