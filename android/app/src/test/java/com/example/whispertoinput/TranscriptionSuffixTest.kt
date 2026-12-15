package com.example.whispertoinput

import org.junit.Assert.assertEquals
import org.junit.Test

class TranscriptionSuffixTest {
    @Test
    fun normalizesAllowedSuffixesAndRejectsDisallowedValues() {
        assertEquals("\n", TranscriptionSuffix.normalize("\n"))
        assertEquals("\n", TranscriptionSuffix.normalize("\r\n"))
        assertEquals(" ", TranscriptionSuffix.normalize(" "))
        assertEquals("", TranscriptionSuffix.normalize(""))
        assertEquals("", TranscriptionSuffix.normalize("\r"))
        assertEquals("", TranscriptionSuffix.normalize("\t"))
        assertEquals("", TranscriptionSuffix.normalize("  "))
        assertEquals("", TranscriptionSuffix.normalize("\n\n"))
        assertEquals("", TranscriptionSuffix.normalize("extra"))
    }

    @Test
    fun enterSuffixAppendsAndroidNewlineWithoutFallingBackToTrailingSpace() {
        assertEquals("hello\n", TranscriptionSuffix.append("hello", "\n", trailingSpace = false))
        assertEquals("hello\n", TranscriptionSuffix.append("hello", "\n", trailingSpace = true))
        assertEquals("hello\n", TranscriptionSuffix.append("hello", "\r\n", trailingSpace = false))
        assertEquals("hello\n", TranscriptionSuffix.append("hello", "\r\n", trailingSpace = true))
    }

    @Test
    fun spaceSuffixAppendsSingleSpaceRegardlessOfTrailingSpaceSetting() {
        assertEquals("hello ", TranscriptionSuffix.append("hello", " ", trailingSpace = false))
        assertEquals("hello ", TranscriptionSuffix.append("hello", " ", trailingSpace = true))
    }

    @Test
    fun micStopAppliesTrailingSpaceSettingOnlyWhenEnabled() {
        assertEquals("hello ", TranscriptionSuffix.append("hello", "", trailingSpace = true))
        assertEquals("hello", TranscriptionSuffix.append("hello", "", trailingSpace = false))
        assertEquals("hello ", TranscriptionSuffix.append("hello", "\t", trailingSpace = true))
        assertEquals("hello", TranscriptionSuffix.append("hello", "\t", trailingSpace = false))
    }

    @Test
    fun resolveForTranscriptionCapturesStopSuffixAndPreservesItAcrossRetries() {
        val enterStop = TranscriptionSuffix.resolveForTranscription(
            currentSuffix = "",
            isStoppingRecording = true,
            attachToEnd = "\n",
        )
        assertEquals("\n", enterStop)

        val crlfStop = TranscriptionSuffix.resolveForTranscription(
            currentSuffix = "",
            isStoppingRecording = true,
            attachToEnd = "\r\n",
        )
        assertEquals("\n", crlfStop)

        val retriedEnter = TranscriptionSuffix.resolveForTranscription(
            currentSuffix = enterStop,
            isStoppingRecording = false,
            attachToEnd = "",
        )
        assertEquals("\n", retriedEnter)
        assertEquals("hello\n", TranscriptionSuffix.append("hello", retriedEnter, trailingSpace = true))

        val spaceStop = TranscriptionSuffix.resolveForTranscription(
            currentSuffix = enterStop,
            isStoppingRecording = true,
            attachToEnd = " ",
        )
        assertEquals(" ", spaceStop)

        val retriedSpace = TranscriptionSuffix.resolveForTranscription(
            currentSuffix = spaceStop,
            isStoppingRecording = false,
            attachToEnd = "",
        )
        assertEquals(" ", retriedSpace)
        assertEquals("hello ", TranscriptionSuffix.append("hello", retriedSpace, trailingSpace = false))

        val micStop = TranscriptionSuffix.resolveForTranscription(
            currentSuffix = enterStop,
            isStoppingRecording = true,
            attachToEnd = "",
        )
        assertEquals("", micStop)

        val retriedMic = TranscriptionSuffix.resolveForTranscription(
            currentSuffix = micStop,
            isStoppingRecording = false,
            attachToEnd = "",
        )
        assertEquals("", retriedMic)
        assertEquals("hello ", TranscriptionSuffix.append("hello", retriedMic, trailingSpace = true))
        assertEquals("hello", TranscriptionSuffix.append("hello", retriedMic, trailingSpace = false))
    }
}
