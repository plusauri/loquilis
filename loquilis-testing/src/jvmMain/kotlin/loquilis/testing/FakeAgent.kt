package loquilis.testing

import java.io.BufferedReader
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.PrintStream
import kotlin.system.exitProcess

/**
 * A stand-in for an agent's command line, so a test can run a real process on every system. It was a `sh` script
 * once, which left Windows untested. A test writes what the agent does with [fakeAgent]; this program reads those
 * steps from the file named first on its command line, and takes the rest of its command line as the agent's
 * arguments, which [FakeScript.recordArgs] can keep.
 *
 * Steps, one a line, a verb then a tab then its argument:
 * - `say` and `err` write a line to standard output or standard error, and `note` appends one to a file (its
 *   argument the file, a tab, the line). In each, `{n}` is the count of lines read so far (from where `count`
 *   started it), `{line}` the last line read, `{args}` the arguments and `{env:NAME}` that variable.
 * - `read` reads a line, and `hang` reads until standard input closes. Input closing ends the program, with 0.
 * - `keep` appends the last line read to a file; `args` writes the arguments, space-separated, to one (`args+` appends).
 * - `cat` writes a file to standard output as it is; `play` writes a file's lines one at a time, a pause apart (its
 *   argument the milliseconds, a tab, the file).
 * - `sleep` waits that many milliseconds, `exit` ends with that code, `count` sets where `{n}` starts.
 * - `each` … `end` repeats its steps for every line read until input closes.
 * - `if` … `else` … `end` runs the first part when the last line read holds the argument, else the second.
 */
public object FakeAgent {
    @JvmStatic
    public fun main(args: Array<String>) {
        val steps = parse(File(args[0]).readLines(Charsets.UTF_8).filter(String::isNotEmpty).iterator(), stopAt = emptySet()).first
        Run(args.drop(1)).steps(steps)
        out.flush()
        exitProcess(0)
    }

    // UTF-8 whatever the system's own, as the real agents write.
    private val out = PrintStream(FileOutputStream(FileDescriptor.out), true, Charsets.UTF_8)
    private val err = PrintStream(FileOutputStream(FileDescriptor.err), true, Charsets.UTF_8)

    private sealed interface Step {
        data class Do(val verb: String, val arg: String) : Step
        data class Each(val body: List<Step>) : Step
        data class If(val holds: String, val then: List<Step>, val otherwise: List<Step>) : Step
    }

    /** The steps up to one of [stopAt], and which one ended them (null at the end of the file). */
    private fun parse(lines: Iterator<String>, stopAt: Set<String>): Pair<List<Step>, String?> {
        val steps = mutableListOf<Step>()
        while (lines.hasNext()) {
            val line = lines.next()
            val verb = line.substringBefore('\t')
            val arg = line.substringAfter('\t', "")
            if (verb in stopAt) return steps to verb
            steps += when (verb) {
                "each" -> Step.Each(parse(lines, setOf("end")).first)
                "if" -> {
                    val (then, ended) = parse(lines, setOf("else", "end"))
                    Step.If(arg, then, if (ended == "else") parse(lines, setOf("end")).first else emptyList())
                }
                else -> Step.Do(verb, arg)
            }
        }
        return steps to null
    }

    private class InputClosed : RuntimeException()

    private class Run(private val arguments: List<String>) {
        private val input = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
        private var line = ""
        private var n = 0

        fun steps(steps: List<Step>) {
            try {
                run(steps)
            } catch (_: InputClosed) {
            }
        }

        private fun read(): String {
            val next = input.readLine() ?: throw InputClosed()
            n++
            return next.also { line = it }
        }

        private fun words(text: String) = text.replace("{n}", n.toString()).replace("{line}", line)
            .replace("{args}", arguments.joinToString(" "))
            .replace(Regex("""\{env:(\w+)}""")) { System.getenv(it.groupValues[1]).orEmpty() }

