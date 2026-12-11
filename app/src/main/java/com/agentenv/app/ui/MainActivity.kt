package com.agentenv.app.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import com.agentenv.app.AgentEnvApp
import com.agentenv.app.chat.ChatAgentBridge
import com.agentenv.app.chat.ChatMessage
import com.agentenv.app.config.AgentBackend
import com.agentenv.app.env.SetupPhase
import com.agentenv.app.env.SetupService
import com.agentenv.app.env.SetupState

class MainActivity : Activity() {
    private lateinit var app: AgentEnvApp
    private lateinit var bridge: ChatAgentBridge

    private lateinit var agentPill: TextView
    private lateinit var statusBanner: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var statusActionBtn: TextView
    private lateinit var scrollView: ScrollView
    private lateinit var messageList: LinearLayout
    private lateinit var inputField: EditText
    private lateinit var sendButton: Button
    private lateinit var statusLine: TextView

    private val bubbleViews = HashMap<String, TextView>()
    private val rowViews = HashMap<String, View>()
    private var activeBubbleId: String? = null
    private var isResumedFlag = false
    private var retryPrompt: String? = null
    private var tts: android.speech.tts.TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeech: String? = null
    private var speechSuppressed = false

    // Live turn timer: a long agent turn must visibly tick so the user
    // knows it is alive, not stuck (status text alone can sit unchanged
    // for minutes during a big tool run).
    private var turnStartedAt = 0L
    private var lastStatusText = "Soch raha hai"
    private val timerHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val timerRunnable = object : Runnable {
        override fun run() {
            if (turnStartedAt == 0L) return
            renderStatusLine()
            timerHandler.postDelayed(this, 1_000)
        }
    }

    private fun renderStatusLine() {
        val secs = ((System.currentTimeMillis() - turnStartedAt) / 1000).coerceAtLeast(0)
        val clock = "%d:%02d".format(secs / 60, secs % 60)
        statusLine.text = "● $lastStatusText · $clock"
        statusLine.visibility = View.VISIBLE
    }

