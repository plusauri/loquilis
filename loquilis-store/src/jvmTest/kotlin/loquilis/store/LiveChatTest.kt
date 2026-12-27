package loquilis.store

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
import loquilis.testing.FakeScript
import loquilis.testing.fakeAgent
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir

/** A chat against a fake agent (a small JVM program, so it runs on every system) standing in for `claude`, with a real library on disk. */
class LiveChatTest {
    @TempDir
    lateinit var dir: Path

    private val opened = lazy { SqliteStore.open(dir.resolve("library.sqlite")) }
    private val store by opened

    // Closed after each test: on Windows an open library cannot be deleted with the test's folder.
    @AfterEach fun closeStore() {
        if (opened.isInitialized()) store.close()
    }

    private fun fake(script: FakeScript.() -> Unit): Agent = ClaudeAgent(command = fakeAgent(dir.toFile(), script))

    /** [dir] as a JSON string's contents, its backslashes (on Windows) escaped. */
    private val dirInJson get() = dir.toString().replace("\\", "\\\\")

    /** Answers every message, says who it is first, and records its arguments. */
    private val answers: Agent get() = fake {
        recordArgs(dir.resolve("args").toFile(), append = true)
        say("""{"type":"system","subtype":"init","model":"m","claude_code_version":"2","session_id":"s1","cwd":"$dirInJson"}""")
        eachLine {
            say("""{"type":"assistant","message":{"content":[{"type":"text","text":"Answer"}]}}""")
            say("""{"type":"result","is_error":false,"result":"Answer","total_cost_usd":0.1,"num_turns":1}""")
        }
    }

    private fun chat(agent: Agent, id: String = store.newConversation(dir, AT).id) = LiveChat(store, id, agent)

    private fun LiveChat.until(wanted: (ChatStatus) -> Boolean): ChatStatus =
        runBlocking { withTimeout(10_000) { status.first(wanted) } }

    private fun LiveChat.exchange(text: String) {
        send(text)
        until { it == ChatStatus.Idle }
    }

    private fun entries(id: String): List<Entry> = buildList { store.forEachEntry(id) { add(it) } }

    private fun kinds(id: String) = entries(id).map { it.body!!.kind::class.simpleName }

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

    @Test fun whatTheAgentSaysIsWrittenBeforeTheTurnEnds() {
        val chat = chat(
            fake {
                read()
                say("""{"type":"assistant","message":{"content":[{"type":"text","text":"Looking"}]}}""")
                hang()
            },
        )
        chat.send("Go")
        runBlocking { withTimeout(10_000) { chat.written.first { store.lastSeq(chat.conversationId) == 2L } } }
        assertEquals(0, assertIs<ChatStatus.Working>(chat.status.value).waiting)
        chat.stop()
    }

    @Test fun aMessageSentMidTurnIsCountedAsWaiting() {
        val slow = fake {
            eachLine {
                sleep(300)
                say("""{"type":"result","is_error":false,"result":"A","num_turns":1}""")
            }
        }
        val chat = chat(slow)
        chat.send("One")
        chat.send("Two")
        assertEquals(1, assertIs<ChatStatus.Working>(chat.status.value).waiting)
        chat.until { it == ChatStatus.Idle }
        assertEquals(2, kinds(chat.conversationId).count { it == "User" })
        chat.stop()
    }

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

    @Test fun aChatRestartsItsAgentAfterItStops() {
        val chat = chat(answers)
        chat.exchange("One")
        chat.stop()
        chat.exchange("Two")
        chat.stop()
        assertEquals(listOf("User", "Text", "TurnEnd", "User", "Text", "TurnEnd"), kinds(chat.conversationId))
    }

    @Test fun aCrashGivesBackWhatNeverWentOutAndRecordsWhy() {
        val crash = fake {
            read()
            err("it went wrong")
            exit(3)
        }
        val chat = chat(crash)
        chat.send("One")
        chat.send("Two")
        val failed = assertIs<ChatStatus.Failed>(chat.until { it is ChatStatus.Failed })
        assertEquals(listOf("Two"), failed.unsent)
        assertTrue("status 3" in failed.reason && "it went wrong" in failed.reason, failed.reason)
        val outcome = store.conversation(chat.conversationId)!!.outcome!!
        assertEquals(OutcomeStatus.OUTCOME_STATUS_ERROR, outcome.status)
    }

