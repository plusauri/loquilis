package loquilis.agents

import com.squareup.wire.Instant
import java.io.File
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `opencode acp` for the whole conversation, which speaks the Agent Client Protocol like Grok. See [AcpParser].
 *
 * OpenCode as it comes runs every tool without asking, writes outside the folder it was given, offers its own
 * cloud models first, and reads the person's Claude instructions. Loquilis starts it with [ENVIRONMENT], so it asks
 * here before anything but reading and searching the folder, offers no cloud models of its own, and reads only the
 * folder's and OpenCode's own instructions. [model] is set once the session opens, as `ollama/gemma4:e2b`.
 * [environment] is what it is started with: [ENVIRONMENT], or [environment] with the Ollama models it may use declared.
 */
public class OpenCodeLiveSession(
    parser: AgentParser,
    workingDir: File,
    model: String?,
    resume: String? = null,
    firstRawSeq: Long = 1,
    command: List<String> = listOf("opencode"),
    now: () -> Instant = { java.time.Instant.now() },
    environment: Map<String, String> = ENVIRONMENT,
) : AgentSession by ProcessSession(
    parser,
    AcpProtocol(workingDir.path, resume, "OpenCode", model = model),
    command + "acp",
    workingDir,
    firstRawSeq,
    now,
    environment,
) {
    public companion object {
        /** What every OpenCode session Loquilis starts is told, checked against OpenCode 2.3.2. */
        public val ENVIRONMENT: Map<String, String> = environment()

        /**
         * [ENVIRONMENT], with [ollamaModels] declared as models of the Ollama at [ollamaUrl] that can call tools.
         * OpenCode finds Ollama's models by itself, but slowly: a session opened straight after a model was made
         * said "Model unavailable", for 30 s and more. A model declared here is there at once. `opencode acp` runs
         * its own server, not OpenCode's background service, so what it is started with is what it reads.
         */
        public fun environment(ollamaUrl: String = "http://localhost:11434", ollamaModels: Collection<String> = emptyList()): Map<String, String> = mapOf(
            "OPENCODE_CONFIG_CONTENT" to buildJsonObject {
                put(
                    "permission",
                    buildJsonObject {
                        put("*", "ask")
                        for (quiet in listOf("read", "glob", "grep", "list")) put(quiet, "allow")
                        put("external_directory", "ask")
                    },
                )
                if (ollamaModels.isNotEmpty()) {
                    putJsonObject("provider") {
                        putJsonObject("ollama") {
                            put("name", "Ollama")
                            // Without a package OpenCode says "Unsupported package". Both this and its own
                            // @opencode/ai/providers/openai-compatible work in 2.3.2.
                            put("npm", "@ai-sdk/openai-compatible")
                            putJsonObject("options") { put("baseURL", "${ollamaUrl.trimEnd('/')}/v1") }
                            putJsonObject("models") {
                                for (model in ollamaModels) putJsonObject(model) { put("tool_call", true) }
                            }
                        }
                    }
                }
            }.toString(),
            "OPENCODE_DISABLE_FREE_MODELS" to "1",
            "OPENCODE_DISABLE_CLAUDE_CODE" to "1",
        )
    }
}
