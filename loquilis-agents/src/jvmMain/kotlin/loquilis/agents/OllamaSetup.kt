package loquilis.agents

import java.io.File
import java.io.IOException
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** How far a computer is from talking to a model through Ollama. */
public sealed interface RunnerState {
    public data object NotInstalled : RunnerState

    public data object NotRunning : RunnerState

    public data object NoModels : RunnerState

    /**
     * Ready, with the models that run here. Cloud models are left out, since they would send data away, and so are the
     * copies Loquilis makes with a longer context ([Ollama.makeContextCopy]), which stand for the model they copy.
     */
    public data class Ready(val models: List<String>) : RunnerState
}

/** One open model offered for download. */
public data class CatalogModel(
    val name: String,
    val label: String,
    val maker: String,
    val downloadGb: Double,
    val memoryGb: Double,
    val goodFor: String,
    /** Whether it can call tools, which an agent such as OpenCode needs. */
    val tools: Boolean = false,
)

/** A download under way: [completed] of [total] bytes, summed over its parts, and what Ollama is doing. */
public data class PullProgress(val status: String, val completed: Long, val total: Long)

/**
 * Gets a newcomer from nothing to a model that answers, with Ollama: whether it is installed and running,
 * which model suits this computer, and the download. It never installs Ollama itself: the person gets it
 * from Ollama's own site, as with any app, so nothing fetched from the internet runs unseen.
 */
