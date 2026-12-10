package com.agentenv.app.ui

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan

/**
 * Tiny markdown renderer for chat bubbles: headings, **bold**, `code`,
 * fenced code blocks (monospace, fences hidden) and - / * bullets.
 * Deliberately small — no dependency, chat stays clean, raw markers
 * never show to the user.
 */
object MarkdownLite {

    fun render(raw: String): CharSequence {
        val out = SpannableStringBuilder()
        var inFence = false
        val lines = raw.split("\n")
        for ((idx, line) in lines.withIndex()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("```")) {
                inFence = !inFence
                continue
            }
            if (out.isNotEmpty()) out.append("\n")
            when {
                inFence -> appendStyled(out, line, mono = true)
                trimmed.startsWith("#") -> {
                    val text = trimmed.trimStart('#').trim()
                    val start = out.length
                    appendInline(out, text)
                    if (out.length > start) {
                        out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        out.setSpan(RelativeSizeSpan(1.12f), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
                trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                    out.append("•  ")
                    appendInline(out, trimmed.substring(2))
                }
                else -> appendInline(out, line)
            }
            if (idx == lines.lastIndex && inFence) {
                // Unterminated fence while streaming: nothing extra needed.
            }
        }
        return out
    }

    private fun appendStyled(out: SpannableStringBuilder, text: String, mono: Boolean) {
        val start = out.length
        out.append(text)
        if (mono && out.length > start) {
            out.setSpan(TypefaceSpan("monospace"), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            out.setSpan(RelativeSizeSpan(0.92f), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    /** Handles **bold** and `code` inline; unmatched markers stay literal. */
    private fun appendInline(out: SpannableStringBuilder, line: String) {
        var i = 0
        while (i < line.length) {
            when {
                line.startsWith("**", i) -> {
                    val end = line.indexOf("**", i + 2)
                    if (end > i + 2) {
                        val start = out.length
                        out.append(line.substring(i + 2, end))
                        out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = end + 2
                    } else {
                        out.append(line[i]); i++
                    }
                }
                line[i] == '`' -> {
                    val end = line.indexOf('`', i + 1)
                    if (end > i + 1) {
                        val start = out.length
                        out.append(line.substring(i + 1, end))
                        out.setSpan(TypefaceSpan("monospace"), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = end + 1
                    } else {
                        out.append(line[i]); i++
                    }
                }
                else -> {
                    out.append(line[i]); i++
                }
            }
        }
    }
}
