package loquilis.agents

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Finds an agent's command the way the person's terminal would, and starts it with that terminal's `PATH`.
 *
 * An app opened from the Finder gets macOS's bare `PATH` (`/usr/bin:/bin:/usr/sbin:/sbin`). The agents are rarely
 * there: `claude` is often under `~/.local/bin` or a Node version manager's folder, `grok` under `~/.grok/bin`,
 * `opencode` under Homebrew's. Started from a terminal, the console inherits the terminal's `PATH` and finds them,
 * so only a packaged app shows the difference. So the search is: the `PATH` this process was given, then the login
 * shell's (read once, with a time limit), then the folders the agents' own installers use. A child process gets the
 * same search as its `PATH`, which `claude` needs to find `node` when it is installed through npm.
 */
public object CommandPath {
    private val home: File = File(System.getProperty("user.home"))
    private val windows: Boolean = System.getProperty("os.name").startsWith("Windows")

    /** The folders searched, in order, without repeats. Read once, on first use. */
    public val search: List<File> by lazy { build(System.getenv("PATH"), loginShellPath(), home, System.getenv("APPDATA").takeIf { windows }) }

    /**
     * [name] as a file to run: itself when it is a path, otherwise the first match in [path]. Null when none.
     *
     * On Windows only names with a program's ending are tried, as Windows itself does: every file there reads as
     * executable, and `npm install -g` puts an extensionless sh script (`opencode`) beside `opencode.cmd`, which
     * Windows cannot start (CreateProcess error 193).
     */
    public fun find(name: String, path: List<File> = search, onWindows: Boolean = windows): File? {
        if (name.contains('/') || name.contains('\\')) return File(name).takeIf { it.canExecute() }
        val names = when {
            !onWindows -> listOf(name)
            WINDOWS_ENDINGS.any { name.endsWith(it, ignoreCase = true) } -> listOf(name)
            else -> WINDOWS_ENDINGS.map { name + it }
        }
        return path.firstNotNullOfOrNull { dir -> names.map { File(dir, it) }.firstOrNull { it.isFile && it.canExecute() } }
    }

    /**
     * A [ProcessBuilder] for [commandLine], its command found by [find] and its `PATH` the [search]. A command not
     * found is left as written, so the failure to start says its name.
     */
    public fun process(commandLine: List<String>): ProcessBuilder {
        val resolved = listOf(find(commandLine.first())?.path ?: commandLine.first()) + commandLine.drop(1)
        return ProcessBuilder(resolved).apply { environment()[pathKey(environment())] = search.joinToString(File.pathSeparator) }
    }

    /**
     * What [commandLine] prints, when it ends within [seconds] with exit status 0; null otherwise. For an agent's
     * own status command, such as `claude auth status`.
     */
    public fun output(commandLine: List<String>, seconds: Long = 15): String? {
        val out = File.createTempFile("loquilis-command", ".txt")
        return try {
            val process = process(commandLine)
                .redirectOutput(out)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .redirectInput(ProcessBuilder.Redirect.from(nullDevice()))
                .start()
            if (!process.waitFor(seconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                null
            } else if (process.exitValue() != 0) null else out.readText()
        } catch (_: java.io.IOException) {
            null
        } finally {
            out.delete()
        }
    }

    /**
     * The search: [given], then [login], then the installers' folders under [home], each folder once. Node version
     * managers' folders come newest version first. On Windows, [appData] adds npm's global folder, where
     * `npm install -g` puts `claude.cmd` and `opencode.cmd`.
     */
    internal fun build(given: String?, login: String?, home: File, appData: String? = null): List<File> {
        val split = { path: String? -> path.orEmpty().split(File.pathSeparator).filter(String::isNotBlank).map(::File) }
        val nvm = File(home, ".nvm/versions/node").listFiles().orEmpty().sortedByDescending { it.name }.map { File(it, "bin") }
        val installers = listOf(".local/bin", ".claude/local", ".grok/bin", ".opencode/bin", ".bun/bin", ".npm-global/bin").map { File(home, it) }
        val system = listOf("/opt/homebrew/bin", "/usr/local/bin", "/usr/bin", "/bin").map(::File)
        val npmOnWindows = listOfNotNull(appData?.let { File(it, "npm") })
        return (split(given) + split(login) + installers + npmOnWindows + nvm + system).distinctBy { it.path }
    }

    /**
     * The login shell's `PATH`, as a terminal would set it, or null on Windows or when the shell does not answer in
     * time. Interactive too (`-i`), since many people set `PATH` in `.zshrc`. Whatever else their startup files print
     * is skipped by looking for a marker around the answer.
     */
    internal fun loginShellPath(shell: String? = System.getenv("SHELL")): String? {
        if (windows) return null
        val out = File.createTempFile("loquilis-path", ".txt")
        return try {
            val process = ProcessBuilder(shell?.ifBlank { null } ?: listOf("/bin/zsh", "/bin/bash", "/bin/sh").first { File(it).exists() }, "-ilc", "printf '\\n$MARK%s$MARK\\n' \"\$PATH\"")
                .redirectOutput(out)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .redirectInput(ProcessBuilder.Redirect.from(nullDevice()))
                .start()
            if (!process.waitFor(LOGIN_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return null
            }
            out.readText().substringAfter(MARK, "").substringBefore(MARK, "").ifBlank { null }
        } catch (_: java.io.IOException) {
            null
        } finally {
            out.delete()
        }
    }

    /** The environment's key for `PATH`, which Windows spells as it likes (`Path`). */
    private fun pathKey(environment: Map<String, String>): String = environment.keys.firstOrNull { it.equals("PATH", ignoreCase = true) } ?: "PATH"

    private fun nullDevice(): File = File(if (windows) "NUL" else "/dev/null")

    private val WINDOWS_ENDINGS = listOf(".exe", ".cmd", ".bat", ".com")
    private const val MARK = "__LOQUILIS_PATH__"
    private const val LOGIN_SECONDS = 5L
}
