package loquilis.views

import androidx.compose.foundation.ContextMenuDataProvider
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import java.awt.datatransfer.StringSelection
import java.nio.file.Path
import kotlinx.coroutines.launch

/** The folder the conversation on show works in, for reading the relative paths in its replies. */
internal val LocalReplyWorkspace = staticCompositionLocalOf<Path?> { null }

/** The actions of the span a right-click last landed on, read as the menu opens. Null where there is no menu. */
internal class ReplyMenu {
    var actions: List<ReplyAction>? = null
}

internal val LocalReplyMenu = staticCompositionLocalOf<ReplyMenu?> { null }

/** A span placed in a whole text, after its processor found it in one run. */
private class Placed(val start: Int, val end: Int, val actions: List<ReplyAction>)

/** Runs [action]: an ask of the computer, or a copy to the clipboard. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun rememberPerform(): (ReplyAction) -> Unit {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    return remember(clipboard, scope) {
        { action ->
            when (action) {
                is ReplyAction.Run -> action.run()
                is ReplyAction.Copy -> scope.launch { clipboard.setClipEntry(ClipEntry(StringSelection(action.text))) }
            }
        }
    }
}

/**
 * Selectable reply text whose spans a person can act on: the right-click menu that [content] is in lists the
 * actions of the span under the pointer, beside Copy. The menu has to be added outside the selection: inside it,
 * the selection's own menu is all that shows (Compose 1.11 on the desktop; `ReplyLinksWindowTest` holds it).
 */
@Composable
internal fun ReplyMenuArea(content: @Composable () -> Unit) {
    val menu = remember { ReplyMenu() }
    val perform = rememberPerform()
    ContextMenuDataProvider(items = { menu.actions.orEmpty().map { action -> ContextMenuItem(action.label) { perform(action) } } }) {
        CompositionLocalProvider(LocalReplyMenu provides menu) { content() }
    }
}

/** A reply as the bubble shows it: selectable, its spans clickable, and a right-click menu that offers their actions. */
@Composable
internal fun ReplyBody(blocks: List<MarkdownBlock>, ink: Color) {
    ReplyMenuArea {
        SelectionContainer(Modifier.clearsReplyMenu(LocalReplyMenu.current)) { MarkdownView(blocks, ink) }
    }
}

/** Clears the last span before the text under the pointer sets its own, so a right-click off a span shows no actions. */
internal fun Modifier.clearsReplyMenu(menu: ReplyMenu?): Modifier = if (menu == null) this else pointerInput(menu) {
    awaitPointerEventScope {
        while (true) {
            if (awaitPointerEvent(PointerEventPass.Initial).buttons.isSecondaryPressed) menu.actions = null
        }
    }
}

/** [runs] as one text, its spans found by the console's processors: a click runs a span's first action. */
@Composable
internal fun ReplyText(
    runs: List<InlineRun>,
    color: Color,
    style: TextStyle,
    modifier: Modifier = Modifier,
    fontWeight: FontWeight? = null,
    softWrap: Boolean = true,
) {
    val palette = LocalPalette.current
    val reading = LocalReplyReading.current
    val workspace = LocalReplyWorkspace.current
    val menu = LocalReplyMenu.current
    val perform = rememberPerform()
    val placed = remember(runs, reading, workspace) { place(runs, reading, ReplyContext(workspace, reading.opener)) }
    val text = buildAnnotatedString {
        var at = 0
        for (run in runs) {
            val look = SpanStyle(
                fontWeight = if (run.bold) FontWeight.Bold else null,
                fontStyle = if (run.italic) FontStyle.Italic else null,
                fontFamily = if (run.code) FontFamily.Monospace else null,
                background = if (run.code) palette.page else Color.Unspecified,
                textDecoration = if (run.strike) TextDecoration.LineThrough else null,
            )
            val linked = look.copy(color = palette.accent, textDecoration = TextDecoration.Underline)
            var written = 0
            for (span in placed.filter { it.start >= at && it.end <= at + run.text.length }) {
                withStyle(look) { append(run.text.substring(written, span.start - at)) }
                withLink(LinkAnnotation.Clickable("reply", TextLinkStyles(linked)) { perform(span.actions.first()) }) {
                    append(run.text.substring(span.start - at, span.end - at))
                }
                written = span.end - at
            }
            withStyle(look) { append(run.text.substring(written)) }
            at += run.text.length
        }
    }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val pointer = if (menu == null || placed.isEmpty()) Modifier else Modifier.pointerInput(placed, menu) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (!event.buttons.isSecondaryPressed) continue
                val offset = layout?.getOffsetForPosition(event.changes.first().position) ?: continue
                placed.firstOrNull { offset in it.start until it.end }?.let { menu.actions = it.actions }
            }
        }
    }
    Text(text, modifier.then(pointer), color = color, style = style, fontWeight = fontWeight, softWrap = softWrap, onTextLayout = { layout = it })
}

/** Every run's spans, placed in the whole text. A run that is a Markdown link is one span with a link's actions. */
private fun place(runs: List<InlineRun>, reading: ReplyReading, context: ReplyContext): List<Placed> {
    val placed = ArrayList<Placed>()
    var at = 0
    for (run in runs) {
        val link = run.link
        if (link != null) placed += Placed(at, at + run.text.length, webActions(link, reading.opener))
        else spansOf(run.text, reading.processors, context).forEach { placed += Placed(at + it.start, at + it.end, it.actions) }
        at += run.text.length
    }
    return placed
}

/** Plain text, as a code block holds it, read the same way. */
internal fun plainRuns(text: String): List<InlineRun> = listOf(InlineRun(text))
