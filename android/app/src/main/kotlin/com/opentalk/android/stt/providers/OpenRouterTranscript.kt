package com.opentalk.android.stt.providers

import java.util.Locale

/** Port of `clean_transcript` (openrouter.rs:98-129) (Package 2). */
object OpenRouterTranscript {
    private val INTRO_PREFIXES = listOf(
        "here is", "here's", "here are", "sure", "certainly", "okay", "ok,", "the transcription", "the transcript", "transcription", "transcript",
    )
    private val LABELS = listOf("transcription:", "transcript:")
    private val QUOTE_PAIRS = listOf('"' to '"', '“' to '”')
    private val REFUSAL_OPENS = listOf(
        "i'm sorry", "i am sorry", "sorry,", "sorry!", "i can't", "i cannot", "i'm unable", "i am unable", "unfortunately",
    )
    private val ABOUT_AUDIO = listOf(
        "transcribe the audio", "transcribe this audio", "transcribe audio", "transcribe the provided audio", "no audio",
        "audio was provided", "audio provided", "audio attached", "audio file attached", "audio content", "receive any audio",
        "receive the audio", "access to the audio", "access to audio", "listen to audio", "listen to the audio",
        "process audio", "process the audio",
    )
    private val PLACEHOLDER_PAIRS = listOf('(' to ')', '[' to ']', '*' to '*', '<' to '>')
    private val PLACEHOLDER_WORDS = listOf(
        "no output", "no audio", "no speech", "no transcript", "silence", "silent", "inaudible", "unintelligible", "blank", "empty",
        "background noise", "music",
    )
    private val WHITESPACE = Regex("\\s+")

    /**
     * Removes the wrapper chat models like to add: code fences, "Here is the transcription:" preambles, a
     * `Transcript:` label and quotes around the whole answer; empty for a placeholder or a short refusal about audio.
     */
    fun clean(raw: String): String {
        var t = raw.trim()
        if (t.startsWith("```")) {
            val nl = t.indexOf('\n')
            t = if (nl < 0) "" else t.substring(nl + 1)
            val fence = t.lastIndexOf("```")
            if (fence >= 0) t = t.substring(0, fence)
            t = t.trim()
        }
        // A leading line that only introduces the transcript.
        val nl = t.indexOf('\n')
        if (nl >= 0) {
            val first = t.substring(0, nl).trim().lowercase(Locale.ROOT)
            if (first.endsWith(':') && INTRO_PREFIXES.any { first.startsWith(it) }) t = t.substring(nl + 1).trim()
        }
        for (label in LABELS) {
            if (t.length > label.length && t.regionMatches(0, label, 0, label.length, ignoreCase = true)) {
                t = t.substring(label.length).trim()
                break
            }
        }
        for ((open, close) in QUOTE_PAIRS) {
            if (t.length >= 2 && t.first() == open && t.last() == close) {
                val inner = t.substring(1, t.length - 1)
                if (open !in inner && close !in inner) {
                    t = inner.trim()
                    break
                }
            }
        }
        return if (isPlaceholder(t) || isRefusal(t)) "" else t
    }

    /**
     * A chat model that never received the audio (or declined) answers "I'm sorry, but I can't transcribe the audio."
     * Deliberately narrow: a short apology that talks about the audio input itself, so a dictated sentence such as
     * "I can't transcribe the interview until Friday" survives.
     */
    internal fun isRefusal(t: String): Boolean {
        val lower = t.trim().lowercase(Locale.ROOT).replace('’', '\'')
        if (lower.codePointCount(0, lower.length) > 240) return false
        return REFUSAL_OPENS.any { lower.startsWith(it) } && ABOUT_AUDIO.any { it in lower }
    }

    /** Chat models answer silence with a bracketed note such as `(No output)` or `[silence]`. */
    internal fun isPlaceholder(t: String): Boolean {
        val inner = PLACEHOLDER_PAIRS.firstNotNullOfOrNull { (o, c) ->
            if (t.length >= 2 && t.first() == o && t.last() == c) t.substring(1, t.length - 1) else null
        }?.trim() ?: return false
        if (inner.isEmpty() || inner.any { it == '(' || it == ')' || it == '[' || it == ']' }) return false
        if (inner.split(WHITESPACE).count { it.isNotEmpty() } > 6) return false
        val lower = inner.lowercase(Locale.ROOT)
        return PLACEHOLDER_WORDS.any { it in lower }
    }
}
