package com.example.whispertoinput

import com.example.whispertoinput.keyboard.WhisperKeyboard
import org.junit.Assert.assertEquals
import org.junit.Test

class WhisperKeyboardRetryFormattingTest {
    @Test
    fun formatRetryDetailLowercasesNormalSentencesAndPreservesAcronyms() {
        assertEquals(
            "could not reach the server.",
            WhisperKeyboard.formatRetryDetail("Could not reach the server."),
        )
        assertEquals(
            "the server rejected authentication.",
            WhisperKeyboard.formatRetryDetail("The server rejected authentication."),
        )
        assertEquals(
            "HTTPS is required unless Allow unsecure HTTP is enabled.",
            WhisperKeyboard.formatRetryDetail("HTTPS is required unless Allow unsecure HTTP is enabled."),
        )
        assertEquals(
            "API keys cannot be sent over HTTP.",
            WhisperKeyboard.formatRetryDetail("API keys cannot be sent over HTTP."),
        )
        assertEquals("", WhisperKeyboard.formatRetryDetail(""))
    }
}
