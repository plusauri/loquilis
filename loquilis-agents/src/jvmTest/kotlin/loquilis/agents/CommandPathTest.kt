package loquilis.agents

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** How an agent's command is found when the app was opened from the Finder, with its bare PATH. */
class CommandPathTest {
    private val home: File = Files.createTempDirectory("loquilis-home").toFile()

    private fun tool(dir: File, name: String): File = File(dir.apply { mkdirs() }, name).apply {
        writeText("#!/bin/sh\necho hi\n")
        setExecutable(true)
    }

    @Test fun theSearchIsTheGivenPathThenTheLoginShellsThenTheInstallersFolders() {
        val nvmOld = File(home, ".nvm/versions/node/v20.1.0/bin").apply { mkdirs() }
        val nvmNew = File(home, ".nvm/versions/node/v24.13.1/bin").apply { mkdirs() }
        val search = CommandPath.build("/usr/bin:/bin", "/opt/given:/usr/bin", home).map(File::getPath)
        assertEquals(listOf("/usr/bin", "/bin", "/opt/given"), search.take(3), "the given PATH, then the login shell's, each folder once")
        assertTrue(search.indexOf(File(home, ".local/bin").path) in 3 until search.indexOf(nvmNew.path), "installers' folders follow")
        assertTrue(search.indexOf(nvmNew.path) < search.indexOf(nvmOld.path), "the newest Node first")
        assertEquals(search.size, search.toSet().size, "no folder twice")
    }

    @Test fun aCommandIsFoundInTheFirstFolderThatHasItAndAPathIsTakenAsItIs() {
        val first = File(home, "a")
        val second = File(home, "b")
        tool(second, "claude")
        val found = tool(first, "claude")
        assertEquals(found, CommandPath.find("claude", listOf(File(home, "empty"), first, second)))
        assertNull(CommandPath.find("grok", listOf(first, second)))
        assertEquals(found, CommandPath.find(found.path, emptyList()), "a path needs no search")
        assertNull(CommandPath.find(File(home, "missing").path, emptyList()))
    }

    @Test fun onWindowsACommandIsFoundUnderItsExecutableNames() {
        val dir = File(home, "w")
        val found = tool(dir, "opencode.cmd")
        assertEquals(found, CommandPath.find("opencode", listOf(dir), onWindows = true))
        assertNull(CommandPath.find("opencode", listOf(dir), onWindows = false))
    }

    @Test fun theLoginShellsPathIsReadPastWhatItsStartupFilesPrint() {
        val shell = File(home, "noisy-shell").apply {
            writeText("#!/bin/sh\necho 'Welcome back'\nPATH=/from/login:/usr/bin\nexport PATH\nshift\n/bin/sh -c \"\$1\"\n")
            setExecutable(true)
        }
        assertEquals("/from/login:/usr/bin", CommandPath.loginShellPath(shell.path))
        assertNull(CommandPath.loginShellPath(File(home, "no-such-shell").path), "a shell that will not start gives nothing")
    }

    @Test fun aCommandsOutputIsKeptOnlyWhenItSucceeds() {
        val ok = tool(File(home, "o"), "ok")
        assertNotNull(CommandPath.output(listOf(ok.path))).also { assertEquals("hi\n", it) }
        val fails = File(home, "o/fails").apply { writeText("#!/bin/sh\necho no\nexit 3\n"); setExecutable(true) }
        assertNull(CommandPath.output(listOf(fails.path)))
        assertNull(CommandPath.output(listOf(File(home, "o/absent").path)))
    }
}
