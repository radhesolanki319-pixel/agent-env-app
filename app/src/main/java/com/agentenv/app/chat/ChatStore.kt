package com.agentenv.app.chat

import com.agentenv.app.env.EnvPaths
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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

    // History writes (JSON build + fsync) used to run on the caller's
    // thread — usually the main thread during streaming, where an
    // fsync can visibly stutter the chat. Saves now snapshot under
    // the lock and write on one background thread; rapid saves
    // coalesce to the newest snapshot instead of queueing up.
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "chat-store-writer").apply { isDaemon = true }
    }
    private val pendingSnapshot = AtomicReference<List<ChatMessage>?>(null)
    private val writerActive = AtomicBoolean(false)

    /** Block (briefly) until the newest queued save is on disk.
     *  Called when the app backgrounds, so a kill right after cannot
     *  lose the last bubbles to a still-queued async write. */
    fun flush() {
        if (pendingSnapshot.get() == null && !writerActive.get()) return
        runCatching {
            writer.submit { drainSaves() }.get(1_500, TimeUnit.MILLISECONDS)
        }
    }

    private fun drainSaves() {
        while (true) {
            val snapshot = pendingSnapshot.getAndSet(null) ?: break
            writeSnapshot(snapshot)
        }
        writerActive.set(false)
        // A save may have landed between the last check and clearing
        // the flag; if so, restart the drain instead of stranding it.
        if (pendingSnapshot.get() != null && writerActive.compareAndSet(false, true)) {
            writer.execute { drainSaves() }
        }
    }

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

    /** Remove one bubble (long-press menu). Returns false when the id is
     *  not in the store (e.g. the unsaved welcome bubble). */
    fun remove(id: String): Boolean {
        synchronized(lock) {
            ensureLoaded()
            val removed = messages.removeAll { it.id == id }
            if (removed) saveLocked()
            return removed
        }
    }

    fun clear() {
        synchronized(lock) {
            // Mark loaded first: clearing before the first load must not
            // let a later ensureLoaded() resurrect the old history file
            // contents into memory after the wipe.
            loaded = true
            messages.clear()
            saveLocked()
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        if (!historyFile.isFile) return
        // A restored/hand-edited history far beyond anything the save
        // path writes (100 bubbles x 60k chars) must not OOM or stall
        // launch on readText: preserve it aside like a corrupt file.
        if (historyFile.length() > MAX_HISTORY_FILE_BYTES) {
            runCatching {
                historyFile.copyTo(
                    File(paths.agentEnvDir, "chat_history.bad.json"),
                    overwrite = true,
                )
            }
            return
        }
        val parsed = runCatching {
            val arr = JSONArray(historyFile.readText())
            val seenIds = HashSet<String>()
            for (i in 0 until arr.length()) {
                // One malformed entry (hand-edited/restored file) must
                // not throw away the whole history: skip just that row.
                val obj = runCatching { arr.getJSONObject(i) }.getOrNull() ?: continue
                // Duplicate ids would make bubble lookup/update hit the
                // wrong row; keep the first copy only. Entries with no
                // id get a fresh one so they stay addressable.
                val mid = obj.optString("id", "").ifBlank { UUID.randomUUID().toString() }
                if (!seenIds.add(mid)) continue
                messages.add(
                    ChatMessage(
                        id = mid,
                        isUser = obj.optBoolean("isUser", false),
                        // Cap on load too, not just on save: one giant
                        // restored bubble must not bloat memory/views.
                        text = obj.optString("text", "")
                            .let {
                                if (it.length > MAX_PERSISTED_CHARS) {
                                    it.take(MAX_PERSISTED_CHARS) +
                                        "\n\n[Baaki hissa history me save nahi hua — bahut lamba tha.]"
                                } else it
                            },
                        agentLabel = obj.optString("agentLabel", "").take(100),
                        isStreaming = obj.optBoolean("isStreaming", false),
                        createdAt = obj.optLong("createdAt", 0L),
                    )
                )
            }
        }
        // A hand-edited or restored history file could hold far more
        // than the save path ever writes; keep only the newest 200 so
        // launch never builds thousands of bubble views.
        while (messages.size > 200) messages.removeAt(0)
        if (parsed.isFailure) {
            // Never silently overwrite an unreadable history: keep the
            // original bytes aside so nothing is lost for good, then
            // start clean (a half-written file from a killed process
            // must not wedge every future launch).
            messages.clear()
            runCatching {
                val bad = File(paths.agentEnvDir, "chat_history.bad.json")
                historyFile.copyTo(bad, overwrite = true)
            }
        }
    }

    private fun saveLocked() {
        // Bound in-memory growth too, not just the file: a very long
        // session must not hold every bubble forever.
        while (messages.size > 200) messages.removeAt(0)
        pendingSnapshot.set(messages.toList())
        if (writerActive.compareAndSet(false, true)) {
            writer.execute { drainSaves() }
        }
    }

    private fun writeSnapshot(snapshot: List<ChatMessage>) {
        runCatching {
            paths.agentEnvDir.mkdirs()
            val arr = JSONArray()
            val tail = if (snapshot.size > 100) snapshot.subList(snapshot.size - 100, snapshot.size) else snapshot
            for (m in tail) {
                if (m.text.isBlank()) continue
                val obj = JSONObject()
                obj.put("id", m.id)
                obj.put("isUser", m.isUser)
                // Cap what is persisted per bubble: one giant pasted log
                // or runaway reply must not bloat the history file and
                // slow every launch. In-memory text stays whole.
                obj.put(
                    "text",
                    if (m.text.length > MAX_PERSISTED_CHARS) {
                        m.text.take(MAX_PERSISTED_CHARS) +
                            "\n\n[Baaki hissa history me save nahi hua — bahut lamba tha.]"
                    } else {
                        m.text
                    },
                )
                obj.put("agentLabel", m.agentLabel)
                obj.put("isStreaming", m.isStreaming)
                obj.put("createdAt", m.createdAt)
                arr.put(obj)
            }
            // Atomic replace: write beside the target, then rename over
            // it, so a kill mid-write leaves either the old or the new
            // complete file — never a torn one.
            val tmp = File(paths.agentEnvDir, "chat_history.json.tmp")
            java.io.FileOutputStream(tmp).use { out ->
                out.write(arr.toString().toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(historyFile)) {
                // Rename within one directory should not fail; if it
                // does, keep the tmp file for manual recovery instead
                // of tearing the live history with a direct write.
                tmp.copyTo(File(paths.agentEnvDir, "chat_history.recovery.json"), overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        private const val MAX_PERSISTED_CHARS = 60_000
        private const val MAX_HISTORY_FILE_BYTES = 8L * 1024 * 1024
    }
}
