package com.example.whispertoinput

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.InterruptedIOException
import java.io.Reader
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

internal sealed class ProbeResult {
    object Ready : ProbeResult()
    object Unreachable : ProbeResult()
    object Timeout : ProbeResult()
    data class HttpError(val code: Int) : ProbeResult()
    data class ModelMissing(val model: String) : ProbeResult()
    object InvalidResponse : ProbeResult()
    object InvalidEndpoint : ProbeResult()
    object DiscoverySkipped : ProbeResult()

    /** Model discovery is optional; only these diagnostic failures permit an upload attempt. */
    val permitsTranscription: Boolean
        get() = this == Ready || this is ModelMissing || this == InvalidResponse ||
            this == DiscoverySkipped || (this is HttpError && code in setOf(404, 405))
}

internal data class EndpointSelection(
    val selected: AppSettings?,
    val primary: ProbeResult,
    val fallback: ProbeResult? = null
) {
    val selectedProbe: ProbeResult?
        get() = when {
            selected == null -> null
            primary == ProbeResult.Ready -> primary
            fallback == ProbeResult.Ready -> fallback
            primary.permitsTranscription -> primary
            else -> fallback
        }

    val usingFallback: Boolean
        get() = selected != null && selectedProbe !== primary

    val timedOut: Boolean
        get() = primary == ProbeResult.Timeout || fallback == ProbeResult.Timeout
}

/** Checks never upload audio, follow redirects, or reuse the main endpoint's key for fallback. */
internal class EndpointAvailability(
    private val probe: suspend (AppSettings) -> ProbeResult = sharedProbe::check
) {
    suspend fun select(settings: AppSettings, checkBoth: Boolean = false): AppSettings? =
        inspect(settings, checkBoth).selected

    suspend fun inspect(settings: AppSettings, checkBoth: Boolean = false): EndpointSelection = coroutineScope {
        val primary = async { probe(settings) }
        val fallbackSettings = settings.fallbackSettingsOrNull()
        val fallback = fallbackSettings?.let { async { probe(it) } }
        val primaryResult = primary.await()
        // A dead optional fallback must not delay a healthy primary on keyboard open.
        if (primaryResult == ProbeResult.Ready && !checkBoth) {
            fallback?.cancel()
            return@coroutineScope EndpointSelection(settings, primaryResult)
        }
        val fallbackResult = fallback?.await()
        EndpointSelection(when {
            primaryResult == ProbeResult.Ready -> settings
            fallbackResult == ProbeResult.Ready -> fallbackSettings
            primaryResult.permitsTranscription -> settings
            fallbackResult?.permitsTranscription == true -> fallbackSettings
            else -> null
        }, primaryResult, fallbackResult)
    }

    companion object {
        // One client and connection pool for the keyboard and settings screen, for this process.
        private val sharedProbe = EndpointProbe()
    }
}

internal class EndpointProbe(
    private val client: OkHttpClient = newHttpClient(),
    private val maxResponseBytes: Long = MAX_MODELS_RESPONSE_BYTES,
) {
    init {
        require(!client.followRedirects && !client.followSslRedirects)
        require(maxResponseBytes > 0L)
    }

    companion object {
        const val MAX_MODELS_RESPONSE_BYTES = 8L * 1024 * 1024
        private const val MAX_JSON_DEPTH = 64

        fun newHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(true)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
            .connectTimeout(3, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS).build()
    }

    suspend fun isAvailable(settings: AppSettings): Boolean = check(settings) == ProbeResult.Ready

    suspend fun check(settings: AppSettings): ProbeResult {
        try {
            val models = EndpointPolicy.resolve(settings).modelsUrl
                ?: return ProbeResult.DiscoverySkipped
            val request = Request.Builder().url(models).get()
                .header("Connection", "close")
                .apply {
                    if (settings.apiKey.isNotEmpty()) header("Authorization", "Bearer ${settings.apiKey}")
                }.build()
            return suspendCancellableCoroutine { continuation ->
                val call = client.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) continuation.resume(e.probeResult())
                    }
                    override fun onResponse(call: Call, response: Response) {
                        val result = response.use {
                            if (!continuation.isActive) {
                                call.cancel()
                                return
                            }
                            if (!it.isSuccessful) ProbeResult.HttpError(it.code) else try {
                                val body = it.body ?: return@use ProbeResult.InvalidResponse
                                if (body.contentLength() > maxResponseBytes) {
                                    call.cancel()
                                    return@use ProbeResult.InvalidResponse
                                }
                                val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                                val bounded = BoundedInputStream(
                                    delegate = body.byteStream(),
                                    maxBytes = maxResponseBytes,
                                    isCancelled = { !continuation.isActive },
                                    onAbort = { call.cancel() },
                                )
                                InputStreamReader(bounded, charset).use { reader ->
                                    ModelsCatalogParser(reader, MAX_JSON_DEPTH).parse(settings.model)
                                }
                            } catch (_: ProbeCancelledException) {
                                return
                            } catch (_: ResponseTooLargeException) {
                                ProbeResult.InvalidResponse
                            } catch (_: InvalidJsonException) {
                                ProbeResult.InvalidResponse
                            } catch (e: IOException) {
                                e.probeResult()
                            } catch (_: Exception) {
                                ProbeResult.InvalidResponse
                            }
                        }
                        if (continuation.isActive) continuation.resume(result)
                    }
                })
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return ProbeResult.InvalidEndpoint
        }
    }
}