        private fun run(steps: List<Step>) {
            for (step in steps) when (step) {
                is Step.Each -> while (true) {
                    read()
                    run(step.body)
                }
                is Step.If -> run(if (step.holds in line) step.then else step.otherwise)
                is Step.Do -> when (step.verb) {
                    "say" -> out.println(words(step.arg))
                    "err" -> err.println(words(step.arg))
                    "read" -> read()
                    "hang" -> while (true) read()
                    "keep" -> File(step.arg).appendText(line + "\n", Charsets.UTF_8)
                    "note" -> File(step.arg.substringBefore('\t')).appendText(words(step.arg.substringAfter('\t')) + "\n", Charsets.UTF_8)
                    "args" -> File(step.arg).writeText(arguments.joinToString(" ") + "\n", Charsets.UTF_8)
                    "args+" -> File(step.arg).appendText(arguments.joinToString(" ") + "\n", Charsets.UTF_8)
                    "sleep" -> Thread.sleep(step.arg.toLong())
                    "cat" -> out.println(File(step.arg).readText(Charsets.UTF_8))
                    "play" -> {
                        val pause = step.arg.substringBefore('\t').toLong()
                        File(step.arg.substringAfter('\t')).readLines(Charsets.UTF_8).forEach {
                            out.println(it)
                            Thread.sleep(pause)
                        }
                    }
                    "count" -> n = step.arg.toInt()
                    "exit" -> {
                        out.flush()
                        err.flush()
                        exitProcess(step.arg.toInt())
                    }
                    else -> error("unknown step ${step.verb}")
                }
            }
        }
    }
}

/** What a [FakeAgent] does, written in order. Each call is one step of the ones [FakeAgent] lists. */
public class FakeScript internal constructor() {
    internal val lines = mutableListOf<String>()

    private fun step(verb: String, arg: String = "") {
        require('\n' !in arg && '\r' !in arg) { "a step is one line: $arg" }
        lines += if (arg.isEmpty()) verb else "$verb\t$arg"
    }

    /** Writes [line] to standard output. `{n}` and `{line}` stand for the count of lines read and the last one. */
    public fun say(line: String): Unit = step("say", line)

    public fun err(line: String): Unit = step("err", line)

    public fun read(): Unit = step("read")

    /** Reads until standard input closes, as an agent waiting for a message that never comes. */
    public fun hang(): Unit = step("hang")

    /** Appends [line] to [file], with the same stand-ins as [say]. */
    public fun note(file: File, line: String): Unit = step("note", "${file.path}\t$line")

    /** Appends the last line read to [file]. */
    public fun keep(file: File): Unit = step("keep", file.path)

    /** Writes the agent's arguments to [file], or adds them as a line when [append]. */
    public fun recordArgs(file: File, append: Boolean = false): Unit = step(if (append) "args+" else "args", file.path)

    public fun sleep(millis: Long): Unit = step("sleep", millis.toString())

    /** Writes [file] to standard output as it is, then a line break. */
    public fun printFile(file: File): Unit = step("cat", file.path)

    /** Writes [file]'s lines one at a time, [millis] apart, as an agent streaming a reply. */
    public fun playLines(file: File, millis: Long): Unit = step("play", "$millis\t${file.path}")

    public fun exit(code: Int): Unit = step("exit", code.toString())

    /** Where `{n}` starts counting. */
    public fun count(from: Int): Unit = step("count", from.toString())

    /** Repeats [body] for each line read, until input closes. */
    public fun eachLine(body: FakeScript.() -> Unit) {
        step("each")
        body()
        step("end")
    }

    /** Runs [then] when the last line read holds [text], else [otherwise]. */
    public fun ifLineHolds(text: String, then: FakeScript.() -> Unit, otherwise: FakeScript.() -> Unit = {}) {
        step("if", text)
        then()
        step("else")
        otherwise()
        step("end")
    }
}

/**
 * A command line that runs [FakeAgent] with the steps [script] writes, kept in a file in [dir]: this JVM's own `java`
 * on this test's class path, so it runs wherever the test does.
 */
public fun fakeAgent(dir: File, script: FakeScript.() -> Unit): List<String> {
    val steps = File.createTempFile("fake-agent", ".steps", dir)
    steps.writeText(FakeScript().apply(script).lines.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
    val java = File(System.getProperty("java.home"), "bin/" + if (File.separatorChar == '\\') "java.exe" else "java")
    // Started for a moment, many times a run: the quick compiler and the shared class archive keep each start short.
    return listOf(
        java.path, "-XX:TieredStopAtLevel=1", "-Xshare:auto",
        "-cp", System.getProperty("java.class.path"),
        FakeAgent::class.java.name, steps.path,
    )
}
