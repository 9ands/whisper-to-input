package com.example.whispertoinput

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DictationChunkQueueTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun fifoOrderingAndClearDeletesAllQueuedFiles() {
        val file1 = temporary.newFile("chunk-1.m4a").apply { writeBytes(byteArrayOf(1, 2)) }
        val file2 = temporary.newFile("chunk-2.m4a").apply { writeBytes(byteArrayOf(3, 4)) }
        val queue = DictationChunkQueue()

        assertTrue(queue.isEmpty())
        assertFalse(queue.hasRetainedAudio)

        val chunk1 = DictationChunk(file = file1, suffix = TranscriptionSuffix.SPACE, isContinuationChunk = true)
        val chunk2 = DictationChunk(file = file2, suffix = TranscriptionSuffix.NEWLINE, isContinuationChunk = false)
        queue.enqueue(chunk1)
        queue.enqueue(chunk2)

        assertEquals(2, queue.size)
        assertTrue(queue.hasRetainedAudio)
        assertSame(chunk1, queue.peek())

        // Loading bytes into chunk1 clears its file reference while preserving retained audio.
        chunk1.setLoadedAudio(byteArrayOf(1, 2))
        assertNull(chunk1.file)
        assertTrue(chunk1.hasPayload)
        assertTrue(queue.hasRetainedAudio)

        queue.clear()
        assertTrue(queue.isEmpty())
        assertFalse(queue.hasRetainedAudio)
        assertNull(chunk1.audio)
        assertNull(chunk2.file)
        assertFalse(file2.exists())
    }

    @Test
    fun limitReachedContinuouslyRollsOverWithSpaceSuffixWhileQueueHasCapacity() {
        val queue = DictationChunkQueue(maxContinuationPendingChunks = 3)
        val file1 = temporary.newFile("part-1.m4a")
        val file2 = temporary.newFile("part-2.m4a")
        val file3 = temporary.newFile("part-3.m4a")

        val rollover1 = ContinuousDictationPolicy.handleLimitReached(
            completedFile = file1,
            queue = queue,
            isTranscribing = false,
            startNextRecording = { file2 },
        )
        assertEquals(LimitRolloverOutcome.Continued, rollover1.outcome)
        assertSame(file2, rollover1.nextRecordingFile)
        assertEquals(1, queue.size)
        val firstQueued = requireNotNull(queue.peek())
        assertSame(file1, firstQueued.file)
        assertEquals(TranscriptionSuffix.SPACE, firstQueued.suffix)
        assertTrue(firstQueued.isContinuationChunk)

        val rollover2 = ContinuousDictationPolicy.handleLimitReached(
            completedFile = file2,
            queue = queue,
            isTranscribing = true,
            startNextRecording = { file3 },
        )
        assertEquals(LimitRolloverOutcome.Continued, rollover2.outcome)
        assertSame(file3, rollover2.nextRecordingFile)
        assertEquals(2, queue.size)

        // Draining chunks keeps continuous recording going indefinitely without hitting the cap.
        assertSame(firstQueued, queue.poll())
        assertEquals(1, queue.size)
        val file4 = temporary.newFile("part-4.m4a")
        val rollover3 = ContinuousDictationPolicy.handleLimitReached(
            completedFile = file3,
            queue = queue,
            isTranscribing = true,
            startNextRecording = { file4 },
        )
        assertEquals(LimitRolloverOutcome.Continued, rollover3.outcome)
        assertSame(file4, rollover3.nextRecordingFile)
        assertEquals(2, queue.size)
    }

    @Test
    fun limitReachedPausesRecordingWhenQueueHitsCapacityWithoutLosingCompletedChunk() {
        val queue = DictationChunkQueue(maxContinuationPendingChunks = 2)
        queue.enqueue(DictationChunk(file = temporary.newFile("q1.m4a"), suffix = TranscriptionSuffix.SPACE, isContinuationChunk = true))
        queue.enqueue(DictationChunk(file = temporary.newFile("q2.m4a"), suffix = TranscriptionSuffix.SPACE, isContinuationChunk = true))
        assertFalse(queue.canContinueRecording)

        var startCalls = 0
        val completed = temporary.newFile("q3.m4a")
        val result = ContinuousDictationPolicy.handleLimitReached(
            completedFile = completed,
            queue = queue,
            isTranscribing = true,
            startNextRecording = {
                startCalls++
                temporary.newFile("should-not-start.m4a")
            },
        )

        assertEquals(LimitRolloverOutcome.PausedQueueFull, result.outcome)
        assertNull(result.nextRecordingFile)
        assertEquals(0, startCalls)
        assertEquals(3, queue.size)
        queue.poll()
        queue.poll()
        val last = requireNotNull(queue.poll())
        assertSame(completed, last.file)
        assertEquals(TranscriptionSuffix.NONE, last.suffix)
        assertFalse(last.isContinuationChunk)
    }

    @Test
    fun limitReachedPreservesCompletedChunkWhenMicrophoneRestartFails() {
        val queue = DictationChunkQueue()
        val completed = temporary.newFile("completed.m4a")

        val result = ContinuousDictationPolicy.handleLimitReached(
            completedFile = completed,
            queue = queue,
            isTranscribing = false,
            startNextRecording = { null },
        )

        assertEquals(LimitRolloverOutcome.StoppedRestartFailed, result.outcome)
        assertNull(result.nextRecordingFile)
        assertEquals(1, queue.size)
        val queued = requireNotNull(queue.peek())
        assertSame(completed, queued.file)
        assertEquals(TranscriptionSuffix.NONE, queued.suffix)
        assertFalse(queued.isContinuationChunk)
    }

    @Test
    fun limitReachedWithUnusableChunkDrainsEarlierWorkOrReportsErrorWithoutRestarting() {
        var startCalls = 0
        val emptyQueue = DictationChunkQueue()
        val emptyResult = ContinuousDictationPolicy.handleLimitReached(
            completedFile = null,
            queue = emptyQueue,
            isTranscribing = false,
            startNextRecording = {
                startCalls++
                temporary.newFile("unused.m4a")
            },
        )
        assertEquals(LimitRolloverOutcome.UnusableChunkError, emptyResult.outcome)
        assertNull(emptyResult.nextRecordingFile)
        assertEquals(0, startCalls)

        val nonEmptyQueue = DictationChunkQueue().apply {
            enqueue(DictationChunk(file = temporary.newFile("earlier.m4a"), suffix = TranscriptionSuffix.SPACE, isContinuationChunk = true))
        }
        val drainResult = ContinuousDictationPolicy.handleLimitReached(
            completedFile = null,
            queue = nonEmptyQueue,
            isTranscribing = true,
            startNextRecording = {
                startCalls++
                temporary.newFile("unused2.m4a")
            },
        )
        assertEquals(LimitRolloverOutcome.DrainRemainingAfterUnusableChunk, drainResult.outcome)
        assertNull(drainResult.nextRecordingFile)
        assertEquals(0, startCalls)
    }

    @Test
    fun failureWhileRecordingNextChunkPreservesBothFailedHeadAndInterruptedTailInOrder() {
        val queue = DictationChunkQueue(maxContinuationPendingChunks = 1)
        val failedHead = DictationChunk(
            audio = byteArrayOf(10, 20, 30),
            suffix = TranscriptionSuffix.SPACE,
            isContinuationChunk = true,
        )
        queue.enqueue(failedHead)
        val interruptedFile = temporary.newFile("in-progress.m4a").apply { writeBytes(byteArrayOf(40, 50)) }

        var stopped = false
        ContinuousDictationPolicy.preserveActiveRecordingOnFailure(
            isRecording = true,
            stopActiveRecording = {
                stopped = true
                interruptedFile
            },
            queue = queue,
        )

        assertTrue(stopped)
        assertEquals(2, queue.size)
        assertSame(failedHead, queue.poll())
        val second = queue.poll()
        assertNotNull(second)
        assertSame(interruptedFile, second!!.file)
        assertEquals(TranscriptionSuffix.NONE, second.suffix)
        assertFalse(second.isContinuationChunk)
    }

    @Test
    fun failureWhenNotRecordingOrWhenInterruptedCaptureIsTooShortLeavesHeadUntouched() {
        val queue = DictationChunkQueue()
        val failedHead = DictationChunk(audio = byteArrayOf(1, 2, 3), suffix = TranscriptionSuffix.NEWLINE)
        queue.enqueue(failedHead)

        var stopCalls = 0
        ContinuousDictationPolicy.preserveActiveRecordingOnFailure(
            isRecording = false,
            stopActiveRecording = {
                stopCalls++
                temporary.newFile("never.m4a")
            },
            queue = queue,
        )
        assertEquals(0, stopCalls)
        assertEquals(1, queue.size)

        ContinuousDictationPolicy.preserveActiveRecordingOnFailure(
            isRecording = true,
            stopActiveRecording = {
                stopCalls++
                null
            },
            queue = queue,
        )
        assertEquals(1, stopCalls)
        assertEquals(1, queue.size)
        assertSame(failedHead, queue.peek())
    }

    @Test
    fun stopWithUnusableFileRespectsQueuedAndPreviouslyCommittedChunks() {
        assertEquals(
            UnusableFinalStopOutcome.DrainQueue,
            ContinuousDictationPolicy.resolveStopWithUnusableFile(
                hasQueuedOrInFlightChunks = true,
                committedChunksInDictation = 0,
            ),
        )
        assertEquals(
            UnusableFinalStopOutcome.FinishCleanly,
            ContinuousDictationPolicy.resolveStopWithUnusableFile(
                hasQueuedOrInFlightChunks = false,
                committedChunksInDictation = 1,
            ),
        )
        assertEquals(
            UnusableFinalStopOutcome.ShowRecordingError,
            ContinuousDictationPolicy.resolveStopWithUnusableFile(
                hasQueuedOrInFlightChunks = false,
                committedChunksInDictation = 0,
            ),
        )
    }
}
