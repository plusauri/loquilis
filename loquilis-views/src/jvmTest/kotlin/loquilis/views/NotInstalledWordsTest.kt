package loquilis.views

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import loquilis.store.AgentReadiness

/** What an agent's card says when its tool is missing or too old, in the words of this system's terminal. */
class NotInstalledWordsTest {
    private val missing = AgentReadiness.NotInstalled("OpenCode", "https://opencode.ai/docs", "npm install -g @opencode/cli")

    @Test fun windowsIsToldToPasteIntoPowerShell() {
        assertTrue("paste this line into PowerShell" in notInstalledWords(missing, os = "Windows 11"))
        assertTrue("paste this line into Terminal" in notInstalledWords(missing, os = "Mac OS X"))
    }

    @Test fun anOldVersionIsNamedAndToBeReplaced() {
        val old = missing.copy(tool = "OpenCode 2", installed = "1.19.6")
        assertEquals(
            "This computer has version 1.19.6, and Loquilis needs OpenCode 2. Replace it from its maker's page, or paste this line into PowerShell. This card notices when it is there.",
            notInstalledWords(old, os = "Windows 11"),
        )
        assertEquals("Needs updating", statusWord(old))
        assertEquals("Not installed", statusWord(missing))
    }
}
