package com.example.whispertoinput

/** A null edge is a field boundary. A missing pair means the editor couldn't supply context. */
internal data class CursorEdges(val before: Char?, val after: Char?)

/** One instance per editor session. Keep only the capability result between insertions. */
internal class TranscriptionSpacing(private val readEdges: () -> CursorEdges?) {
    private var hasContext = readSafely() != null

    private fun readSafely(): CursorEdges? = try {
        readEdges()
    } catch (_: RuntimeException) {
        null
    }

    fun format(text: String): String {
        if (text.isBlank()) return text
        val edges = if (hasContext) readSafely() else null
        if (edges == null) {
            hasContext = false
            return text.trimEnd() + " "
        }
        return buildString {
            if (edges.before != null && needsSpace(edges.before, text.first())) append(' ')
            append(text)
            if (edges.after != null && needsSpace(text.last(), edges.after)) append(' ')
        }
    }

    private fun needsSpace(left: Char, right: Char): Boolean =
        (left.isLetterOrDigit() || left in ".,!?:;…。！？؟۔।॥)]}”’»›」』】）\"'") &&
            (right.isLetterOrDigit() || right in "([{“‘«‹「『【（\"")
}
