package loquilis.views

import androidx.compose.runtime.staticCompositionLocalOf
import java.nio.file.Path

/**
 * Finds what a person can act on in a reply: a web link, a file the agent wrote about. Each [ReplySpan] it returns
 * takes the link look; a click runs the span's first action, and a right-click lists them all beside Copy.
 *
 * A processor is handed one stretch of text with one look at a time, so a code span arrives whole, and it runs
 * again only when the text changes. It returns spans in order that do not overlap; the console keeps the first of
 * two that do, taking processors in their order. Decision: `doc/decisions/0004-reply-processors.md`.
 */
public fun interface ReplyProcessor {
    public fun spans(text: String, context: ReplyContext): List<ReplySpan>
}

/**
 * What a processor knows besides the text. [workspace] is the folder the conversation works in, or null when it
 * has none; a relative path is read against it. [opener] does what an action asks of the computer.
 */
public class ReplyContext(public val workspace: Path?, public val opener: Opener)

/** The characters [start] until [end] of the text a processor was handed, and what a person can do with them. */
public class ReplySpan(public val start: Int, public val end: Int, public val actions: List<ReplyAction>) {
    init {
        require(start in 0 until end) { "a span holds at least one character: $start until $end" }
        require(actions.isNotEmpty()) { "a span offers at least one action" }
    }
}

/** One thing a person can do with a span, named as a menu says it. */
public sealed interface ReplyAction {
    public val label: String

    /** Asks the computer for something, through the [ReplyContext.opener] it was made with. */
    public class Run(override val label: String, public val run: () -> Unit) : ReplyAction

    /** Puts [text] on the clipboard. */
    public class Copy(override val label: String, public val text: String) : ReplyAction
}

/** The processors a console runs over every reply, in order: links first, then local files. */
public val standardReplyProcessors: List<ReplyProcessor> = listOf(WebLinks, LocalPaths)

/** What a reply is read with: the processors, and the opener their actions use. A console provides it. */
internal class ReplyReading(val processors: List<ReplyProcessor>, val opener: Opener)

internal val LocalReplyReading = staticCompositionLocalOf { ReplyReading(standardReplyProcessors, SystemOpener(Editor.standard)) }

/** The spans of [text] from every processor, in order, the first one kept where two overlap. */
internal fun spansOf(text: String, processors: List<ReplyProcessor>, context: ReplyContext): List<ReplySpan> {
    val kept = ArrayList<ReplySpan>()
    for (processor in processors) {
        for (span in processor.spans(text, context)) {
            if (span.end > text.length) continue
            if (kept.none { it.start < span.end && span.start < it.end }) kept += span
        }
    }
    return kept.sortedBy { it.start }
}
