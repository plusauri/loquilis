package loquilis.store

import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import loquilis.core.EntryKind
import loquilis.core.inlineContent
import loquilis.core.kind
import loquilis.model.ToolCall
import loquilis.model.Visibility
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** A conversation leaves the console as Markdown to read, and as one zip to send. */
class ConversationMarkdownTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun aRecordedTakeReadsAsMessagesUnderWhoWroteThem() {
        recorded(dir.resolve("a.sqlite")).use { store ->
            val markdown = conversationMarkdown(store, CONVERSATION, agentName = { if (it == "claude") "Claude" else it })

            assertTrue(markdown.startsWith("# A take\n\n- Agent: Claude"), markdown.take(200))
            assertTrue("\n## You\n" in markdown && "\n## Claude\n" in markdown, markdown.take(2000))
            // Each user message the take holds is there, in order.
            val asked = store.allEntries().mapNotNull { (it.body?.kind as? EntryKind.User)?.message?.text }.map { store.text(it).trim() }
            assertTrue(asked.isNotEmpty())
            var from = 0
            for (text in asked) {
                val at = markdown.indexOf(text, from)
                assertTrue(at >= 0, "missing or out of order: $text")
                from = at
            }
            assertTrue("```" in markdown, "tool output is fenced")
        }
    }

    @Test
    fun thinkingStaysOutUnlessAskedFor() {
        recorded(dir.resolve("b.sqlite")).use { store ->
            val thinking = store.allEntries().filter { it.visibility == Visibility.VISIBILITY_PRIVATE }
                .mapNotNull { (it.body?.kind as? EntryKind.Reasoning)?.thinking?.text }.map { store.text(it) }.firstOrNull { it.isNotBlank() }
            val plain = conversationMarkdown(store, CONVERSATION)
            val all = conversationMarkdown(store, CONVERSATION, includePrivate = true)
            assertFalse("_Thinking_" in plain)
            assertTrue(thinking != null, "the take holds thinking, so this test means something")
            assertTrue("_Thinking_" in all && thinking.lines().first().trim() in all)
        }
    }

    /** OpenCode gives a shell call no description, so the command is what says what it did. */
    @Test
    fun aToolCallShowsWhatItRan() {
        fun call(input: String, mediaType: String = "", description: String = "", path: String = "", tool: String = "shell") =
            callMarkdown(ToolCall(tool = tool, input = inlineContent(input, mediaType), description = description, target_path = path), input, 40)

        assertEquals(listOf("**shell** · `ls -la plans`"), call("ls -la plans"))
        assertEquals(listOf("**bash** · `List the plans`", "```\nls -la plans\n```"), call("ls -la plans", description = "List the plans", tool = "bash"))
        val script = "cd plans\ngrep -n 'retire' *.json"
        assertEquals(listOf("**shell**", "```\n$script\n```"), call(script))
        assertEquals(listOf("**shell** · `echo 'hi'`"), call("echo `hi`"))
        // Other tools: the file or the description when there is one, else their arguments, shortened.
        assertEquals(listOf("**read** · `plans/a.json`"), call("""{"filePath":"plans/a.json"}""", "application/json", path = "plans/a.json", tool = "read"))
        assertEquals(listOf("""**grep** · `{"pattern": "retire"}`"""), call("{\"pattern\":\n \"retire\"}", "application/json", tool = "grep"))
        assertEquals(listOf("**read** · this folder"), call("""{"filePath":"."}""", "application/json", path = ".", tool = "read"))
        val long = call("""{"q":"${"x".repeat(200)}"}""", "application/json", tool = "search").single()
        assertTrue(long.endsWith("…`") && long.length < 150, long)
        assertEquals(listOf("**todo**"), call("{}", "application/json", tool = "todo"))
    }

    @Test
    fun aFenceIsLongerThanAnyBackticksInsideAndLongOutputIsCut() {
        assertEquals("````\nsay ```hi```\n````", fenced("say ```hi```", 40))
        val cut = fenced((1..50).joinToString("\n") { "line $it" }, 40)
        assertTrue(cut.startsWith("```\nline 1\n") && "line 40\n```" in cut && "line 41" !in cut, cut)
        assertTrue(cut.endsWith("_(10 more lines)_"), cut)
    }

    @Test
    fun theZipHoldsTheMarkdownAndAnExportThatImportsBack() {
        val zip = dir.resolve("out/A take.zip")
        recorded(dir.resolve("c.sqlite")).use { store -> exportConversationZip(store, CONVERSATION, zip, AT) }

        val unzipped = dir.resolve("unzipped")
        val names = mutableListOf<String>()
        ZipInputStream(Files.newInputStream(zip)).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                names += entry.name
                val target = unzipped.resolve(entry.name)
                Files.createDirectories(target.parent)
                Files.copy(input, target)
            }
        }
        assertTrue(listOf("conversation.md", "manifest.json", "entries.jsonl", "raw.jsonl.gz").all { it in names }, names.toString())
        assertTrue(names.none { '\\' in it }, names.toString())
        assertTrue(Files.readString(unzipped.resolve("conversation.md")).startsWith("# A take"))
        SqliteStore.open(dir.resolve("d.sqlite")).use { store ->
            assertEquals(CONVERSATION, importConversation(store, unzipped))
            assertEquals(7, store.turnCount(CONVERSATION, MAIN))
        }
    }
}
