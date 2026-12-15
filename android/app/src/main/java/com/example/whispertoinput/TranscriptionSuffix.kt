package com.example.whispertoinput

/** Pure allowlist and formatting helper for suffixes requested when stopping dictation. */
internal object TranscriptionSuffix {
    const val NONE = ""
    const val SPACE = " "
    const val NEWLINE = "\n"

    fun normalize(attachToEnd: String): String = when (attachToEnd) {
        SPACE -> SPACE
        NEWLINE, "\r\n" -> NEWLINE
        else -> NONE
    }

    fun resolveForTranscription(
        currentSuffix: String,
        isStoppingRecording: Boolean,
        attachToEnd: String,
    ): String = if (isStoppingRecording) normalize(attachToEnd) else normalize(currentSuffix)

    fun append(text: String, attachToEnd: String, trailingSpace: Boolean): String {
        val explicitSuffix = normalize(attachToEnd)
        val suffix = when {
            explicitSuffix.isNotEmpty() -> explicitSuffix
            trailingSpace -> SPACE
            else -> NONE
        }
        return text + suffix
    }
}
