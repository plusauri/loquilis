package loquilis.store

import java.io.IOException
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import loquilis.agents.AgentParser
import loquilis.agents.AgentSession
import loquilis.agents.Ollama
import loquilis.model.AgentBinding
import loquilis.model.Conversation
import org.junit.jupiter.api.io.TempDir

/**
 * OpenCode and plain chat run on a copy of the chosen model with a 32k context, made once, loaded ahead of the first
 * message, let go of at the end, and never shown in place of the model the person chose.
 */
class ContextCopyAgentTest {
    @TempDir lateinit var dir: Path

    private val made = mutableListOf<String>()
    private val loaded = mutableListOf<Pair<String, String>>()
    private val freed = mutableListOf<String>()
    private val makeCopy = { _: String, model: String -> made += model; Ollama.contextCopyName(model) }
    private val load = { _: String, model: String, keepAlive: String -> loaded += model to keepAlive; Unit }

    private fun withStore(test: (SqliteStore) -> Unit) = SqliteStore.open(dir.resolve("library.sqlite")).use(test)

    private fun LocalChatAgent.run(conversation: Conversation) =
        start(conversation, parser(conversation.id, { _, _ -> error("nothing is written") }), 1).close()

    @Test fun plainChatRunsOnTheCopyMadeOnceAndFreesIt() = withStore { store ->
        val agent = LocalChatAgent(store, "http://127.0.0.1:9", unload = { _, model -> freed += model }, makeCopy = makeCopy, load = load)
        val first = store.newConversation(dir, Instant.EPOCH, cli = "local", model = "gemma3:4b")
        val second = store.newConversation(dir, Instant.EPOCH, cli = "local", model = "gemma3:4b")
        agent.run(first)
        agent.run(second)
        agent.close()

        assertEquals(listOf("gemma3:4b"), made, "made once while the console is open")
        assertEquals(listOf("gemma3:4b-loquilis-32k"), freed)
    }

    @Test fun preparingLoadsTheCopyForTheTimeChosen() = withStore { store ->
        val agent = LocalChatAgent(store, "http://127.0.0.1:9", keepAlive = { "5m" }, makeCopy = makeCopy, load = load)
        agent.prepare(store.newConversation(dir, Instant.EPOCH, cli = "local", model = "gemma3:4b"))
        assertEquals(listOf("gemma3:4b-loquilis-32k" to "5m"), loaded)
    }

    @Test fun aCloudModelOrARunnerElsewhereGetsNoCopyAndNoLoad() = withStore { store ->
        val agent = LocalChatAgent(store, "http://127.0.0.1:9", makeCopy = makeCopy, load = load)
        agent.prepare(store.newConversation(dir, Instant.EPOCH, cli = "local", model = "gpt-oss:120b-cloud"))
        val away = LocalChatAgent(store, "http://192.168.1.20:11434", makeCopy = makeCopy, load = load)
        away.prepare(store.newConversation(dir, Instant.EPOCH, cli = "local", model = "gemma3:4b"))
        assertTrue(made.isEmpty() && loaded.isEmpty(), "$made $loaded")
    }

    @Test fun whenOllamaWillNotMakeACopyTheModelItselfIsUsed() = withStore { store ->
        val agent = LocalChatAgent(store, "http://127.0.0.1:9", unload = { _, model -> freed += model }, makeCopy = { _, _ -> throw IOException("old Ollama") })
        agent.run(store.newConversation(dir, Instant.EPOCH, cli = "local", model = "gemma3:4b"))
        agent.close()
        assertEquals(listOf("gemma3:4b"), freed)
    }

    @Test fun openCodePreparesTheCopyOfTheModelItWasGiven() {
        val agent = OpenCodeAgent(keepAlive = { "2m" }, makeCopy = makeCopy, load = load, unload = { _, model -> freed += model })
        agent.prepare(Conversation(id = "c", agent = AgentBinding(cli = "opencode", model = "gemma4:e2b")))
        agent.prepare(Conversation(id = "d", agent = AgentBinding(cli = "opencode", reported_model = "ollama/gemma4:e2b-loquilis-32k")))
        agent.prepare(Conversation(id = "e", agent = AgentBinding(cli = "opencode", reported_model = "opencode/big-pickle")))
        agent.close()

        assertEquals(listOf("gemma4:e2b"), made, "made once; another provider's model is not Ollama's")
        assertEquals(List(2) { "gemma4:e2b-loquilis-32k" to "2m" }, loaded)
        assertEquals(listOf("gemma4:e2b-loquilis-32k"), freed)
    }

    @Test fun afterATurnOpenCodeIsHeldForTheTimeChosenThen() {
        var minutes = "2m"
        val agent = OpenCodeAgent(keepAlive = { minutes }, makeCopy = makeCopy, load = load, unload = { _, _ -> })
        val conversation = Conversation(id = "c", agent = AgentBinding(cli = "opencode", model = "gemma4:e2b"))
        agent.turnEnded(conversation)
        minutes = "1m"
        agent.turnEnded(conversation)
        assertEquals(listOf("2m", "1m"), loaded.map { it.second }, "a change in settings applies from the next turn")
    }

