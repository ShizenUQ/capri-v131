package com.caprichooms.capricore

import java.util.Locale

/**
 * Conversational mood extraction.
 *
 * The LLM is told to start every reply with `[MOOD: <expression>]`. This file parses that tag out of the
 * (possibly token-split) stream so it never reaches the chat bubbles, the overlay bubble or TTS, and maps
 * it onto one of the sprite expressions Capri actually owns.
 */
object CapriMood {

    /** The only expressions the model may pick. Every entry is also a real sprite / avatar-catalog id. */
    val ALLOWED: List<String> = listOf(
        "neutral", "happy", "smirk", "annoyed", "concerned", "surprised",
        "skeptical", "flirty", "thinking", "focused", "sleepy"
    )

    /** Used when a reply carries no (or an unreadable) mood tag. Flip to "smirk" here if you prefer. */
    const val FALLBACK = "neutral"

    private val SYNONYMS: Map<String, String> = mapOf(
        "excited" to "happy", "joy" to "happy", "joyful" to "happy", "laughing" to "happy",
        "laugh" to "happy", "cheerful" to "happy", "pleased" to "happy", "proud" to "happy",
        "amused" to "smirk", "smug" to "smirk", "playful" to "flirty", "teasing" to "flirty",
        "wink" to "flirty", "angry" to "annoyed", "irritated" to "annoyed", "mad" to "annoyed",
        "frustrated" to "annoyed", "sad" to "concerned", "worried" to "concerned",
        "anxious" to "concerned", "embarrassed" to "concerned", "sympathetic" to "concerned",
        "shocked" to "surprised", "astonished" to "surprised", "amazed" to "surprised",
        "confused" to "skeptical", "doubtful" to "skeptical", "suspicious" to "skeptical",
        "curious" to "thinking", "pondering" to "thinking", "thoughtful" to "thinking",
        "serious" to "focused", "attentive" to "focused", "determined" to "focused",
        "tired" to "sleepy", "drowsy" to "sleepy", "calm" to "neutral", "idle" to "neutral"
    )

    /** Maps a raw label to an allowed mood, or null if it cannot be understood. */
    fun normalize(raw: String?): String? {
        val key = raw?.trim()?.lowercase(Locale.ROOT)?.replace(Regex("[\\s_\\-]+"), "") ?: return null
        if (key.isEmpty()) return null
        if (key in ALLOWED) return key
        return SYNONYMS[key]
    }

    private val TAG = Regex(
        "\\[\\s*MOOD\\s*[:=]\\s*([A-Za-z][A-Za-z _\\-]{0,23}?)\\s*\\]",
        RegexOption.IGNORE_CASE
    )

    /** Non-streaming helper: removes every mood tag and returns (cleanText, firstMoodOrNull). */
    fun stripAll(text: String): Pair<String, String?> {
        var first: String? = null
        val cleaned = TAG.replace(text) { m ->
            if (first == null) first = normalize(m.groupValues[1]) ?: FALLBACK
            ""
        }
        return cleaned.replace(Regex("[ \\t]{2,}"), " ").trim() to first
    }

    /** Streaming filter: feed raw tokens, receive text that is safe to display and speak. */
    class StreamFilter {
        private enum class Verdict { COMPLETE, PARTIAL, NOT_TAG }

        private val hold = StringBuilder()
        private var newMood: String? = null
        private var seenTag = false
        private var emittedText = false
        private var lastEmittedChar: Char? = null
        private var swallowLeadingSpace = false

        /** True once any visible (non-blank) character has been released. */
        val hasEmittedText: Boolean get() = emittedText

        /** Returns the first parsed mood exactly once (null otherwise). */
        fun consumeNewMood(): String? {
            val m = newMood
            newMood = null
            return m
        }

        fun feed(chunk: String): String {
            hold.append(chunk)
            return drain(final = false)
        }

