package loquilis.store

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import loquilis.testing.fakeAgent

/** Whether each agent can start here, and the one thing missing when it cannot. */
class AgentReadinessTest {
    private val dir: File = Files.createTempDirectory("loquilis-readiness").toFile()
    private val signIn = listOf("claude", "auth", "login")

    private fun tool(name: String): File = File(dir, name).apply {
        writeText("#!/bin/sh\nexit 0\n")
        setExecutable(true)
    }

    @Test fun claudeSaysWhichAccountItIsSignedInTo() {
        assertEquals(AgentReadiness.Ready("Signed in with a Claude subscription"), claudeReadiness("""{"loggedIn":true,"authMethod":"claude.ai"}""", signIn))
        assertEquals("Signed in to the Anthropic Console (billed by use)", (claudeReadiness("""{"loggedIn":true,"authMethod":"console"}""", signIn) as AgentReadiness.Ready).detail)
        assertEquals(AgentReadiness.SignedOut(signIn, "Not signed in to an Anthropic account"), claudeReadiness("""{"loggedIn":false}""", signIn))
    }

    @Test fun claudeWordsItCannotReadNeverStopAStart() {
        assertIs<AgentReadiness.Ready>(claudeReadiness("Logged in as someone", signIn))
        assertIs<AgentReadiness.Ready>(claudeReadiness("""{"status":"ok"}""", signIn))
    }

    @Test fun anAgentWhoseToolIsMissingSaysWhereToGetIt() {
        val missing = File(dir, "absent").path
        val claude = assertIs<AgentReadiness.NotInstalled>(ClaudeAgent(command = listOf(missing), env = emptyMap()).readiness())
        assertEquals("Claude Code", claude.tool)
        assertEquals("https://code.claude.com/docs/en/setup", claude.page)
        assertEquals("OpenCode", assertIs<AgentReadiness.NotInstalled>(OpenCodeAgent(command = listOf(missing)).readiness()).tool)
        assertEquals("https://x.ai/cli", assertIs<AgentReadiness.NotInstalled>(GrokAgent(command = listOf(missing), env = emptyMap()).readiness()).page)
    }

    @Test fun claudeWithAnApiKeyIsReadyWithoutAskingIt() {
        val ready = ClaudeAgent(command = listOf(tool("claude").path), env = mapOf("ANTHROPIC_API_KEY" to "k")).readiness()
        assertEquals(AgentReadiness.Ready("Uses the API key in ANTHROPIC_API_KEY"), ready)
    }

    @Test fun grokIsSignedInOnceItHasSavedASignIn() {
        val grok = tool("grok")
        val credentials = File(dir, "auth.json")
        val signedOut = assertIs<AgentReadiness.SignedOut>(GrokAgent(listOf(grok.path), emptyMap(), credentials).readiness())
        assertEquals(listOf(grok.path, "login", "--oauth"), signedOut.signIn)
        credentials.writeText("{}")
        assertIs<AgentReadiness.Ready>(GrokAgent(listOf(grok.path), emptyMap(), credentials).readiness())
        assertIs<AgentReadiness.Ready>(GrokAgent(listOf(grok.path), mapOf("XAI_API_KEY" to "k"), File(dir, "none")).readiness())
    }

    private fun openCodeSaying(version: String) = OpenCodeAgent(command = fakeAgent(dir) { say(version) })

    @Test fun openCode2IsReadyAndSaysItsVersion() {
        assertEquals(AgentReadiness.Ready("OpenCode 2.3.2"), openCodeSaying("opencode v2.3.2").readiness())
    }

    /** npm's `opencode-ai` is OpenCode 1, which said "model not found" and sat at "Working…" on a Windows laptop. */
    @Test fun openCode1ReadsAsNeedingReplacingWithTheLineThatDoesIt() {
        val old = assertIs<AgentReadiness.NotInstalled>(openCodeSaying("1.19.6").readiness())
        assertEquals("1.19.6", old.installed)
        assertEquals("OpenCode 2", old.tool)
        assertEquals(installLine(OpenCodeAgent.UNIX_INSTALL, OpenCodeAgent.WINDOWS_REPLACE), old.installLine)
    }

    @Test fun openCode1DoesNotStartAndSaysWhy() {
        val agent = openCodeSaying("1.19.6")
        val conversation = loquilis.model.Conversation(id = "c", workspace_path = dir.path)
        val refused = kotlin.test.assertFailsWith<java.io.IOException> { agent.start(conversation, agent.parser("c", { _, _ -> error("unused") }), 1) }
        kotlin.test.assertTrue("OpenCode 1.19.6" in refused.message!! && "OpenCode 2" in refused.message!!, refused.message)
    }

    @Test fun openCodesVersionIsReadFromWhatItPrints() {
        assertEquals("2.3.2", OpenCodeAgent.readVersion("opencode v2.3.2\n"))
        assertEquals("1.19.6", OpenCodeAgent.readVersion("1.19.6"))
        assertEquals(null, OpenCodeAgent.readVersion("something else"))
        kotlin.test.assertTrue(OpenCodeAgent.isOpenCode2("2.6.6") && OpenCodeAgent.isOpenCode2("10.0.0"))
        kotlin.test.assertFalse(OpenCodeAgent.isOpenCode2("1.19.6"))
    }

    @Test fun windowsGetsTheNpmLineAndPowerShell() {
        assertEquals("npm install -g @opencode/cli --allow-scripts=@opencode/cli", installLine(OpenCodeAgent.UNIX_INSTALL, OpenCodeAgent.WINDOWS_INSTALL, os = "Windows 11"))
        assertEquals("PowerShell", terminalName("Windows 11"))
        assertEquals("Terminal", terminalName("Mac OS X"))
    }

    @Test fun theInstallLineIsTheOneForThisSystemsTerminal() {
        assertEquals("unix", installLine("unix", "ps", os = "Mac OS X"))
        assertEquals("ps", installLine("unix", "ps", os = "Windows 11"))
        assertEquals(null, installLine("unix", null, os = "Windows 11"))
    }
}
