package com.example.whispertoinput

import org.junit.Assert.assertEquals
import org.junit.Test

class TranscriptionSpacingTest {
    private fun insert(before: String, speech: String, after: String = ""): String {
        val spacing = TranscriptionSpacing { CursorEdges(before.lastOrNull(), after.firstOrNull()) }
        return before + spacing.format(speech) + after
    }

    @Test fun separatesWordsAndSentencesWithoutALeadingOrTrailingSpaceAtFieldEdges() {
        assertEquals("Afterwards. But then", insert("Afterwards.", "But then"))
        assertEquals("She said she would be", insert("She said", "she would be"))
        assertEquals("However, I think", insert("However,", "I think"))
        assertEquals("Hello", insert("", "Hello"))
        assertEquals("Yes! Really?", insert("Yes!", "Really?"))
    }

    @Test fun handlesBothSidesOfInsertionAndRespectsExistingWhitespace() {
        assertEquals("I completely agree", insert("I", "completely", "agree"))
        assertEquals("I completely agree", insert("I ", "completely", " agree"))
        assertEquals("First. Second", insert("", "First.", "Second"))
        assertEquals("Hello\nworld", insert("Hello\n", "world"))
        assertEquals("Hello, everyone.", insert("Hello", ", everyone", "."))
        assertEquals("(for example)", insert("(", "for example", ")"))
    }

    @Test fun probesAtOpenAndReadsFreshEdgesForEveryInsertion() {
        var reads = 0
        var edges = CursorEdges(null, null)
        val spacing = TranscriptionSpacing { reads++; edges }
        assertEquals(1, reads)
        edges = CursorEdges('.', null)
        assertEquals(" Next", spacing.format("Next"))
        edges = CursorEdges(null, 'a')
        assertEquals("Then ", spacing.format("Then"))
        assertEquals(3, reads)
    }

    @Test fun unavailableAtOpenAlwaysAppendsEvenAfterPunctuationUntilNextSession() {
        var reads = 0
        fun read(): CursorEdges? = if (++reads == 1) null else CursorEdges(null, null)
        val spacing = TranscriptionSpacing(::read)
        for (text in listOf("hello", "Done.", "Yes!", "Really?", "Wait…", "Already spaced  ")) {
            assertEquals(text.trimEnd() + " ", spacing.format(text))
        }
        assertEquals(1, reads)
        assertEquals("Next", TranscriptionSpacing(::read).format("Next"))
    }

    @Test fun failureDuringInsertionAlsoDisablesFurtherReads() {
        var reads = 0
        val spacing = TranscriptionSpacing {
            if (++reads == 1) CursorEdges('x', null) else error("Editor unavailable")
        }
        assertEquals("First. ", spacing.format("First."))
        assertEquals("Second ", spacing.format("Second"))
        assertEquals(2, reads)
    }

    @Test fun exceptionAtOpenFallsBackAndBlankSpeechStaysBlank() {
        val spacing = TranscriptionSpacing { throw UnsupportedOperationException() }
        assertEquals("Done. ", spacing.format("Done."))
        assertEquals("", spacing.format(""))
    }
}
