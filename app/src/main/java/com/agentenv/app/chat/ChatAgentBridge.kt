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
    private val claudeSessionFile = File(paths.agentEnvDir, "claude-session-id")
    private val agySessionFile = File(paths.agentEnvDir, "agy-conversation-id")

    @Volatile
    private var claudeSessionId: String? = readSession(claudeSessionFile)

    @Volatile
    private var agyConversationId: String? = readSession(agySessionFile)

    private fun readSession(file: File): String? =
        runCatching { file.readText().trim().takeIf { it.isNotBlank() } }.getOrNull()

    private fun saveClaudeSession(id: String) {
        claudeSessionId = id
        runCatching { paths.agentEnvDir.mkdirs(); claudeSessionFile.writeText(id) }
    }

    private fun saveAgySession(id: String) {
        agyConversationId = id
        runCatching { paths.agentEnvDir.mkdirs(); agySessionFile.writeText(id) }
    }

    private fun clearClaudeSession() {
        claudeSessionId = null
        runCatching { claudeSessionFile.delete() }
    }

    private fun clearAgySession() {
        agyConversationId = null
        runCatching { agySessionFile.delete() }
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
        clearClaudeSession()
        clearAgySession()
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
                    AgentBackend.CLAUDE -> runClaude(prompt, config, onChunk, onStatus, finish, allowResumeRetry = true)
                    AgentBackend.AGY -> runAgy(prompt, config, onChunk, onStatus, finish, allowResumeRetry = true)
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

    private fun runClaude(
        prompt: String,
        config: UserConfig,
        onChunk: (String) -> Unit,
        onStatus: (String) -> Unit,
        onDone: (String, String?) -> Unit,
        allowResumeRetry: Boolean,
    ) {
        val cliJs = File(paths.prefixDir, "lib/node_modules/@anthropic-ai/claude-code/cli.js")
        val claudeBin = File(paths.prefixDir, "bin/claude")
        if (!cliJs.exists() && !claudeBin.exists()) {
            onDone("", "Claude Code is not installed yet. Wait for setup to finish or check Terminal.")
            return
        }
        if (config.apiKey.isBlank()) {
            onDone("", "No API key configured. Open Settings to enter your API key.")
            return
        }

        val model = config.model.ifBlank { "qwen3-235b" }
        val resumeFlag = claudeSessionId?.let { " --resume ${q(it)}" } ?: ""
        val permFlag = " --permission-mode ${config.permissionMode.cliValue}"
        val claudeCmd = if (cliJs.exists()) {
            "node ${q(cliJs.absolutePath)} -p ${q(prompt)} --output-format stream-json --include-partial-messages --verbose --model ${q(model)}$permFlag$resumeFlag"
        } else {
            "claude -p ${q(prompt)} --output-format stream-json --include-partial-messages --verbose --model ${q(model)}$permFlag$resumeFlag"
        }

        val spec = runner.buildBashCommandSpec(claudeCmd, config, paths.homeDir)
        val process = runner.startProcess(spec)
        registerProcess(process)
        val watchdog = Watchdog(process).also { it.start() }
        runCatching { process.outputStream.close() }

        val accumulated = StringBuilder()
        val nonJsonDiagnostics = ArrayList<String>()
        var streamError: String? = null

        BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
            while (true) {
                val rawLine = runCatching { reader.readLine() }.getOrNull() ?: break
                watchdog.touch()
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                if (!line.startsWith("{")) {
                    val clean = OutputSanitizer.cleanLine(line)
                    if (clean.isNotEmpty()) {
                        if (nonJsonDiagnostics.size < 50) nonJsonDiagnostics.add(clean)
                    }
                    continue
                }

                val json = runCatching { JSONObject(line) }.getOrNull() ?: continue
                val type = json.optString("type")
                when (type) {
                    "system" -> {
                        val sid = json.optString("session_id")
                        if (sid.isNotBlank()) saveClaudeSession(sid)
                    }
                    "stream_event" -> {
                        val ev = json.optJSONObject("event")
                        if (ev?.optString("type") == "content_block_start") {
                            val block = ev.optJSONObject("content_block")
                            if (block?.optString("type") == "tool_use") {
                                onStatus(friendlyTool(block.optString("name")))
                            }
                        }
                        val delta = ev?.optJSONObject("delta")
                        if (delta?.optString("type") == "text_delta") {
                            val chunk = OutputSanitizer.cleanChunk(delta.optString("text"))
                            if (chunk.isNotEmpty()) {
                                accumulated.append(chunk)
                                onChunk(accumulated.toString())
                            }
                        }
                    }
                    "assistant" -> {
                        val msgObj = json.optJSONObject("message")
                        val content = msgObj?.optJSONArray("content")
                        if (content != null && accumulated.isEmpty()) {
                            for (i in 0 until content.length()) {
                                val block = content.optJSONObject(i) ?: continue
                                if (block.optString("type") == "tool_use") {
                                    onStatus(friendlyTool(block.optString("name")))
                                }
                                if (block.optString("type") == "text") {
                                    val text = OutputSanitizer.cleanChunk(block.optString("text"))
                                    if (text.isNotEmpty()) {
                                        accumulated.append(text)
                                        onChunk(accumulated.toString())
                                    }
                                }
                            }
                        }
                    }
                    "result" -> {
                        val sid = json.optString("session_id")
                        if (sid.isNotBlank()) saveClaudeSession(sid)
                        val isErr = json.optBoolean("is_error", false)
                        val resText = OutputSanitizer.cleanChunk(json.optString("result"))
                        if (isErr) {
                            streamError = resText.ifBlank { "Claude Code returned an error." }
                        } else if (resText.isNotBlank() && accumulated.isEmpty()) {
                            accumulated.append(resText)
                            onChunk(accumulated.toString())
                        }
                    }
                }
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
        if (streamError != null) {
            if (allowResumeRetry && accumulated.isEmpty() && looksLikeStaleResume(streamError!!)) {
                clearClaudeSession()
                runClaude(prompt, config, onChunk, onStatus, onDone, allowResumeRetry = false)
                return
            }
            onDone(accumulated.toString().trim(), streamError)
            return
        }
        val finalText = accumulated.toString().trim()
        if (exitCode != 0 && finalText.isEmpty()) {
            val diag = nonJsonDiagnostics.takeLast(6).joinToString("\n").ifBlank {
                "Claude Code exited with code $exitCode"
            }
            if (allowResumeRetry && looksLikeStaleResume(diag)) {
                clearClaudeSession()
                runClaude(prompt, config, onChunk, onStatus, onDone, allowResumeRetry = false)
                return
            }
            onDone("", diag)
        } else {
            onDone(finalText.ifBlank { "(No output)" }, null)
        }
    }

    private fun runAgy(
        prompt: String,
        config: UserConfig,
        onChunk: (String) -> Unit,
        onStatus: (String) -> Unit,
        onDone: (String, String?) -> Unit,
        allowResumeRetry: Boolean,
    ) {
        val agyBin = File(paths.homeDir, ".local/bin/agy")
        if (!agyBin.exists()) {
            onDone("", "Antigravity CLI (agy) is not installed yet. Wait for setup or check Terminal.")
            return
        }

        val resumeArg = agyConversationId?.let { " --resume ${q(it)}" } ?: ""
        val cmd = "${q(agyBin.absolutePath)} --input-format stream-json --output-format stream-json --print-timeout 5m --dangerously-skip-permissions$resumeArg"
        val spec = runner.buildBashCommandSpec(cmd, config, paths.homeDir)
        val process = runner.startProcess(spec)
        registerProcess(process)
        val watchdog = Watchdog(process).also { it.start() }

        val requestLine = JSONObject()
            .put("event", "user")
            .put("message", JSONObject().put("content", prompt))
            .toString() + "\n"
        runCatching {
            process.outputStream.write(requestLine.toByteArray(Charsets.UTF_8))
            process.outputStream.flush()
            process.outputStream.close()
        }

        val accumulated = StringBuilder()
        val nonJsonDiagnostics = ArrayList<String>()
        var streamError: String? = null
        var sawSuccess = false

        BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
            while (true) {
                val rawLine = runCatching { reader.readLine() }.getOrNull() ?: break
                watchdog.touch()
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                if (!line.startsWith("{")) {
                    val clean = OutputSanitizer.cleanLine(line)
                    if (clean.isNotEmpty()) if (nonJsonDiagnostics.size < 50) nonJsonDiagnostics.add(clean)
                    continue
                }
                val root = runCatching { JSONObject(line) }.getOrNull() ?: continue
                when (root.optString("event")) {
                    "init" -> {
                        val cid = root.optString("conversation_id")
                        if (cid.isNotBlank()) saveAgySession(cid)
                    }
                    "step_update" -> {
                        val step = root.optJSONObject("step_update") ?: continue
                        val stepType = step.optString("step_type")
                        if (stepType.contains("tool", true) || stepType.contains("command", true)) {
                            val toolName = step.optString("tool_name").ifBlank {
                                step.optJSONObject("tool_info")?.optString("name").orEmpty()
                            }
                            if (toolName.isNotBlank() && step.optString("state") != "DONE") {
                                onStatus(friendlyTool(toolName))
                            }
                        }
                        val delta = OutputSanitizer.cleanChunk(step.optString("text_delta"))
                        if (delta.isNotEmpty()) {
                            accumulated.append(delta)
                            onChunk(accumulated.toString())
                        }
                    }
                    "result" -> {
                        val result = root.optJSONObject("result") ?: root
                        val cid = result.optString("conversation_id")
                        if (cid.isNotBlank()) saveAgySession(cid)
                        val status = result.optString("status", "")
                        if (status.equals("SUCCESS", ignoreCase = true)) {
                            sawSuccess = true
                            val resp = OutputSanitizer.cleanChunk(result.optString("response"))
                            if (resp.isNotBlank() && accumulated.isEmpty()) {
                                accumulated.append(resp)
                                onChunk(accumulated.toString())
                            }
                            ProcessTree.killTree(process)
                            break
                        } else {
                            streamError = OutputSanitizer.cleanLine(
                                result.optString("error").ifBlank { "Antigravity returned status: $status" }
                            )
                            ProcessTree.killTree(process)
                            break
                        }
                    }
                }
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
        if (streamError != null) {
            if (allowResumeRetry && accumulated.isEmpty() && looksLikeStaleResume(streamError!!)) {
                clearAgySession()
                runAgy(prompt, config, onChunk, onStatus, onDone, allowResumeRetry = false)
                return
            }
            onDone(accumulated.toString().trim(), agyErrorText(streamError!!))
            return
        }
        val finalText = accumulated.toString().trim()
        if (finalText.isEmpty() && exitCode != 0 && !sawSuccess) {
            val diag = nonJsonDiagnostics.takeLast(6).joinToString("\n").ifBlank {
                "Antigravity exited with code $exitCode"
            }
            if (allowResumeRetry && looksLikeStaleResume(diag)) {
                clearAgySession()
                runAgy(prompt, config, onChunk, onStatus, onDone, allowResumeRetry = false)
                return
            }
            onDone("", agyErrorText(diag))
        } else {
            onDone(finalText.ifBlank { "(No output)" }, null)
        }
    }

    // Antigravity needs a one-time Google sign-in (agy login) that only the
    // user can do; turn a raw auth failure into that exact next step.
    private fun agyErrorText(raw: String): String {
        val t = raw.lowercase()
        val authLike = listOf(
            "sign in", "login", "log in", "unauthorized", "unauthenticated",
            "credential", "oauth", "authentication",
        ).any { it in t }
        return if (authLike) {
            "Antigravity sign-in needed. Settings me 'Antigravity Sign-in' dabao, " +
                "browser me Google login pura karo, phir yahan dobara bhejo.\n\n($raw)"
        } else raw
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