    private val setupListener: (SetupState) -> Unit = { state ->
        updateSetupBanner(state)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as AgentEnvApp
        bridge = app.bridge
        liveInstance = this
        speechSuppressed = speechSuppressedInProcess

        setContentView(buildRootView())
        restoreDraft()
        // A turn that was streaming when the process died left a stuck
        // bubble; heal it and offer one-tap resend of its prompt.
        // Skipped if a turn is genuinely running in this process
        // (activity recreated under a live turn).
        val interruptedPrompt =
            if (turnActiveInProcess) null else app.chatStore.recoverInterrupted()
        renderSavedMessages()
        if (bridge.isRunning() && turnActiveInProcess) {
            // Recreated under a live turn (rotation etc.): reattach to
            // the streaming bubble so chunks, the timer, and Stop all
            // keep working on this instance instead of a dead one.
            activeBubbleId = app.chatStore.list()
                .lastOrNull { it.isStreaming && !it.isUser }?.id
            turnStartedAt = turnStartedAtInProcess
                .takeIf { it > 0 } ?: System.currentTimeMillis()
            setStreamingUi(true)
            renderStatusLine()
            timerHandler.removeCallbacks(timerRunnable)
            timerHandler.postDelayed(timerRunnable, 1_000)
        } else if (retryPromptInProcess != null) {
            // Recreated after a failed turn: keep the one-tap resend.
            retryPrompt = retryPromptInProcess
            statusLine.text = "Turn fail hua — dobara bhejne ke liye yahan tap karo"
            statusLine.visibility = View.VISIBLE
        } else if (interruptedPrompt != null) {
            retryPrompt = interruptedPrompt
            statusLine.text = "Pichla jawab adhoora reh gaya — dobara bhejne ke liye yahan tap karo"
            statusLine.visibility = View.VISIBLE
        }

        app.setupManager.addListener(setupListener)
        app.setupManager.ensureReadyAsync()
        // Android 13+: without this the keepalive notification stays hidden.
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7)
        }
    }

    override fun onResume() {
        super.onResume()
        isResumedFlag = true
        // The answer is on screen now; the "jawab taiyaar" alert is moot.
        runCatching {
            getSystemService(android.app.NotificationManager::class.java).cancel(DONE_NOTIF_ID)
        }
        refreshHeaderState()
        updateSetupBanner(app.setupManager.currentState)
    }

    override fun onPause() {
        isResumedFlag = false
        // Chat saves are async now; make sure the newest bubbles are
        // on disk before the app can be killed in the background.
        app.chatStore.flush()
        super.onPause()
    }

    // Unsent message text survives app kill / rotation / setup detours:
    // saved on every keystroke (tiny), restored on launch, cleared on send
    // (sending empties the field, which the watcher persists as empty).
    private fun restoreDraft() {
        val prefs = getSharedPreferences(UI_PREFS, MODE_PRIVATE)
        val draft = prefs.getString(KEY_DRAFT, "").orEmpty()
        if (draft.isNotEmpty()) {
            inputField.setText(draft)
            inputField.setSelection(inputField.text.length)
        }
        inputField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun onTextChanged(c: CharSequence?, a: Int, b: Int, d: Int) {}
            override fun afterTextChanged(e: Editable?) {
                prefs.edit().putString(KEY_DRAFT, e?.toString().orEmpty()).apply()
            }
        })
    }

    // Long turns often finish while the user is in another app; without
    // this there is no signal the answer arrived (keepalive notif only
    // says work is running). Only fires when chat is not on screen.
    private fun notifyTurnDone(agentLabel: String, display: String, isError: Boolean) {
        if (isResumedFlag) return
        runCatching {
            val manager = getSystemService(android.app.NotificationManager::class.java)
            if (manager.getNotificationChannel(DONE_CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    android.app.NotificationChannel(
                        DONE_CHANNEL_ID, "Agent jawab",
                        android.app.NotificationManager.IMPORTANCE_DEFAULT,
                    )
                )
            }
            val open = android.app.PendingIntent.getActivity(
                this, 0,
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                    android.app.PendingIntent.FLAG_IMMUTABLE,
            )
            val snippet = display.replace(Regex("\\s+"), " ").trim().take(300)
            val notif = android.app.Notification.Builder(this, DONE_CHANNEL_ID)
                .setContentTitle(
                    if (isError) "$agentLabel — kuch gadbad hui"
                    else "$agentLabel — jawab taiyaar hai"
                )
                .setContentText(snippet)
                .setStyle(android.app.Notification.BigTextStyle().bigText(snippet))
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            manager.notify(DONE_NOTIF_ID, notif)
        }
    }

    override fun onDestroy() {
        timerHandler.removeCallbacks(timerRunnable)
        app.setupManager.removeListener(setupListener)
        if (liveInstance === this) liveInstance = null
        // Only a real finish (user backing out) stops the turn.
        // Recreation (rotation/theme) reattaches on the new instance,
        // and a system reclaim of a stopped activity (low memory,
        // "don't keep activities") must not kill a live CLI either.
        if (isFinishing) {
            speechSuppressed = true
            bridge.stop()
        }
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
        super.onDestroy()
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

        // Top bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(UiTheme.SURFACE)
            setPadding(dp(14), dp(12), dp(12), dp(12))
        }

        val title = TextView(this).apply {
            text = "AgentEnv"
            setTextColor(UiTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(Typeface.DEFAULT_BOLD)
        }
        topBar.addView(title)

        agentPill = TextView(this).apply {
            setTextColor(UiTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            background = UiTheme.roundedBox(this@MainActivity, UiTheme.SURFACE_ALT, 14, UiTheme.BORDER)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener { showAgentPicker(it) }
        }
        val pillLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(10) }
        topBar.addView(agentPill, pillLp)

        val spacer = View(this)
        topBar.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))

        val newChatBtn = makeHeaderAction("+ New") { confirmNewChat() }
        topBar.addView(newChatBtn)

        val terminalBtn = makeHeaderAction("Terminal") {
            startActivity(Intent(this, TerminalActivity::class.java))
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(8)
        }
        val terminalLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(8) }
        topBar.addView(terminalBtn, terminalLp)

        val settingsBtn = makeHeaderAction("Settings") {
            startActivity(Intent(this, SettingsActivity::class.java))
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.marginStart = dp(8)
        }
        val settingsLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(8) }
        topBar.addView(settingsBtn, settingsLp)

        root.addView(topBar)
        root.addView(makeDivider())

        // Automatic first-run setup / key warning banner
        statusBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(UiTheme.SURFACE_ALT)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            visibility = View.GONE
        }
        statusText = TextView(this).apply {
            setTextColor(UiTheme.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        statusBanner.addView(statusText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        statusActionBtn = TextView(this).apply {
            setTextColor(UiTheme.ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setPadding(dp(10), dp(4), dp(4), dp(4))
        }
        statusBanner.addView(statusActionBtn)
        root.addView(statusBanner)

        // Slim utility bar: chat search + jump back to the newest message
        // (smart auto-scroll lets the user read old messages mid-stream;
        // without this, getting back down meant manual scrolling).
        val utilBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(UiTheme.BG)
            setPadding(dp(12), dp(6), dp(12), dp(0))
        }
        utilBar.addView(makeHeaderAction("Khoj") { showChatSearch() })
        val bottomBtn = makeHeaderAction("\u2193 Neeche") { scrollToBottom(force = true) }
        utilBar.addView(bottomBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(8) })
        root.addView(utilBar)

        // Chat message area
        scrollView = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(UiTheme.BG)
        }
        messageList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        scrollView.addView(messageList)
        root.addView(scrollView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Live tool-activity line (clean label only, never saved to chat)
        statusLine = TextView(this).apply {
            setTextColor(UiTheme.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(16), dp(4), dp(16), dp(4))
            visibility = View.GONE
            setOnClickListener {
                val prompt = retryPrompt
                if (prompt != null && !bridge.isRunning()) {
                    retryPrompt = null
                    visibility = View.GONE
                    sendPrompt(prompt, addUserBubble = false)
                }
            }
        }
        root.addView(statusLine)

        // Bottom composer bar
        root.addView(makeDivider())
        val composer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setBackgroundColor(UiTheme.SURFACE)
            setPadding(dp(10), dp(8), dp(10), dp(10))
        }

        inputField = EditText(this).apply {
            hint = "Message"
            setHintTextColor(UiTheme.TEXT_SECONDARY)
            setTextColor(UiTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            background = UiTheme.roundedBox(this@MainActivity, UiTheme.SURFACE_ALT, 18, UiTheme.BORDER)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 5
            minHeight = dp(42)
        }
        // Attach a phone file: copied into ~/projects/attachments/ inside the
        // Linux home so Claude Code / agy can actually read it; the path is
        // added to the message text (no raw terminal junk in chat).
        val attachBtn = Button(this).apply {
            text = "+"
            isAllCaps = false
            setTextColor(UiTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            background = UiTheme.roundedBox(this@MainActivity, UiTheme.SURFACE_ALT, 18, UiTheme.BORDER)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            contentDescription = "Attach file"
            setOnClickListener { pickAttachment() }
        }
        composer.addView(
            attachBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)).apply {
                marginEnd = dp(8)
            },
        )
        // Voice input: system speech recognizer (Hindi first — the user
        // speaks Hinglish); result lands in the draft, never auto-sends,
        // so a misheard word can be fixed before sending.
        val micBtn = Button(this).apply {
            text = "Mic"
            isAllCaps = false
            setTextColor(UiTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = UiTheme.roundedBox(this@MainActivity, UiTheme.SURFACE_ALT, 18, UiTheme.BORDER)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            contentDescription = "Voice input"
            setOnClickListener { startVoiceInput() }
        }
        composer.addView(
            micBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)).apply {
                marginEnd = dp(8)
            },
        )
        composer.addView(inputField, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        sendButton = Button(this).apply {
            text = "Send"
            isAllCaps = false
            setTextColor(UiTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = UiTheme.roundedBox(this@MainActivity, UiTheme.USER_BUBBLE, 18)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnClickListener { onSendOrStop() }
        }
        val sendLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            dp(42),
        ).apply { marginStart = dp(8) }
        composer.addView(sendButton, sendLp)

        root.addView(composer)
        refreshHeaderState()
        return root
    }

    // Chat search: find an old message by word and jump straight to it.
    // Searches saved bubbles only (the welcome bubble is not stored).
    private fun showChatSearch() {
        val input = EditText(this).apply {
            hint = "Kya khojna hai?"
            setSingleLine(true)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Chat me khoj")
            .setView(input)
            .setPositiveButton("Khojo") { _, _ ->
                val query = input.text.toString().trim()
                if (query.isNotEmpty()) showSearchResults(query)
            }
            .setNegativeButton("Band karo", null)
            .show()
    }

    private fun showSearchResults(query: String) {
        val hits = app.chatStore.list().filter {
            it.text.contains(query, ignoreCase = true)
        }
        if (hits.isEmpty()) {
            android.widget.Toast.makeText(
                this, "\"$query\" nahi mila", android.widget.Toast.LENGTH_SHORT,
            ).show()
            return
        }
        val labels = hits.map { m ->
            val who = if (m.isUser) "Tum" else m.agentLabel.ifBlank { "Agent" }
            val flat = m.text.replace(Regex("\\s+"), " ").trim()
            val at = flat.indexOf(query, ignoreCase = true).coerceAtLeast(0)
            val start = (at - 30).coerceAtLeast(0)
            val snippet = flat.substring(start, (start + 90).coerceAtMost(flat.length))
            "$who: " + (if (start > 0) "..." else "") + snippet
        }.toTypedArray()
        android.app.AlertDialog.Builder(this)
            .setTitle("${hits.size} jagah mila")
            .setItems(labels) { _, which -> jumpToMessage(hits[which].id) }
            .setNegativeButton("Band karo", null)
            .show()
    }

    private fun jumpToMessage(id: String) {
        val row = rowViews[id] ?: return
        scrollView.post {
            scrollView.smoothScrollTo(0, (row.top - dp(12)).coerceAtLeast(0))
            // Brief highlight so the found bubble is obvious on arrival.
            row.setBackgroundColor(UiTheme.SURFACE_ALT)
            timerHandler.postDelayed({ row.setBackgroundColor(0) }, 1_600)
        }
    }

    // Fresh conversation: clears saved bubbles AND the persisted Claude/agy
    // session ids, so the next message starts a new CLI session instead of
    // resuming the old context. Provider/model/key settings are untouched.
    private fun confirmNewChat() {
        if (bridge.isRunning()) {
            android.widget.Toast.makeText(
                this, "Agent is working — Stop it first, then start a new chat.",
                android.widget.Toast.LENGTH_SHORT,
            ).show()
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("New chat?")
            .setMessage("Current chat history will be cleared and Claude / Antigravity will start a fresh session. Files and settings stay as they are.")
            .setPositiveButton("New chat") { _, _ ->
                stopSpeech()
                bridge.resetConversations()
                app.chatStore.clear()
                activeBubbleId = null
                renderSavedMessages()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun makeHeaderAction(label: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            setTextColor(UiTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = UiTheme.roundedBox(this@MainActivity, UiTheme.SURFACE_ALT, 10, UiTheme.BORDER)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { onClick() }
        }

    private fun makeDivider(): View = View(this).apply {
        setBackgroundColor(UiTheme.BORDER)
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
    }

    private fun refreshHeaderState() {
        val cfg = app.settings.load()
        agentPill.text = "${cfg.agent.displayName} ▾"
    }

    private fun showAgentPicker(anchor: View) {
        val menu = PopupMenu(this, anchor)
        AgentBackend.entries.forEachIndexed { idx, backend ->
            menu.menu.add(0, idx, idx, backend.displayName)
        }
        menu.setOnMenuItemClickListener { item ->
            val chosen = AgentBackend.entries[item.itemId]
            app.settings.setSelectedAgent(chosen)
            refreshHeaderState()
            true
        }
        menu.show()
    }

    private fun updateSetupBanner(state: SetupState) {
        val cfg = app.settings.load()
        when (state.phase) {
            SetupPhase.EXTRACTING, SetupPhase.INSTALLING_TOOLS -> {
                statusBanner.visibility = View.VISIBLE
                statusText.setTextColor(UiTheme.TEXT_PRIMARY)
                statusText.text = state.message
                statusActionBtn.text = "Logs"
                statusActionBtn.visibility = View.VISIBLE
                statusActionBtn.setOnClickListener {
                    startActivity(Intent(this, TerminalActivity::class.java))
                }
            }
            SetupPhase.FAILED -> {
                statusBanner.visibility = View.VISIBLE
                statusText.setTextColor(UiTheme.WARN)
                statusText.text = state.message
                statusActionBtn.text = "Retry"
                statusActionBtn.visibility = View.VISIBLE
                statusActionBtn.setOnClickListener {
                    app.setupManager.ensureReadyAsync(forceToolSetup = true)
                }
            }
            SetupPhase.READY -> {
                if (cfg.apiKey.isBlank() && cfg.agent == AgentBackend.CLAUDE) {
                    statusBanner.visibility = View.VISIBLE
                    statusText.setTextColor(UiTheme.TEXT_SECONDARY)
                    statusText.text = "Environment ready. Add your API key in Settings to chat."
                    statusActionBtn.text = "Settings"
                    statusActionBtn.visibility = View.VISIBLE
                    statusActionBtn.setOnClickListener {
                        startActivity(Intent(this, SettingsActivity::class.java))
                    }
                } else {
                    statusBanner.visibility = View.GONE
                }
            }
            SetupPhase.IDLE -> {
                statusBanner.visibility = View.GONE
            }
        }
    }

    private fun renderSavedMessages() {
        messageList.removeAllViews()
        bubbleViews.clear()
        rowViews.clear()
        val items = app.chatStore.list()
        if (items.isEmpty()) {
            addBubbleView(
                ChatMessage(
                    isUser = false,
                    text = "Welcome to AgentEnv. Linux prefix and agent tools configure automatically on first launch. Open Terminal for raw shell access or Settings to enter your API key.",
                    agentLabel = "AgentEnv",
                )
            )
            return
        }
        for (m in items) {
            addBubbleView(m)
        }
        scrollToBottom(force = true)
    }

    private fun onSendOrStop() {
        stopSpeech()
        // turnActiveInProcess clears in onDone, a hair before the
        // bridge clears isRunning(); a Send tap in that window is a
        // send, not a Stop.
        if (bridge.isRunning() && turnActiveInProcess) {
            // bridge.stop() still fires onDone with error==null; keep
            // that stopped/partial text from being read aloud.
            speechSuppressed = true
            speechSuppressedInProcess = true
            bridge.stop()
            return
        }
        val text = inputField.text.toString().trim()
        if (text.isEmpty()) return
        if (text.length > 100_000) {
            // The prompt travels inside the CLI command line, which the
            // OS caps near 128 KB — a giant paste would die with a
            // cryptic exec error. Keep the draft and say so plainly.
            statusLine.text = "Message bahut lamba hai (${text.length / 1000}k akshar) — chhota karo ya file attach karo"
            statusLine.visibility = View.VISIBLE
            return
        }
        inputField.setText("")
        sendPrompt(text, addUserBubble = true)
    }

    private fun sendPrompt(text: String, addUserBubble: Boolean) {
        speechSuppressed = false
        speechSuppressedInProcess = false
        retryPromptInProcess = null
        val cfg = app.settings.load()
        if (addUserBubble) {
            val userMsg = app.chatStore.add(ChatMessage(isUser = true, text = text))
            addBubbleView(userMsg)
        }

        val agentMsg = app.chatStore.add(
            ChatMessage(
                isUser = false,
                text = "Thinking...",
                agentLabel = cfg.agent.displayName,
                isStreaming = true,
            )
        )
        activeBubbleId = agentMsg.id
        addBubbleView(agentMsg)
        setStreamingUi(true)
        turnActiveInProcess = true
        turnStartedAt = System.currentTimeMillis()
        turnStartedAtInProcess = turnStartedAt
        lastStatusText = "Soch raha hai"
        retryPrompt = null
        renderStatusLine()
        timerHandler.removeCallbacks(timerRunnable)
        timerHandler.postDelayed(timerRunnable, 1_000)
        scrollToBottom(force = true)
        // Keep the app alive through a long agent turn (paired release in onDone).
        SetupService.acquire(this, "Agent is working")

        bridge.send(
            prompt = text,
            config = cfg,
            onChunk = { streamed ->
                // Persist regardless of which activity instance is
                // alive; paint on the live one (recreation-safe).
                app.chatStore.updateText(agentMsg.id, streamed, streaming = true)
                // Resolve the live instance inside the runnable, not
                // here: recreation may swap instances between this
                // background thread and the main looper running it.
                timerHandler.post {
                    val ui = liveInstance ?: this@MainActivity
                    if (ui.activeBubbleId == agentMsg.id) {
                        ui.setBubbleText(ui.bubbleViews[agentMsg.id], streamed, isUser = false)
                        ui.scrollToBottom()
                    }
                }
            },
            onStatus = { status ->
                timerHandler.post {
                    val ui = liveInstance ?: this@MainActivity
                    if (ui.activeBubbleId == agentMsg.id) {
                        ui.lastStatusText = status
                        ui.renderStatusLine()
                    }
                }
            },
            onDone = { finalText, error ->
                val emptyReply = error == null && finalText.isBlank()
                val display = when {
                    error != null && finalText.isNotEmpty() -> "$finalText\n\n[Error: $error]"
                    error != null -> "Error: $error"
                    emptyReply -> "[Agent ne khaali jawab diya — dobara bhejne ke liye neeche tap karo.]"
                    else -> finalText
                }
                // Persist + flush before anything else: if the app is
                // backgrounded, releasing the keepalive service below
                // lets the OS kill the process, and a still-queued
                // async save would lose the finished reply.
                app.chatStore.updateText(agentMsg.id, display, streaming = false)
                app.chatStore.flush()
                turnActiveInProcess = false
                turnStartedAtInProcess = 0L
                retryPromptInProcess =
                    if (error != null || emptyReply) text else null
                timerHandler.post {
                    val ui = liveInstance ?: this@MainActivity
                    ui.setBubbleText(ui.bubbleViews[agentMsg.id], display, isUser = false)
                    if (error != null || emptyReply) {
                        // One tap resends the same prompt (no duplicate
                        // user bubble) — network/agent hiccups are common
                        // on mobile data and retyping is the worst part.
                        ui.retryPrompt = text
                        ui.statusLine.text = "Turn fail hua — dobara bhejne ke liye yahan tap karo"
                        ui.statusLine.visibility = View.VISIBLE
                    } else {
                        ui.retryPrompt = null
                        ui.statusLine.visibility = View.GONE
                    }
                    ui.activeBubbleId = null
                    ui.turnStartedAt = 0L
                    ui.timerHandler.removeCallbacks(ui.timerRunnable)
                    ui.setStreamingUi(false)
                    SetupService.release(ui)
                    ui.notifyTurnDone(cfg.agent.displayName, display, error != null)
                    if (error == null && cfg.voiceReply && cfg.agent != AgentBackend.SHELL &&
                        !ui.speechSuppressed && !ui.isDestroyed && !ui.isFinishing
                    ) {
                        ui.speakReply(finalText)
                    }
                    ui.scrollToBottom()
                }
            },
        )
    }

    private fun setBubbleText(view: TextView?, raw: String, isUser: Boolean) {
        view?.text = if (isUser) raw else MarkdownLite.render(raw)
    }

    private fun setStreamingUi(streaming: Boolean) {
        if (streaming) {
            sendButton.text = "Stop"
            sendButton.background = UiTheme.roundedBox(this, UiTheme.DANGER, 18)
        } else {
            sendButton.text = "Send"
            sendButton.background = UiTheme.roundedBox(this, UiTheme.USER_BUBBLE, 18)
        }
    }

    private fun addBubbleView(msg: ChatMessage) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (msg.isUser) Gravity.END else Gravity.START
            setPadding(0, dp(4), 0, dp(4))
        }

        val bubbleContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val fill = if (msg.isUser) UiTheme.USER_BUBBLE else UiTheme.AGENT_BUBBLE
            background = UiTheme.roundedBox(this@MainActivity, fill, 16)
            setPadding(dp(13), dp(9), dp(13), dp(9))
        }

        if (!msg.isUser && msg.agentLabel.isNotBlank()) {
            val label = TextView(this).apply {
                text = msg.agentLabel
                setTextColor(UiTheme.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(0, 0, 0, dp(2))
            }
            bubbleContainer.addView(label)
        }

        val body = TextView(this).apply {
            text = if (msg.isUser) msg.text else MarkdownLite.render(msg.text)
            setTextColor(UiTheme.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextIsSelectable(true)
            maxWidth = (resources.displayMetrics.widthPixels * 0.80f).toInt()
            // Long-press menu: copy the whole bubble (selectable text
            // alone is fiddly on a phone for long agent replies) or
            // delete just this one message.
            setOnLongClickListener {
                val rawText = app.chatStore.list().firstOrNull { it.id == msg.id }?.text
                    ?: text.toString()
                // Own messages can also be loaded back into the composer
                // to fix a typo and resend (the old bubble stays; the
                // resend is a new message, history is never rewritten).
                val options = if (msg.isUser) {
                    arrayOf("Copy karo", "Badal kar dobara bhejo", "Share karo", "Yeh message hatao")
                } else {
                    arrayOf("Copy karo", "Share karo", "Yeh message hatao")
                }
                android.app.AlertDialog.Builder(this@MainActivity)
                    .setItems(options) { _, which ->
                        when (options[which]) {
                            "Copy karo" -> {
                                val cm = getSystemService(
                                    android.content.Context.CLIPBOARD_SERVICE,
                                ) as android.content.ClipboardManager
                                cm.setPrimaryClip(
                                    android.content.ClipData.newPlainText("AgentEnv", rawText),
                                )
                                android.widget.Toast.makeText(
                                    this@MainActivity, "Copied",
                                    android.widget.Toast.LENGTH_SHORT,
                                ).show()
                            }
                            "Badal kar dobara bhejo" -> {
                                if (bridge.isRunning()) {
                                    android.widget.Toast.makeText(
                                        this@MainActivity,
                                        "Jawab abhi aa raha hai — pehle Stop karo",
                                        android.widget.Toast.LENGTH_SHORT,
                                    ).show()
                                } else {
                                    inputField.setText(rawText)
                                    inputField.setSelection(inputField.text.length)
                                    inputField.requestFocus()
                                }
                            }
                            "Share karo" -> {
                                val share = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, rawText)
                                }
                                runCatching {
                                    startActivity(Intent.createChooser(share, "Message share karo"))
                                }
                            }
                            "Yeh message hatao" -> {
                                if (msg.id == activeBubbleId) {
                                    android.widget.Toast.makeText(
                                        this@MainActivity,
                                        "Jawab abhi aa raha hai — pehle Stop karo",
                                        android.widget.Toast.LENGTH_SHORT,
                                    ).show()
                                } else if (app.chatStore.remove(msg.id)) {
                                    renderSavedMessages()
                                    android.widget.Toast.makeText(
                                        this@MainActivity, "Message hat gaya",
                                        android.widget.Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            }
                        }
                    }
                    .show()
                true
            }
        }
        bubbleContainer.addView(body)
        if (msg.createdAt > 0L) {
            val time = TextView(this).apply {
                // Today: just the time. Older: date too, so a bubble
                // from last week does not look like this morning's.
                val cal = java.util.Calendar.getInstance()
                val today = cal.get(java.util.Calendar.DAY_OF_YEAR) to
                    cal.get(java.util.Calendar.YEAR)
                cal.timeInMillis = msg.createdAt
                val msgDay = cal.get(java.util.Calendar.DAY_OF_YEAR) to
                    cal.get(java.util.Calendar.YEAR)
                val pattern = if (msgDay == today) "HH:mm" else "dd MMM, HH:mm"
                text = java.text.SimpleDateFormat(pattern, java.util.Locale.getDefault())
                    .format(java.util.Date(msg.createdAt))
                setTextColor(UiTheme.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                gravity = if (msg.isUser) Gravity.END else Gravity.START
                setPadding(0, dp(2), 0, 0)
            }
            bubbleContainer.addView(time)
        }
        bubbleViews[msg.id] = body
        rowViews[msg.id] = row

        row.addView(bubbleContainer)
        messageList.addView(row)
    }

    // force=true: always jump (first load, own send). Otherwise only
    // follow the stream when the user is already near the bottom —
    // yanking the view down on every streamed chunk while they are
    // reading older messages above is infuriating.
    private fun scrollToBottom(force: Boolean = false) {
        scrollView.post {
            if (force || isNearBottom()) {
                scrollView.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    private fun isNearBottom(): Boolean {
        val child = scrollView.getChildAt(0) ?: return true
        val remaining = child.height - (scrollView.scrollY + scrollView.height)
        return remaining < dp(240)
    }

    // Voice reply (Settings toggle, default off): reads the finished
    // agent answer aloud. Code fences/URLs/markdown are not read out,
    // length is capped, and any send/stop/mic tap silences it at once.
    private fun speakReply(raw: String) {
        val cleaned = raw
            .replace(Regex("(?s)```.*?```"), " code block. ")
            .replace(Regex("https?://\\S+"), "link")
            .replace(Regex("[#*_>`~|]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(1500)
        if (cleaned.isBlank()) return
        val engine = tts
        if (engine == null) {
            pendingSpeech = cleaned
            tts = android.speech.tts.TextToSpeech(this) { status ->
                ttsReady = status == android.speech.tts.TextToSpeech.SUCCESS
                if (!ttsReady) {
                    // Reset so the next reply retries init instead of
                    // queueing speech forever on a dead engine.
                    runCatching { tts?.shutdown() }
                    tts = null
                }
                if (ttsReady) {
                    val hi = java.util.Locale("hi", "IN")
                    val r = tts?.setLanguage(hi)
                    if (r == android.speech.tts.TextToSpeech.LANG_MISSING_DATA ||
                        r == android.speech.tts.TextToSpeech.LANG_NOT_SUPPORTED
                    ) {
                        tts?.setLanguage(java.util.Locale("en", "IN"))
                    }
                    pendingSpeech?.let { speakNow(it) }
                }
                pendingSpeech = null
            }
        } else if (ttsReady) {
            speakNow(cleaned)
        } else {
            pendingSpeech = cleaned
        }
    }

    private fun speakNow(text: String) {
        runCatching {
            tts?.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "agentenv-reply")
        }
    }

    private fun stopSpeech() {
        pendingSpeech = null
        runCatching { tts?.stop() }
    }

    private fun startVoiceInput() {
        stopSpeech()
        val intent = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            )
            putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
            putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "Bolo...")
        }
        runCatching { startActivityForResult(intent, REQ_VOICE) }
            .onFailure {
                android.widget.Toast.makeText(
                    this, "Voice input is phone par nahi mila", android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
    }

    private fun pickAttachment() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        runCatching { startActivityForResult(intent, REQ_ATTACH) }
            .onFailure {
                android.widget.Toast.makeText(
                    this, "File picker nahi khula", android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VOICE) {
            if (resultCode != RESULT_OK) return
            val spoken = data
                ?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()?.trim().orEmpty()
            if (spoken.isEmpty()) return
            val existing = inputField.text.toString().trim()
            inputField.setText(if (existing.isEmpty()) spoken else "$existing $spoken")
            inputField.setSelection(inputField.text.length)
            return
        }
        if (requestCode != REQ_ATTACH || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        kotlin.concurrent.thread(isDaemon = true) {
            val result = runCatching {
                var displayName = "attachment"
                var sizeBytes = -1L
                contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (cursor.moveToFirst()) {
                        if (idx >= 0) {
                            cursor.getString(idx)?.takeIf { it.isNotBlank() }
                                ?.let { displayName = it }
                        }
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                            sizeBytes = cursor.getLong(sizeIdx)
                        }
                    }
                }
                // Cap: a huge video would fill app storage and the agent
                // cannot read it anyway.
                if (sizeBytes > 25L * 1024 * 1024) {
                    error("File bahut badi hai (25 MB se zyada) — chhoti file bhejo")
                }
                // Safe filename: no path separators or shell surprises.
                val safe = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    .trim('.', '_').ifBlank { "attachment" }
                val dir = java.io.File(app.paths.homeDir, "projects/attachments").apply { mkdirs() }
                var target = java.io.File(dir, safe)
                var n = 1
                while (target.exists()) {
                    val dot = safe.lastIndexOf('.')
                    val renamed = if (dot > 0) {
                        safe.substring(0, dot) + "-$n" + safe.substring(dot)
                    } else {
                        "$safe-$n"
                    }
                    target = java.io.File(dir, renamed)
                    n++
                }
                val input = contentResolver.openInputStream(uri)
                    ?: error("File nahi khuli")
                try {
                    // Enforce the cap during the copy too: some providers
                    // report no SIZE (-1), and an uncapped copy of a huge
                    // file would fill app storage before any check fired.
                    input.use { src ->
                        target.outputStream().use { dst ->
                            val buf = ByteArray(64 * 1024)
                            var copied = 0L
                            while (true) {
                                val read = src.read(buf)
                                if (read < 0) break
                                copied += read
                                if (copied > 25L * 1024 * 1024) {
                                    error("File bahut badi hai (25 MB se zyada) — chhoti file bhejo")
                                }
                                dst.write(buf, 0, read)
                            }
                        }
                    }
                } catch (e: Exception) {
                    target.delete() // never leave a partial attachment behind
                    throw e
                }
                target.name
            }
            runOnUiThread {
                result.onSuccess { name ->
                    // Relative path: agent cwd is the Linux home, and not
                    // every tool expands a literal ~.
                    val note = "[Attached file: projects/attachments/$name — please read it]"
                    val existing = inputField.text.toString().trim()
                    inputField.setText(if (existing.isEmpty()) note else "$existing\n$note")
                    inputField.setSelection(inputField.text.length)
                    android.widget.Toast.makeText(
                        this, "File lag gayi: $name", android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }.onFailure { e ->
                    android.widget.Toast.makeText(
                        this, "Attach fail: ${e.message}", android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    private fun dp(v: Int): Int = UiTheme.dp(this, v)

    companion object {
        private const val REQ_ATTACH = 51
        private const val REQ_VOICE = 52
        private const val UI_PREFS = "agentenv_ui"
        private const val KEY_DRAFT = "chat_draft"
        private const val DONE_CHANNEL_ID = "agent_done"
        private const val DONE_NOTIF_ID = 1002

        // Process-wide: distinguishes "activity recreated under a live
        // turn" from "process restarted after a killed turn".
        @Volatile
        private var turnActiveInProcess = false

        @Volatile
        private var turnStartedAtInProcess = 0L

        // The currently-created chat screen, if any. Turn callbacks
        // are registered once at send time but must paint on whichever
        // instance is alive when chunks arrive.
        @Volatile
        private var liveInstance: MainActivity? = null

        // Turn-adjacent UI state that must survive recreation too.
        @Volatile
        private var retryPromptInProcess: String? = null

        @Volatile
        private var speechSuppressedInProcess = false
    }
}
