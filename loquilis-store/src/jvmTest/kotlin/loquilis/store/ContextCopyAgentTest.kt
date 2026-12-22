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

    @Test fun theCopyReadsAsTheModelChosen() {
        val reported = Conversation(id = "c", agent = AgentBinding(cli = "opencode", model = "gemma4:e2b", reported_model = "ollama/gemma4:e2b-loquilis-32k"))
        assertEquals("ollama/gemma4:e2b", reported.modelInUse)
    }

    @Test fun preparingShowsLoadingUntilTheModelIsReady() = withStore { store ->
        val release = CountDownLatch(1)
        val agent = object : Agent {
            override fun parser(conversationId: String, blobs: loquilis.core.BlobSink, newId: () -> String): AgentParser = error("not started")
            override fun start(conversation: Conversation, parser: AgentParser, firstRawSeq: Long): AgentSession = error("not started")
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
