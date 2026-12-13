package com.example.whispertoinput

import okhttp3.MultipartBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TranscriptionProtocolTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun request(settings: AppSettings = AppSettings(model = "whisper-1", endpoint = "http://gx10:8020/v1/audio/transcriptions", allowInsecure = true)) = TranscriptionProtocol.buildRequest(
        settings, temporary.newFile().apply { writeBytes(byteArrayOf(1, 2, 3)) }, "audio/mp4"
    )

    @Test fun unconfiguredSettingsCannotUpload() {
        assertThrows(TranscriptionException::class.java) { request(AppSettings()) }
    }

    @Test fun optedInLocalEndpointIsKeylessAndMultipartHasBoundary() {
        val request = request(AppSettings(model = "whisper-1", endpoint = "http://gx10:8020/v1/audio/transcriptions", language = "en", allowInsecure = true))
        assertEquals("http://gx10:8020/v1/audio/transcriptions", request.url.toString())
        assertNull(request.header("Authorization"))
        assertNull(request.header("Content-Type")) // The transport derives it from the body.
        val body = request.body as MultipartBody
        assertTrue(body.contentType().toString().contains("boundary=${body.boundary}"))
        val buffer = Buffer()
        body.writeTo(buffer)
        val wire = buffer.readUtf8()
        assertTrue(wire.contains("name=\"file\"; filename=\"audio.m4a\""))
        assertTrue(wire.contains("name=\"model\""))
        assertTrue(wire.contains("\r\n\r\nwhisper-1\r\n"))
        assertTrue(wire.contains("name=\"language\""))
        assertTrue(wire.contains("\r\n\r\nen\r\n"))
        assertTrue(wire.contains("name=\"response_format\""))
        assertTrue(wire.contains("\r\n\r\njson\r\n"))
        assertFalse(wire.contains("audio_file"))
    }

    @Test fun httpsHasOptionalAuthorizationAndPreservesOnlyConfiguredQuery() {
        val endpoint = "https://example.test/v1?tenant=a%20b&tenant=c"
        val request = request(AppSettings(model = "whisper-1", endpoint = endpoint, apiKey = "unit-test-token"))
        assertEquals("Bearer unit-test-token", request.header("Authorization"))
        assertEquals("https://example.test/v1/audio/transcriptions?tenant=a%20b&tenant=c", request.url.toString())
        assertEquals(2, request.url.querySize)
        assertNull(request.url.queryParameter("encode"))
        assertNull(request.url.queryParameter("language"))
        assertNull(request.url.queryParameter("task"))
        assertNull(request(AppSettings(model = "whisper-1", endpoint = "https://example.test/v1")).header("Authorization"))
    }

    @Test fun buildRequestResolvesShortEndpointShapes() {
        val cases = listOf(
            "http://192.168.1.10:8020" to "http://192.168.1.10:8020/v1/audio/transcriptions",
            "http://192.168.1.10:8020/v1" to "http://192.168.1.10:8020/v1/audio/transcriptions",
            "http://192.168.1.10:8020/v1/" to "http://192.168.1.10:8020/v1/audio/transcriptions",
            "http://192.168.1.10:8020/v1/audio" to "http://192.168.1.10:8020/v1/audio/transcriptions",
            "https://openrouter.ai/api/v1" to "https://openrouter.ai/api/v1/audio/transcriptions",
            "https://openrouter.ai/api/v1/audio/transcriptions" to "https://openrouter.ai/api/v1/audio/transcriptions",
        )
        for ((endpoint, expectedUrl) in cases) {
            val built = request(AppSettings(model = "whisper-1", endpoint = endpoint, allowInsecure = true))
            assertEquals("resolved url for $endpoint", expectedUrl, built.url.toString())
        }
    }

    @Test fun blankLanguageOmitsLanguageForAutomaticDetection() {
        val buffer = Buffer()
        request(AppSettings(model = "whisper-1", endpoint = "http://gx10:8020/v1/audio/transcriptions", language = "", allowInsecure = true)).body!!.writeTo(buffer)
        assertFalse(buffer.readUtf8().contains("name=\"language\""))
    }

    @Test fun optionalLanguageValidationAllowsBlankAndValidCodes() {
        listOf("", "en", "fr", "en-US", "zh-Hant").forEach {
            assertTrue("Expected '$it' to be valid", TranscriptionProtocol.isValidOptionalLanguage(it))
        }
        listOf("e", "english", "123", "en_US", "fr\n", " ").forEach {
            assertFalse("Expected '$it' to be invalid", TranscriptionProtocol.isValidOptionalLanguage(it))
        }
        assertTrue(TranscriptionProtocol.isSupportedModelLanguage(AppSettings.ENGLISH_ONLY_MODEL, ""))
        assertTrue(TranscriptionProtocol.isSupportedModelLanguage(AppSettings.ENGLISH_ONLY_MODEL, "en"))
        assertFalse(TranscriptionProtocol.isSupportedModelLanguage(AppSettings.ENGLISH_ONLY_MODEL, "fr"))
        assertTrue(TranscriptionProtocol.isSupportedModelLanguage("whisper-1", "fr"))
    }

    @Test fun jsonAndTextAreParsedWithoutReturningJsonToTheKeyboard() {
        assertEquals("hello", TranscriptionProtocol.parseText(" {\"text\":\" hello \"} ", "application/json"))
        assertEquals("hello", TranscriptionProtocol.parseText("{\"text\":\"hello\",\"segments\":[]}"))
        assertEquals("hello\nworld", TranscriptionProtocol.parseText(" hello\nworld ", "text/plain"))
        assertEquals("hello", TranscriptionProtocol.parseText("\uFEFF{\"text\":\"hello\"}"))
    }

    @Test fun invalidEmptyOrErrorResponsesAreRejected() {
        listOf("", "  ", "{}", "{\"text\":null}", "{\"text\":42}", "{\"text\":\" \"}",
            "{\"error\":\"secret server trace\"}", "{broken", "[]", "<html>error</html>").forEach { body ->
            val error = assertThrows(TranscriptionException::class.java) { TranscriptionProtocol.parseText(body) }
            assertFalse(error.message!!.contains("secret server trace"))
        }
        assertThrows(TranscriptionException::class.java) {
            TranscriptionProtocol.parseText("not JSON", "application/json; charset=utf-8")
        }
    }

    @Test fun invalidRecordingAndModelAreRejectedBeforeNetworking() {
        val empty = temporary.newFile()
        assertThrows(TranscriptionException::class.java) {
            TranscriptionProtocol.buildRequest(AppSettings(model = "whisper-1", endpoint = "http://gx10:8020/v1/audio/transcriptions", allowInsecure = true), empty, "audio/mp4")
        }
        assertThrows(TranscriptionException::class.java) { request(AppSettings(endpoint = "https://example.test/transcribe", model = "")) }
        assertThrows(TranscriptionException::class.java) {
            TranscriptionProtocol.buildRequest(AppSettings(model = "whisper-1", endpoint = "http://gx10:8020/v1/audio/transcriptions", allowInsecure = true), empty.apply { writeText("audio") }, "text/plain")
        }
    }

    @Test fun invalidFallbackModelAndLanguageAreRejected() {
        val settings = AppSettings(model = "whisper-1", endpoint = "http://gx10:8020/v1/audio/transcriptions", allowInsecure = true, fallbackEndpoint = "https://fallback.example/v1/audio/transcriptions")
        assertThrows(TranscriptionException::class.java) {
            TranscriptionProtocol.validateSettings(settings.copy(fallbackModel = ""))
        }
        assertThrows(TranscriptionException::class.java) {
            TranscriptionProtocol.validateSettings(settings.copy(fallbackLanguage = "fr\n"))
        }
        // Unused fallback fields do not prevent saving main-server settings.
        TranscriptionProtocol.validateSettings(settings.copy(fallbackEndpoint = "", fallbackModel = ""))
    }

    @Test fun settingsToStringRedactsBothKeyAndEndpoint() {
        val settings = AppSettings(model = "whisper-1", endpoint = "https://example.test/?secret=query", apiKey = "unit-test-token")
        assertFalse(settings.toString().contains("unit-test-token"))
        assertFalse(settings.toString().contains("secret=query"))
    }
}
