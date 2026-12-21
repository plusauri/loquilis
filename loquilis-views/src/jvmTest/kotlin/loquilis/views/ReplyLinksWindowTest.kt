@file:OptIn(ExperimentalTestApi::class)

package loquilis.views

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A reply's links in the window: a click runs the first action, a right-click lists them all. The menu half also
 * pins how Compose collects menu items, which a Compose upgrade may change (see [ReplyMenuArea]).
 */
class ReplyLinksWindowTest {
    private val workspace: Path = Files.createTempDirectory("loquilis-reply-window").toRealPath()
    private val source = workspace.resolve("src/Main.kt").also { it.parent.createDirectories(); it.writeText("fun main() {}\n") }
    private val chart = workspace.resolve("chart.png").also { it.writeText("png") }
    private val opener = FakeOpener()
    private val clipboard = FakeClipboard()

    @AfterTest
    fun cleanUp() {
        workspace.toFile().deleteRecursively()
    }

    private fun ComposeUiTest.show(reply: String) {
        setContent {
            CompositionLocalProvider(
                LocalClipboard provides clipboard,
                LocalClipboardManager provides clipboard.manager,
                LocalReplyReading provides ReplyReading(standardReplyProcessors, opener),
                LocalReplyWorkspace provides workspace,
            ) {
                ConsoleTheme { ReplyBody(markdownBlocks(reply), LocalPalette.current.agentInk) }
            }
        }
        waitForIdle()
    }

    @Test
    fun aClickOpensAFile() = runDesktopComposeUiTest {
        show("`chart.png`")
        onNodeWithText("chart.png").performClick()
        waitForIdle()
        assertEquals(listOf("open $chart"), opener.asked)
    }

    @Test
    fun aClickOnAFileAtALineOpensTheEditorThere() = runDesktopComposeUiTest {
        show("`src/Main.kt:7`")
        onNodeWithText("src/Main.kt:7").performClick()
        waitForIdle()
        assertEquals(listOf("openAt $source:7:1"), opener.asked)
    }

    @Test
    fun aRightClickOffersTheFilesActionsAndCopiesItsPath() = runDesktopComposeUiTest {
        show("`chart.png`")
        onNodeWithText("chart.png").performMouseInput { rightClick(center) }
        waitForIdle()
        for (label in listOf("Open", "Open in VS Code", "Reveal", "Preview", "Copy path")) {
            assertEquals(1, onAllNodesWithText(label).fetchSemanticsNodes().size, "the menu offers $label")
        }
        onNodeWithText("Copy path").performClick()
        waitForIdle()
        assertEquals(chart.toString(), clipboard.text)
        assertTrue(opener.asked.isEmpty())
    }

    @Test
    fun aRightClickOffAFileOffersNoneOfItsActions() = runDesktopComposeUiTest {
        show("Nothing to open in this sentence at all, `chart.png`")
        onNodeWithText("Nothing to open", substring = true).performMouseInput { rightClick(centerLeft.copy(x = centerLeft.x + 20f)) }
        waitForIdle()
        assertEquals(0, onAllNodesWithText("Reveal").fetchSemanticsNodes().size)
    }

    @Test
    fun aMarkdownLinkOpensAndCopies() = runDesktopComposeUiTest {
        show("[the docs](https://example.com/docs)")
        onNodeWithText("the docs").performMouseInput { click(center) }
        waitForIdle()
        assertEquals(listOf("browse https://example.com/docs"), opener.asked)
        onNodeWithText("the docs").performMouseInput { rightClick(center) }
        waitForIdle()
        onNodeWithText("Copy link").performClick()
        waitForIdle()
        assertEquals("https://example.com/docs", clipboard.text)
    }
}
