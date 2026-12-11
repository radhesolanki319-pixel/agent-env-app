package com.agentenv.app.chat

import com.agentenv.app.config.AgentBackend
import com.agentenv.app.config.UserConfig
import com.agentenv.app.env.EnvPaths
import com.agentenv.app.runtime.OutputSanitizer
import com.agentenv.app.runtime.ProcessTree
import com.agentenv.app.runtime.ShellRunner
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class ChatAgentBridge(
    private val paths: EnvPaths,
) {
    private val runner = ShellRunner(paths)
    private val executor = Executors.newCachedThreadPool()

    @Volatile
    private var activeProcess: Process? = null

    // Session ids persist on disk so a conversation resumes after the app
    // process is killed / reopened (plan Phase 2), not only in-memory.
    private val hermesSessionFile = File(paths.agentEnvDir, "hermes-session-started")

    @Volatile
    private var hermesSessionStarted: Boolean = hermesSessionFile.isFile

    private fun readSession(file: File): String? =
        runCatching { file.readText().trim().takeIf { it.isNotBlank() } }.getOrNull()

    private fun markHermesSession() {
        hermesSessionStarted = true
        runCatching { paths.agentEnvDir.mkdirs(); hermesSessionFile.writeText("1") }
    }

    private fun clearHermesSession() {
        hermesSessionStarted = false
        runCatching { hermesSessionFile.delete() }
    }

    private fun looksLikeStaleResume(text: String): Boolean {
        val t = text.lowercase()
        return "resume" in t || "no conversation" in t ||
            "session not found" in t || "conversation not found" in t
    }

    private val stopRequested = AtomicBoolean(false)

    // Inactivity watchdog: a hung CLI (dead network, wedged provider)
    // must not leave the chat on "Thinking..." forever with only Stop
    // as an escape. If the agent prints nothing at all for this long,
    // kill it and surface a retryable error. Long tool runs still emit
    // stream-json events, so silence this long means genuinely stuck.
    private val inactivityLimitMs = 12 * 60 * 1000L

    private inner class Watchdog(private val process: Process) {
        val lastLineAt = AtomicLong(System.currentTimeMillis())
        val timedOut = AtomicBoolean(false)
        @Volatile var done = false

        fun start() {
            executor.execute {
                while (!done && process.isAlive) {
                    Thread.sleep(15_000)
                    if (!done && process.isAlive &&
                        System.currentTimeMillis() - lastLineAt.get() > inactivityLimitMs
                    ) {
                        timedOut.set(true)
                        // Whole tree: a surviving grandchild would
                        // keep the pipe (and the turn) wedged.
                        ProcessTree.killTree(process)
                        break
                    }
                }
            }
        }

        fun touch() = lastLineAt.set(System.currentTimeMillis())
        fun finish() { done = true }
    }

    private val timeoutError =
        "Agent 12 minute se bilkul chup tha (network/provider atka lagta hai), " +
            "isliye turn band kar diya. Dobara bhejne ke liye neeche tap karo."

    // True from send() until the turn's onDone, including the window
    // before the child process spawns. isRunning() used to check only
    // the process, so a Stop tap in that window looked like a fresh
    // send and could start a second overlapping turn.
    private val running = AtomicBoolean(false)

    fun isRunning(): Boolean = running.get()

    /** Register a freshly spawned turn process; honour a Stop that was
     *  tapped before the process existed. */
    private fun registerProcess(process: Process) {
        activeProcess = process
        if (stopRequested.get()) executor.execute { ProcessTree.killTree(process) }
    }

    fun stop() {
        stopRequested.set(true)
        val p = activeProcess
        if (p != null) {
            executor.execute { ProcessTree.killTree(p) }
        }
    }

    fun resetConversations() {
        clearHermesSession()
    }

    fun send(
        prompt: String,
        config: UserConfig,
        onChunk: (String) -> Unit,
        onStatus: (String) -> Unit = {},
        onDone: (finalText: String, error: String?) -> Unit,
    ) {
        // One turn at a time, enforced here (not only in the UI): a
        // double-tap / retry race must not spawn overlapping CLIs.
        if (!running.compareAndSet(false, true)) {
            onDone("", "Ek jawab abhi chal raha hai — pehle use pura hone do ya Stop dabao.")
            return
        }
        stopRequested.set(false)
        // Release `running` BEFORE onDone so a retry tap inside/just
        // after the done callback is not wrongly rejected as overlap;
        // doneOnce also guarantees onDone fires exactly once.
        val doneOnce = AtomicBoolean(false)
        val finish: (String, String?) -> Unit = { text, err ->
            if (doneOnce.compareAndSet(false, true)) {
                running.set(false)
                onDone(text, err)
            }
        }
        executor.execute {
            try {
                when (config.agent) {
                    AgentBackend.HERMES -> runHermes(prompt, config, onChunk, onStatus, finish, allowResumeRetry = true)
                    AgentBackend.SHELL -> runShell(prompt, config, onChunk, finish)
                }
            } catch (t: Throwable) {
                finish("", t.message ?: "Unexpected error")
            } finally {
                activeProcess = null
                running.set(false)
            }
        }
    }

    private fun runHermes(
        prompt: String,
        config: UserConfig,
        onChunk: (String) -> Unit,
        onStatus: (String) -> Unit,
        onDone: (String, String?) -> Unit,
        allowResumeRetry: Boolean,
    ) {
        val hermesBin = listOf(
            File(paths.homeDir, ".local/bin/hermes"),
            File(paths.prefixDir, "bin/hermes"),
        ).firstOrNull { it.exists() }
        if (hermesBin == null) {
            onDone("", "Hermes Agent abhi install nahi hua. Setup pura hone do ya Terminal dekho.")
            return
        }
        if (config.apiKey.isBlank()) {
            onDone("", "No API key configured. Open Settings to enter your API key.")
            return
        }

        val model = config.model.ifBlank { "qwen3-235b" }
        // -z = oneshot prompt, -c = continue last session (Hermes CLI).
        val continueFlag = if (hermesSessionStarted) " -c" else ""
        val cmd = "${q(hermesBin.absolutePath)} -z ${q(prompt)} -m ${q(model)}$continueFlag"
        val spec = runner.buildBashCommandSpec(cmd, config, paths.homeDir)
        val process = runner.startProcess(spec)
        registerProcess(process)
        val watchdog = Watchdog(process).also { it.start() }
        runCatching { process.outputStream.close() }
        onStatus("Hermes soch raha hai…")

        val accumulated = StringBuilder()
        val diagnostics = ArrayList<String>()
        BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
            while (true) {
                val rawLine = runCatching { reader.readLine() }.getOrNull() ?: break
                watchdog.touch()
                val clean = OutputSanitizer.cleanChunk(rawLine)
                if (clean.isBlank()) continue
                if (diagnostics.size < 50) diagnostics.add(clean)
                if (accumulated.isNotEmpty()) accumulated.append('\n')
                accumulated.append(clean)
                onChunk(accumulated.toString())
            }
        }

        val exitCode = runCatching { process.waitFor() }.getOrDefault(-1)
        watchdog.finish()
        if (stopRequested.get()) {
            val partial = accumulated.toString().trim()
            onDone(if (partial.isNotEmpty()) "$partial\n\n[Stopped]" else "[Stopped]", null)
            return
        }
        if (watchdog.timedOut.get()) {
            onDone(accumulated.toString().trim(), timeoutError)
            return
        }
        val finalText = accumulated.toString().trim()
        if (exitCode != 0 && finalText.isEmpty()) {
            val diag = diagnostics.takeLast(6).joinToString("\n").ifBlank {
                "Hermes exited with code $exitCode"
            }
            if (allowResumeRetry && hermesSessionStarted && looksLikeStaleResume(diag)) {
                clearHermesSession()
                runHermes(prompt, config, onChunk, onStatus, onDone, allowResumeRetry = false)
                return
            }
            onDone("", diag)
        } else {
            markHermesSession()
            onDone(finalText.ifBlank { "(No output)" }, null)
        }
    }

    // Clean one-line activity label for the chat status line — never raw
    // tool JSON or terminal text in chat (standing rule).
    private fun friendlyTool(name: String): String {
        val n = name.lowercase()
        return when {
            "read" in n || "view" in n || "cat" in n -> "File padh raha hai…"
            "write" in n || "edit" in n || "create" in n -> "File likh raha hai…"
            "bash" in n || "command" in n || "shell" in n || "exec" in n -> "Command chala raha hai…"
            "grep" in n || "search" in n || "find" in n || "glob" in n -> "Khoj raha hai…"
            "web" in n || "fetch" in n || "browser" in n -> "Web dekh raha hai…"
            "task" in n || "agent" in n -> "Helper agent chala raha hai…"
            else -> "Kaam kar raha hai…"
        }
    }

    private fun runShell(
        command: String,
        config: UserConfig,
        onChunk: (String) -> Unit,
        onDone: (String, String?) -> Unit,
    ) {
        val spec = runner.buildBashCommandSpec(command, config, paths.homeDir)
        val process = runner.startProcess(spec)
        registerProcess(process)
        val watchdog = Watchdog(process).also { it.start() }
        runCatching { process.outputStream.close() }

        // Cap shell output: `yes` / `cat` of a huge file must not OOM
        // the app or make every chunk copy megabytes. Keep reading
        // (so the pipe never blocks the child) but stop storing.
        val cap = 200_000
        var truncated = false
        val accumulated = StringBuilder()
        BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
            while (true) {
                val rawLine = runCatching { reader.readLine() }.getOrNull() ?: break
                watchdog.touch()
                if (accumulated.length >= cap) { truncated = true; continue }
                val clean = OutputSanitizer.cleanChunk(rawLine)
                if (accumulated.isNotEmpty()) accumulated.append('\n')
                accumulated.append(clean.take(cap - accumulated.length))
                onChunk(accumulated.toString())
            }
        }
        val code = process.waitFor()
        watchdog.finish()
        if (watchdog.timedOut.get() && !stopRequested.get()) {
            onDone(accumulated.toString().trim(), timeoutError)
            return
        }
        if (truncated) accumulated.append("\n…(output bahut lamba tha, kaat diya)")
        val text = accumulated.toString().trim()
        if (stopRequested.get()) {
            onDone(if (text.isNotEmpty()) "$text\n\n[Stopped]" else "[Stopped]", null)
        } else if (code != 0 && text.isEmpty()) {
            onDone("", "Command exited with code $code")
        } else {
            onDone(text.ifBlank { "(exit $code)" }, null)
        }
    }

    private fun q(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}
