package com.example.whispertoinput

// Include a comma introducing a hesitation, but keep the previous sentence's full stop.
private val filler = Regex("""(?:,[ \t]*)?\b(?:um|uh|mm)\b[,.]*[ \t]*""", RegexOption.IGNORE_CASE)

internal fun removeFillers(text: String): String {
    if (!filler.containsMatchIn(text)) return text
    return filler.replace(text) { match ->
        val before = text.getOrNull(match.range.first - 1)
        val after = text.getOrNull(match.range.last + 1)
        if (before?.isLetterOrDigit() == true && after?.isLetterOrDigit() == true) " " else ""
    }.trim()
}
