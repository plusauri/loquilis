package loquilis.agents

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The copy of a model with a 32k context that OpenCode and plain chat run on. A small server stands in for Ollama;
 * what it is sent is what Ollama 0.40.22 was seen to take, making the copy in 0.3 s with nothing downloaded.
 */
class OllamaContextCopyTest {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { start() }
    private val url = "http://127.0.0.1:${server.address.port}"
    private val received = mutableMapOf<String, JsonObject>()

    @AfterTest fun close() = server.stop(0)

    private fun answer(path: String, status: Int = 200, body: String = """{"status":"success"}""") = server.createContext(path) { exchange ->
        val sent = exchange.requestBody.readBytes().decodeToString()
        if (sent.isNotBlank()) received[path] = Json.parseToJsonElement(sent).jsonObject
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    @Test fun aCopyIsNamedByItsModelsTagSoItStillReadsAsThatModel() {
        assertEquals("gemma4:e2b-loquilis-32k", Ollama.contextCopyName("gemma4:e2b"))
        assertEquals("llama3:latest-loquilis-32k", Ollama.contextCopyName("llama3"), "with no tag, Ollama's own")
        assertEquals("library/qwen3:8b-loquilis-32k", Ollama.contextCopyName("library/qwen3:8b"))
        assertEquals("gemma4:e2b-loquilis-32k", Ollama.contextCopyName("gemma4:e2b-loquilis-32k"), "a copy is not copied again")
        assertTrue(Ollama.isContextCopy("gemma4:e2b-loquilis-32k"))
        assertTrue(Ollama.isContextCopy("ollama/gemma4:e2b-loquilis-32k"))
        assertFalse(Ollama.isContextCopy("gemma4:e2b"))
        assertFalse(Ollama.isContextCopy("loquilis-32k"), "the suffix counts only in a tag")
    }

    @Test fun aCopyReadsAsTheModelThePersonChose() {
        assertEquals("gemma4:e2b", Ollama.chosenModel("gemma4:e2b-loquilis-32k"))
        assertEquals("ollama/gemma4:e2b", Ollama.chosenModel("ollama/gemma4:e2b-loquilis-32k"), "as OpenCode reports it")
        assertEquals("gemma3:4b", Ollama.chosenModel("gemma3:4b"))
    }

    @Test fun makingACopyAsksOllamaForTheModelWithA32kContext() {
        answer("/api/create")
        assertEquals("gemma4:e2b-loquilis-32k", Ollama.makeContextCopy(url, "gemma4:e2b"))
        val sent = received.getValue("/api/create")
        assertEquals("gemma4:e2b-loquilis-32k", sent["model"]!!.jsonPrimitive.content)
        assertEquals("gemma4:e2b", sent["from"]!!.jsonPrimitive.content)
        assertEquals(32768, sent["parameters"]!!.jsonObject["num_ctx"]!!.jsonPrimitive.int)
        assertEquals("false", sent["stream"]!!.jsonPrimitive.content)
    }

    @Test fun aCloudModelOrACopyIsUsedAsItIs() {
        answer("/api/create")
        assertEquals("gpt-oss:120b-cloud", Ollama.makeContextCopy(url, "gpt-oss:120b-cloud"))
        assertEquals("gemma4:e2b-loquilis-32k", Ollama.makeContextCopy(url, "gemma4:e2b-loquilis-32k"))
        assertTrue(received.isEmpty(), "nothing asked of Ollama")
    }

    @Test fun aRefusedCopySaysWhatOllamaSaid() {
        answer("/api/create", 404, """{"error":"model 'nope:1b' not found"}""")
        assertEquals("model 'nope:1b' not found", assertFailsWith<IOException> { Ollama.makeContextCopy(url, "nope:1b") }.message)
    }

    @Test fun loadingAsksWithNoPromptAndTheTimeToKeepIt() {
        answer("/api/generate", body = """{"model":"gemma4:e2b-loquilis-32k","response":"","done":true,"done_reason":"load"}""")
        Ollama.load(url, "gemma4:e2b-loquilis-32k", "5m")
        val sent = received.getValue("/api/generate")
        assertEquals(setOf("model", "keep_alive"), sent.keys)
        assertEquals("5m", sent["keep_alive"]!!.jsonPrimitive.content)
    }

    @Test fun theModelListLeavesCopiesOut() {
        answer("/api/tags", body = """{"models":[{"name":"gemma4:e2b-loquilis-32k"},{"name":"gemma4:e2b"}]}""")
        assertEquals(RunnerState.Ready(listOf("gemma4:e2b")), OllamaSetup(url, listOf(File("/no/such/Ollama"))).check())
    }

    @Test fun openCodeIsToldOfTheCopySoItIsThereAtOnce() {
        val config = Json.parseToJsonElement(
            OpenCodeLiveSession.environment("http://localhost:11434", listOf("gemma4:e2b-loquilis-32k")).getValue("OPENCODE_CONFIG_CONTENT"),
        ).jsonObject
        val ollama = config["provider"]!!.jsonObject["ollama"]!!.jsonObject
        assertEquals("@ai-sdk/openai-compatible", ollama["npm"]!!.jsonPrimitive.content, "with no package OpenCode says Unsupported package")
        assertEquals("http://localhost:11434/v1", ollama["options"]!!.jsonObject["baseURL"]!!.jsonPrimitive.content)
        assertEquals("true", ollama["models"]!!.jsonObject["gemma4:e2b-loquilis-32k"]!!.jsonObject["tool_call"]!!.jsonPrimitive.content)
        assertEquals("ask", config["permission"]!!.jsonObject["*"]!!.jsonPrimitive.content, "the permissions are kept")
    }

    @Test fun withNoModelsToDeclareOpenCodeIsToldAsBefore() {
        val config = Json.parseToJsonElement(OpenCodeLiveSession.ENVIRONMENT.getValue("OPENCODE_CONFIG_CONTENT")).jsonObject
        assertEquals(setOf("permission"), config.keys)
    }
}
