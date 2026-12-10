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
import com.agentenv.app.config.ProviderPreset
import com.agentenv.app.config.UserConfig
import com.agentenv.app.runtime.OutputSanitizer
import com.agentenv.app.runtime.ShellRunner
import java.io.File
import kotlin.concurrent.thread

class SettingsActivity : Activity() {
    private lateinit var app: AgentEnvApp

    private lateinit var agentSpinner: Spinner
    private lateinit var presetSpinner: Spinner
    private lateinit var baseUrlInput: EditText
    private lateinit var modelInput: EditText
    private lateinit var apiKeyInput: EditText
    private lateinit var keyToggleBtn: TextView
    private lateinit var healthOutput: TextView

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

    private fun populateFromSettings() {
        val cfg = app.settings.load()
        agentSpinner.setSelection(AgentBackend.entries.indexOf(cfg.agent).coerceAtLeast(0))
        presetSpinner.setSelection(ProviderPreset.entries.indexOf(cfg.preset).coerceAtLeast(0))
        baseUrlInput.setText(cfg.baseUrl)
        modelInput.setText(cfg.model)
        apiKeyInput.setText(cfg.apiKey)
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
            apiKey = apiKeyInput.text.toString().trim(),
        )
        app.settings.save(cfg)
        app.setupManager.syncProviderNow()
        Toast.makeText(this, "Saved and synced to ~/.agentenv/provider.env", Toast.LENGTH_SHORT).show()
    }

    private fun runHealthCheck() {
        healthOutput.visibility = View.VISIBLE
        healthOutput.text = "Checking prefix and CLIs..."
        val cfg = app.settings.load()
        val runner = ShellRunner(app.paths)
        thread(isDaemon = true) {
            val cmd = buildString {
                append("echo PREFIX=\$PREFIX; ")
                append("echo LINKER=").append(app.paths.linkerPath() ?: "direct").append("; ")
                append("echo BASH=\$(bash --version | head -n1); ")
                append("echo NODE=\$(node --version 2>&1 || echo missing); ")
                append("echo CLAUDE=\$(claude --version 2>&1 | head -n1 || echo missing); ")
                append("echo AGY=\$(agy --version 2>&1 | head -n1 || echo missing); ")
                append("echo DPKG_WRAPPER=\$(head -n1 \"\$PREFIX/bin/dpkg\" 2>/dev/null || echo missing)")
            }
            val result = runCatching {
                val proc = runner.startProcess(runner.buildBashCommandSpec(cmd, cfg, app.paths.homeDir))
                val out = proc.inputStream.bufferedReader().readText()
                proc.waitFor()
                OutputSanitizer.cleanChunk(out)
            }.getOrElse { "Health check failed: ${it.message}" }

            runOnUiThread {
                healthOutput.text = result.trim()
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
