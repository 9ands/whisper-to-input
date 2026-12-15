package com.example.whispertoinput

import org.junit.Assert.*
import org.junit.Test

class EndpointPolicyTest {
    @Test fun acceptsExplicitHttpsAndOptedInHttpHost() {
        assertTrue(EndpointPolicy.validate("https://example.test:8443/custom/transcribe", false).isHttps)
        assertEquals("gx10", EndpointPolicy.validate(AppSettings(endpoint = "http://gx10:8020/v1/audio/transcriptions", allowInsecure = true)).host)
        assertEquals("gx10", EndpointPolicy.validate("http://gx10:8020/custom", true).host)
    }

    @Test fun freshInstallRequiresExplicitHttpOptIn() {
        assertFalse(AppSettings().allowInsecure)
        assertThrows(TranscriptionException::class.java) { EndpointPolicy.validate(AppSettings()) }
    }

    @Test fun httpOnAnyHostRequiresToggleAndRejectsKeys() {
        listOf("gx10", "gx10.example.test", "localhost", "127.0.0.1", "192.168.1.10", "[::1]", "example.test").forEach { host ->
            val endpoint = "http://$host:8020/v1/audio/transcriptions"
            assertFalse(EndpointPolicy.validate(endpoint, true).isHttps)
            assertThrows(TranscriptionException::class.java) { EndpointPolicy.validate(endpoint, false) }
            assertThrows(TranscriptionException::class.java) { EndpointPolicy.validate(endpoint, true, "secret") }
        }
    }

    @Test fun refusesCredentialsFragmentsAndMalformedUrls() {
        listOf("https://user:password@example.test/transcribe", "https://@example.test/transcribe",
            "https://example.test/transcribe#fragment", "https://example.test/transcribe#", "ftp://example.test/file",
            "/v1/audio/transcriptions", " https://example.test/transcribe", "https://example.test/\ntranscribe",
            "https://gx10\\@example.test/transcribe").forEach { endpoint ->
            assertThrows(TranscriptionException::class.java) { EndpointPolicy.validate(endpoint, true) }
        }
    }

    @Test fun credentialQueryParametersAreRejectedWithoutEchoingSecrets() {
        listOf("api_key", "API-KEY", "token", "password", "%61pi_key").forEach { parameter ->
            val endpoint = "https://example.test/transcribe?$parameter=unit-test-token"
            val error = assertThrows(TranscriptionException::class.java) {
                EndpointPolicy.validate(endpoint, false)
            }
            assertFalse(error.message!!.contains("unit-test-token"))
            assertEquals(
                EndpointUrlCheck.Invalid(EndpointUrlError.CREDENTIAL_QUERY_PARAMETER),
                EndpointPolicy.inspectUrl(endpoint),
            )
        }
        val queryUrl = EndpointPolicy.validate("https://example.test/v1?api-version=2024-06-01", false)
        assertEquals("api-version=2024-06-01", queryUrl.encodedQuery)
        assertEquals(
            EndpointUrlCheck.Valid(queryUrl),
            EndpointPolicy.inspectUrl("https://example.test/v1?api-version=2024-06-01"),
        )
    }

    @Test fun apiKeyIsNeverAllowedOverCleartextAndCannotInjectHeaders() {
        assertThrows(TranscriptionException::class.java) {
            EndpointPolicy.validate(AppSettings(apiKey = "unit-test-token"))
        }
        assertThrows(TranscriptionException::class.java) {
            EndpointPolicy.validate("https://example.test/transcribe", false, "token\r\nInjected: yes")
        }
        assertThrows(TranscriptionException::class.java) {
            EndpointPolicy.validate("https://example.test/transcribe", false, " token ")
        }
    }

