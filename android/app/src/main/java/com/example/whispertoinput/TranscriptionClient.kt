package com.example.whispertoinput

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.Request
import okio.Buffer
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class TranscriptionOutcome(
    val text: String,
    val usedAlternative: Boolean,
)

internal sealed class TranscriptionAttemptState {
    data class Retrying(val attempt: Int, val maxAttempts: Int) : TranscriptionAttemptState()
    object TryingAlternative : TranscriptionAttemptState()
}

/** The callback owns and closes every response; no response object escapes to a cancelled coroutine. */
class TranscriptionClient internal constructor(
    private val client: OkHttpClient = newHttpClient()
) {
    init {
        require(!client.followRedirects && !client.followSslRedirects) { "Redirects must be disabled." }
    }

    suspend fun transcribe(settings: AppSettings, audio: File, mediaType: String): String {
        return transcribe(TranscriptionProtocol.buildRequest(settings, audio, mediaType))
    }

    suspend fun transcribe(settings: AppSettings, audio: ByteArray, mediaType: String): String =
        transcribe(TranscriptionProtocol.buildRequest(settings, audio, mediaType))

    internal suspend fun transcribeWithRetry(
        primary: AppSettings,
        alternative: AppSettings?,
        audio: ByteArray,
        mediaType: String,
        maxTimeoutAttempts: Int = DEFAULT_TIMEOUT_ATTEMPTS,
        retryDelayMillis: Long = DEFAULT_RETRY_DELAY_MILLIS,
        onAttempt: suspend (TranscriptionAttemptState) -> Unit = {},
    ): TranscriptionOutcome {
        var lastError: TranscriptionException? = null
        for (attempt in 1..maxTimeoutAttempts) {
            if (attempt > 1) {
                onAttempt(TranscriptionAttemptState.Retrying(attempt, maxTimeoutAttempts))
                if (retryDelayMillis > 0L) delay(retryDelayMillis)
            }
            try {
                return TranscriptionOutcome(transcribe(primary, audio, mediaType), usedAlternative = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: TranscriptionException) {
                lastError = e
                if (e.isTimeout && attempt < maxTimeoutAttempts) {
                    continue
                }
                if (!e.allowsFailover || alternative == null) {
                    throw e
                }
                break
            }
        }
        if (alternative != null && lastError?.allowsFailover == true) {
            onAttempt(TranscriptionAttemptState.TryingAlternative)
            return TranscriptionOutcome(transcribe(alternative, audio, mediaType), usedAlternative = true)
        }
        throw lastError ?: TranscriptionException("Transcription failed. Check your settings and try again.")
    }

    private suspend fun transcribe(request: Request): String {
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(networkError(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val text = response.use {
                            if (!continuation.isActive) return
                            // Never display, log, or allocate an untrusted HTTP error body.
                            if (!it.isSuccessful) throw TranscriptionProtocol.httpError(it.code)
                            val body = it.body ?: throw TranscriptionException("The server returned an empty response.")
                            if (body.contentLength() > TranscriptionProtocol.MAX_RESPONSE_BYTES) {
                                throw TranscriptionException("The transcription response exceeded the size limit.")
                            }
                            val buffer = Buffer()
                            val source = body.source()
                            val max = TranscriptionProtocol.MAX_RESPONSE_BYTES.toLong()
                            while (buffer.size <= max) {
                                if (!continuation.isActive) return
                                val read = source.read(buffer, minOf(8192L, max + 1 - buffer.size))
                                if (read == -1L) break
                            }
                            if (buffer.size > max) {
                                throw TranscriptionException("The transcription response exceeded the size limit.")
                            }
                            val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                            TranscriptionProtocol.parseText(buffer.readString(charset), body.contentType()?.toString())
                        }
                        if (continuation.isActive) continuation.resume(text)
                    } catch (e: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(when (e) {
                            is TranscriptionException -> e
                            is IOException -> networkError(e)
                            else -> TranscriptionException("The server returned an invalid transcription response.")
                        })
                    }
                }
            })
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_ATTEMPTS = 3
        const val DEFAULT_RETRY_DELAY_MILLIS = 500L

        fun newHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(35, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            // Avoid transparently resending an upload after a connection failure.
            .retryOnConnectionFailure(false)
            .build()

        private fun networkError(error: IOException): TranscriptionException = when (error) {
            is SSLException -> TranscriptionException(
                "The secure connection failed. Check the server's HTTPS certificate."
            )
            is InterruptedIOException -> TranscriptionException(
                "The transcription request timed out. Check the server and try again.",
                isTimeout = true,
                allowsFailover = true,
            )
            else -> TranscriptionException(
                "Could not reach the transcription server. Check the endpoint and network connection.",
                allowsFailover = true,
            )
        }
    }
}
