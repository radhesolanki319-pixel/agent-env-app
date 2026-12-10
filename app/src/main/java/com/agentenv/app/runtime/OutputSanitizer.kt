package com.agentenv.app.runtime

// Strips ANSI escape sequences, OSC sequences, and terminal control characters
// so chat bubbles display clean text only.
object OutputSanitizer {
    private val OSC_REGEX = Regex("\u001B\\][^\u0007\u001B]*(?:\u0007|\u001B\\\\)")
    private val CSI_REGEX = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
    private val ESC_REGEX = Regex("\u001B[@-Z\\\\-_]")
    private val CTRL_REGEX = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F]")

    fun cleanChunk(raw: String): String {
        if (raw.isEmpty()) return ""
        var text = raw.replace("\r\n", "\n")
        // Handle carriage-return progress overwrites cleanly.
        if ('\r' in text) {
            val lines = text.split('\n')
            text = lines.joinToString("\n") { line ->
                val idx = line.lastIndexOf('\r')
                if (idx >= 0) line.substring(idx + 1) else line
            }
        }
        text = OSC_REGEX.replace(text, "")
        text = CSI_REGEX.replace(text, "")
        text = ESC_REGEX.replace(text, "")
        text = CTRL_REGEX.replace(text, "")
        return text
    }

    fun cleanLine(raw: String): String = cleanChunk(raw).trim()
}
