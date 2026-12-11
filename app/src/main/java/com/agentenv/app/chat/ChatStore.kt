package com.agentenv.app.chat

import com.agentenv.app.env.EnvPaths
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val isUser: Boolean,
    val text: String,
    val agentLabel: String = "",
    val isStreaming: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
)

class ChatStore(private val paths: EnvPaths) {
    private val lock = Any()
    private val messages = ArrayList<ChatMessage>()
    private val historyFile: File get() = File(paths.agentEnvDir, "chat_history.json")
    private var loaded = false

    fun list(): List<ChatMessage> {
        synchronized(lock) {
            ensureLoaded()
            return messages.toList()
        }
    }

    fun add(msg: ChatMessage): ChatMessage {
        synchronized(lock) {
            ensureLoaded()
            messages.add(msg)
            saveLocked()
            return msg
        }
    }

    fun updateText(id: String, newText: String, streaming: Boolean) {
        synchronized(lock) {
            ensureLoaded()
            val idx = messages.indexOfFirst { it.id == id }
            if (idx >= 0) {
                messages[idx] = messages[idx].copy(text = newText, isStreaming = streaming)
                // Persist partial answers too (throttled): if the app is
                // killed mid-turn, the half-written reply must survive
                // instead of reverting to a stuck "Thinking..." bubble.
                val now = System.currentTimeMillis()
                if (!streaming || now - lastStreamSaveAt >= 3_000) {
                    lastStreamSaveAt = now
                    saveLocked()
                }
            }
        }
    }

    private var lastStreamSaveAt = 0L

    /**
     * If the last saved bubble was still streaming when the process died,
     * that turn never finished: mark it interrupted (keeping any partial
     * text) and return the user prompt before it so the UI can offer a
     * one-tap resend. Returns null when nothing was interrupted.
     * Also heals pre-v0.14 histories where a dead turn left a permanent
     * "Thinking..." bubble (streaming flag was not persisted then).
     */
    fun recoverInterrupted(): String? {
        synchronized(lock) {
            ensureLoaded()
            val last = messages.lastOrNull() ?: return null
            if (last.isUser) return null
            val stuck = last.isStreaming || last.text.trim() == "Thinking..."
            if (!stuck) return null
            val note = "[Jawab adhoora reh gaya — app beech me band ho gaya tha.]"
            val healed = if (last.text.isBlank() || last.text.trim() == "Thinking...") {
                note
            } else {
                last.text.trimEnd() + "\n\n" + note
            }
            messages[messages.lastIndex] =
                last.copy(text = healed, isStreaming = false)
            saveLocked()
            return messages.dropLast(1).lastOrNull { it.isUser }?.text
        }
    }

    fun clear() {
        synchronized(lock) {
            messages.clear()
            saveLocked()
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        if (!historyFile.isFile) return
        runCatching {
            val arr = JSONArray(historyFile.readText())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                messages.add(
                    ChatMessage(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        isUser = obj.optBoolean("isUser", false),
                        text = obj.optString("text", ""),
                        agentLabel = obj.optString("agentLabel", ""),
                        isStreaming = obj.optBoolean("isStreaming", false),
                        createdAt = obj.optLong("createdAt", 0L),
                    )
                )
            }
        }
    }

    private fun saveLocked() {
        runCatching {
            paths.agentEnvDir.mkdirs()
            val arr = JSONArray()
            val tail = if (messages.size > 100) messages.subList(messages.size - 100, messages.size) else messages
            for (m in tail) {
                if (m.text.isBlank()) continue
                val obj = JSONObject()
                obj.put("id", m.id)
                obj.put("isUser", m.isUser)
                obj.put("text", m.text)
                obj.put("agentLabel", m.agentLabel)
                obj.put("isStreaming", m.isStreaming)
                obj.put("createdAt", m.createdAt)
                arr.put(obj)
            }
            historyFile.writeText(arr.toString())
        }
    }
}
