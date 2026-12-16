package com.example.whispertoinput

import java.io.File

/**
 * Single audio segment awaiting transcription or retry inside an active editor session.
 *
 * Pending chunks remain on disk in app-private cache storage until they reach the head of the
 * queue, keeping heap memory bounded to at most one loaded chunk at a time. Once loaded into
 * [audio], the temporary file is deleted and the bytes are retained until insertion succeeds or
 * the user cancels/leaves the editor.
 */
internal class DictationChunk(
    var file: File? = null,
    var audio: ByteArray? = null,
    val suffix: String = TranscriptionSuffix.NONE,
    val isContinuationChunk: Boolean = false,
) {
    val hasPayload: Boolean
        get() = (audio?.isNotEmpty() == true) || file != null

    fun setLoadedAudio(bytes: ByteArray) {
        file = null
        audio = bytes
    }

    fun deleteFile() {
        file?.delete()
        file = null
    }

    fun clear() {
        deleteFile()
        audio = null
    }
}

/**
 * FIFO queue of dictation chunks owned by a single [WhisperInputService] editor session.
 * All mutations occur on the main thread.
 */
internal class DictationChunkQueue(
    val maxContinuationPendingChunks: Int = DEFAULT_MAX_CONTINUATION_PENDING_CHUNKS,
) {
    private val chunks = ArrayDeque<DictationChunk>()

    val size: Int
        get() = chunks.size

    val canContinueRecording: Boolean
        get() = chunks.size < maxContinuationPendingChunks

    val hasRetainedAudio: Boolean
        get() = chunks.any { it.hasPayload }

    fun isEmpty(): Boolean = chunks.isEmpty()

    fun isNotEmpty(): Boolean = chunks.isNotEmpty()

    fun enqueue(chunk: DictationChunk) {
        chunks.addLast(chunk)
    }

    fun peek(): DictationChunk? = chunks.firstOrNull()

    fun poll(): DictationChunk? = chunks.removeFirstOrNull()

    fun clear() {
        while (chunks.isNotEmpty()) {
            chunks.removeFirst().clear()
        }
    }

    companion object {
        const val DEFAULT_MAX_CONTINUATION_PENDING_CHUNKS = 4
    }
}

internal enum class LimitRolloverOutcome {
    /** Completed chunk enqueued with space separator; next chunk is actively recording. */
    Continued,
    /** Completed chunk enqueued as final; recording paused because pending queue hit capacity. */
    PausedQueueFull,
    /** Completed chunk enqueued as final; recording stopped because microphone restart failed. */
    StoppedRestartFailed,
    /** Completed chunk was unusable, but earlier queued chunks still need to finish transcribing. */
    DrainRemainingAfterUnusableChunk,
    /** Completed chunk was unusable and nothing earlier is queued; show recording error. */
    UnusableChunkError,
}

internal data class LimitRolloverResult(
    val outcome: LimitRolloverOutcome,
    val nextRecordingFile: File? = null,
)

internal enum class UnusableFinalStopOutcome {
    DrainQueue,
    FinishCleanly,
    ShowRecordingError,
}

/**
 * Pure-JVM decision policy for continuous chunked dictation rollovers, stops, and failures.
 */
internal object ContinuousDictationPolicy {
    fun handleLimitReached(
        completedFile: File?,
        queue: DictationChunkQueue,
        isTranscribing: Boolean,
        startNextRecording: () -> File?,
    ): LimitRolloverResult {
        if (completedFile == null) {
            val outcome = if (queue.isNotEmpty() || isTranscribing) {
                LimitRolloverOutcome.DrainRemainingAfterUnusableChunk
            } else {
                LimitRolloverOutcome.UnusableChunkError
            }
            return LimitRolloverResult(outcome = outcome, nextRecordingFile = null)
        }

        val canContinue = queue.canContinueRecording
        val nextFile = if (canContinue) startNextRecording() else null
        return if (nextFile != null) {
            queue.enqueue(
                DictationChunk(
                    file = completedFile,
                    suffix = TranscriptionSuffix.SPACE,
                    isContinuationChunk = true,
                ),
            )
            LimitRolloverResult(
                outcome = LimitRolloverOutcome.Continued,
                nextRecordingFile = nextFile,
            )
        } else {
            queue.enqueue(
                DictationChunk(
                    file = completedFile,
                    suffix = TranscriptionSuffix.NONE,
                    isContinuationChunk = false,
                ),
            )
            LimitRolloverResult(
                outcome = if (canContinue) {
                    LimitRolloverOutcome.StoppedRestartFailed
                } else {
                    LimitRolloverOutcome.PausedQueueFull
                },
                nextRecordingFile = null,
            )
        }
    }

    fun resolveStopWithUnusableFile(
        hasQueuedOrInFlightChunks: Boolean,
        committedChunksInDictation: Int,
    ): UnusableFinalStopOutcome = when {
        hasQueuedOrInFlightChunks -> UnusableFinalStopOutcome.DrainQueue
        committedChunksInDictation > 0 -> UnusableFinalStopOutcome.FinishCleanly
        else -> UnusableFinalStopOutcome.ShowRecordingError
    }

    /**
     * When the head chunk fails while a subsequent chunk is still being recorded, stop the
     * active recording and append it behind the failed chunk so no speech is lost and retrying
     * submits every chunk in chronological order.
     */
    fun preserveActiveRecordingOnFailure(
        isRecording: Boolean,
        stopActiveRecording: () -> File?,
        queue: DictationChunkQueue,
    ) {
        if (!isRecording) return
        val interruptedFile = stopActiveRecording() ?: return
        queue.enqueue(
            DictationChunk(
                file = interruptedFile,
                suffix = TranscriptionSuffix.NONE,
                isContinuationChunk = false,
            ),
        )
    }
}
