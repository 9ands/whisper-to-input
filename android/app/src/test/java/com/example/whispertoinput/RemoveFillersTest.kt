package com.example.whispertoinput

import org.junit.Assert.assertEquals
import org.junit.Test

class RemoveFillersTest {
    @Test fun removesRepeatedFillersAndTheirPunctuation() {
        for (fillers in listOf("uh, mm,", "uh, uh,", "um. Um.", "UH, mM, uM...")) {
            assertEquals("", removeFillers(fillers))
            assertEquals("Hello.", removeFillers("$fillers Hello."))
            assertEquals("I agree.", removeFillers("I, $fillers agree."))
            assertEquals("Done.", removeFillers("Done. $fillers"))
        }
    }

    @Test fun leavesOtherWordsAndUnrelatedFormattingAlone() {
        val text = "Umber, summer, uhura, hmm, 10mm, résumé.\nNext  line."
        assertEquals(text, removeFillers(text))
        assertEquals(text, removeFillers("Um, $text"))
    }

    @Test fun keepsSentenceBoundariesAndSeparatesWords() {
        assertEquals("First. Second.", removeFillers("First. Um. Second."))
        assertEquals("I think so.", removeFillers("I um think UH,so."))
        assertEquals("Yes", removeFillers("Yes, uh, mm,"))
        assertEquals("Yes, please.", removeFillers("Yes, please. Um."))
    }
}
