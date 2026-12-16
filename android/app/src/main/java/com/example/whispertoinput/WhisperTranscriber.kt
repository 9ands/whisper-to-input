/*
 * This file is part of Whisper To Input, see <https://github.com/j3soon/whisper-to-input>.
 *
 * Copyright (c) 2023-2025 Yan-Bin Diau, Johnson Sun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package com.example.whispertoinput

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

class WhisperTranscriber {
    private val supervisor = SupervisorJob()
    private val scope = CoroutineScope(supervisor + Dispatchers.Main)
    private val client = TranscriptionClient()
    private val lifecycleLock = Any()
    private var currentTranscriptionJob: Job? = null

    internal suspend fun transcribe(
        settings: AppSettings,
        audio: ByteArray,
        mediaType: String,
        attachToEnd: String,
        alternative: AppSettings? = null,
        onAttempt: (TranscriptionAttemptState) -> Unit = {},
    ): TranscriptionOutcome {
        val result = withContext(Dispatchers.IO) {
            val outcome = client.transcribeWithRetry(
                primary = settings,
                alternative = alternative,
                audio = audio,
                mediaType = mediaType,
                onAttempt = { state ->
                    withContext(Dispatchers.Main) {
                        coroutineContext.ensureActive()
                        onAttempt(state)
                    }
                },
            )
            coroutineContext.ensureActive()
            // The service retains the bytes until insertion succeeds or the user
            // discards/leaves the editor. HTTP success alone must not lose the audio.
            val formatted = TranscriptionSuffix.append(
                text = outcome.text,
                attachToEnd = attachToEnd,
                trailingSpace = settings.trailingSpace,
            )
            TranscriptionOutcome(formatted, outcome.usedAlternative)
        }
        coroutineContext.ensureActive()
        return result
    }

    internal fun startAsync(
        settings: AppSettings,
        audio: ByteArray,
        mediaType: String,
        attachToEnd: String,
        callback: (String, Boolean) -> Unit,
        exceptionCallback: (String) -> Unit,
        alternative: AppSettings? = null,
        onAttempt: (TranscriptionAttemptState) -> Unit = {},
    ) {
        synchronized(lifecycleLock) {
            if (!supervisor.isActive) return
            currentTranscriptionJob?.cancel()
            val job = scope.launch(start = CoroutineStart.LAZY) {
                val result = try {
                    transcribe(
                        settings = settings,
                        audio = audio,
                        mediaType = mediaType,
                        attachToEnd = attachToEnd,
                        alternative = alternative,
                        onAttempt = onAttempt,
                    )
                } catch (e: CancellationException) {
                    // Propagate cancellation: it cancels the actual OkHttp Call and emits no callbacks.
                    throw e
                } catch (e: Exception) {
                    coroutineContext.ensureActive()
                    val message = if (e is TranscriptionException) e.message!!
                        else "Transcription failed. Check your settings and try again."
                    exceptionCallback(message)
                    return@launch
                }
                coroutineContext.ensureActive()
                callback(result.text, result.usedAlternative)
            }
            currentTranscriptionJob = job
            job.invokeOnCompletion {
                synchronized(lifecycleLock) {
                    if (currentTranscriptionJob === job) currentTranscriptionJob = null
                }
            }
            job.start()
        }
    }

    fun stop() = synchronized(lifecycleLock) {
        currentTranscriptionJob?.cancel()
        currentTranscriptionJob = null
    }

    /** Call from service destruction; stop() remains reusable for subsequent recordings. */
    fun close() = synchronized(lifecycleLock) {
        currentTranscriptionJob?.cancel()
        currentTranscriptionJob = null
        scope.cancel()
    }
}