    @Test fun resolvesVariousEndpointShapesToTranscriptionAndModelsUrls() {
        val cases = listOf(
            Triple("http://192.168.1.10:8020", "http://192.168.1.10:8020/v1/audio/transcriptions", "http://192.168.1.10:8020/v1/models"),
            Triple("http://192.168.1.10:8020/", "http://192.168.1.10:8020/v1/audio/transcriptions", "http://192.168.1.10:8020/v1/models"),
            Triple("http://192.168.1.10:8020///", "http://192.168.1.10:8020/v1/audio/transcriptions", "http://192.168.1.10:8020/v1/models"),
            Triple("http://192.168.1.10:8020/v1", "http://192.168.1.10:8020/v1/audio/transcriptions", "http://192.168.1.10:8020/v1/models"),
            Triple("http://192.168.1.10:8020/v1/", "http://192.168.1.10:8020/v1/audio/transcriptions", "http://192.168.1.10:8020/v1/models"),
            Triple("http://192.168.1.10:8020/v1/audio", "http://192.168.1.10:8020/v1/audio/transcriptions", "http://192.168.1.10:8020/v1/models"),
            Triple("http://192.168.1.10:8020/v1/audio/", "http://192.168.1.10:8020/v1/audio/transcriptions", "http://192.168.1.10:8020/v1/models"),
            Triple("http://192.168.1.10:8020/v1/audio/transcriptions", "http://192.168.1.10:8020/v1/audio/transcriptions", "http://192.168.1.10:8020/v1/models"),
            Triple("http://192.168.1.10:8020/v1/audio/transcriptions/", "http://192.168.1.10:8020/v1/audio/transcriptions", "http://192.168.1.10:8020/v1/models"),
            Triple("http://192.168.1.10:8020/v1/models", "http://192.168.1.10:8020/v1/audio/transcriptions", "http://192.168.1.10:8020/v1/models"),
            Triple("http://192.168.1.10:8020/v1/models/", "http://192.168.1.10:8020/v1/audio/transcriptions", "http://192.168.1.10:8020/v1/models"),
            Triple("http://[::1]:8020", "http://[::1]:8020/v1/audio/transcriptions", "http://[::1]:8020/v1/models"),
            Triple("https://openrouter.ai/api/v1", "https://openrouter.ai/api/v1/audio/transcriptions", "https://openrouter.ai/api/v1/models"),
            Triple("https://openrouter.ai/api/v1/audio/transcriptions", "https://openrouter.ai/api/v1/audio/transcriptions", "https://openrouter.ai/api/v1/models"),
            Triple("https://api.groq.com/openai/v1/", "https://api.groq.com/openai/v1/audio/transcriptions", "https://api.groq.com/openai/v1/models"),
            Triple("https://generativelanguage.googleapis.com/v1beta/openai", "https://generativelanguage.googleapis.com/v1beta/openai/audio/transcriptions", "https://generativelanguage.googleapis.com/v1beta/openai/models"),
            Triple("https://example.test/audio/transcriptions", "https://example.test/audio/transcriptions", "https://example.test/models"),
            Triple("https://example.test/audio", "https://example.test/audio/transcriptions", "https://example.test/models"),
            Triple("https://example.test/models", "https://example.test/audio/transcriptions", "https://example.test/models"),
            Triple("https://example.test/my-audio", "https://example.test/my-audio/audio/transcriptions", "https://example.test/my-audio/models"),
            Triple("https://example.test/not-models", "https://example.test/not-models/audio/transcriptions", "https://example.test/not-models/models"),
            Triple("https://example.test/my%20api/v1?tenant=a%20b&tenant=c", "https://example.test/my%20api/v1/audio/transcriptions?tenant=a%20b&tenant=c", "https://example.test/my%20api/v1/models?tenant=a%20b&tenant=c"),
        )
        for ((input, expectedTranscription, expectedModels) in cases) {
            val resolved = EndpointPolicy.resolve(input, allowInsecure = true)
            assertEquals("transcription for $input", expectedTranscription, resolved.transcriptionUrl.toString())
            assertEquals("models for $input", expectedModels, resolved.modelsUrl.toString())
        }
    }
}
