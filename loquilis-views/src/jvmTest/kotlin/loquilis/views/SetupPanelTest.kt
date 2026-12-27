@file:OptIn(ExperimentalTestApi::class)

package loquilis.views

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import loquilis.agents.OllamaSetup
import loquilis.store.LocalChatAgent
import loquilis.store.OpenCodeAgent
import loquilis.store.SqliteStore
import loquilis.store.Store
import loquilis.store.newConversation

/** The setup card, with a small server standing in for Ollama. */
class SetupPanelTest {
    private val dir: Path = tempDir()
    private val store: Store = SqliteStore.open(dir.resolve("library.sqlite"))
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { start() }
    private val url = "http://127.0.0.1:${server.address.port}"
    @Volatile private var models = "[]"
    private val pulled = CountDownLatch(1)
    private val release = CountDownLatch(1)

    init {
        server.createContext("/api/tags") { exchange ->
            val bytes = """{"models":$models}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/api/pull") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { out ->
                out.write("""{"status":"pulling a","digest":"a","total":3400000000,"completed":1700000000}""".toByteArray() + '\n'.code.toByte())
                out.flush()
                pulled.countDown()
                release.await(10, TimeUnit.SECONDS)
                models = """[{"name":"gemma3:4b"}]"""
                out.write("""{"status":"success"}""".toByteArray() + '\n'.code.toByte())
            }
        }
    }

    @AfterTest fun close() {
        release.countDown()
        server.stop(0)
    }

    private fun ComposeUiTest.open(setup: OllamaSetup): LibraryState {
        val state = LibraryState(
            store,
            mapOf("local" to LocalChatAgent(store, url)),
            setups = mapOf("local" to setup),
            // A 16 GB computer with room to spare, whatever runs the test: what is suggested depends on it.
            memoryGb = { 16.0 },
            freeDiskGb = { 500.0 },
        )
        setContent { ConsoleTheme { LibraryWindow(state) { agent, model -> state.newConversation(dir, agent, model) } } }
        waitForIdle()
        return state
    }

    /** The one button opens the New conversation page, and Return starts the conversation with no name. */
    private fun ComposeUiTest.startConversation() {
        onNodeWithText("New conversation…").performClick()
        waitForIdle()
        onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
    }

    private fun ComposeUiTest.showing(text: String) {
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun ComposeUiTest.shot(name: String) {
        val folder = File("build/review-shots").apply { mkdirs() }
        ImageIO.write(windowShot(), "png", File(folder, "$name.png"))
    }

    /**
     * The New conversation page sets the agents on an open model here apart from the one that works through an
     * account, and with a model in Ollama, OpenCode's card can say where its words go before any conversation.
     */
    @Test fun theNewConversationPageSetsOpenModelsApart() = runDesktopComposeUiTest(1300, 800) {
        models = """[{"name":"gemma3:4b"}]"""
        val state = LibraryState(
            store,
            mapOf(
                "claude" to ready(loquilis.store.ClaudeAgent(env = emptyMap())),
                "local" to LocalChatAgent(store, url),
                "opencode" to ready(OpenCodeAgent(ollamaUrl = url)),
            ),
            setups = mapOf("local" to OllamaSetup(url, emptyList()), "opencode" to OllamaSetup(url, emptyList())),
            networks = { emptyList() },
        )
        setContent { ConsoleTheme { LibraryWindow(state) { _, _ -> } } }
        showing("Ollama is running")
        assertEquals(2, onAllNodesWithText("Open model · Free").fetchSemanticsNodes().size)
        assertEquals(1, onAllNodesWithText("Your account").fetchSemanticsNodes().size)
        showing("The model runs on this computer")
        showing("Your words stay on this computer")
        shot("new-conversation-open")
        // Under the pointer an open card lifts, and stays lifted while the pointer rests there.
        onAllNodesWithText("Open model · Free")[0].performMouseInput { moveTo(center) }
        mainClock.advanceTimeBy(1_000)
        waitForIdle()
        shot("new-conversation-open-hover")
        onNodeWithText("Your account").performMouseInput { moveTo(center) }
        mainClock.advanceTimeBy(1_000)
        waitForIdle()
        shot("new-conversation-account-hover")
        state.close()
    }

    @Test fun withNoModelTheCardOffersOneAndTheConversationStartsOnceItIsDownloaded() = runDesktopComposeUiTest(1100, 760) {
        val state = open(OllamaSetup(url, emptyList()))
        startConversation()
        showing("Suits this computer")
        assertEquals(0, state.conversations.size, "no conversation before a model is here")
        shot("setup-models")

        onAllNodesWithText("Download")[0].performClick()
        pulled.await(10, TimeUnit.SECONDS)
        showing("1.7 GB of 3.4 GB")
        showing("Cancel download")
        shot("setup-downloading")

        release.countDown()
        waitUntil(timeoutMillis = 10_000) { state.conversations.size == 1 }
        assertEquals(null, state.setup)
        assertEquals("gemma3:4b", state.conversations.single().agent?.model, "the downloaded model is the one used")
        showing("Stays on this computer · gemma3:4b")
        state.close()
    }

    @Test fun withNoOllamaTheCardSendsThePersonToItsSite() = runDesktopComposeUiTest(1100, 760) {
        val state = open(OllamaSetup("http://127.0.0.1:1", emptyList()))
        startConversation()
        showing("Get Ollama")
        shot("setup-install")
        onNodeWithText("Cancel").performClick()
        waitUntil(timeoutMillis = 5_000) { state.setup == null }
        state.close()
    }

    @Test fun aReadyRunnerOffersItsModelsWithTheLastUsedFirst() = runDesktopComposeUiTest(1100, 760) {
        models = """[{"name":"gemma3:1b"},{"name":"gemma3:4b"}]"""
        store.newConversation(dir, java.time.Instant.now(), cli = "local", model = "gemma3:4b")
        val state = open(OllamaSetup(url, emptyList()))
        startConversation()
        showing("Choose a model")
        showing("Or download another")
        shot("setup-choose")
        onAllNodesWithText("Start")[0].performClick()
        waitUntil(timeoutMillis = 10_000) { state.conversations.size == 2 }
        assertEquals(null, state.setup)
        assertEquals("gemma3:4b", state.conversations.first { it.id == state.currentId }.agent?.model)
        state.close()
    }

    @Test fun returnStartsWithTheFirstModelAndEscapeCloses() = runDesktopComposeUiTest(1100, 760) {
        models = """[{"name":"gemma3:1b"}]"""
        val state = open(OllamaSetup(url, emptyList()))
        startConversation()
        showing("Choose a model")
        topRoot().performKeyInput { pressKey(Key.Escape) }
        waitUntil(timeoutMillis = 5_000) { state.setup == null }

        startConversation()
        showing("Choose a model")
        topRoot().performKeyInput { pressKey(Key.Enter) }
        waitUntil(timeoutMillis = 10_000) { state.conversations.size == 1 }
        assertEquals("gemma3:1b", state.conversations.single().agent?.model)
        state.close()
    }

    /** A model that would take most of the free memory waits in its conversation, saying its size, to be loaded or not. */
    @Test fun aLoadThatWouldTakeMostOfTheMemoryAsksFirst() = runDesktopComposeUiTest(1100, 760) {
        val loads = java.util.concurrent.atomic.AtomicInteger()
        val local = LocalChatAgent(store, url)
        val agent = object : loquilis.store.Agent by local {
            override fun memoryToLoad(conversation: loquilis.model.Conversation) = loquilis.agents.ModelMemory("gemma4:e2b", 7.4, 5.4)
            override fun prepare(conversation: loquilis.model.Conversation) { loads.incrementAndGet() }
        }
        val state = LibraryState(store, mapOf("local" to agent), networks = { emptyList() })
        setContent { ConsoleTheme { LibraryWindow(state) { _, _ -> } } }
        state.newConversation(dir, "local", "gemma4:e2b")
        showing(MEMORY_TITLE)
        showing("holds about 7.4 GB while it answers, and about 5.4 GB is free now")
        shot("memory-card")
        assertEquals(0, loads.get(), "nothing loads until the person says so")
        onNodeWithText("Load it").performClick()
        waitUntil(timeoutMillis = 5_000) { loads.get() == 1 }
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(MEMORY_TITLE).fetchSemanticsNodes().isEmpty() }
        state.close()
    }

    @Test fun anAgentThatUsesToolsIsOfferedOnlyModelsThatCan() = runDesktopComposeUiTest(1100, 760) {
        models = """[{"name":"gemma3:4b"},{"name":"gemma4:e2b"}]"""
        server.createContext("/api/show") { exchange ->
            val asked = exchange.requestBody.readBytes().decodeToString()
            val bytes = (if ("gemma4" in asked) """{"capabilities":["completion","tools"]}""" else """{"capabilities":["completion"]}""").toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        val state = LibraryState(store, mapOf("opencode" to ready(OpenCodeAgent(ollamaUrl = url))), setups = mapOf("opencode" to OllamaSetup(url, emptyList())))
        setContent { ConsoleTheme { LibraryWindow(state) { agent, model -> state.newConversation(dir, agent, model) } } }
        startConversation()
        showing("only models that can use them are listed")
        showing("Gemma 4, small")

        assertEquals(listOf("gemma4:e2b"), state.setup!!.installed)
        assertEquals(0, onAllNodesWithText("Gemma 3, small").fetchSemanticsNodes().size, "it cannot call tools")
        shot("setup-tools")
        state.close()
    }
}
