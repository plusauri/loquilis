package loquilis.agents

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a model would take of the memory, read from a small server standing in for Ollama and from what systems print. */
class ModelMemoryTest {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { start() }
    private val url = "http://127.0.0.1:${server.address.port}"

    @AfterTest fun close() = server.stop(0)

    private fun answers(list: String, models: String) = server.createContext("/api/$list") { exchange ->
        val bytes = """{"models":[$models]}""".toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    @Test fun aCatalogModelTakesWhatItWasMeasuredAtAndAnotherItsFilesAndSomeContext() {
        answers("ps", "")
        answers("tags", """{"name":"other:7b","size":5000000000}""")
        assertEquals(ModelMemory("gemma4:e2b", 7.4, 10.0), MemoryCheck.toLoad(url, "gemma4:e2b") { 10.0 })
        assertEquals(ModelMemory("other:7b", 6.5, 10.0), MemoryCheck.toLoad(url, "other:7b") { 10.0 })
        assertEquals(null, MemoryCheck.toLoad(url, "unknown:1b") { 10.0 })
        assertEquals(null, MemoryCheck.toLoad(url, "gemma4:e2b") { null }, "the system does not say")
    }

    @Test fun nothingIsSaidOfAModelAlreadyLoadedOrRunElsewhere() {
        answers("ps", """{"name":"gemma4:e2b-loquilis-32k"}""")
        assertEquals(null, MemoryCheck.toLoad(url, "gemma4:e2b") { 1.0 })
        assertEquals(null, MemoryCheck.toLoad(url, "gpt-oss:120b-cloud") { 1.0 })
        assertEquals(null, MemoryCheck.toLoad("http://192.168.1.20:11434", "gemma4:e2b") { 1.0 })
        assertEquals(null, MemoryCheck.toLoad("http://127.0.0.1:9", "gemma4:e2b") { 1.0 }, "no Ollama")
    }

    @Test fun moreThanHalfOfWhatIsFreeIsTight() {
        assertTrue(ModelMemory("m", 7.4, 10.0).tight)
        assertFalse(ModelMemory("m", 7.4, 40.0).tight)
    }

    @Test fun freeMemoryCountsWhatIsHeldOnlyAsCache() {
        val mac = """
            Mach Virtual Memory Statistics: (page size of 16384 bytes)
            Pages free:                                    11321.
            Pages active:                                 314466.
            Pages inactive:                               283126.
            Pages speculative:                             30623.
            Pages purgeable:                                2993.
        """.trimIndent()
        assertEquals(5.4, MemoryCheck.readVmStat(mac)!!, 0.05)
        assertEquals(null, MemoryCheck.readVmStat("something else"))
        assertEquals(8.4, MemoryCheck.readMeminfo("MemFree: 100 kB\nMemAvailable:    8192000 kB\n")!!, 0.05)
        assertTrue(MemoryCheck.freeGb()!! > 0, "this computer says")
    }
}
