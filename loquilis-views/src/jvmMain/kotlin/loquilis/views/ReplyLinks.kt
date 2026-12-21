package loquilis.views

import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** The actions for a web or mail link. A Markdown link's look comes from the reply; these give it the same menu. */
internal fun webActions(url: String, opener: Opener): List<ReplyAction> = listOf(
    ReplyAction.Run(if (url.startsWith("mailto:", ignoreCase = true)) "Write email" else "Open link") { opener.browse(url) },
    ReplyAction.Copy(if (url.startsWith("mailto:", ignoreCase = true)) "Copy address" else "Copy link", url.removePrefix("mailto:")),
)

/**
 * Web links the Markdown reader leaves as text: those in code, and bare `www.` names. Only what a browser or mail
 * app opens becomes a link, since the agent wrote it.
 */
public object WebLinks : ReplyProcessor {
    private val URL = Regex("""(?i)\b(?:https?://|mailto:|www\.)[^\s<>"'`]+""")

    override fun spans(text: String, context: ReplyContext): List<ReplySpan> = URL.findAll(text).mapNotNull { match ->
        val found = match.value.trimEnd(*TRAILING).let(::balanced)
        if (found.length < 5 || found.equals("www.", ignoreCase = true)) return@mapNotNull null
        val url = if (found.startsWith("www.", ignoreCase = true)) "https://$found" else found
        ReplySpan(match.range.first, match.range.first + found.length, webActions(url, context.opener))
    }.toList()
}

/** A file or folder found in a reply: where it is, and the line and column the reply named, if any. */
internal data class FoundPath(val start: Int, val end: Int, val path: Path, val line: Int?, val column: Int?)

/**
 * Paths to files and folders that exist: absolute, under the home folder (`~/`), or relative to the conversation's
 * workspace, with a line and column when the reply wrote `File.kt:42` or `File.kt:42:7`. A path that does not exist
 * gets nothing, so a made-up name never looks like something to click.
 */
public object LocalPaths : ReplyProcessor {
    override fun spans(text: String, context: ReplyContext): List<ReplySpan> =
        findPaths(text, context.workspace).map { ReplySpan(it.start, it.end, pathActions(it, context)) }
}

private val PREVIEWED = setOf(
    "png", "jpg", "jpeg", "gif", "webp", "heic", "tif", "tiff", "bmp", "svg", "pdf", "html", "htm",
    "csv", "tsv", "txt", "md", "json", "mp4", "mov", "m4v", "mp3", "m4a", "wav",
)

internal fun pathActions(found: FoundPath, context: ReplyContext): List<ReplyAction> {
    val path = found.path
    val opener = context.opener
    val file = Files.isRegularFile(path)
    val editor = opener.editor
    val actions = ArrayList<ReplyAction>()
    if (found.line != null && file) {
        actions += ReplyAction.Run(if (editor != null) "Open in ${editor.name} at line ${found.line}" else "Open") {
            opener.openAt(path, found.line, found.column ?: 1)
        }
    }
    actions += ReplyAction.Run("Open") { opener.open(path) }
    if (found.line == null && file && editor != null) actions += ReplyAction.Run("Open in ${editor.name}") { opener.openAt(path, 1, 1) }
    actions += ReplyAction.Run(opener.revealLabel) { opener.reveal(path) }
    if (opener.previews && file && path.extension() in PREVIEWED) actions += ReplyAction.Run("Preview") { opener.preview(path) }
    actions += ReplyAction.Copy("Copy path", path.toString())
    val workspace = context.workspace?.toAbsolutePath()?.normalize()
    if (workspace != null && path.startsWith(workspace) && path != workspace) {
        actions += ReplyAction.Copy("Copy relative path", workspace.relativize(path).toString())
    }
    return actions.distinctBy { it.label }
}

private fun Path.extension(): String = fileName?.toString()?.substringAfterLast('.', "")?.lowercase().orEmpty()

/** At most this many names are looked up on disk for one stretch of text, so a long listing stays cheap. */
private const val MOST_LOOKUPS = 64

/** Where a token ends: space, quotes, brackets and the marks that close a sentence or a list. */
private val TOKEN = Regex("""[^\s"'`<>()\[\]{}|,;*]+""")
private val LINE = Regex("""^(.*?)(?::(\d+))?(?::(\d+))?$""")
private val TRAILING = charArrayOf('.', ',', ';', ':', '!', '?')
private val BARE_FILE = Regex("""^[\w.-]+\.[A-Za-z][A-Za-z0-9]{0,7}$""")
private val WINDOWS_ROOT = Regex("""^[A-Za-z]:[\\/].*""")

/**
 * The paths in [text] that exist. A stretch that is a path as a whole, as a code span often is, is taken whole,
 * spaces and all; otherwise each word is tried on its own.
 */
internal fun findPaths(
    text: String,
    workspace: Path?,
    home: Path? = System.getProperty("user.home")?.let(Path::of),
    exists: (Path) -> Boolean = Files::exists,
): List<FoundPath> {
    var lookups = 0
    fun look(candidate: String, at: Int): FoundPath? {
        if (lookups >= MOST_LOOKUPS) return null
        val (name, line, column) = LINE.matchEntire(candidate)?.destructured ?: return null
        val path = resolve(name, workspace, home) ?: return null
        lookups++
        if (!exists(path)) return null
        return FoundPath(at, at + candidate.length, path, line.toIntOrNull(), column.toIntOrNull())
    }

    val trimmed = text.trim()
    if (trimmed.isNotEmpty() && '\n' !in trimmed && looksLikePath(trimmed.trimEnd(*TRAILING))) {
        look(trimmed.trimEnd(*TRAILING), text.indexOf(trimmed))?.let { return listOf(it) }
    }
    return TOKEN.findAll(text).mapNotNull { match ->
        val candidate = match.value.trimEnd(*TRAILING)
        if (looksLikePath(candidate)) look(candidate, match.range.first) else null
    }.toList()
}

/** A word worth a look on disk: it has a folder in it, starts at home, or names a file with an extension. */
private fun looksLikePath(word: String): Boolean {
    if (word.length < 2 || word.length > 1024 || "://" in word || word.startsWith("www.", ignoreCase = true)) return false
    val name = LINE.matchEntire(word)?.groupValues?.get(1) ?: return false
    return '/' in name || '\\' in name || name.startsWith("~") || BARE_FILE.matches(name)
}

private fun resolve(name: String, workspace: Path?, home: Path?): Path? = try {
    when {
        name == "~" -> home
        name.startsWith("~/") -> home?.resolve(name.drop(2))
        name.startsWith("/") || WINDOWS_ROOT.matches(name) -> Path.of(name)
        else -> workspace?.resolve(name)
    }?.toAbsolutePath()?.normalize()
} catch (_: InvalidPathException) {
    null
}

/** A link's closing bracket stays only when the link opened one, as `wiki/Foo_(bar)` does. */
private fun balanced(url: String): String {
    var end = url.length
    while (end > 0 && url[end - 1] == ')' && url.take(end).count { it == ')' } > url.take(end).count { it == '(' }) end--
    return url.take(end).trimEnd(*TRAILING)
}