private class ProbeCancelledException : RuntimeException()
private class ResponseTooLargeException : RuntimeException()
private class InvalidJsonException : RuntimeException()

private class BoundedInputStream(
    private val delegate: InputStream,
    private val maxBytes: Long,
    private val isCancelled: () -> Boolean,
    private val onAbort: () -> Unit,
) : InputStream() {
    private var totalBytes = 0L

    override fun read(): Int {
        val single = ByteArray(1)
        val count = read(single, 0, 1)
        return if (count == -1) -1 else single[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (isCancelled()) {
            onAbort()
            throw ProbeCancelledException()
        }
        if (len == 0) return 0
        if (totalBytes > maxBytes) {
            onAbort()
            throw ResponseTooLargeException()
        }
        val remainingPlusOne = (maxBytes - totalBytes).coerceAtMost(Int.MAX_VALUE.toLong() - 1L) + 1L
        val toRead = minOf(len.toLong(), remainingPlusOne).toInt()
        val count = delegate.read(b, off, toRead)
        if (count == -1) return -1
        totalBytes += count
        if (totalBytes > maxBytes) {
            onAbort()
            throw ResponseTooLargeException()
        }
        return count
    }

    override fun close() {
        delegate.close()
    }
}

/**
 * Streaming RFC 8259 JSON parser for OpenAI-compatible `/models` catalogs.
 * Scans `{"data":[{"id":"..."}, ...]}` in O(nesting depth) heap memory without buffering the body.
 */
private class ModelsCatalogParser(
    private val reader: Reader,
    private val maxDepth: Int,
) {
    private val buffer = CharArray(8192)
    private var pos = 0
    private var limit = 0

    fun parse(targetModel: String): ProbeResult {
        if (peek() == '\uFEFF'.code) pos++
        skipWhitespace()
        if (peek() != '{'.code) return ProbeResult.InvalidResponse
        expect('{')
        var hasDataArray = false
        var modelFound = false
        skipWhitespace()
        if (peek() == '}'.code) {
            pos++
        } else {
            while (true) {
                skipWhitespace()
                val isDataKey = readStringMatches("data")
                skipWhitespace()
                expect(':')
                skipWhitespace()
                if (isDataKey) {
                    if (peek() == '['.code) {
                        hasDataArray = true
                        modelFound = parseDataArray(targetModel)
                    } else {
                        hasDataArray = false
                        modelFound = false
                        skipValue(depth = 1)
                    }
                } else {
                    skipValue(depth = 1)
                }
                skipWhitespace()
                when (next()) {
                    ','.code -> continue
                    '}'.code -> break
                    else -> throw InvalidJsonException()
                }
            }
        }
        skipWhitespace()
        if (peek() != -1) return ProbeResult.InvalidResponse
        return when {
            !hasDataArray -> ProbeResult.InvalidResponse
            modelFound -> ProbeResult.Ready
            else -> ProbeResult.ModelMissing(targetModel)
        }
    }

    private fun parseDataArray(targetModel: String): Boolean {
        expect('[')
        var found = false
        skipWhitespace()
        if (peek() == ']'.code) {
            pos++
            return false
        }
        while (true) {
            skipWhitespace()
            if (peek() == '{'.code) {
                if (found) {
                    skipObject(depth = 3)
                } else if (parseModelObject(targetModel)) {
                    found = true
                }
            } else {
                skipValue(depth = 2)
            }
            skipWhitespace()
            when (next()) {
                ','.code -> continue
                ']'.code -> return found
                else -> throw InvalidJsonException()
            }
        }
    }

    private fun parseModelObject(targetModel: String): Boolean {
        expect('{')
        var matchesModel = false
        skipWhitespace()
        if (peek() == '}'.code) {
            pos++
            return false
        }
        while (true) {
            skipWhitespace()
            val isIdKey = readStringMatches("id")
            skipWhitespace()
            expect(':')
            skipWhitespace()
            if (isIdKey) {
                if (peek() == '"'.code) {
                    matchesModel = readStringMatches(targetModel)
                } else {
                    matchesModel = false
                    skipValue(depth = 3)
                }
            } else {
                skipValue(depth = 3)
            }
            skipWhitespace()
            when (next()) {
                ','.code -> continue
                '}'.code -> return matchesModel
                else -> throw InvalidJsonException()
            }
        }
    }

    private fun skipValue(depth: Int) {
        skipWhitespace()
        when (peek()) {
            '{'.code -> skipObject(depth + 1)
            '['.code -> skipArray(depth + 1)
            '"'.code -> readStringMatches(null)
            't'.code -> skipLiteral("true")
            'f'.code -> skipLiteral("false")
            'n'.code -> skipLiteral("null")
            '-'.code, in '0'.code..'9'.code -> skipNumber()
            else -> throw InvalidJsonException()
        }
    }

    private fun skipObject(depth: Int) {
        if (depth > maxDepth) throw InvalidJsonException()
        expect('{')
        skipWhitespace()
        if (peek() == '}'.code) {
            pos++
            return
        }
        while (true) {
            skipWhitespace()
            readStringMatches(null)
            skipWhitespace()
            expect(':')
            skipValue(depth)
            skipWhitespace()
            when (next()) {
                ','.code -> continue
                '}'.code -> return
                else -> throw InvalidJsonException()
            }
        }
    }

    private fun skipArray(depth: Int) {
        if (depth > maxDepth) throw InvalidJsonException()
        expect('[')
        skipWhitespace()
        if (peek() == ']'.code) {
            pos++
            return
        }
        while (true) {
            skipValue(depth)
            skipWhitespace()
            when (next()) {
                ','.code -> continue
                ']'.code -> return
                else -> throw InvalidJsonException()
            }
        }
    }

    private fun readStringMatches(target: String?): Boolean {
        expect('"')
        var index = 0
        var matches = target != null
        while (true) {
            val raw = next()
            if (raw == -1) throw InvalidJsonException()
            if (raw == '"'.code) {
                return matches && target != null && index == target.length
            }
            if (raw < 0x20) throw InvalidJsonException()
            val decoded = if (raw == '\\'.code) {
                when (next()) {
                    '"'.code -> '"'
                    '\\'.code -> '\\'
                    '/'.code -> '/'
                    'b'.code -> '\b'
                    'f'.code -> '\u000C'
                    'n'.code -> '\n'
                    'r'.code -> '\r'
                    't'.code -> '\t'
                    'u'.code -> readUnicodeEscape()
                    else -> throw InvalidJsonException()
                }
            } else {
                Char(raw)
            }
            if (matches) {
                if (index < target!!.length && target[index] == decoded) {
                    index++
                } else {
                    matches = false
                }
            }
        }
    }

    private fun readUnicodeEscape(): Char {
        var codePoint = 0
        repeat(4) {
            val c = next()
            val digit = when (c) {
                in '0'.code..'9'.code -> c - '0'.code
                in 'a'.code..'f'.code -> c - 'a'.code + 10
                in 'A'.code..'F'.code -> c - 'A'.code + 10
                else -> throw InvalidJsonException()
            }
            codePoint = (codePoint shl 4) or digit
        }
        return Char(codePoint)
    }

    private fun skipLiteral(literal: String) {
        for (ch in literal) {
            if (next() != ch.code) throw InvalidJsonException()
        }
    }

    private fun skipNumber() {
        if (peek() == '-'.code) pos++
        when (next()) {
            '0'.code -> {
                if (peek() in '0'.code..'9'.code) throw InvalidJsonException()
            }
            in '1'.code..'9'.code -> {
                while (peek() in '0'.code..'9'.code) pos++
            }
            else -> throw InvalidJsonException()
        }
        if (peek() == '.'.code) {
            pos++
            if (next() !in '0'.code..'9'.code) throw InvalidJsonException()
            while (peek() in '0'.code..'9'.code) pos++
        }
        val exp = peek()
        if (exp == 'e'.code || exp == 'E'.code) {
            pos++
            val sign = peek()
            if (sign == '+'.code || sign == '-'.code) pos++
            if (next() !in '0'.code..'9'.code) throw InvalidJsonException()
            while (peek() in '0'.code..'9'.code) pos++
        }
    }

    private fun skipWhitespace() {
        while (true) {
            when (peek()) {
                ' '.code, '\t'.code, '\n'.code, '\r'.code -> pos++
                else -> return
            }
        }
    }

    private fun expect(expected: Char) {
        if (next() != expected.code) throw InvalidJsonException()
    }

    private fun peek(): Int {
        if (pos < limit || fill()) return buffer[pos].code
        return -1
    }

    private fun next(): Int {
        if (pos < limit || fill()) return buffer[pos++].code
        return -1
    }

    private fun fill(): Boolean {
        while (pos >= limit) {
            pos = 0
            val read = reader.read(buffer, 0, buffer.size)
            if (read == -1) {
                limit = 0
                return false
            }
            limit = read
        }
        return true
    }
}

private fun IOException.probeResult(): ProbeResult =
    if (this is InterruptedIOException) ProbeResult.Timeout else ProbeResult.Unreachable
