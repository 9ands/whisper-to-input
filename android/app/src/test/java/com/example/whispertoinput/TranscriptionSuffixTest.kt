package com.example.whispertoinput

import org.junit.Assert.assertEquals
import org.junit.Test

class TranscriptionSuffixTest {
    @Test
    fun addsOneSpaceAfterWordsAndNonTerminalPunctuation() {
        for (text in listOf("hello", "next,", "note:", "wait;", "“hello”", "3.14")) {
            assertEquals("$text ", TranscriptionSuffix.append(text))
        }
    }

    @Test
    fun leavesSentenceEndingsIntactEvenInsideQuotesOrBrackets() {
        for (text in listOf("Done.", "Really?", "Yes!", "Wait…", "“Done.”", "(What?!)", "好。", "نعم؟")) {
            assertEquals(text, TranscriptionSuffix.append(text))
        }
    }

    @Test
    fun doesNotAddSpaceToEmptyOrAlreadySpacedText() {
        for (text in listOf("", " ", "hello ", "hello\n")) {
            assertEquals(text, TranscriptionSuffix.append(text))
        }
    }
}
