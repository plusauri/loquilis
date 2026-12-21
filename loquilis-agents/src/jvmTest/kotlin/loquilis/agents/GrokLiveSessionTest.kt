package loquilis.agents

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import loquilis.testing.FakeScript
import loquilis.testing.fakeAgent
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import loquilis.core.ContentFactory
import loquilis.core.kind
import loquilis.model.Decision

/** The process side, with a fake agent (a small JVM program, so it runs on every system) standing in for `grok`. */
class GrokLiveSessionTest {
    private val dir: File = Files.createTempDirectory("grok-session").toFile()
    private val stdin = File(dir, "stdin")

    /** Reads a line and keeps it in [stdin]. */
    private fun FakeScript.take() {
        read()
        keep(stdin)
    }

    /** Initialize, then a new session (or, without [sessionId], a resumed one). */
    private fun FakeScript.opening(sessionId: Boolean = true) {
        recordArgs(File(dir, "args"))
        take()
        say("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}""")
        take()
        say("""{"jsonrpc":"2.0","id":2,"result":{${if (sessionId) "\"sessionId\":\"s1\"," else ""}"models":{"currentModelId":"m"}}}""")
    }

    private val answers = fakeAgent(dir) {
        opening()
        // Lines read count up from the two of the opening, so the first prompt is answered as id 3.
        eachLine {
            keep(stdin)
            say("""{"jsonrpc":"2.0","method":"session/update","params":{"update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Answer"}}}}""")
            say("""{"jsonrpc":"2.0","id":{n},"result":{"stopReason":"end_turn"}}""")
        }
    }

    private fun session(command: List<String>, resume: String? = null, model: String? = null): GrokLiveSession {
        val parser = AcpParser("c1", ContentFactory(MemoryBlobs()), idsInOrder())
        return GrokLiveSession(parser, dir, model = model, resume = resume, command = command)
    }

    private fun collect(s: GrokLiveSession) = runBlocking { withTimeout(10_000) { s.events.toList() } }

    private fun entriesOf(events: List<SessionEvent>) =
        EntryLog().also { log -> events.filterIsInstance<SessionEvent.Parsed>().forEach { log.apply(it.output) } }.entries

    @Test fun messagesWaitForTheSessionAndGoOneAtATime() {
        val s = session(answers)
        s.send("First")
        s.send("Second")
        s.close()
        val events = collect(s)
        assertEquals(SessionEvent.Ended(0, ""), events.last())
        assertEquals(listOf("User", "Text", "TurnEnd", "User", "Text", "TurnEnd"), entriesOf(events).map { it.body!!.kind::class.simpleName })
        val sent = stdin.readLines()
        assertEquals(4, sent.size)
        assertTrue(""""method":"initialize"""" in sent[0])
        assertTrue(""""method":"session/new"""" in sent[1])
        assertTrue(""""yoloMode":false""" in sent[1])
        assertTrue(""""sessionId":"s1"""" in sent[2] && "First" in sent[2])
        assertTrue(""""id":5""" in sent[3] && "Second" in sent[3], "3 is kept for setting a model")
    }

    @Test fun theAgentIsStartedInItsStdioForm() {
        val s = session(answers, model = "a-model")
        s.close()
        collect(s)
        assertEquals("agent --model a-model stdio", File(dir, "args").readText().trim())
    }

    @Test fun aResumedSessionAsksAgainAndKeepsItsId() {
        val resumed = fakeAgent(dir) {
            opening(sessionId = false)
            take()
        }
        val s = session(resumed, resume = "s9")
        s.send("Again")
        s.close()
        collect(s)
        val sent = stdin.readLines()
        assertTrue(""""method":"session/resume"""" in sent[1] && """"sessionId":"s9"""" in sent[1] && """"yoloMode":false""" in sent[1])
        assertTrue(""""sessionId":"s9"""" in sent[2])
    }

    @Test fun aRefusedSessionEndsWithTheReasonAndKeepsTheMessage() {
        val refused = fakeAgent(dir) {
            read()
            say("""{"jsonrpc":"2.0","id":1,"result":{}}""")
            read()
            say("""{"jsonrpc":"2.0","id":2,"error":{"code":-32000,"message":"No such session"}}""")
            sleep(30_000)
        }
        val s = session(refused, resume = "gone")
        s.send("Hello")
        val ended = assertIs<SessionEvent.Ended>(collect(s).last())
        assertEquals("No such session", ended.errorTail)
        assertEquals(listOf("Hello"), ended.unsent)
    }

    @Test fun anAskIsAnsweredAndAStopWithdrawsAnOpenOne() {
        val asking = fakeAgent(dir) {
            opening()
            take()
            say("""{"jsonrpc":"2.0","id":70,"method":"session/request_permission","params":{"toolCall":{},"options":[{"optionId":"allow-once","kind":"allow_once"}]}}""")
            take()
            say("""{"jsonrpc":"2.0","id":71,"method":"session/request_permission","params":{"toolCall":{},"options":[{"optionId":"allow-once","kind":"allow_once"}]}}""")
            take()
            take()
            say("""{"jsonrpc":"2.0","id":3,"result":{"stopReason":"cancelled"}}""")
        }
        val s = session(asking)
        s.send("Go")
        fun nextAsk(): PermissionAsk = runBlocking {
            withTimeout(10_000) {
                (s.events.first { it is SessionEvent.Parsed && it.output is ParseOutput.Ask } as SessionEvent.Parsed).output.let { (it as ParseOutput.Ask).ask }
            }
        }
        s.answer(nextAsk(), Decision.DECISION_ALLOW_ONCE)
        nextAsk()
        s.interrupt()
        s.close()
        collect(s)
        val sent = stdin.readLines()
        assertTrue(""""optionId":"allow-once"""" in sent[3] && """"id":70""" in sent[3])
        assertTrue(""""method":"session/cancel"""" in sent[4])
        assertTrue(""""id":71""" in sent[5] && """"outcome":"cancelled"""" in sent[5])
    }

    @Test fun aRequestItCannotServeIsTurnedDown() {
        val requesting = fakeAgent(dir) {
            opening()
            say("""{"jsonrpc":"2.0","id":90,"method":"fs/read_text_file","params":{}}""")
            take()
            take()
        }
        val s = session(requesting)
        s.send("Go")
        collect(s)
        // The refusal and the prompt race to the agent, so either may come last.
        val sent = stdin.readLines().drop(2)
        assertTrue(sent.any { """"id":90""" in it && "-32601" in it }, sent.toString())
    }
}
