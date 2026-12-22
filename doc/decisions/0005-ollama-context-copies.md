# 0005: Local models run on a copy with a 32k context, loaded ahead

## Status

Accepted. Built in app 0.1.39, for the first run on Windows (Tutilis task `console-first-run-on-windows`, items 3 and 8).

## The problem

Ollama loads a model with a 4096-token context on a GPU under 24 GB, which is most laptops. OpenCode's first prompt alone is longer, so on a Windows laptop every question failed with "the prompt is longer than the context length", and the only fix was an environment variable and a restart of Ollama. OpenCode reaches Ollama through its OpenAI-style address (`/v1`), which ignores a context asked for per request (`num_ctx`), so the console cannot simply ask for more.

A cold load is slow too: on the laptop, 15 s after Ollama's idle unload and 1 min 40 s the first time on a new graphics card, all of it spent after the person pressed Send.

## The decision

- **A copy with the context built in.** For the model a person chose, the agent makes `<model>-loquilis-32k` (`Ollama.makeContextCopy`: `/api/create` with `from` and `parameters.num_ctx` 32768). The copy shares its model's files, so nothing is downloaded or stored, and making it again changes nothing (0.3 s on Ollama 0.40.22). OpenCode and plain chat both run on it. The name is a tag, so the copy still reads as its model.
- **Always, not when needed.** Nothing Ollama reports says reliably what context a model will get (`serving_context_length` is missing on base models and on MLX), so the copy is made every time a local model runs.
- **Never shown.** The copy is left out of the model list (`OllamaSetup.check`), and a conversation reads its model as the one chosen (`Conversation.modelInUse` through `Ollama.chosenModel`), though OpenCode reports the copy.
- **Declared to OpenCode.** OpenCode finds Ollama's models by itself, but slowly: a new model was listed only after 30 to 50 s, and a fresh server said "Model unavailable" even for a model it had. So the copy is declared in the `OPENCODE_CONFIG_CONTENT` the session starts with (`OpenCodeLiveSession.environment`: provider `ollama`, package `@ai-sdk/openai-compatible`, `baseURL` `<ollama>/v1`, the model with `tool_call`). `opencode acp` runs its own server, not OpenCode 2's background service, so this reaches it.
- **When Ollama will not make it** (an older Ollama, say), the model itself is used, as before. A computer whose Ollama gives a long context anyway still works.
- **Loaded ahead.** `Agent.prepare` makes the copy and loads it (`Ollama.load`: `/api/generate` with no prompt and the console's keep-model time). `LiveChat.prepare` runs it on its own thread and shows `ChatStatus.Loading`, "Loading the model…", while nothing else is under way. The composer calls it when a conversation opens and when typing starts after a pause; it does nothing within a minute of a load that worked.
- **Let go of** when the console closes, as before, now the copy. A copy is never deleted: it costs nothing, and deleted while loaded Ollama keeps it in memory with no name left to free it by.

## Checked

On a Mac with Ollama 0.40.22 and OpenCode 2.3.2, `gemma3:4b` loads at 4096 and a 26k-token prompt through `/v1` fails at once; its copy loads at 32768 and answers. `LOQUILIS_LOCAL=1 ./gradlew :loquilis-store:jvmTest --tests '*theRealOpenCode*'` runs the real OpenCode through `LiveChat`: prepared, the copy of `gemma4:e2b` is loaded at 32768 in about 17 s before anything is sent, and OpenCode answers in about 12 s.
