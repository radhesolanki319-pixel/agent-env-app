package com.agentenv.app.config

import android.content.Context
import android.content.SharedPreferences

enum class AgentBackend(val id: String, val displayName: String) {
    CLAUDE("claude", "Claude Code"),
    AGY("agy", "Antigravity (agy)"),
    SHELL("shell", "Linux Shell");

    companion object {
        fun fromId(id: String?): AgentBackend =
            entries.firstOrNull { it.id == id } ?: CLAUDE
    }
}

enum class ProviderPreset(val id: String, val displayName: String, val defaultBaseUrl: String, val defaultModel: String) {
    FREELLMAPI("freellmapi", "FreeLLMAPI (Default)", "https://freellmapi-backup.onrender.com/v1", "qwen3-235b"),
    ANTHROPIC("anthropic", "Anthropic Direct", "https://api.anthropic.com", "claude-sonnet-4-20250514"),
    CUSTOM("custom", "Custom OpenAI/Anthropic", "https://freellmapi-backup.onrender.com/v1", "qwen3-235b");

    companion object {
        fun fromId(id: String?): ProviderPreset =
            entries.firstOrNull { it.id == id } ?: FREELLMAPI
    }
}

// How much Claude Code may do without asking. In headless (-p) chat there
// is no approval prompt to answer, so "default" can silently block edits;
// acceptEdits is the safe middle, bypass is the user's explicit choice.
enum class PermissionMode(val id: String, val displayName: String, val cliValue: String) {
    ACCEPT_EDITS("accept_edits", "File edits auto-allow (recommended)", "acceptEdits"),
    BYPASS("bypass", "Full bypass — sab kuch auto (apna phone, apni marzi)", "bypassPermissions"),
    DEFAULT("default", "Default / ask (edits ruk sakte hain)", "default");

    companion object {
        fun fromId(id: String?): PermissionMode =
            entries.firstOrNull { it.id == id } ?: ACCEPT_EDITS
    }
}

data class UserConfig(
    val agent: AgentBackend,
    val preset: ProviderPreset,
    val baseUrl: String,
    val model: String,
    val apiKey: String,
    val permissionMode: PermissionMode = PermissionMode.ACCEPT_EDITS,
    val voiceReply: Boolean = false,
) {
    // Claude Code expects ANTHROPIC_BASE_URL without the trailing /v1 suffix.
    fun anthropicRootUrl(): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        return if (trimmed.endsWith("/v1")) trimmed.removeSuffix("/v1") else trimmed
    }

    fun openAiV1Url(): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        return when {
            trimmed.isEmpty() -> ProviderPreset.FREELLMAPI.defaultBaseUrl
            trimmed.endsWith("/v1") -> trimmed
            else -> "$trimmed/v1"
        }
    }
}

class AppSettings(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): UserConfig {
        val preset = ProviderPreset.fromId(prefs.getString(KEY_PRESET, ProviderPreset.FREELLMAPI.id))
        val agent = AgentBackend.fromId(prefs.getString(KEY_AGENT, AgentBackend.CLAUDE.id))
        val baseUrl = prefs.getString(KEY_BASE_URL, null)
            ?.takeIf { it.isNotBlank() }
            ?: ProviderPreset.FREELLMAPI.defaultBaseUrl
        val model = prefs.getString(KEY_MODEL, null)
            ?.takeIf { it.isNotBlank() }
            ?: ProviderPreset.FREELLMAPI.defaultModel
        val apiKey = prefs.getString(KEY_API_KEY, "") ?: ""
        val permissionMode = PermissionMode.fromId(prefs.getString(KEY_PERMISSION_MODE, null))
        val voiceReply = prefs.getBoolean(KEY_VOICE_REPLY, false)
        return UserConfig(
            agent = agent,
            preset = preset,
            baseUrl = baseUrl,
            model = model,
            apiKey = apiKey,
            permissionMode = permissionMode,
            voiceReply = voiceReply,
        )
    }

    fun save(config: UserConfig) {
        prefs.edit()
            .putString(KEY_AGENT, config.agent.id)
            .putString(KEY_PRESET, config.preset.id)
            .putString(KEY_BASE_URL, config.baseUrl.trim())
            .putString(KEY_MODEL, config.model.trim())
            .putString(KEY_API_KEY, config.apiKey.trim())
            .putString(KEY_PERMISSION_MODE, config.permissionMode.id)
            .putBoolean(KEY_VOICE_REPLY, config.voiceReply)
            .apply()
    }

    fun setSelectedAgent(agent: AgentBackend) {
        prefs.edit().putString(KEY_AGENT, agent.id).apply()
    }

    companion object {
        private const val PREFS_NAME = "agentenv_settings"
        private const val KEY_AGENT = "selected_agent"
        private const val KEY_PRESET = "provider_preset"
        private const val KEY_BASE_URL = "provider_base_url"
        private const val KEY_MODEL = "provider_model"
        private const val KEY_API_KEY = "provider_api_key"
        private const val KEY_PERMISSION_MODE = "permission_mode"
        private const val KEY_VOICE_REPLY = "voice_reply"
    }
}
