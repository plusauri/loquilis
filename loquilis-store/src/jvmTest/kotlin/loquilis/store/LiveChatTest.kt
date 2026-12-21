package loquilis.store

import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.condition.DisabledOnOs
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import loquilis.core.kind
import loquilis.model.Decision
import loquilis.model.EntryState
import loquilis.model.Entry
import loquilis.model.OutcomeStatus
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir

/** A chat against a shell script standing in for `claude`, with a real library on disk. */
class LiveChatTest {
    @TempDir
    lateinit var dir: Path

    private val store by lazy { SqliteStore.open(dir.resolve("library.sqlite")) }

    private fun fake(body: String): Agent {
        val script = dir.resolve("fake-claude.sh")
        script.writeText("#!/bin/sh\n$body\n")
        return ClaudeAgent(command = listOf("/bin/sh", script.toString()))
    }

    /** Answers every message, says who it is first, and records its arguments. */
    private val answers: Agent get() = fake(
        """
        echo "$@" >> "$dir/args"
        printf '%s\n' '{"type":"system","subtype":"init","model":"m","claude_code_version":"2","session_id":"s1","cwd":"$dir"}'
        while read -r line; do
          printf '%s\n' '{"type":"assistant","message":{"content":[{"type":"text","text":"Answer"}]}}'
          printf '%s\n' '{"type":"result","is_error":false,"result":"Answer","total_cost_usd":0.1,"num_turns":1}'
        done
        """.trimIndent(),
    )

    private fun chat(agent: Agent, id: String = store.newConversation(dir, AT).id) = LiveChat(store, id, agent)

    private fun LiveChat.until(wanted: (ChatStatus) -> Boolean): ChatStatus =
        runBlocking { withTimeout(10_000) { status.first(wanted) } }

    private fun LiveChat.exchange(text: String) {
        send(text)
        until { it == ChatStatus.Idle }
    }

    private fun entries(id: String): List<Entry> = buildList { store.forEachEntry(id) { add(it) } }