    @Test fun anAgentThatCannotStartGivesTheMessageBack() {
        val chat = chat(ClaudeAgent(command = listOf(dir.resolve("no-such-program").toString())))
        chat.send("Hello")
        val failed = assertIs<ChatStatus.Failed>(chat.status.value)
        assertEquals(listOf("Hello"), failed.unsent)
        assertEquals(0, store.lastSeq(chat.conversationId))
    }

    @Test fun aKilledTurnIsClosedBeforeTheConversationCarriesOn() {
        val hanging = fake {
            read()
            say("""{"type":"assistant","message":{"content":[{"type":"tool_use","id":"t1","name":"Bash","input":{"command":"sleep 9"}}]}}""")
            hang()
        }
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

    private val asking: Agent get() = fake {
        eachLine {
            say("""{"type":"control_request","request_id":"r1","request":{"subtype":"can_use_tool","tool_name":"Bash","input":{"command":"ls"},"description":"List"}}""")
            read()
            say("""{"type":"result","is_error":false,"result":"Done","num_turns":1}""")
        }
    }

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

    /** OpenCode 1 went on "Working…" after Stop, for minutes. Stop always stops, ending an agent that goes on. */
    @Test fun stopEndsAnAgentThatGoesOnAfterBeingAsked() {
        val chat = chat(fake { eachLine { } })
        chat.send("Go")
        assertIs<ChatStatus.Working>(chat.status.value)
        val asked = System.currentTimeMillis()
        chat.interrupt()
        runBlocking { withTimeout(15_000) { chat.status.first { it == ChatStatus.Idle } } }
        assertTrue(System.currentTimeMillis() - asked >= 4_000, "asked first, and ended only when that did nothing")
        chat.send("Again")
        assertIs<ChatStatus.Working>(chat.status.value, "the next message starts it again")
        chat.stop()
        assertEquals(ChatStatus.Idle, chat.status.value)
    }

    private fun LiveChat.awaitAsk() = runBlocking { withTimeout(10_000) { asks.first { it.isNotEmpty() } } }.single()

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

    @Test fun anAskTheAgentWithdrawsGoesAway() {
        val chat = chat(
            fake {
                read()
                say("""{"type":"control_request","request_id":"r1","request":{"subtype":"can_use_tool","tool_name":"Bash","input":{}}}""")
                sleep(200)
                say("""{"type":"control_cancel_request","request_id":"r1"}""")
                hang()
            },
        )
        chat.send("Go")
        chat.awaitAsk()
        runBlocking { withTimeout(10_000) { chat.asks.first { it.isEmpty() } } }
        chat.stop()
    }

    @Test fun anAgentThatDiesLeavesNoAskBehind() {
        val chat = chat(
            fake {
                read()
                say("""{"type":"control_request","request_id":"r1","request":{"subtype":"can_use_tool","tool_name":"Bash","input":{}}}""")
                exit(1)
            },
        )
        chat.send("Go")
        chat.until { it is ChatStatus.Failed }
        assertTrue(chat.asks.value.isEmpty())
    }

    @Test fun commandsSurviveARecoveryInPlace() {
        val hanging = fake {
            read()
            say("""{"type":"control_request","request_id":"r1","request":{"subtype":"can_use_tool","tool_name":"Bash","input":{}}}""")
            read()
            say("""{"type":"assistant","message":{"content":[{"type":"text","text":"Going"}]}}""")
            hang()
        }
        val first = chat(hanging)
        first.send("Go")
        first.answer(first.awaitAsk(), Decision.DECISION_DENY)
        runBlocking { withTimeout(10_000) { first.written.first { store.lastSeq(first.conversationId) == 4L } } }
        first.stop()
        val before = entries(first.conversationId)
        assertEquals(0, recover(store, first.conversationId, AT) { newId -> parserFor(store, newId, first.conversationId) })
        assertEquals(before, entries(first.conversationId))
    }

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

    /**
     * The real OpenCode on a real Ollama model, which costs nothing but needs both installed and the model downloaded
     * (`LOQUILIS_LOCAL_MODEL`, `gemma4:e2b` by default), so it runs only with LOQUILIS_LOCAL=1. Prepared, the chosen
     * model's 32k copy is loaded before anything is sent, and OpenCode answers on it, its first prompt and all.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "LOQUILIS_LOCAL", matches = "1")
    fun theRealOpenCodeAnswersOnTheModelsCopyWithA32kContext() {
        val model = System.getenv("LOQUILIS_LOCAL_MODEL") ?: "gemma4:e2b"
        val agent = OpenCodeAgent(keepAlive = { "2m" })
        val id = store.newConversation(dir, AT, cli = "opencode", model = model).id
        val chat = LiveChat(store, id, agent)
        val started = System.currentTimeMillis()
        // Not held back for its size: the person running this asked for it.
        chat.loadAnyway()
        assertEquals(ChatStatus.Loading, chat.status.value)
        runBlocking { withTimeout(300_000) { chat.status.first { it == ChatStatus.Idle } } }
        println("LOCAL loaded in ${System.currentTimeMillis() - started} ms")
        val loaded = java.net.URI.create("http://localhost:11434/api/ps").toURL().readText()
        assertTrue(""""${loquilis.agents.Ollama.contextCopyName(model)}"""" in loaded && """"context_length":32768""" in loaded, loaded)
        val asked = System.currentTimeMillis()
        chat.send("Reply with only the word OK. Use no tools.")
        runBlocking { withTimeout(300_000) { chat.status.first { it is ChatStatus.Idle || it is ChatStatus.Failed } } }
        println("LOCAL answered in ${System.currentTimeMillis() - asked} ms")
        val runner = "http://localhost:11434"
        val copy = loquilis.agents.Ollama.contextCopyName(model)
        fun ps() = java.net.URI.create("$runner/api/ps").toURL().readText()

        // Let go of between two messages, OpenCode's next request loads it for Ollama's own five minutes; the turn's
        // end says the time chosen again.
        loquilis.agents.Ollama.unload(runner, copy)
        chat.send("Reply with only the word YES. Use no tools.")
        runBlocking { withTimeout(300_000) { chat.status.first { it is ChatStatus.Idle || it is ChatStatus.Failed } } }
        Thread.sleep(3_000)
        val until = Regex(""""expires_at":"([^"]+)"""").find(ps())!!.groupValues[1]
        val left = java.time.Duration.between(java.time.Instant.now(), java.time.OffsetDateTime.parse(until)).seconds
        println("LOCAL kept for another $left s; loaded: ${ps()}")
        assertTrue(left in 60..120, "kept $left s, not the two minutes chosen")

        chat.stop()
        agent.close()
        Thread.sleep(3_000)
        assertTrue(copy !in ps(), "closing frees the model: ${ps()}")
        val conversation = store.conversation(id)!!
        assertTrue(conversation.outcome?.status != OutcomeStatus.OUTCOME_STATUS_ERROR, conversation.outcome?.reason.orEmpty())
        assertTrue("Text" in kinds(id), kinds(id).toString())
        assertEquals("ollama/$model", conversation.modelInUse, "the copy reads as the model chosen")
    }

    /**
     * Whether a model is fit for the catalog as one that works with OpenCode: it opens a file and answers from it, three
     * times of three. Same switch and model setting as above. Run it before a model's `tools` is set in `local-models.json`.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "LOQUILIS_LOCAL", matches = "1")
    fun theRealOpenCodeAnswersFromAFileItReads() {
        val model = System.getenv("LOQUILIS_LOCAL_MODEL") ?: "gemma4:e2b"
        java.nio.file.Files.writeString(dir.resolve("trip.json"), """{"traveler":"Robin","destination":"Lisbon","nights":17}""")
        val agent = OpenCodeAgent(keepAlive = { "2m" })
        val right = (1..3).count { round ->
            val id = store.newConversation(dir, AT, cli = "opencode", model = model).id
            val chat = LiveChat(store, id, agent)
            val asked = System.currentTimeMillis()
            chat.send("How many nights is the trip in trip.json? Read the file, then answer in one sentence.")
            val ended = runBlocking { kotlinx.coroutines.withTimeoutOrNull(90_000) { chat.status.first { it is ChatStatus.Idle || it is ChatStatus.Failed } } }
            chat.stop()
            val reply = entries(id).mapNotNull { it.body?.agent_text?.text?.inline_ }.joinToString(" ")
            println("LOCAL $model round $round: ${System.currentTimeMillis() - asked} ms, $ended, ${kinds(id)}: $reply")
            if (round == 1) println("LOCAL memory " + java.net.URI.create("http://localhost:11434/api/ps").toURL().readText())
            "Call" in kinds(id) && "17" in reply
        }
        agent.close()
        assertEquals(3, right, "$model answered from the file $right times of 3")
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
