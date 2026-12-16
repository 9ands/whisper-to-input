package com.example.whispertoinput

internal object TranscriptionSuffix {
    private const val SENTENCE_ENDINGS = ".!?…。！？؟۔।॥"
    private const val CLOSING_MARKS = "\"'”’»›)]}」』】）"

    fun append(text: String): String {
        if (text.isEmpty() || text.last().isWhitespace()) return text
        val last = text.lastOrNull { it !in CLOSING_MARKS }
        return if (last != null && last in SENTENCE_ENDINGS) text else "$text "
    }
}