    @Test fun aModelStillLoadingAsTheConsoleClosesIsLetGoOf() {
        lateinit var agent: OpenCodeAgent
        agent = OpenCodeAgent(makeCopy = makeCopy, load = { _, model, _ -> agent.close(); loaded += model to "" }, unload = { _, model -> freed += model })
        val conversation = Conversation(id = "c", agent = AgentBinding(cli = "opencode", model = "gemma4:e2b"))
        agent.prepare(conversation)
        assertEquals(2, freed.size, "at the close, and again once the load that was under way is done")
        agent.prepare(conversation)
        assertEquals(1, loaded.size, "closed, it loads nothing more")
    }

    /** An agent whose model needs [needs] GB of 8 free, counting what is loaded and each turn's end. */
    private inner class Heavy(private val needs: Double) : Agent {
        val events = java.util.concurrent.LinkedBlockingQueue<String>()
        override val loadsModel = true
        override fun parser(conversationId: String, blobs: loquilis.core.BlobSink, newId: () -> String): AgentParser =
            loquilis.agents.OpenAiChatParser(conversationId, loquilis.core.ContentFactory(blobs), newId)
        override fun start(conversation: Conversation, parser: AgentParser, firstRawSeq: Long): AgentSession =
            loquilis.agents.HttpChatSession(parser, "http://127.0.0.1:9", "m", "", emptyList(), firstRawSeq)
        override fun memoryToLoad(conversation: Conversation) = loquilis.agents.ModelMemory("m", needs, 8.0)
        override fun prepare(conversation: Conversation) { events += "loaded" }
        override fun turnEnded(conversation: Conversation) { events += "turn ended" }
        fun next(): String? = events.poll(10, TimeUnit.SECONDS)
    }

    private fun LiveChat.settled() = runBlocking { withTimeout(10_000) { status.first { it == ChatStatus.Idle } } }

    @Test fun aLoadThatWouldTakeMostOfTheFreeMemoryWaitsToBeAccepted() = withStore { store ->
        val agent = Heavy(needs = 7.4)
        val chat = LiveChat(store, store.newConversation(dir, Instant.EPOCH, cli = "local", model = "m").id, agent)
        chat.prepare()
        assertEquals(7.4, runBlocking { withTimeout(10_000) { chat.held.first { it != null } } }!!.needsGb)
        chat.settled()
        assertTrue(agent.events.isEmpty(), "nothing loads before the person says so")
        chat.loadAnyway()
        assertEquals("loaded", agent.next())
        assertEquals(null, chat.held.value)
    }

    @Test fun aLoadThatLeavesMostOfTheFreeMemoryDoesNotWait() = withStore { store ->
        val agent = Heavy(needs = 2.9)
        val chat = LiveChat(store, store.newConversation(dir, Instant.EPOCH, cli = "local", model = "m").id, agent)
        chat.prepare()
        assertEquals("loaded", agent.next())
        assertEquals(null, chat.held.value)
    }

    @Test fun aMessageAcceptsTheLoadAndTheModelIsMadeReadyAgainWhileTheAgentRuns() = withStore { store ->
        val agent = Heavy(needs = 7.4)
        val chat = LiveChat(store, store.newConversation(dir, Instant.EPOCH, cli = "local", model = "m").id, agent)
        chat.prepare()
        runBlocking { withTimeout(10_000) { chat.held.first { it != null } } }
        chat.settled()
        chat.send("hello")
        assertEquals(null, chat.held.value)
        assertEquals("turn ended", agent.next())
        chat.settled()
        chat.prepare()
        assertEquals("loaded", agent.next(), "the agent is still up, and its model may have been let go of")
        chat.stop()
    }

    @Test fun theCopyReadsAsTheModelChosen() {
        val reported = Conversation(id = "c", agent = AgentBinding(cli = "opencode", model = "gemma4:e2b", reported_model = "ollama/gemma4:e2b-loquilis-32k"))
        assertEquals("ollama/gemma4:e2b", reported.modelInUse)
    }

    @Test fun preparingShowsLoadingUntilTheModelIsReady() = withStore { store ->
        val release = CountDownLatch(1)
        val agent = object : Agent {
            override fun parser(conversationId: String, blobs: loquilis.core.BlobSink, newId: () -> String): AgentParser = error("not started")
            override fun start(conversation: Conversation, parser: AgentParser, firstRawSeq: Long): AgentSession = error("not started")
            override val loadsModel = true
            override fun prepare(conversation: Conversation) {
                release.await(10, TimeUnit.SECONDS)
            }
        }
        val chat = LiveChat(store, store.newConversation(dir, Instant.EPOCH, cli = "local", model = "m").id, agent)
        chat.prepare()
        assertEquals(ChatStatus.Loading, chat.status.value)
        chat.prepare()
        release.countDown()
        runBlocking { withTimeout(10_000) { chat.status.first { it == ChatStatus.Idle } } }
    }
}
