package com.example.whispertoinput

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI

data class ResolvedEndpoint(
    val transcriptionUrl: HttpUrl,
    val modelsUrl: HttpUrl?,
)

internal enum class EndpointUrlError(val message: String) {
    INVALID_URL("Enter a valid absolute HTTP or HTTPS transcription URL."),
    CREDENTIALS_OR_FRAGMENT("Endpoint URLs must not contain credentials or fragments."),
    CREDENTIAL_QUERY_PARAMETER("Put API credentials in the API key field, not the endpoint URL."),
}

internal sealed class EndpointUrlCheck {
    data class Valid(val url: HttpUrl) : EndpointUrlCheck()
    data class Invalid(val error: EndpointUrlError) : EndpointUrlCheck()
}

/** Policy is applied both when saving settings and immediately before every request. */
object EndpointPolicy {
    internal const val MAX_API_KEY_LENGTH = 4096
    private val CREDENTIAL_PARAMETERS = setOf(
        "key", "api_key", "apikey", "token", "access_token", "authorization", "password"
    )
    private val API_VERSION_SEGMENT =
        Regex("v[0-9]+(?:\\.[0-9]+)*(?:(?:alpha|beta)[0-9]*)?", RegexOption.IGNORE_CASE)

    internal fun isValidApiKey(apiKey: String): Boolean =
        apiKey.length <= MAX_API_KEY_LENGTH && apiKey.all { it.code in 33..126 }

    internal fun inspectUrl(endpoint: String): EndpointUrlCheck {
        if (endpoint.isBlank() || endpoint.any { it.isWhitespace() || it.isISOControl() } ||
            '\\' in endpoint) {
            return EndpointUrlCheck.Invalid(EndpointUrlError.INVALID_URL)
        }
        val uri = try { URI(endpoint) } catch (_: Exception) {
            return EndpointUrlCheck.Invalid(EndpointUrlError.INVALID_URL)
        }
        val url = endpoint.toHttpUrlOrNull()
            ?: return EndpointUrlCheck.Invalid(EndpointUrlError.INVALID_URL)
        if (!uri.isAbsolute || uri.rawAuthority == null || uri.rawUserInfo != null ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || uri.rawFragment != null) {
            return EndpointUrlCheck.Invalid(EndpointUrlError.CREDENTIALS_OR_FRAGMENT)
        }
        if (url.queryParameterNames.any { it.lowercase().replace('-', '_') in CREDENTIAL_PARAMETERS }) {
            return EndpointUrlCheck.Invalid(EndpointUrlError.CREDENTIAL_QUERY_PARAMETER)
        }
        // Preserve an existing query verbatim through HttpUrl; never append ASR-specific parameters.
        return EndpointUrlCheck.Valid(url)
    }

    fun validate(settings: AppSettings): HttpUrl = validate(
        settings.endpoint, settings.allowInsecure, settings.apiKey
    )

    fun validate(endpoint: String, allowInsecure: Boolean, apiKey: String = ""): HttpUrl {
        val url = when (val check = inspectUrl(endpoint)) {
            is EndpointUrlCheck.Valid -> check.url
            is EndpointUrlCheck.Invalid -> throw TranscriptionException(check.error.message)
        }
        if (!url.isHttps) {
            if (!allowInsecure) {
                throw TranscriptionException("HTTPS is required unless Allow unsecure HTTP is enabled.")
            }
            if (apiKey.isNotEmpty()) {
                throw TranscriptionException("API keys cannot be sent over HTTP. Use HTTPS or remove the key.")
            }
        }
        if (!isValidApiKey(apiKey)) {
            throw TranscriptionException("The API key contains unsupported characters.")
        }
        return url
    }

    fun resolve(settings: AppSettings): ResolvedEndpoint = resolve(
        settings.endpoint, settings.allowInsecure, settings.apiKey
    )

    fun resolve(endpoint: String, allowInsecure: Boolean, apiKey: String = ""): ResolvedEndpoint =
        resolve(validate(endpoint, allowInsecure, apiKey))

    fun resolve(url: HttpUrl): ResolvedEndpoint {
        val trimmed = url.encodedPath.trimEnd('/')
        val basePath = when {
            trimmed.isEmpty() -> "/v1"
            trimmed.endsWith("/audio/transcriptions") ->
                trimmed.removeSuffix("/audio/transcriptions").trimEnd('/')
            trimmed.endsWith("/audio") ->
                trimmed.removeSuffix("/audio").trimEnd('/')
            trimmed.endsWith("/models") ->
                trimmed.removeSuffix("/models").trimEnd('/')
            isOpenAiBasePath(trimmed) -> trimmed
            else -> return ResolvedEndpoint(transcriptionUrl = url, modelsUrl = null)
        }
        return ResolvedEndpoint(
            transcriptionUrl = url.newBuilder().encodedPath("$basePath/audio/transcriptions").build(),
            modelsUrl = url.newBuilder().encodedPath("$basePath/models").build(),
        )
    }

    private fun isOpenAiBasePath(trimmedPath: String): Boolean {
        val lastSegment = trimmedPath.substringAfterLast('/')
        return lastSegment.equals("openai", ignoreCase = true) ||
            API_VERSION_SEGMENT.matches(lastSegment)
    }
}

/** Messages in this exception are fixed client strings, never untrusted server/error text. */
class TranscriptionException(
    message: String,
    val isTimeout: Boolean = false,
    val allowsFailover: Boolean = false,
) : Exception(message)
