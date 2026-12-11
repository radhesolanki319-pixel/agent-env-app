package com.agentenv.app.ui

import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.agentenv.app.AgentEnvApp
import com.agentenv.app.runtime.OutputSanitizer
import com.agentenv.app.runtime.PtyBridge
import com.agentenv.app.runtime.PtySession
import com.agentenv.app.runtime.ShellRunner
import java.io.InputStream
import java.io.OutputStream
import kotlin.concurrent.thread

class TerminalActivity : Activity() {
    private lateinit var app: AgentEnvApp
    private lateinit var runner: ShellRunner

    private lateinit var modeBadge: TextView
    private lateinit var outputView: TextView
    private lateinit var scrollView: ScrollView
    private lateinit var commandInput: EditText

    private val outputBuffer = StringBuilder()
    // Own command history (pipe mode has no shell history, and even PTY
    // history is invisible): Pichhla/Agla chips cycle submitted commands
    // back into the input box, newest last. Persisted across launches.
    private val commandHistory = ArrayList<String>()
    private var historyIndex = -1
    private var ptySession: PtySession? = null
    private var fallbackProcess: Process? = null
    private var stdinStream: OutputStream? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as AgentEnvApp
        runner = ShellRunner(app.paths)

        loadCommandHistory()
        setContentView(buildRootView())
        startShellSession()
        // One-tap flows (e.g. Settings -> Antigravity Sign-in) pass a command
        // to run as soon as the shell is up; user still does the login taps.
        intent.getStringExtra("run_command")?.takeIf { it.isNotBlank() }?.let { cmd ->
            window.decorView.postDelayed({ sendLine(cmd) }, 900)
        }
    }

    override fun onDestroy() {
        stopShellSession()
        super.onDestroy()
    }

    private fun buildRootView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiTheme.TERMINAL_BG)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        // Top toolbar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(UiTheme.SURFACE)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        val backBtn = makeChip("← Chat") { finish() }
        topBar.addView(backBtn)

        val title = TextView(this).apply {
            text = "Terminal"
            setTextColor(UiTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(Typeface.DEFAULT_BOLD)
        }
        val titleLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(10) }
        topBar.addView(title, titleLp)

        modeBadge = TextView(this).apply {
            text = if (PtyBridge.available) "PTY" else "PIPE"
            setTextColor(UiTheme.SUCCESS)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }
        topBar.addView(modeBadge)
        topBar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        topBar.addView(makeChip("Clear") {
            outputBuffer.clear()
            outputView.text = ""
        })

        val restartBtn = makeChip("Restart") {
            stopShellSession()
            startShellSession()
        }
        val rLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(6) }
        topBar.addView(restartBtn, rLp)

        root.addView(topBar)

        // Output console
        scrollView = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(UiTheme.TERMINAL_BG)
        }
        outputView = TextView(this).apply {
            setTextColor(UiTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        scrollView.addView(outputView)
        root.addView(scrollView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Quick helper bar (scrollable sideways: phone keyboards have no
        // Esc / arrow / Ctrl keys, and agy login + apt prompts need them)
        val quickBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(UiTheme.SURFACE)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        quickBar.addView(makeChip("Ctrl+C") { sendCtrlC() })
        quickBar.addView(makeChip("Esc") { sendRaw("\u001B") }, spacedLp())
        quickBar.addView(makeChip("↑") { sendRaw("\u001B[A") }, spacedLp())
        quickBar.addView(makeChip("↓") { sendRaw("\u001B[B") }, spacedLp())
        quickBar.addView(makeChip("Tab") { sendRaw("\t") }, spacedLp())
        quickBar.addView(makeChip("Ctrl+D") { sendRaw("\u0004") }, spacedLp())
        quickBar.addView(makeChip("Health") { sendLine("which bash node npm claude agy dpkg; claude --version 2>&1; agy --version 2>&1") }, spacedLp())
        quickBar.addView(makeChip("Crash Log") { sendLine("cat \"\$HOME/.agentenv/logs/last-crash.txt\" 2>/dev/null || echo no-crash-recorded") }, spacedLp())
        quickBar.addView(makeChip("Setup Log") { sendLine("tail -n 40 \"\$HOME/.agentenv/logs/setup.log\"") }, spacedLp())
        quickBar.addView(makeChip("Pichhla") { stepHistory(-1) }, spacedLp())
        quickBar.addView(makeChip("Agla") { stepHistory(1) }, spacedLp())
        quickBar.addView(makeChip("Copy") { copyOutput() }, spacedLp())
        val quickScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(UiTheme.SURFACE)
            addView(quickBar)
        }
        root.addView(quickScroll)

        // Command input bar
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(UiTheme.SURFACE_ALT)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }

        val promptLabel = TextView(this).apply {
            text = "$ "
            setTextColor(UiTheme.ACCENT)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        inputRow.addView(promptLabel)

        commandInput = EditText(this).apply {
            hint = "Enter shell command..."
            setHintTextColor(UiTheme.TEXT_SECONDARY)
            setTextColor(UiTheme.TEXT_PRIMARY)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = null
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitCommand()
                    true
                } else {
                    false
                }
            }
        }
        inputRow.addView(commandInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val runBtn = Button(this).apply {
            text = "Run"
            isAllCaps = false
            setTextColor(UiTheme.TEXT_PRIMARY)
            background = UiTheme.roundedBox(this@TerminalActivity, UiTheme.USER_BUBBLE, 10)
            setOnClickListener { submitCommand() }
        }
        inputRow.addView(runBtn)

        root.addView(inputRow)
        return root
    }

    private fun spacedLp(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { marginStart = dp(6) }

    private fun makeChip(label: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            setTextColor(UiTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            background = UiTheme.roundedBox(this@TerminalActivity, UiTheme.SURFACE_ALT, 8, UiTheme.BORDER)
            setPadding(dp(9), dp(5), dp(9), dp(5))
            setOnClickListener { onClick() }
        }

    private fun startShellSession() {
        val config = app.settings.load()
        val spec = runner.buildInteractiveShellSpec(config, app.paths.homeDir)
        appendOutput("[Starting ${spec.executable} in ${app.paths.prefixDir.absolutePath}]\n")

        if (PtyBridge.available) {
            runCatching {
                val pty = PtySession.start(spec.executable, spec.argv, spec.env, spec.cwd, rows = 36, cols = 80)
                ptySession = pty
                modeBadge.text = "PTY"
                modeBadge.setTextColor(UiTheme.SUCCESS)
                startReaderThread(pty.input) {
                    val code = pty.waitFor()
                    appendOutput("\n[Shell exited with code $code]\n")
                }
                return
            }.onFailure { err ->
                appendOutput("[PTY fallback: ${err.message}]\n")
            }
        }

        modeBadge.text = "PIPE"
        modeBadge.setTextColor(UiTheme.WARN)
        val proc = runner.startProcess(spec)
        fallbackProcess = proc
        stdinStream = proc.outputStream
        startReaderThread(proc.inputStream) {
            val code = proc.waitFor()
            appendOutput("\n[Shell exited with code $code]\n")
        }
    }

    private fun startReaderThread(stream: InputStream, onEof: () -> Unit) {
        thread(isDaemon = true, name = "term-reader") {
            val buf = ByteArray(8192)
            try {
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    if (n > 0) {
                        val text = OutputSanitizer.cleanChunk(String(buf, 0, n, Charsets.UTF_8))
                        appendOutput(text)
                    }
                }
            } catch (_: Throwable) {
            }
            onEof()
        }
    }

    private fun stopShellSession() {
        ptySession?.let {
            it.kill()
            it.close()
        }
        ptySession = null
        fallbackProcess?.destroyForcibly()
        fallbackProcess = null
        stdinStream = null
    }

    private fun submitCommand() {
        val cmd = commandInput.text.toString()
        commandInput.setText("")
        val trimmed = cmd.trim()
        if (trimmed.isNotEmpty() && commandHistory.lastOrNull() != trimmed) {
            commandHistory.add(trimmed)
            while (commandHistory.size > 100) commandHistory.removeAt(0)
            saveCommandHistory()
        }
        historyIndex = -1
        sendLine(cmd)
    }

    private fun stepHistory(delta: Int) {
        if (commandHistory.isEmpty()) return
        historyIndex = when {
            historyIndex < 0 && delta < 0 -> commandHistory.lastIndex
            historyIndex < 0 -> return
            historyIndex + delta > commandHistory.lastIndex -> -1
            else -> (historyIndex + delta).coerceAtLeast(0)
        }
        if (historyIndex < 0) {
            commandInput.setText("")
            return
        }
        commandInput.setText(commandHistory[historyIndex])
        commandInput.setSelection(commandInput.text.length)
    }

    private fun copyOutput() {
        val text = outputBuffer.toString().takeLast(20_000)
        if (text.isBlank()) return
        val clipboard = getSystemService(android.content.ClipboardManager::class.java)
        if (clipboard == null) {
            android.widget.Toast.makeText(this, "Copy nahi ho paya", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("terminal", text))
        android.widget.Toast.makeText(this, "Terminal output copy ho gaya", android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun historyFile() = java.io.File(app.paths.agentEnvDir, "terminal_history.txt")

    private fun loadCommandHistory() {
        runCatching {
            val f = historyFile()
            if (f.isFile) commandHistory.addAll(
                f.readLines().filter { it.isNotBlank() }.takeLast(100)
                    .map { unescapeHistory(it) }
            )
        }
    }

    private fun unescapeHistory(line: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < line.length) {
            if (line[i] == '\\' && i + 1 < line.length) {
                when (line[i + 1]) {
                    'n' -> { out.append('\n'); i += 2 }
                    '\\' -> { out.append('\\'); i += 2 }
                    else -> { out.append(line[i]); i++ }
                }
            } else {
                out.append(line[i]); i++
            }
        }
        return out.toString()
    }

    private fun saveCommandHistory() {
        runCatching {
            app.paths.agentEnvDir.mkdirs()
            val encoded = commandHistory.joinToString("\n") {
                it.replace("\\", "\\\\").replace("\n", "\\n")
            }
            val tmp = java.io.File(app.paths.agentEnvDir, "terminal_history.txt.tmp")
            tmp.writeText(encoded)
            if (!tmp.renameTo(historyFile())) {
                historyFile().writeText(encoded)
                tmp.delete()
            }
        }
    }

    private fun sendLine(line: String) {
        if (ptySession == null && fallbackProcess == null) return
        if (ptySession == null) {
            appendOutput("$ $line\n")
        }
        sendRaw(line + "\n")
    }

    private fun sendRaw(text: String) {
        val pty = ptySession
        if (pty != null) {
            thread(isDaemon = true) { pty.writeText(text) }
            return
        }
        val out = stdinStream ?: return
        thread(isDaemon = true) {
            runCatching {
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
            }
        }
    }

    private fun sendCtrlC() {
        val pty = ptySession
        if (pty != null) {
            thread(isDaemon = true) { pty.sendInterrupt() }
        } else {
            stopShellSession()
            startShellSession()
        }
    }

    private fun appendOutput(text: String) {
        if (text.isEmpty()) return
        runOnUiThread {
            outputBuffer.append(text)
            if (outputBuffer.length > 60_000) {
                outputBuffer.delete(0, outputBuffer.length - 45_000)
            }
            outputView.text = outputBuffer.toString()
            scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun dp(v: Int): Int = UiTheme.dp(this, v)
}