public class OllamaSetup(
    private val baseUrl: String = "http://localhost:11434",
    private val installedAt: List<File> = DEFAULT_PLACES,
    /** How to start it. Null means this computer's way, read from where Ollama is when [start] runs: see [launchFor]. */
    private val launch: List<String>? = null,
) {
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()

    public fun check(): RunnerState {
        val answer = try {
            client.send(HttpRequest.newBuilder(URI.create("$baseUrl/api/tags")).timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.ofString())
        } catch (_: IOException) {
            return if (installedAt.any(File::exists)) RunnerState.NotRunning else RunnerState.NotInstalled
        }
        val listed = (Json.parseToJsonElement(answer.body()) as? JsonObject)?.get("models") as? JsonArray
        val models = listed.orEmpty().mapNotNull { (it as? JsonObject)?.str("name") }
            .filterNot { Ollama.isCloudModel(it) || Ollama.isContextCopy(it) }
        return if (models.isEmpty()) RunnerState.NoModels else RunnerState.Ready(models)
    }

    /** Whether Ollama says [model] can call tools. Not knowing reads as no. */
    public fun canUseTools(model: String): Boolean {
        val call = HttpRequest.newBuilder(URI.create("$baseUrl/api/show"))
            .timeout(Duration.ofSeconds(3))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(buildJsonObject { put("model", model) }.toString()))
            .build()
        val answer = runCatching { client.send(call, HttpResponse.BodyHandlers.ofString()).body() }.getOrNull() ?: return false
        val capabilities = runCatching { (Json.parseToJsonElement(answer) as? JsonObject)?.get("capabilities") as? JsonArray }.getOrNull()
        return capabilities.orEmpty().any { (it as? JsonPrimitive)?.content == "tools" }
    }

    /** Starts Ollama's runner, the app where there is one. Whether it worked shows in the next [check]. */
    public fun start() {
        val command = launch ?: launchFor(System.getProperty("os.name"), installedAt.firstOrNull(File::exists)) ?: return
        // Nothing reads its output, so none is kept: a runner's log would otherwise fill the pipe and stall it.
        runCatching { ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start() }
    }

    /**
     * Downloads [model], reporting as it goes, until Ollama says it is done. Throws with Ollama's own words
     * when it refuses. Interrupting the calling thread stops it.
     */
    public fun pull(model: String, progress: (PullProgress) -> Unit) {
        val body = buildJsonObject {
            put("model", model)
            put("stream", true)
        }.toString()
        val request = HttpRequest.newBuilder(URI.create("$baseUrl/api/pull"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = try {
            client.send(request, HttpResponse.BodyHandlers.ofLines())
        } catch (failure: IOException) {
            throw IOException("Nothing answered at $baseUrl. Is Ollama running?", failure)
        }
        // Each part reports its own bytes, so the whole is their sum.
        val parts = LinkedHashMap<String, Pair<Long, Long>>()
        var done = false
        response.body().use { lines ->
            for (line in lines) {
                if (Thread.currentThread().isInterrupted) return
                val event = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: continue
                event.str("error")?.let { throw IOException(it) }
                val status = event.str("status").orEmpty()
                val digest = event.str("digest")
                val total = (event["total"] as? JsonPrimitive)?.longOrNull
                if (digest != null && total != null) parts[digest] = ((event["completed"] as? JsonPrimitive)?.longOrNull ?: 0L) to total
                progress(PullProgress(status, parts.values.sumOf { it.first }, parts.values.sumOf { it.second }))
                if (status == "success") done = true
            }
        }
        if (!done) throw IOException("The download of $model ended before it finished.")
    }

    public companion object {
        /** Where Ollama is put on this computer: see [placesFor]. */
        public val DEFAULT_PLACES: List<File> =
            placesFor(System.getProperty("os.name"), System.getProperty("user.home"), System.getenv("LOCALAPPDATA"))

        /**
         * Where Ollama's installers put it. On a Mac, the app and the command-line tool (Homebrew's too); on
         * Windows, the per-user install, its tray app first; elsewhere, the install script's and a package's
         * place. The first that exists is what [launchFor] starts.
         */
        public fun placesFor(os: String, home: String, localAppData: String?): List<File> = when {
            os.startsWith("Mac") -> listOf(
                File("/Applications/Ollama.app"),
                File(home, "Applications/Ollama.app"),
                File("/usr/local/bin/ollama"),
                File("/opt/homebrew/bin/ollama"),
            )
            os.startsWith("Windows") -> {
                val folder = File(File(localAppData?.let(::File) ?: File(File(home, "AppData"), "Local"), "Programs"), "Ollama")
                listOf(File(folder, "ollama app.exe"), File(folder, "ollama.exe"))
            }
            else -> listOf(File("/usr/local/bin/ollama"), File("/usr/bin/ollama"))
        }

        /**
         * How to start Ollama found at [found], or null with nothing found. A Mac app opens with `-g`, leaving
         * the console in front, so a newcomer stays on the card and not on Ollama's welcome. Windows' tray app
         * starts its own runner. A bare command-line tool runs `serve`.
         */
        public fun launchFor(os: String, found: File?): List<String>? = when {
            found == null -> null
            os.startsWith("Mac") && found.name.endsWith(".app") -> listOf("open", "-g", "-a", found.path)
            // Explorer starts it as a double-click would. Started straight from a program with no console, as
            // a desktop app is, the tray app comes up but the runner it starts dies at once, with nothing logged.
            os.startsWith("Windows") && found.name == "ollama app.exe" -> listOf("explorer.exe", found.path)
            else -> listOf(found.path, "serve")
        }

        /** Ollama's download page, opened in the person's browser. */
        public const val DOWNLOAD_PAGE: String = "https://ollama.com/download"

        /** The models offered, from the catalog that ships inside. */
        public val catalog: List<CatalogModel> by lazy {
            val text = checkNotNull(OllamaSetup::class.java.getResource("/loquilis/local-models.json")) { "local-models.json is missing" }.readText()
            readCatalog(text)
        }

        public fun readCatalog(text: String): List<CatalogModel> =
            ((Json.parseToJsonElement(text) as JsonObject)["models"] as JsonArray).map { item ->
                val model = item as JsonObject
                fun number(key: String) = (model[key] as JsonPrimitive).doubleOrNull ?: 0.0
                CatalogModel(
                    model.str("name")!!,
                    model.str("label")!!,
                    model.str("maker").orEmpty(),
                    number("download_gb"),
                    number("memory_gb"),
                    model.str("good_for").orEmpty(),
                    tools = (model["tools"] as? JsonPrimitive)?.booleanOrNull ?: false,
                )
            }

        /**
         * The best model, the last in the catalog's order, that leaves most of the memory to everything else: one using over about a third
         * made a 16 GB Mac with other work open stutter. With too little memory for any, the smallest.
         */
        public fun recommend(models: List<CatalogModel>, memoryGb: Double = installedMemoryGb()): CatalogModel =
            models.filter { it.memoryGb <= memoryGb * SHARE }.lastOrNull() ?: models.minBy { it.memoryGb }

        /** Whether [model] leaves most of [memoryGb] to everything else, as [recommend] wants. */
        public fun suits(model: CatalogModel, memoryGb: Double): Boolean = model.memoryGb <= memoryGb * SHARE

        public fun installedMemoryGb(): Double {
            val bean = ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean
            return (bean?.totalMemorySize ?: 0L) / GB
        }

        /** Disk free where Ollama keeps models, under the home folder. */
        public fun freeDiskGb(): Double = File(System.getProperty("user.home")).usableSpace / GB

        // A third: at 0.35 an 8 GB Mac (8.6 GB as Java reads it) just took gemma3:4b at 2.9 GB, leaving too little.
        private const val SHARE = 0.33
        private const val GB = 1_000_000_000.0
    }
}