    private fun kinds(id: String) = entries(id).map { it.body!!.kind::class.simpleName }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun anExchangeIsOnDiskAndTheFirstMessageNamesTheConversation() {
        val chat = chat(answers)
        chat.exchange("Tell me about plovers\nand more")
        assertEquals(listOf("User", "Text", "TurnEnd"), kinds(chat.conversationId))
        val conversation = store.conversation(chat.conversationId)!!
        assertEquals("Tell me about plovers", conversation.title)
        assertEquals("s1", conversation.agent!!.agent_session_id)
        assertEquals(3, store.rawCount(chat.conversationId))
        assertEquals(1, store.search("plovers").size)
        chat.stop()
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun whatTheAgentSaysIsWrittenBeforeTheTurnEnds() {
        val chat = chat(
            fake(
                """
                read -r line
                printf '%s\n' '{"type":"assistant","message":{"content":[{"type":"text","text":"Looking"}]}}'
                read -r never
                """.trimIndent(),
            ),
        )
        chat.send("Go")
        runBlocking { withTimeout(10_000) { chat.written.first { store.lastSeq(chat.conversationId) == 2L } } }
        assertEquals(0, assertIs<ChatStatus.Working>(chat.status.value).waiting)
        chat.stop()
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun aMessageSentMidTurnIsCountedAsWaiting() {
        val slow = fake("while read -r line; do sleep 0.3; printf '%s\\n' '{\"type\":\"result\",\"is_error\":false,\"result\":\"A\",\"num_turns\":1}'; done")
        val chat = chat(slow)
        chat.send("One")
        chat.send("Two")
        assertEquals(1, assertIs<ChatStatus.Working>(chat.status.value).waiting)
        chat.until { it == ChatStatus.Idle }
        assertEquals(2, kinds(chat.conversationId).count { it == "User" })
        chat.stop()
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun aNewSessionCarriesOnTheStoredConversation() {
        val id = chat(answers).run {
            exchange("One")
            stop()
            conversationId
        }
        val before = entries(id)
        val next = chat(answers, id)
        next.exchange("Two")
        next.stop()

        val after = entries(id)
        assertEquals(before, after.take(before.size))
        assertEquals((1L..after.size).toList(), after.map { it.seq })
        assertEquals(before.last().id, after[before.size].parent_id)
        assertEquals(2, store.turnCount(id, store.conversation(id)!!.main_branch_id))
        assertEquals(after.last().raw!!.last_seq, store.rawCount(id))
        val args = dir.resolve("args").readLines()
        assertTrue("--resume" !in args[0], args[0])
        assertTrue("--resume s1" in args[1], args[1])
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun aChatRestartsItsAgentAfterItStops() {
        val chat = chat(answers)
        chat.exchange("One")
        chat.stop()
        chat.exchange("Two")
        chat.stop()
        assertEquals(listOf("User", "Text", "TurnEnd", "User", "Text", "TurnEnd"), kinds(chat.conversationId))
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun aCrashGivesBackWhatNeverWentOutAndRecordsWhy() {
        val crash = fake("read -r line\necho 'it went wrong' >&2\nexit 3")
        val chat = chat(crash)
        chat.send("One")
        chat.send("Two")
        val failed = assertIs<ChatStatus.Failed>(chat.until { it is ChatStatus.Failed })
        assertEquals(listOf("Two"), failed.unsent)
        assertTrue("status 3" in failed.reason && "it went wrong" in failed.reason, failed.reason)
        val outcome = store.conversation(chat.conversationId)!!.outcome!!
        assertEquals(OutcomeStatus.OUTCOME_STATUS_ERROR, outcome.status)
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun anAgentThatCannotStartGivesTheMessageBack() {
        val chat = chat(ClaudeAgent(command = listOf(dir.resolve("no-such-program").toString())))
        chat.send("Hello")
        val failed = assertIs<ChatStatus.Failed>(chat.status.value)
        assertEquals(listOf("Hello"), failed.unsent)
        assertEquals(0, store.lastSeq(chat.conversationId))
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun aKilledTurnIsClosedBeforeTheConversationCarriesOn() {
        val hanging = fake(
            """
            read -r line
            printf '%s\n' '{"type":"assistant","message":{"content":[{"type":"tool_use","id":"t1","name":"Bash","input":{"command":"sleep 9"}}]}}'
            read -r never
            """.trimIndent(),
        )
        val first = chat(hanging)
        first.send("Go")
        runBlocking { withTimeout(10_000) { first.written.first { store.lastSeq(first.conversationId) == 2L } } }
        first.stop()
        val next = chat(answers, first.conversationId)
        next.exchange("Again")
        next.stop()
        assertEquals(listOf("User", "Call", "User", "Text", "TurnEnd"), kinds(first.conversationId))
        assertTrue(dir.resolve("args").readText().isNotEmpty())
    }

    private val asking: Agent get() = fake(
        """
        while read -r line; do
          printf '%s\n' '{"type":"control_request","request_id":"r1","request":{"subtype":"can_use_tool","tool_name":"Bash","input":{"command":"ls"},"description":"List"}}'
          read -r answer
          printf '%s\n' '{"type":"result","is_error":false,"result":"Done","num_turns":1}'
        done
        """.trimIndent(),
    )

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test
    fun aLocalChatCarriesOnFromTheLibraryAfterARestart() {
        val seen = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { start() }
        server.createContext("/v1/chat/completions") { exchange ->
            seen += exchange.requestBody.readBytes().decodeToString()
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { out ->
                val reply = """{"choices":[{"delta":{"content":"Answer ${seen.size}"}}]}"""
                out.write("data: $reply\n\ndata: [DONE]\n\n".toByteArray())
            }
        }
        val agent = LocalChatAgent(store, "http://127.0.0.1:${server.address.port}")
        val conversation = store.newConversation(Path.of(""), java.time.Instant.now(), cli = "local", model = "m")
        fun exchange(text: String) {
            val chat = LiveChat(store, conversation.id, agent)
            chat.send(text)
            chat.until { it is ChatStatus.Idle }
            chat.stop()
        }

        exchange("First question")
        exchange("Second question")
        server.stop(0)

        val second = seen[1]
        assertTrue("First question" in second && "Answer 1" in second && "Second question" in second, second)
        // Told it has no tools, so asked about a file it says so rather than asking for the file's text.
        assertTrue(seen.all { "cannot open, read or list files" in it && "OpenCode" in it }, seen.first())
        assertEquals(2, store.turnCount(conversation.id, conversation.main_branch_id))
        assertEquals("", store.conversation(conversation.id)?.workspace_path)
    }

    private fun LiveChat.awaitAsk() = runBlocking { withTimeout(10_000) { asks.first { it.isNotEmpty() } } }.single()

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun anAskWaitsForItsAnswerAndGoes() {
        val chat = chat(asking)
        chat.send("Go")
        val ask = chat.awaitAsk()
        assertEquals("Bash", ask.tool)
        assertIs<ChatStatus.Working>(chat.status.value)
        chat.answer(ask, Decision.DECISION_ALLOW_ONCE)
        assertTrue(chat.asks.value.isEmpty())
        chat.until { it == ChatStatus.Idle }
        assertEquals(listOf("User", "Permission", "Command", "Text", "TurnEnd"), kinds(chat.conversationId))
        chat.stop()
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun anAskTheAgentWithdrawsGoesAway() {
        val chat = chat(
            fake(
                """
                read -r line
                printf '%s\n' '{"type":"control_request","request_id":"r1","request":{"subtype":"can_use_tool","tool_name":"Bash","input":{}}}'
                sleep 0.2
                printf '%s\n' '{"type":"control_cancel_request","request_id":"r1"}'
                read -r never
                """.trimIndent(),
            ),
        )
        chat.send("Go")
        chat.awaitAsk()
        runBlocking { withTimeout(10_000) { chat.asks.first { it.isEmpty() } } }
        chat.stop()
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun anAgentThatDiesLeavesNoAskBehind() {
        val chat = chat(fake("read -r line\nprintf '%s\\n' '{\"type\":\"control_request\",\"request_id\":\"r1\",\"request\":{\"subtype\":\"can_use_tool\",\"tool_name\":\"Bash\",\"input\":{}}}'\nexit 1"))
        chat.send("Go")
        chat.until { it is ChatStatus.Failed }
        assertTrue(chat.asks.value.isEmpty())
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun commandsSurviveARecoveryInPlace() {
        val hanging = fake(
            """
            read -r line
            printf '%s\n' '{"type":"control_request","request_id":"r1","request":{"subtype":"can_use_tool","tool_name":"Bash","input":{}}}'
            read -r answer
            printf '%s\n' '{"type":"assistant","message":{"content":[{"type":"text","text":"Going"}]}}'
            read -r never
            """.trimIndent(),
        )
        val first = chat(hanging)
        first.send("Go")
        first.answer(first.awaitAsk(), Decision.DECISION_DENY)
        runBlocking { withTimeout(10_000) { first.written.first { store.lastSeq(first.conversationId) == 4L } } }
        first.stop()
        val before = entries(first.conversationId)
        assertEquals(0, recover(store, first.conversationId, AT) { newId -> parserFor(store, newId, first.conversationId) })
        assertEquals(before, entries(first.conversationId))
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "the stand-in agent is a sh script")

    @Test fun aNewConversationOpensEmpty() {
        val id = store.newConversation(dir, AT).id
        assertEquals("", store.conversation(id)!!.title)
        assertEquals(dir.toString(), store.conversation(id)!!.workspace_path)
        assertEquals(id, store.conversations(limit = 1).single().id)
    }

    /** The real agent's own protocol: an answer, then a stop mid-command. Runs only with LOQUILIS_LIVE=1. */
    @Test
    @EnabledIfEnvironmentVariable(named = "LOQUILIS_LIVE", matches = "1")
    fun theRealClaudeAsksAndStops() {
        val agent = ClaudeAgent(extraArgs = listOf("--setting-sources", "project,local"))
        val id = store.newConversation(dir, AT, model = "claude-haiku-5-5").id
        val chat = LiveChat(store, id, agent)
        chat.send("Use the Bash tool to run exactly: echo hello > note.txt  Then reply DONE.")
        chat.answer(runBlocking { withTimeout(60_000) { chat.asks.first { it.isNotEmpty() } } }.single(), Decision.DECISION_ALLOW_ONCE)
        runBlocking { withTimeout(60_000) { chat.status.first { it == ChatStatus.Idle } } }
        assertEquals("hello", dir.resolve("note.txt").readText().trim())

        chat.send("Use the Bash tool to run exactly: python3 -c \"import time; time.sleep(25)\"  Then reply DONE.")
        chat.answer(runBlocking { withTimeout(60_000) { chat.asks.first { it.isNotEmpty() } } }.single(), Decision.DECISION_ALLOW_ONCE)
        Thread.sleep(2000)
        val started = System.currentTimeMillis()
        chat.interrupt()
        runBlocking { withTimeout(20_000) { chat.status.first { it == ChatStatus.Idle } } }
        println("LIVE stopped in ${System.currentTimeMillis() - started} ms")
        chat.exchange("Reply with only OK.")
        chat.stop()
        entries(id).forEach { println("LIVE ${it.seq} ${it.body!!.kind::class.simpleName} ${it.state}") }
        assertEquals(3, store.turnCount(id, store.conversation(id)!!.main_branch_id))
        assertEquals(2, kinds(id).count { it == "Permission" })
        val ends = entries(id).filter { it.body?.turn_result != null }.map { it.state }
        assertEquals(listOf(EntryState.ENTRY_STATE_COMPLETE, EntryState.ENTRY_STATE_INTERRUPTED, EntryState.ENTRY_STATE_COMPLETE), ends)
    }

    /** The real Grok: it asks despite settings that approve everything, stops, and remembers across a restart. Costs a few cents. */
    @Test
    @EnabledIfEnvironmentVariable(named = "LOQUILIS_LIVE", matches = "1")
    fun theRealGrokAsksStopsAndRemembers() {
        val id = store.newConversation(dir, AT, cli = "grok").id
        val chat = LiveChat(store, id, GrokAgent())
        chat.send("Use your terminal tool to run exactly: echo hello > note.txt  Then reply DONE.")
        chat.answer(runBlocking { withTimeout(90_000) { chat.asks.first { it.isNotEmpty() } } }.single(), Decision.DECISION_ALLOW_ONCE)
        runBlocking { withTimeout(90_000) { chat.status.first { it == ChatStatus.Idle } } }
        assertEquals("hello", dir.resolve("note.txt").readText().trim())

        chat.send("Write a 2000 word essay on lighthouses. Use no tools.")
        Thread.sleep(4000)
        val started = System.currentTimeMillis()
        chat.interrupt()
        runBlocking { withTimeout(20_000) { chat.status.first { it == ChatStatus.Idle } } }
        println("LIVE stopped in ${System.currentTimeMillis() - started} ms")
        chat.stop()

        val again = LiveChat(store, id, GrokAgent())
        again.send("Use your terminal tool to run exactly: echo again >> note.txt  Then reply DONE.")
        again.answer(runBlocking { withTimeout(90_000) { again.asks.first { it.isNotEmpty() } } }.single(), Decision.DECISION_ALLOW_ONCE)
        runBlocking { withTimeout(90_000) { again.status.first { it == ChatStatus.Idle } } }
        again.stop()
        entries(id).forEach { println("LIVE ${it.seq} ${it.body!!.kind::class.simpleName} ${it.state}") }
        val ends = entries(id).filter { it.body?.turn_result != null }
        println("LIVE cost ${ends.map { it.body!!.turn_result!!.usage?.cost_micro_usd }}")
        assertEquals(listOf(EntryState.ENTRY_STATE_COMPLETE, EntryState.ENTRY_STATE_INTERRUPTED, EntryState.ENTRY_STATE_COMPLETE), ends.map { it.state })
        assertEquals(2, kinds(id).count { it == "Permission" })
        assertEquals("hello\nagain", dir.resolve("note.txt").readText().trim())
    }

    /** The real agent across two processes. Costs a few cents, so it runs only with LOQUILIS_LIVE=1. */
    @Test
    @EnabledIfEnvironmentVariable(named = "LOQUILIS_LIVE", matches = "1")
    fun theRealClaudeRemembersAcrossARestart() {
        val agent = ClaudeAgent(extraArgs = listOf("--setting-sources", "project,local", "--permission-mode", "dontAsk"))
        val id = store.newConversation(dir, AT, model = "claude-haiku-5-5").id
        fun exchange(text: String) = LiveChat(store, id, agent).run {
            send(text)
            runBlocking { withTimeout(120_000) { status.first { it !is ChatStatus.Working } } }
            assertEquals(ChatStatus.Idle, status.value)
            stop()
        }
        exchange("Remember the word plover. Reply with only OK.")
        exchange("What word did I ask you to remember? Reply with only that word.")

        val all = entries(id)
        val reply = all.mapNotNull { it.body?.agent_text?.text?.inline_ }.last()
        assertTrue(reply.contains("plover", ignoreCase = true), reply)
        assertEquals(2, all.count { it.body?.turn_result != null })
        all.mapNotNull { it.body?.turn_result?.usage?.cost_micro_usd }.forEach { println("LIVE turn cost micro-usd $it") }
        println("LIVE total " + store.conversation(id)!!.total_usage?.cost_micro_usd)
    }
}
