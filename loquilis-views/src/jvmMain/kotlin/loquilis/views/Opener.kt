package loquilis.views

import java.awt.Desktop
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/**
 * What a reply's actions ask of the computer. Nothing here runs on its own: each call is a click a person made.
 * [SystemOpener] is the real one; a test or a host passes its own.
 */
public interface Opener {
    /** What the file manager is called here: "Reveal in Finder" on a Mac, "Reveal in Explorer" on Windows. */
    public val revealLabel: String

    /** Whether [preview] shows a file without opening an app, as Quick Look does on a Mac. */
    public val previews: Boolean

    /** The editor a file opens in at a line, or null when files open in their default app. */
    public val editor: Editor?

    /** Opens [path] in its default app; a folder opens in the file manager. */
    public fun open(path: Path)

    /** Opens [path] in [editor] at [line] and [column], counted from 1; in its default app when there is none. */
    public fun openAt(path: Path, line: Int, column: Int)

    /** Shows [path] selected in the file manager. */
    public fun reveal(path: Path)

    /** Shows [path] without opening an app. */
    public fun preview(path: Path)

    /** Opens a web or mail link in the browser or mail app. */
    public fun browse(uri: String)
}

/**
 * An editor that opens a file at a line from a link. [template] holds `{path}`, `{line}` and `{column}`; `{path}`
 * is the absolute path with forward slashes, starting with one, and with what a URL cannot hold escaped.
 */
public data class Editor(val name: String, val template: String) {
    /** The link that opens [path] at [line] and [column]. */
    public fun linkFor(path: Path, line: Int, column: Int): String =
        template.replace("{path}", linkPath(path)).replace("{line}", line.toString()).replace("{column}", column.toString())

    public companion object {
        public val VsCode: Editor = Editor("VS Code", "vscode://file{path}:{line}:{column}")
        public val Cursor: Editor = Editor("Cursor", "cursor://file{path}:{line}:{column}")
        public val IntelliJ: Editor = Editor("IntelliJ IDEA", "idea://open?file={path}&line={line}&column={column}")
        public val Zed: Editor = Editor("Zed", "zed://file{path}:{line}:{column}")

        /** The editors offered by name; any other template can be set as well. */
        public val known: List<Editor> = listOf(VsCode, Cursor, IntelliJ, Zed)

        /** The editor a console starts with. */
        public val standard: Editor = VsCode

        /** The known editor with [template], or one called "Custom" for any other; null for the default app. */
        public fun forTemplate(template: String): Editor? =
            if (template.isBlank()) null else known.firstOrNull { it.template == template } ?: Editor("Custom", template)
    }
}

/** [path] as a link holds it: `/Users/me/a b.kt` → `/Users/me/a%20b.kt`, `C:\x\y.kt` → `/C:/x/y.kt`. */
internal fun linkPath(path: Path): String {
    val slashed = path.toAbsolutePath().toString().replace('\\', '/').let { if (it.startsWith("/")) it else "/$it" }
    return buildString {
        for (byte in slashed.toByteArray(Charsets.UTF_8)) {
            val c = byte.toInt() and 0xff
            if (c < 0x80 && (c.toChar().isLetterOrDigit() || c.toChar() in "/-._~:")) append(c.toChar()) else append("%%%02X".format(c))
        }
    }
}

/** The computer's own file manager, default apps, Quick Look on a Mac, and [editor] for a file at a line. */
public class SystemOpener(
    override val editor: Editor?,
    private val os: String = System.getProperty("os.name").orEmpty(),
) : Opener {
    private val mac = os.startsWith("Mac")
    private val windows = os.startsWith("Windows")

    override val revealLabel: String = when {
        mac -> "Reveal in Finder"
        windows -> "Reveal in Explorer"
        else -> "Show in folder"
    }

    override val previews: Boolean = mac

    override fun open(path: Path): Unit = later {
        if (mac) run("open", path.toString()) else Desktop.getDesktop().open(path.toFile())
    }

    override fun openAt(path: Path, line: Int, column: Int) {
        val editor = editor ?: return open(path)
        browse(editor.linkFor(path, line, column))
    }

    override fun reveal(path: Path): Unit = later {
        when {
            mac -> run("open", "-R", path.toString())
            windows -> run("explorer", "/select,", path.toString())
            Desktop.getDesktop().isSupported(Desktop.Action.BROWSE_FILE_DIR) -> Desktop.getDesktop().browseFileDirectory(path.toFile())
            else -> Desktop.getDesktop().open((if (Files.isDirectory(path)) path else path.parent).toFile())
        }
    }

    override fun preview(path: Path): Unit = later { if (mac) run("qlmanage", "-p", path.toString()) else Desktop.getDesktop().open(path.toFile()) }

    override fun browse(uri: String): Unit = later {
        if (mac) run("open", uri) else Desktop.getDesktop().browse(URI(uri))
    }

    /** Off the window's thread: a file manager or an app can take a moment to answer. */
    private fun later(work: () -> Unit) {
        Thread({ runCatching(work) }, "loquilis-open").apply { isDaemon = true }.start()
    }

    private fun run(vararg command: String) {
        ProcessBuilder(*command).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    }
}
