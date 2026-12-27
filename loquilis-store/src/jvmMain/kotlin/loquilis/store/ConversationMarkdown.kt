package loquilis.store

import com.squareup.wire.Instant
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.deleteRecursively
import kotlin.io.path.ExperimentalPathApi
import loquilis.core.CommandKind
import loquilis.core.EntryKind
import loquilis.core.kind
import loquilis.model.TextRole
import loquilis.model.ToolCall
import loquilis.model.Visibility

/**
 * [conversationId] as Markdown a person can read, paste into a message or attach to a bug report: the title, the
 * agent and model, then each message under a heading for who wrote it. Tool calls are one line each and their output
 * a fenced block, cut at [resultLines] lines. Private entries (the agent's thinking) are left out unless
 * [includePrivate], as [exportConversation] leaves them out. [agentName] turns an agent's `cli` into its name.
 */
public fun conversationMarkdown(
    store: Store,
    conversationId: String,
    agentName: (cli: String) -> String = { it },
    includePrivate: Boolean = false,
    resultLines: Int = 40,
): String {
    val conversation = requireNotNull(store.conversation(conversationId)) { "no conversation $conversationId" }
    val agent = agentName(conversation.agent?.cli.orEmpty()).ifEmpty { "Agent" }
    val out = StringBuilder()
    out.append("# ").append(conversation.title.ifBlank { "Conversation" }).append("\n\n")
    out.append("- Agent: ").append(listOfNotNull(agent, conversation.modelInUse).joinToString(" · ")).append('\n')
    conversation.created_at?.let { out.append("- Started: ").append(dateWords(it)).append('\n') }
    out.append('\n')

    // Who the last block was from, so a heading is written only when the writer changes.
    var speaker: String? = null
    fun under(who: String) {
        if (speaker == who) return
        speaker = who
        out.append("## ").append(who).append("\n\n")
    }
    fun paragraph(text: String) {
        if (text.isBlank()) return
        out.append(text.trimEnd()).append("\n\n")
    }

    store.forEachEntry(conversationId) { entry ->
        if (!includePrivate && entry.visibility == Visibility.VISIBILITY_PRIVATE) return@forEachEntry
        when (val kind = entry.body?.kind) {
            is EntryKind.User -> {
                under("You")
                paragraph(store.text(kind.message.text))
                kind.message.attachments.forEach { paragraph("_Attached: ${it.name.ifEmpty { "a file" }}_") }
            }
            is EntryKind.Text -> {
                under(if (kind.text.role == TextRole.TEXT_ROLE_INJECTED) "Note" else agent)
                paragraph(store.text(kind.text.text))
            }
            is EntryKind.Reasoning -> {
                under(agent)
                paragraph(store.text(kind.thinking.text).lines().joinToString("\n") { "> $it".trimEnd() }.let { "> _Thinking_\n>\n$it" })
            }
            is EntryKind.Call -> {
                under(agent)
                callMarkdown(kind.call, kind.call.input?.let(store::text).orEmpty(), resultLines).forEach(::paragraph)
            }
            is EntryKind.Result -> {
                under(agent)
                val output = store.text(kind.result.output)
                if (output.isNotBlank()) paragraph((if (kind.result.is_error) "Failed:\n\n" else "") + fenced(output, resultLines))
                else if (kind.result.is_error) paragraph("_The tool failed._")
            }
            is EntryKind.Made -> {
                under(agent)
                paragraph("_Made: ${kind.artifact.title.ifEmpty { "a file" }}_")
            }
            is EntryKind.Sub -> {
                under(agent)
                paragraph("_Started a helper: ${kind.subAgent.label.ifEmpty { "subagent" }}_")
            }
            is EntryKind.Permission -> {
                under(agent)
                paragraph("_Asked permission: ${kind.request.description.ifEmpty { "to use a tool" }}_")
            }
            is EntryKind.Command -> if (kind.command.kind is CommandKind.Interrupt) {
                under("You")
                paragraph("_Stopped the agent._")
            }
            is EntryKind.Note -> paragraph("_${kind.notice.text.trim()}_")
            is EntryKind.TurnEnd, EntryKind.Unknown, null -> {}
        }
    }
    return out.toString().trimEnd() + "\n"
}

