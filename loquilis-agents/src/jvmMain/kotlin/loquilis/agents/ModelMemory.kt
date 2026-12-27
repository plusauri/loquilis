package loquilis.agents

import java.io.File
import java.lang.management.ManagementFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** What loading [model] would take of this computer's memory: about [needsGb], with about [freeGb] free now. */
public data class ModelMemory(val model: String, val needsGb: Double, val freeGb: Double) {
    /** Whether it would take more than half of what is free. Loading one that did froze a 16 GB Mac for several seconds. */
    public val tight: Boolean get() = needsGb > freeGb * MOST

    private companion object {
        const val MOST = 0.5
    }
}

/** How much memory this computer has free, and how much a model in Ollama would take of it. */
public object MemoryCheck {
    /**
     * What loading [model] on the Ollama at [baseUrl] would take, or null when there is nothing to say: it is loaded
     * already, runs in Ollama's cloud or on another computer, or Ollama does not answer. [model] is as the person
     * chose it, and its longer-context copy ([Ollama.contextCopyName]) being loaded counts as it being loaded.
     */
    public fun toLoad(baseUrl: String, model: String, freeGb: () -> Double? = ::freeGb): ModelMemory? {
        if (Ollama.isCloudModel(model) || !Ollama.isLoopback(baseUrl)) return null
        val names = setOf(model, Ollama.contextCopyName(model))
        val loaded = models(baseUrl, "ps") ?: return null
        if (loaded.any { it.str("name") in names }) return null
        val needs = OllamaSetup.catalog.firstOrNull { it.name == model }?.memoryGb ?: sizeGb(baseUrl, names) ?: return null
        return ModelMemory(model, needs, freeGb() ?: return null)
    }

    /**
     * A model outside the catalog holds its files and its context, which varies: with 32k, `granite4.1:3b` held 2.9 GB
     * more than its files, `qwen3.5:4b` 0.3 more and `gemma3:4b` 0.5 less. So this is a middle guess.
     */
    private fun sizeGb(baseUrl: String, names: Set<String>): Double? =
        models(baseUrl, "tags")?.firstOrNull { it.str("name") in names }?.let { (it["size"] as? JsonPrimitive)?.longOrNull }?.let { it / GB + CONTEXT_GB }

    private fun models(baseUrl: String, list: String): List<JsonObject>? = runCatching {
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build()
        val call = HttpRequest.newBuilder(URI.create("$baseUrl/api/$list")).timeout(Duration.ofSeconds(3)).GET().build()
        val answer = client.send(call, HttpResponse.BodyHandlers.ofString())
        ((Json.parseToJsonElement(answer.body()) as JsonObject)["models"] as JsonArray).filterIsInstance<JsonObject>()
    }.getOrNull()

    /**
     * Memory a program could take now without pushing others out, in GB, or null when the system does not say. Java's
     * own figure leaves out what a Mac or Linux holds only as cache, which read as almost nothing free on a Mac with
     * 5 GB to spare, so those two are asked themselves.
     */
    public fun freeGb(): Double? {
        val os = System.getProperty("os.name")
        return when {
            os.startsWith("Mac") -> CommandPath.output(listOf("/usr/bin/vm_stat"))?.let(::readVmStat)
            os.startsWith("Linux") -> runCatching { File("/proc/meminfo").readText() }.getOrNull()?.let(::readMeminfo)
            else -> (ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean)?.freeMemorySize?.let { it / GB }
        }
    }

    /** What a Mac's `vm_stat` says is free or held only as cache. */
    internal fun readVmStat(said: String): Double? {
        val page = Regex("page size of (\\d+) bytes").find(said)?.groupValues?.get(1)?.toLong() ?: return null
        val pages = listOf("free", "inactive", "speculative", "purgeable").map { kind ->
            Regex("Pages $kind:\\s+(\\d+)").find(said)?.groupValues?.get(1)?.toLong() ?: return null
        }
        return pages.sum() * page / GB
    }

    /** Linux's own estimate of what can be taken, `MemAvailable`. */
    internal fun readMeminfo(said: String): Double? =
        Regex("MemAvailable:\\s+(\\d+) kB").find(said)?.groupValues?.get(1)?.toLong()?.let { it * 1024 / GB }

    private const val CONTEXT_GB = 1.5
    private const val GB = 1_000_000_000.0
}
