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

data class UserConfig(
    val agent: AgentBackend,
    val preset: ProviderPreset,
    val baseUrl: String,
    val model: String,
    val apiKey: String,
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
        return UserConfig(
            agent = agent,
            preset = preset,
            baseUrl = baseUrl,
            model = model,
            apiKey = apiKey,
        )
    }

    fun save(config: UserConfig) {
        prefs.edit()
            .putString(KEY_AGENT, config.agent.id)
            .putString(KEY_PRESET, config.preset.id)
            .putString(KEY_BASE_URL, config.baseUrl.trim())
            .putString(KEY_MODEL, config.model.trim())
            .putString(KEY_API_KEY, config.apiKey.trim())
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
    }
}
