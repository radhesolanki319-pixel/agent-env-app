package com.agentenv.app.ui

import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.agentenv.app.AgentEnvApp
import com.agentenv.app.config.AgentBackend
import com.agentenv.app.config.PermissionMode
import com.agentenv.app.config.ProviderPreset
import com.agentenv.app.env.UpdateChecker
import com.agentenv.app.config.UserConfig
import com.agentenv.app.runtime.OutputSanitizer
import com.agentenv.app.runtime.ShellRunner
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

class SettingsActivity : Activity() {
    private lateinit var app: AgentEnvApp

    private lateinit var agentSpinner: Spinner
    private lateinit var permissionSpinner: Spinner
    private lateinit var updateBtn: Button
    private var pendingUpdateUrl: String? = null
    private lateinit var presetSpinner: Spinner
    private lateinit var baseUrlInput: EditText
    private lateinit var modelInput: EditText
    private lateinit var apiKeyInput: EditText
    private lateinit var keyToggleBtn: TextView
    private lateinit var healthOutput: TextView
    private lateinit var batteryBtn: Button
    private lateinit var storageAccessBtn: Button
    private lateinit var voiceReplySwitch: android.widget.Switch

    private var keyVisible = false
    private var spinnerInitialized = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as AgentEnvApp
        setContentView(buildRootView())
        populateFromSettings()
    }

    private fun buildRootView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiTheme.BG)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(UiTheme.SURFACE)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val backBtn = TextView(this).apply {
            text = "← Chat"
            setTextColor(UiTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = UiTheme.roundedBox(this@SettingsActivity, UiTheme.SURFACE_ALT, 10, UiTheme.BORDER)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { finish() }
        }
        topBar.addView(backBtn)

        val title = TextView(this).apply {
            text = "Settings"
            setTextColor(UiTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(Typeface.DEFAULT_BOLD)
        }
        val titleLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(12) }
        topBar.addView(title, titleLp)
        root.addView(topBar)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }

        form.addView(makeLabel("Active Chat Agent"))
        agentSpinner = Spinner(this).apply {
            background = UiTheme.roundedBox(this@SettingsActivity, UiTheme.SURFACE_ALT, 10, UiTheme.BORDER)
            adapter = ArrayAdapter(
                this@SettingsActivity,
                android.R.layout.simple_spinner_dropdown_item,
                AgentBackend.entries.map { it.displayName },
            )
        }
        form.addView(agentSpinner, fieldLp())

        form.addView(makeLabel("Claude Code Permission Mode"))
        permissionSpinner = Spinner(this).apply {
            background = UiTheme.roundedBox(this@SettingsActivity, UiTheme.SURFACE_ALT, 10, UiTheme.BORDER)
            adapter = ArrayAdapter(
                this@SettingsActivity,
                android.R.layout.simple_spinner_dropdown_item,
                PermissionMode.entries.map { it.displayName },
            )
        }
        form.addView(permissionSpinner, fieldLp())

        voiceReplySwitch = android.widget.Switch(this).apply {
            text = "Awaaz me jawab (voice reply — jawab bol kar sunaye)"
            setTextColor(UiTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(4), dp(10), dp(4), dp(10))
        }
        form.addView(voiceReplySwitch, fieldLp())

        form.addView(makeLabel("Provider Preset"))
        presetSpinner = Spinner(this).apply {
            background = UiTheme.roundedBox(this@SettingsActivity, UiTheme.SURFACE_ALT, 10, UiTheme.BORDER)
            adapter = ArrayAdapter(
                this@SettingsActivity,
                android.R.layout.simple_spinner_dropdown_item,
                ProviderPreset.entries.map { it.displayName },
            )
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    if (!spinnerInitialized) return
                    val preset = ProviderPreset.entries[pos]
                    if (preset != ProviderPreset.CUSTOM) {
                        baseUrlInput.setText(preset.defaultBaseUrl)
                        modelInput.setText(preset.defaultModel)
                    }
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        form.addView(presetSpinner, fieldLp())

        form.addView(makeLabel("Provider Base URL"))
        baseUrlInput = makeEditText("https://freellmapi-backup.onrender.com/v1")
        form.addView(baseUrlInput, fieldLp())

        form.addView(makeLabel("Model"))
        modelInput = makeEditText("qwen3-235b")
        form.addView(modelInput, fieldLp())

        form.addView(makeLabel("API Key (stored locally, never hardcoded)"))
        val keyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        apiKeyInput = makeEditText("Paste API key...").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        keyRow.addView(apiKeyInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        keyToggleBtn = TextView(this).apply {
            text = "Show"
            setTextColor(UiTheme.ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(12), dp(10), dp(6), dp(10))
            setOnClickListener { toggleKeyVisibility() }
        }
        keyRow.addView(keyToggleBtn)
        form.addView(keyRow, fieldLp())

        val saveBtn = Button(this).apply {
            text = "Save & Sync Environment"
            isAllCaps = false
            setTextColor(UiTheme.TEXT_PRIMARY)
            background = UiTheme.roundedBox(this@SettingsActivity, UiTheme.USER_BUBBLE, 12)
            setOnClickListener { saveSettings() }
        }
        form.addView(saveBtn, buttonLp())

        val setupBtn = Button(this).apply {
            text = "Re-run Automatic Tool Setup (Node / Claude 2.1.112 / agy)"
            isAllCaps = false
            setTextColor(UiTheme.TEXT_PRIMARY)
            background = UiTheme.roundedBox(this@SettingsActivity, UiTheme.SURFACE_ALT, 12, UiTheme.BORDER)
            setOnClickListener {
                app.setupManager.ensureReadyAsync(forceToolSetup = true)
                Toast.makeText(this@SettingsActivity, "Tool setup started in background", Toast.LENGTH_SHORT).show()
            }
        }
        form.addView(setupBtn, buttonLp())

        val agyLoginBtn = Button(this).apply {
            text = "Antigravity Sign-in (agy login — ek baar)"
            isAllCaps = false
            setTextColor(UiTheme.TEXT_PRIMARY)
            background = UiTheme.roundedBox(this@SettingsActivity, UiTheme.SURFACE_ALT, 12, UiTheme.BORDER)
            setOnClickListener {
                val intent = Intent(this@SettingsActivity, TerminalActivity::class.java)
                intent.putExtra("run_command", "agy login")
                startActivity(intent)
            }
        }
        form.addView(agyLoginBtn, buttonLp())

        val aptBtn = Button(this).apply {
            text = "Update Linux Packages (apt update + upgrade)"
            isAllCaps = false
            setTextColor(UiTheme.TEXT_PRIMARY)
            background = UiTheme.roundedBox(this@SettingsActivity, UiTheme.SURFACE_ALT, 12, UiTheme.BORDER)
            setOnClickListener {
                // Runs visibly in Terminal; dpkg wrapper + Claude repair
                // guards restore themselves after package upgrades.
                val intent = Intent(this@SettingsActivity, TerminalActivity::class.java)
                intent.putExtra(
                    "run_command",
                    "DEBIAN_FRONTEND=noninteractive apt update && " +
                        "DEBIAN_FRONTEND=noninteractive apt upgrade -y " +
                        "-o Dpkg::Options::=--force-confold",
                )
                startActivity(intent)
            }
        }
        form.addView(aptBtn, buttonLp())

        storageAccessBtn = Button(this).apply {
            isAllCaps = false
            setTextColor(UiTheme.TEXT_PRIMARY)
            background = UiTheme.roundedBox(this@SettingsActivity, UiTheme.SURFACE_ALT, 12, UiTheme.BORDER)
            setOnClickListener { requestStorageAccess() }
        }
        form.addView(storageAccessBtn, buttonLp())
        refreshStorageAccessButton()

        val checkBtn = Button(this).apply {
            text = "Inspect Environment Health"
            isAllCaps = false
            setTextColor(UiTheme.TEXT_PRIMARY)
            background = UiTheme.roundedBox(this@SettingsActivity, UiTheme.SURFACE_ALT, 12, UiTheme.BORDER)
            setOnClickListener { runHealthCheck() }
        }
        form.addView(checkBtn, buttonLp())

        val storageBtn = Button(this).apply {
            text = "Storage Size & Clear Caches (apt / npm / ~/.cache)"
            isAllCaps = false
            setTextColor(UiTheme.TEXT_PRIMARY)
            background = UiTheme.roundedBox(this@SettingsActivity, UiTheme.SURFACE_ALT, 12, UiTheme.BORDER)
            setOnClickListener { showStorageAndClearCaches() }
        }
        form.addView(storageBtn, buttonLp())

        batteryBtn = Button(this).apply {
            isAllCaps = false
            setTextColor(UiTheme.TEXT_PRIMARY)
            background = UiTheme.roundedBox(this@SettingsActivity, UiTheme.SURFACE_ALT, 12, UiTheme.BORDER)
            setOnClickListener { requestBatteryExemption() }
        }
        form.addView(batteryBtn, buttonLp())
        refreshBatteryButton()

        val backupBtn = Button(this).apply {
            text = "Backup Home to Zip (projects, chats — no API key)"
            isAllCaps = false
            setTextColor(UiTheme.TEXT_PRIMARY)
            background = UiTheme.roundedBox(this@SettingsActivity, UiTheme.SURFACE_ALT, 12, UiTheme.BORDER)
            setOnClickListener {
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/zip"
                    putExtra(Intent.EXTRA_TITLE, "agentenv-home-backup.zip")
                }
                startActivityForResult(intent, REQ_BACKUP)
            }
        }
        form.addView(backupBtn, buttonLp())

        val restoreBtn = Button(this).apply {
            text = "Restore Home from Zip Backup"
            isAllCaps = false
            setTextColor(UiTheme.TEXT_PRIMARY)
            background = UiTheme.roundedBox(this@SettingsActivity, UiTheme.SURFACE_ALT, 12, UiTheme.BORDER)
            setOnClickListener {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/zip"
                }
                startActivityForResult(intent, REQ_RESTORE)
            }
        }
        form.addView(restoreBtn, buttonLp())

        val exportChatBtn = Button(this).apply {
            text = "Export Chat (share as text)"
            isAllCaps = false
            setTextColor(UiTheme.TEXT_PRIMARY)
            background = UiTheme.roundedBox(this@SettingsActivity, UiTheme.SURFACE_ALT, 12, UiTheme.BORDER)
            setOnClickListener { exportChat() }
        }
        form.addView(exportChatBtn, buttonLp())

        val reportBtn = Button(this).apply {
            text = "Phone Test Report Share Karo (setup/health/crash — key kabhi nahi)"
            isAllCaps = false
            setTextColor(UiTheme.TEXT_PRIMARY)
            background = UiTheme.roundedBox(this@SettingsActivity, UiTheme.SURFACE_ALT, 12, UiTheme.BORDER)
            setOnClickListener { shareTestReport() }
        }
        form.addView(reportBtn, buttonLp())

        updateBtn = Button(this).apply {
            text = "Check for App Update"
            isAllCaps = false
            setTextColor(UiTheme.TEXT_PRIMARY)
            background = UiTheme.roundedBox(this@SettingsActivity, UiTheme.SURFACE_ALT, 12, UiTheme.BORDER)
            setOnClickListener {
                val url = pendingUpdateUrl
                if (url != null) {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } else {
                    checkForUpdate()
                }
            }
        }
        form.addView(updateBtn, buttonLp())

        healthOutput = TextView(this).apply {
            setTextColor(UiTheme.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), dp(12), dp(10), dp(12))
            background = UiTheme.roundedBox(this@SettingsActivity, UiTheme.TERMINAL_BG, 10, UiTheme.BORDER)
            visibility = View.GONE
        }
        form.addView(healthOutput, buttonLp())

        scroll.addView(form)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return root
    }

    // Share the visible conversation as plain text (WhatsApp/Drive/notes).
    // Only chat bubbles -- provider, model and API key are never included.
    private fun exportChat() {
        val items = app.chatStore.list().filter { it.text.isNotBlank() }
        if (items.isEmpty()) {
            Toast.makeText(this, "Chat khaali hai — export karne ko kuch nahi", Toast.LENGTH_SHORT).show()
            return
        }
        val text = buildString {
            appendLine("AgentEnv chat export")
            appendLine()
            for (m in items) {
                appendLine(if (m.isUser) "Main:" else "${m.agentLabel.ifBlank { "Agent" }}:")
                appendLine(m.text.trim())
                appendLine()
            }
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "AgentEnv chat")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        runCatching { startActivity(Intent.createChooser(intent, "Chat share karo")) }
            .onFailure {
                Toast.makeText(this, "Share nahi khula: ${it.message}", Toast.LENGTH_LONG).show()
            }
    }

    private fun populateFromSettings() {
        val cfg = app.settings.load()
        agentSpinner.setSelection(AgentBackend.entries.indexOf(cfg.agent).coerceAtLeast(0))
        permissionSpinner.setSelection(PermissionMode.entries.indexOf(cfg.permissionMode).coerceAtLeast(0))
        presetSpinner.setSelection(ProviderPreset.entries.indexOf(cfg.preset).coerceAtLeast(0))
        baseUrlInput.setText(cfg.baseUrl)
        modelInput.setText(cfg.model)
        apiKeyInput.setText(cfg.apiKey)
        voiceReplySwitch.isChecked = cfg.voiceReply
        spinnerInitialized = true
    }

    private fun toggleKeyVisibility() {
        keyVisible = !keyVisible
        val cursor = apiKeyInput.selectionStart
        apiKeyInput.inputType = if (keyVisible) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        keyToggleBtn.text = if (keyVisible) "Hide" else "Show"
        if (cursor >= 0) apiKeyInput.setSelection(cursor.coerceAtMost(apiKeyInput.text.length))
    }

    private fun saveSettings() {
        val cfg = UserConfig(
            agent = AgentBackend.entries[agentSpinner.selectedItemPosition],
            preset = ProviderPreset.entries[presetSpinner.selectedItemPosition],
            baseUrl = baseUrlInput.text.toString().trim().ifBlank { ProviderPreset.FREELLMAPI.defaultBaseUrl },
            model = modelInput.text.toString().trim().ifBlank { ProviderPreset.FREELLMAPI.defaultModel },
            permissionMode = PermissionMode.entries[permissionSpinner.selectedItemPosition],
            voiceReply = voiceReplySwitch.isChecked,
            apiKey = apiKeyInput.text.toString().trim(),
        )
        app.settings.save(cfg)
        app.setupManager.syncProviderNow()
        Toast.makeText(this, "Saved and synced to ~/.agentenv/provider.env", Toast.LENGTH_SHORT).show()
    }

    private fun checkForUpdate() {
        healthOutput.visibility = View.VISIBLE
        healthOutput.text = "Update check ho raha hai…"
        thread(isDaemon = true) {
            val result = runCatching { UpdateChecker.check(this) }
            runOnUiThread {
                result.onSuccess { r ->
                    when {
                        r.updateAvailable -> {
                            pendingUpdateUrl = r.apkUrl
                            updateBtn.text = "Naya version v${r.latestVersionName ?: "?"} — Download APK"
                            healthOutput.text =
                                "Naya version mila: v${r.latestVersionName ?: "?"} (${r.latestTag})\n" +
                                "Abhi installed: v${r.currentVersionName}\n" +
                                "Upar wala button dabao — APK download hoga, phir install dabana hai. " +
                                "Purani app ke upar hi lagega, data bacha rahega."
                        }
                        r.latestVersionCode == null -> {
                            healthOutput.text =
                                "Latest release: ${r.latestTag} (version jaankari nahi mili)\n" +
                                "Abhi installed: v${r.currentVersionName}"
                        }
                        else -> {
                            healthOutput.text =
                                "App up to date hai: v${r.currentVersionName} (latest ${r.latestTag})"
                        }
                    }
                }.onFailure { e ->
                    healthOutput.text = "Update check fail: ${e.message ?: "network error"}"
                }
            }
        }
    }

    private fun collectHealth(): String {
        val cfg = app.settings.load()
        val runner = ShellRunner(app.paths)
        val cmd = buildString {
            append("echo PREFIX=\$PREFIX; ")
            append("echo LINKER=").append(app.paths.linkerPath() ?: "direct").append("; ")
            append("echo BASH=\$(bash --version | head -n1); ")
            append("echo NODE=\$(node --version 2>&1 || echo missing); ")
            append("echo CLAUDE=\$(claude --version 2>&1 | head -n1 || echo missing); ")
            append("echo AGY=\$(agy --version 2>&1 | head -n1 || echo missing); ")
            append("echo PYTHON=\$(python3 --version 2>&1 || echo missing); ")
            append("echo SSH=\$(ssh -V 2>&1 | head -n1 || echo missing); ")
            append("echo RG=\$(rg --version 2>/dev/null | head -n1 || echo missing); ")
            append("echo DPKG_WRAPPER=\$(head -n1 \"\$PREFIX/bin/dpkg\" 2>/dev/null || echo missing)")
        }
        return runCatching {
            val proc = runner.startProcess(runner.buildBashCommandSpec(cmd, cfg, app.paths.homeDir))
            // A wedged CLI (e.g. agy --version hanging) must not hang
            // the health check / test report forever: read on a side
            // thread, give it 20s, then kill and report partial output.
            val outRef = java.util.concurrent.atomic.AtomicReference("")
            val reader = thread(isDaemon = true) {
                runCatching { outRef.set(proc.inputStream.bufferedReader().readText()) }
            }
            reader.join(20_000)
            val timedOut = reader.isAlive
            if (timedOut) {
                runCatching { proc.destroy() }
                reader.join(2_000)
                if (proc.isAlive) runCatching { proc.destroyForcibly() }
            } else {
                proc.waitFor()
            }
            val clean = OutputSanitizer.cleanChunk(outRef.get()).trim()
            if (timedOut) {
                (clean + "\nHEALTH_TIMEOUT=20s (koi CLI atka hua hai)").trim()
            } else clean
        }.getOrElse { "Health check failed: ${it.message}" }
    }

    private fun runHealthCheck() {
        healthOutput.visibility = View.VISIBLE
        healthOutput.text = "Checking prefix and CLIs..."
        thread(isDaemon = true) {
            val result = collectHealth()
            runOnUiThread { healthOutput.text = result }
        }
    }

    // One-tap evidence for phone testing: versions, setup phase, health,
    // setup-log tail and last crash -- shareable as plain text. The API
    // key is never included: only "key set: yes/no", and the whole text
    // is scrubbed for the stored key value and common secret shapes
    // before sharing (setup logs can echo URLs/errors).
    private fun shareTestReport() {
        healthOutput.visibility = View.VISIBLE
        healthOutput.text = "Report ban rahi hai..."
        thread(isDaemon = true) {
            val cfg = app.settings.load()
            val pkg = runCatching { packageManager.getPackageInfo(packageName, 0) }.getOrNull()
            fun tail(file: File, lines: Int): String = runCatching {
                if (!file.isFile) "(nahi hai)" else file.readLines().takeLast(lines).joinToString("\n")
            }.getOrElse { "(padha nahi gaya: ${it.message})" }
            val state = app.setupManager.currentState
            var report = buildString {
                appendLine("AgentEnv phone test report")
                appendLine("app version: ${pkg?.versionName ?: "?"} (code ${pkg?.let { if (android.os.Build.VERSION.SDK_INT >= 28) it.longVersionCode else @Suppress("DEPRECATION") it.versionCode.toLong() } ?: "?"})")
                appendLine("phone: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})")
                appendLine("setup phase: ${state.phase} — ${state.message}")
                appendLine("agent: ${cfg.agent.displayName}, model: ${cfg.model}")
                appendLine("provider: ${cfg.baseUrl}")
                appendLine("api key set: ${if (cfg.apiKey.isBlank()) "no" else "yes"}")
                appendLine("bootstrap ready: ${app.paths.bootstrapMarker.isFile}, tool setup done: ${app.paths.setupDoneMarker.isFile}")
                appendLine()
                appendLine("--- health ---")
                appendLine(collectHealth())
                appendLine()
                appendLine("--- setup log (aakhri 80 line) ---")
                appendLine(tail(app.paths.setupLogFile, 80))
                appendLine()
                appendLine("--- last crash ---")
                appendLine(tail(app.paths.crashLogFile, 40))
            }
            if (cfg.apiKey.isNotBlank()) report = report.replace(cfg.apiKey, "[KEY CHHUPAYA]")
            report = report
                .replace(Regex("(?i)bearer\\s+\\S+"), "Bearer [CHHUPAYA]")
                .replace(Regex("(?i)(api[_-]?key|authorization|token|password)([\"']?\\s*[:=]\\s*[\"']?)\\S+"), "$1$2[CHHUPAYA]")
                .replace(Regex("sk-[A-Za-z0-9_-]{8,}"), "[KEY CHHUPAYA]")
                .take(12000)
            runOnUiThread {
                healthOutput.text = report
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "AgentEnv phone test report")
                    putExtra(Intent.EXTRA_TEXT, report)
                }
                runCatching { startActivity(Intent.createChooser(intent, "Report share karo")) }
                    .onFailure {
                        Toast.makeText(this@SettingsActivity, "Share nahi khula: ${it.message}", Toast.LENGTH_LONG).show()
                    }
            }
        }
    }

    // Shows environment size, then clears only regenerable caches
    // (apt archives, npm cache, ~/.cache) -- never home data, sessions,
    // provider settings, or installed tools.
    private fun showStorageAndClearCaches() {
        healthOutput.visibility = View.VISIBLE
        healthOutput.text = "Measuring storage..."
        thread(isDaemon = true) {
            fun dirSize(f: File): Long {
                // Never follow symlinks: ~/storage points at the whole
                // phone storage and would inflate/loop the measurement.
                if (Files.isSymbolicLink(f.toPath())) return 0L
                if (!f.exists()) return 0L
                if (f.isFile) return f.length()
                return f.listFiles()?.sumOf { dirSize(it) } ?: 0L
            }
            fun fmt(bytes: Long): String = when {
                bytes >= 1_000_000_000 -> String.format("%.2f GB", bytes / 1e9)
                bytes >= 1_000_000 -> String.format("%.1f MB", bytes / 1e6)
                bytes >= 1_000 -> String.format("%.1f KB", bytes / 1e3)
                else -> "$bytes B"
            }
            val prefix = app.paths.prefixDir
            val home = app.paths.homeDir
            val before = dirSize(prefix) + dirSize(home)
            val cacheDirs = listOf(
                File(prefix, "var/cache/apt/archives"),
                File(home, ".cache"),
                File(home, ".npm/_cacache"),
            )
            var freed = 0L
            for (dir in cacheDirs) {
                if (!dir.isDirectory) continue
                freed += dirSize(dir)
                dir.listFiles()?.forEach { it.deleteRecursively() }
            }
            val after = dirSize(prefix) + dirSize(home)
            val text = buildString {
                append("Environment storage: ").append(fmt(after))
                append(" (Linux ").append(fmt(dirSize(prefix)))
                append(", home ").append(fmt(dirSize(home))).append(")\n")
                append("Caches cleared: ").append(fmt(freed.coerceAtLeast(before - after)))
                append("\nInstalled tools, chats and settings untouched.")
            }
            runOnUiThread { healthOutput.text = text }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::batteryBtn.isInitialized) refreshBatteryButton()
        if (::storageAccessBtn.isInitialized) refreshStorageAccessButton()
    }

    // Phone files inside Linux, Termux-style: ~/storage/shared etc. are
    // symlinks to /storage/emulated/0. Android 11+ needs the user's
    // All-files-access grant; older Android uses the legacy permission.
    private fun hasStorageAccess(): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            android.os.Environment.isExternalStorageManager()
        } else {
            checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }

    private fun refreshStorageAccessButton() {
        if (hasStorageAccess()) {
            ensureStorageSymlinks()
            storageAccessBtn.text = "Phone Files: ~/storage ready ✓ (shared, downloads, dcim…)"
        } else {
            storageAccessBtn.text = "Phone Files Access do (~/storage — downloads, photos)"
        }
    }

    private fun requestStorageAccess() {
        if (hasStorageAccess()) {
            ensureStorageSymlinks()
            Toast.makeText(this, "~/storage ready hai", Toast.LENGTH_SHORT).show()
            return
        }
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val direct = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName"),
            )
            runCatching { startActivity(direct) }.onFailure {
                runCatching {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }.onFailure {
                    Toast.makeText(
                        this, "System Settings me AgentEnv ko All files access do",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        } else {
            requestPermissions(
                arrayOf(
                    android.Manifest.permission.READ_EXTERNAL_STORAGE,
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
                ),
                REQ_STORAGE,
            )
        }
    }

    private fun ensureStorageSymlinks() {
        runCatching {
            val sharedRoot = android.os.Environment.getExternalStorageDirectory()
            val storageDir = File(app.paths.homeDir, "storage").apply { mkdirs() }
            val links = mapOf(
                "shared" to sharedRoot,
                "downloads" to File(sharedRoot, "Download"),
                "dcim" to File(sharedRoot, "DCIM"),
                "pictures" to File(sharedRoot, "Pictures"),
                "music" to File(sharedRoot, "Music"),
                "movies" to File(sharedRoot, "Movies"),
                "documents" to File(sharedRoot, "Documents"),
            )
            for ((name, target) in links) {
                if (!target.exists()) continue
                val link = File(storageDir, name)
                if (Files.isSymbolicLink(link.toPath())) continue
                if (link.exists()) continue // never clobber a real user folder
                android.system.Os.symlink(target.absolutePath, link.absolutePath)
            }
        }
    }

    // OriginOS/Android battery savers can kill long agent turns. Asking for
    // the exemption is the user's one tap; status is shown honestly.
    private fun refreshBatteryButton() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val exempt = pm.isIgnoringBatteryOptimizations(packageName)
        batteryBtn.text = if (exempt) {
            "Battery: unrestricted ✓ (long agent turns protected)"
        } else {
            "Battery: allow unrestricted (protect long agent turns)"
        }
    }

    private fun requestBatteryExemption() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "Already unrestricted", Toast.LENGTH_SHORT).show()
            return
        }
        val direct = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName"),
        )
        runCatching { startActivity(direct) }.onFailure {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }.onFailure {
                Toast.makeText(this, "Open system Battery settings for AgentEnv", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_BACKUP -> backupHome(uri)
            REQ_RESTORE -> restoreHome(uri)
        }
    }

    // Paths never backed up / never restored over: the API key lives in
    // provider.env and ~/.claude/settings.json, caches are regenerable.
    private fun isExcluded(rel: String): Boolean =
        // ~/storage symlinks to the whole phone storage — never back it up.
        rel == "storage" || rel.startsWith("storage/") ||
            rel == ".agentenv/provider.env" ||
            rel == ".claude/settings.json" ||
            rel == ".cache" || rel.startsWith(".cache/") ||
            rel == ".npm/_cacache" || rel.startsWith(".npm/_cacache/") ||
            rel == ".agentenv/logs" || rel.startsWith(".agentenv/logs/")

    private fun backupHome(uri: Uri) {
        healthOutput.visibility = View.VISIBLE
        healthOutput.text = "Backing up home..."
        thread(isDaemon = true) {
            val home = app.paths.homeDir
            var count = 0
            val result = runCatching {
                val out = contentResolver.openOutputStream(uri)
                    ?: error("Could not open destination")
                ZipOutputStream(out.buffered()).use { zip ->
                    home.walkTopDown()
                        .onEnter { dir ->
                            val rel = dir.relativeTo(home).path
                            rel.isEmpty() || !isExcluded(rel)
                        }
                        .forEach { file ->
                            if (!file.isFile) return@forEach
                            if (Files.isSymbolicLink(file.toPath())) return@forEach
                            val rel = file.relativeTo(home).path
                            if (isExcluded(rel)) return@forEach
                            zip.putNextEntry(ZipEntry(rel))
                            file.inputStream().use { it.copyTo(zip) }
                            zip.closeEntry()
                            count++
                        }
                }
                "Backup done: $count files. API key was NOT included."
            }.getOrElse { "Backup failed: ${it.message}" }
            runOnUiThread { healthOutput.text = result }
        }
    }

    private fun restoreHome(uri: Uri) {
        healthOutput.visibility = View.VISIBLE
        healthOutput.text = "Restoring home..."
        thread(isDaemon = true) {
            val home = app.paths.homeDir
            var count = 0
            val result = runCatching {
                val input = contentResolver.openInputStream(uri)
                    ?: error("Could not open backup file")
                val homeCanonical = home.canonicalPath
                ZipInputStream(input.buffered()).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        val rel = entry.name
                        // Zip-slip guard + never overwrite key files.
                        if (entry.isDirectory || isExcluded(rel)) continue
                        val target = File(home, rel)
                        if (!target.canonicalPath.startsWith(homeCanonical + File.separator)) continue
                        target.parentFile?.mkdirs()
                        target.outputStream().use { zip.copyTo(it) }
                        if (rel.startsWith(".local/bin/")) {
                            runCatching { target.setExecutable(true, false) }
                        }
                        count++
                    }
                }
                // Regenerate provider files from current Settings so a
                // restored home can never reset provider/model/key.
                app.setupManager.syncProviderNow()
                "Restore done: $count files. Settings/provider unchanged."
            }.getOrElse { "Restore failed: ${it.message}" }
            runOnUiThread { healthOutput.text = result }
        }
    }

    companion object {
        private const val REQ_BACKUP = 41
        private const val REQ_RESTORE = 42
        private const val REQ_STORAGE = 43
    }

    private fun makeLabel(textValue: String): TextView = TextView(this).apply {
        text = textValue
        setTextColor(UiTheme.TEXT_SECONDARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setPadding(0, dp(12), 0, dp(6))
    }

    private fun makeEditText(hintValue: String): EditText = EditText(this).apply {
        hint = hintValue
        setHintTextColor(UiTheme.TEXT_SECONDARY)
        setTextColor(UiTheme.TEXT_PRIMARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        background = UiTheme.roundedBox(this@SettingsActivity, UiTheme.SURFACE_ALT, 10, UiTheme.BORDER)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setSingleLine(true)
    }

    private fun fieldLp(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    )

    private fun buttonLp(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = dp(14) }

    private fun dp(v: Int): Int = UiTheme.dp(this, v)
}