        /** Call at end of stream: releases anything still held (e.g. an unfinished "[MOO"). */
        fun finish(): String = drain(final = true)

        private fun drain(final: Boolean): String {
            val out = StringBuilder()
            while (hold.isNotEmpty()) {
                if (swallowLeadingSpace || (!emittedText && out.isEmpty())) {
                    var i = 0
                    while (i < hold.length && hold[i].isWhitespace()) i++
                    if (i > 0) hold.delete(0, i)
                    if (hold.isEmpty()) break
                    swallowLeadingSpace = false
                }
                val open = hold.indexOf("[")
                if (open < 0) {
                    emit(out, hold.toString())
                    hold.clear()
                    break
                }
                if (open > 0) {
                    emit(out, hold.substring(0, open))
                    hold.delete(0, open)
                }
                when (classify(hold.toString())) {
                    Verdict.COMPLETE -> {
                        val m = TAG.find(hold.toString())!!
                        if (!seenTag) {
                            seenTag = true
                            newMood = normalize(m.groupValues[1]) ?: FALLBACK
                        }
                        hold.delete(0, m.value.length)
                        val prev = lastEmittedChar
                        swallowLeadingSpace = prev == null || prev.isWhitespace()
                    }
                    Verdict.PARTIAL -> {
                        if (final) {
                            emit(out, hold.toString())
                            hold.clear()
                        }
                        break
                    }
                    Verdict.NOT_TAG -> {
                        emit(out, "[")
                        hold.delete(0, 1)
                    }
                }
            }
            return out.toString()
        }

        private fun emit(out: StringBuilder, text: String) {
            if (text.isEmpty()) return
            out.append(text)
            lastEmittedChar = text.last()
            if (text.any { !it.isWhitespace() }) emittedText = true
        }

        /** [s] always starts with '['. */
        private fun classify(s: String): Verdict {
            if (TAG.matchAt(s, 0) != null) return Verdict.COMPLETE
            if (s.length > 48) return Verdict.NOT_TAG
            val t = s.substring(1).trimStart().uppercase(Locale.ROOT)
            if (t.length <= 4) return if ("MOOD".startsWith(t)) Verdict.PARTIAL else Verdict.NOT_TAG
            if (!t.startsWith("MOOD")) return Verdict.NOT_TAG
            val r = t.substring(4).trimStart()
            if (r.isEmpty()) return Verdict.PARTIAL
            if (r[0] != ':' && r[0] != '=') return Verdict.NOT_TAG
            val label = r.substring(1).trimStart()
            if (label.length > 24 + 4) return Verdict.NOT_TAG
            return if (label.all { it.isLetter() || it == ' ' || it == '_' || it == '-' }) {
                Verdict.PARTIAL
            } else {
                Verdict.NOT_TAG
            }
        }
    }

    /**
     * Wraps a stream consumer: mood tags are removed before [onDelta] sees any text, [onMood] fires as soon as
     * the tag is read (before the text that follows it), and a fallback mood is guaranteed.
     */
    class Sink(
        private val onDelta: (String) -> Unit,
        private val onMood: (String) -> Unit
    ) {
        private val filter = StreamFilter()
        private val cleaned = StringBuilder()
        private var moodSent = false

        fun accept(chunk: String) {
            release(filter.feed(chunk))
        }

        /** Flushes the filter and returns the full clean reply. */
        fun finish(): String {
            release(filter.finish())
            if (!moodSent) sendMood(FALLBACK)
            return cleaned.toString().trim()
        }

        private fun release(out: String) {
            filter.consumeNewMood()?.let { sendMood(it) }
            if (out.isEmpty()) return
            if (!moodSent && filter.hasEmittedText) sendMood(FALLBACK)
            cleaned.append(out)
            onDelta(out)
        }

        private fun sendMood(mood: String) {
            moodSent = true
            try {
                onMood(mood)
            } catch (_: Throwable) {
            }
        }
    }
}