/**
 * A tool call as Markdown: its tool in bold, what the agent said it is for or the file it works on, and what it ran.
 * A command ([input] as text) shows whole, inline when it is one short line and said nothing else, else fenced and
 * cut at [maxLines]; other input is JSON arguments, shown inline and shortened, only when nothing else says what the
 * call did. OpenCode gives most shell calls no description, so without the command a call read as a bare **shell**.
 */
internal fun callMarkdown(call: ToolCall, input: String, maxLines: Int): List<String> {
    val tool = "**${call.tool.ifEmpty { "Tool" }}**"
    // The conversation's own folder, which an agent names `.`, says nothing to a reader as a dot.
    val here = call.target_path in setOf(".", "./")
    val what = listOf(call.target_path, call.description).firstOrNull { it.isNotBlank() }
    val given = input.trim()
    val isCommand = given.isNotEmpty() && call.input?.media_type.orEmpty().let { it.isEmpty() || it.startsWith("text/") }
    fun code(text: String) = if (here && text == what) " · this folder" else " · `${text.replace("`", "'")}`"
    return when {
        isCommand && what == null && '\n' !in given && given.length <= INLINE_COMMAND -> listOf(tool + code(given))
        isCommand -> listOf(tool + (what?.let(::code) ?: "")) + if (given == what) emptyList() else listOf(fenced(given, maxLines))
        what == null && given.isNotEmpty() && given != "{}" -> listOf(tool + code(shortened(given.replace(Regex("\\s+"), " "))))
        else -> listOf(tool + (what?.let(::code) ?: ""))
    }
}

/** The longest command shown on the tool's own line; a longer one goes in a block of its own. */
private const val INLINE_COMMAND = 120

private fun shortened(text: String): String = if (text.length <= INLINE_COMMAND) text else text.take(INLINE_COMMAND - 1) + "…"

/** [text] in a code fence longer than any run of backticks in it, cut to [maxLines] lines with a note saying so. */
internal fun fenced(text: String, maxLines: Int): String {
    val lines = text.trimEnd().lines()
    val shown = lines.take(maxLines).joinToString("\n")
    val cut = lines.size - maxLines
    val fence = "`".repeat(maxOf(3, (Regex("`+").findAll(shown).maxOfOrNull { it.value.length } ?: 0) + 1))
    return "$fence\n$shown\n$fence" + if (cut > 0) "\n\n_($cut more lines)_" else ""
}

private val dateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC)

private fun dateWords(at: Instant): String = dateFormat.format(java.time.Instant.ofEpochSecond(at.getEpochSecond(), at.getNano().toLong()))

/**
 * One file a person can send: a zip holding `conversation.md` ([conversationMarkdown]) beside the folder export
 * ([exportConversation]: manifest, entries, raw lines and blobs), which [importConversation] reads back once
 * unzipped. Getting a conversation off another computer needs nothing more.
 */
@OptIn(ExperimentalPathApi::class)
public fun exportConversationZip(
    store: Store,
    conversationId: String,
    zipFile: Path,
    exportedAt: Instant,
    agentName: (cli: String) -> String = { it },
    includePrivate: Boolean = false,
) {
    val folder = Files.createTempDirectory("loquilis-export")
    try {
        exportConversation(store, conversationId, folder, exportedAt, includePrivate)
        Files.writeString(folder.resolve("conversation.md"), conversationMarkdown(store, conversationId, agentName, includePrivate))
        zipFile.toAbsolutePath().parent?.let(Files::createDirectories)
        ZipOutputStream(Files.newOutputStream(zipFile)).use { zip ->
            Files.walk(folder).use { paths ->
                paths.filter(Files::isRegularFile).sorted().forEach { file ->
                    // Forward slashes whatever the system, as zip readers expect.
                    zip.putNextEntry(ZipEntry(folder.relativize(file).joinToString("/")))
                    Files.copy(file, zip)
                    zip.closeEntry()
                }
            }
        }
    } finally {
        folder.deleteRecursively()
    }
}
