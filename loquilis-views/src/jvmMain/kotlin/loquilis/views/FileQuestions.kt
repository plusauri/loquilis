package loquilis.views

/**
 * Whether [text] seems to ask about the person's own files: one named as a file, folder or document, a file name,
 * a path, or their plan. It errs toward yes, because the person can always send it anyway. A long message is taken
 * to carry the text it asks about, so it is not held. English only, as the console's own words are.
 */
internal fun asksAboutFiles(text: String): Boolean {
    if (text.isBlank() || text.length > PASTED_CHARS) return false
    val lower = text.lowercase()
    return FILE_WORDS.containsMatchIn(lower) || FILE_NAME.containsMatchIn(text) || PATH.containsMatchIn(text)
}

/** Longer than a question: a message this long most likely has the text in it. */
private const val PASTED_CHARS = 800

/**
 * "File" only as a thing, after a word that makes it one, since in a planning console "when should I file for…"
 * is about taxes or benefits, not a document. "Plan" only as theirs, for the same reason.
 */
private val FILE_WORDS = Regex(
    """\b(files|(the|this|that|my|a|your|our|which|what|each) file|file (name|names|called|named)|folders?|""" +
        """director(y|ies)|documents?|pdfs?|spreadsheets?|attached|attachments?|workspace|work folder|""" +
        """(my|the|this|our) (plans?|notes|dossiers?|library|project))\b""",
)

private val FILE_NAME = Regex(
    """\b[\w-]+\.(md|txt|pdf|csv|tsv|xlsx?|docx?|json|ya?ml|html?|xml|kt|py|js|ts|java|sqlite|db|zip)\b""",
    RegexOption.IGNORE_CASE,
)

/** A folder path, Unix (`~/Documents/`, `./plans/`) or Windows (`C:\`). */
private val PATH = Regex("""(^|\s)(~|\.{1,2})?/[\w.-]+/|\b[A-Za-z]:\\""")

/**
 * The host's words for what a conversation's folder holds, used where the console tells a chat that cannot read files
 * what it is missing. Loquilis knows only that there is a folder; a host that knows what it keeps there names it, as
 * Tutilis names the plans and the guides it gives its agents. Set on [LibraryState.folderWords].
 */
public data class FolderWords(
    /** What the card's title says the chat cannot open: "Local chat cannot open your files". */
    val short: String = "your files",
    /** What the chat cannot open, in full. Null names the files in the conversation's own folder. */
    val holds: String? = null,
    /** What it therefore cannot answer: "so it cannot answer questions about what is in them". */
    val cannotAnswer: String = "questions about what is in them",
)
