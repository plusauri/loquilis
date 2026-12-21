package loquilis.views

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Records what a reply's actions asked for, so no test opens anything on the computer. */
class FakeOpener(override val editor: Editor? = Editor.VsCode, override val previews: Boolean = true) : Opener {
    val asked = ArrayList<String>()
    override val revealLabel: String = "Reveal"
    override fun open(path: Path) { asked += "open $path" }
    override fun openAt(path: Path, line: Int, column: Int) { asked += "openAt $path:$line:$column" }
    override fun reveal(path: Path) { asked += "reveal $path" }
    override fun preview(path: Path) { asked += "preview $path" }
    override fun browse(uri: String) { asked += "browse $uri" }
}

/** What becomes a link in a reply, and what each offers. */
class ReplyLinksTest {
    private val root: Path = Files.createTempDirectory("loquilis-reply").toRealPath()
    private val workspace = root.resolve("work").createDirectories()
    private val home = root.resolve("home").createDirectories()
    private val source = workspace.resolve("src/Main.kt").also { it.parent.createDirectories(); it.writeText("fun main() {}\n") }
    private val chart = workspace.resolve("out/chart one.png").also { it.parent.createDirectories(); it.writeText("png") }
    private val notes = home.resolve("notes.md").also { it.writeText("notes") }
    private val opener = FakeOpener()
    private val context = ReplyContext(workspace, opener)

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private fun found(text: String) = findPaths(text, workspace, home).map { text.substring(it.start, it.end) to it }

    @Test
    fun relativeAbsoluteAndHomePathsThatExist() {
        val text = "Edited src/Main.kt, see $source and ~/notes.md; src/Missing.kt is gone."
        assertEquals(listOf("src/Main.kt", source.toString(), "~/notes.md"), found(text).map { it.first })
        assertEquals(listOf(source, source, notes), found(text).map { it.second.path })
    }

    @Test
    fun lineAndColumn() {
        val (words, path) = found("Failing at src/Main.kt:12:5.").single()
        assertEquals("src/Main.kt:12:5", words)
        assertEquals(12, path.line)
        assertEquals(5, path.column)
        assertEquals(null, found("in src/Main.kt:3").single().second.column)
    }

    @Test
    fun aCodeSpanThatIsAPathIsTakenWholeSpacesAndAll() {
        val (words, path) = found("out/chart one.png").single()
        assertEquals("out/chart one.png", words)
        assertEquals(chart, path.path)
    }

    @Test
    fun nothingWithoutAWorkspaceForARelativePathAndNothingForWebLinks() {
        assertTrue(findPaths("src/Main.kt", null, home).isEmpty())
        assertTrue(found("https://example.com/src/Main.kt and www.example.com").isEmpty())
    }

    @Test
    fun webLinksInCodeAndBareWww() {
        val text = "Run `curl https://example.com/a(b)` or see (www.example.org/docs)."
        val spans = WebLinks.spans(text, context).map { text.substring(it.start, it.end) }
        assertEquals(listOf("https://example.com/a(b)", "www.example.org/docs"), spans)
        val www = WebLinks.spans(text, context).last()
        (www.actions.first() as ReplyAction.Run).run()
        assertEquals("browse https://www.example.org/docs", opener.asked.single())
    }

    @Test
    fun aFileAtALineOpensInTheEditorThere() {
        val path = findPaths("src/Main.kt:12", workspace, home).single()
        val actions = pathActions(path, context)
        assertEquals(
            listOf("Open in VS Code at line 12", "Open", "Reveal", "Copy path", "Copy relative path"),
            actions.map { it.label },
        )
        (actions.first() as ReplyAction.Run).run()
        assertEquals("openAt $source:12:1", opener.asked.single())
        assertEquals("src/Main.kt", (actions.last() as ReplyAction.Copy).text)
    }

    @Test
    fun aPictureOpensAndPreviews() {
        val actions = pathActions(findPaths("out/chart one.png", workspace, home).single(), context)
        assertEquals(listOf("Open", "Open in VS Code", "Reveal", "Preview", "Copy path", "Copy relative path"), actions.map { it.label })
        (actions.first() as ReplyAction.Run).run()
        assertEquals("open $chart", opener.asked.single())
    }

    @Test
    fun withNoEditorALineOpensTheFileInItsApp() {
        val plain = ReplyContext(workspace, FakeOpener(editor = null, previews = false))
        val actions = pathActions(findPaths("src/Main.kt:12", workspace, home).single(), plain)
        assertEquals(listOf("Open", "Reveal", "Copy path", "Copy relative path"), actions.map { it.label })
    }

    @Test
    fun theFirstProcessorKeepsAnOverlap() {
        val text = "https://example.com/x"
        val both = spansOf(text, listOf(WebLinks, ReplyProcessor { _, _ -> listOf(ReplySpan(0, 5, listOf(ReplyAction.Copy("x", "x")))) }), context)
        assertEquals(listOf(0 to text.length), both.map { it.start to it.end })
    }

    @Test
    fun editorLinks() {
        val path = Path.of("/Users/me/a b.kt")
        assertEquals("vscode://file/Users/me/a%20b.kt:4:2", Editor.VsCode.linkFor(path, 4, 2))
        assertEquals("idea://open?file=/Users/me/a%20b.kt&line=4&column=2", Editor.IntelliJ.linkFor(path, 4, 2))
        assertEquals(Editor.Zed, Editor.forTemplate(Editor.Zed.template))
        assertEquals("Custom", Editor.forTemplate("myeditor://{path}")?.name)
        assertEquals(null, Editor.forTemplate(""))
    }
}
