package com.example.whispertoinput

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SettingsValidatorTest {
    private val validMain = AppSettings(
        endpoint = "https://main.example/v1/audio/transcriptions",
        model = "whisper-1",
        language = "en",
        apiKey = "main-token",
    )

    private val validWithFallback = validMain.copy(
        fallbackEndpoint = "https://fallback.example/v1/audio/transcriptions",
        fallbackModel = "whisper-1",
        fallbackLanguage = "es-419",
        fallbackApiKey = "fallback-token",
    )

    @Test
    fun mainServerErrorsAreReportedBeforeFallbackServerErrors() {
        val invalidMainAndFallback = AppSettings(
            endpoint = "",
            model = "",
            language = "english",
            apiKey = "bad key",
            fallbackEndpoint = "",
            fallbackModel = "",
            fallbackLanguage = "bad_lang",
            fallbackApiKey = "fallback key",
        )
        assertEquals(
            SettingsValidationError(SettingsField.ENDPOINT, SettingsValidationReason.INVALID_ENDPOINT),
            SettingsValidator.validate(invalidMainAndFallback),
        )

        val invalidMainModelAndFallback = validMain.copy(
            model = "",
            fallbackEndpoint = "not-a-url",
            fallbackApiKey = "bad key",
        )
        assertEquals(
            SettingsValidationError(SettingsField.MODEL, SettingsValidationReason.INVALID_MODEL),
            SettingsValidator.validate(invalidMainModelAndFallback),
        )

        val invalidMainLanguageAndFallback = validMain.copy(
            language = "english",
            fallbackEndpoint = "",
            fallbackApiKey = "orphaned-key",
        )
        assertEquals(
            SettingsValidationError(SettingsField.LANGUAGE, SettingsValidationReason.INVALID_LANGUAGE),
            SettingsValidator.validate(invalidMainLanguageAndFallback),
        )

        val invalidMainApiKeyAndFallback = validMain.copy(
            apiKey = "bad key",
            fallbackEndpoint = "http://fallback.example/v1",
            fallbackApiKey = "fallback-key",
        )
        assertEquals(
            SettingsValidationError(SettingsField.API_KEY, SettingsValidationReason.INVALID_API_KEY),
            SettingsValidator.validate(invalidMainApiKeyAndFallback),
        )
    }

    @Test
    fun mainServerValidatesFieldsInVisualOrder() {
        assertEquals(
            SettingsValidationError(SettingsField.ENDPOINT, SettingsValidationReason.HTTP_NOT_ALLOWED),
            SettingsValidator.validate(
                AppSettings(
                    endpoint = "http://gx10:8020/v1",
                    model = "",
                    language = "english",
                    apiKey = "bad key",
                    allowInsecure = false,
                ),
            ),
        )
        assertEquals(
            SettingsValidationError(SettingsField.MODEL, SettingsValidationReason.INVALID_MODEL),
            SettingsValidator.validate(
                validMain.copy(model = "bad\nmodel", language = "english", apiKey = "bad key"),
            ),
        )
        assertEquals(
            SettingsValidationError(SettingsField.LANGUAGE, SettingsValidationReason.ENGLISH_MODEL_ONLY),
            SettingsValidator.validate(
                validMain.copy(model = AppSettings.ENGLISH_ONLY_MODEL, language = "fr", apiKey = "bad key"),
            ),
        )
        assertEquals(
            SettingsValidationError(SettingsField.API_KEY, SettingsValidationReason.HTTP_KEY_NOT_ALLOWED),
            SettingsValidator.validate(
                validMain.copy(endpoint = "http://gx10:8020/v1", allowInsecure = true, apiKey = "secret"),
            ),
        )
        assertEquals(
            SettingsValidationError(SettingsField.API_KEY, SettingsValidationReason.INVALID_API_KEY),
            SettingsValidator.validate(validMain.copy(apiKey = "a".repeat(4097))),
        )
    }

    @Test
    fun fallbackApiKeyAndMissingUrlErrorsTargetFallbackApiKeyField() {
        assertEquals(
            SettingsValidationError(
                SettingsField.FALLBACK_API_KEY,
                SettingsValidationReason.FALLBACK_API_KEY_WITHOUT_ENDPOINT,
            ),
            SettingsValidator.validate(
                validMain.copy(fallbackEndpoint = "", fallbackApiKey = "leftover-fallback-key"),
            ),
        )
        assertEquals(
            SettingsValidationError(
                SettingsField.FALLBACK_API_KEY,
                SettingsValidationReason.FALLBACK_API_KEY_WITHOUT_ENDPOINT,
            ),
            SettingsValidator.validate(
                validMain.copy(fallbackEndpoint = "   ", fallbackApiKey = "leftover-fallback-key"),
            ),
        )
        assertEquals(
            SettingsValidationError(SettingsField.FALLBACK_API_KEY, SettingsValidationReason.INVALID_API_KEY),
            SettingsValidator.validate(validWithFallback.copy(fallbackApiKey = "bad key")),
        )
        assertEquals(
            SettingsValidationError(SettingsField.FALLBACK_API_KEY, SettingsValidationReason.INVALID_API_KEY),
            SettingsValidator.validate(validWithFallback.copy(fallbackApiKey = "clé-secrète")),
        )
        assertEquals(
            SettingsValidationError(SettingsField.FALLBACK_API_KEY, SettingsValidationReason.INVALID_API_KEY),
            SettingsValidator.validate(validWithFallback.copy(fallbackApiKey = "k".repeat(4097))),
        )
        assertEquals(
            SettingsValidationError(SettingsField.FALLBACK_API_KEY, SettingsValidationReason.HTTP_KEY_NOT_ALLOWED),
            SettingsValidator.validate(
                validWithFallback.copy(
                    fallbackEndpoint = "http://fallback.example:8020/v1",
                    allowInsecure = true,
                    fallbackApiKey = "fallback-token",
                ),
            ),
        )
        assertEquals(
            SettingsValidationError(SettingsField.FALLBACK_ENDPOINT, SettingsValidationReason.HTTP_NOT_ALLOWED),
            SettingsValidator.validate(
                validWithFallback.copy(
                    fallbackEndpoint = "http://fallback.example:8020/v1",
                    allowInsecure = false,
                    fallbackApiKey = "",
                ),
            ),
        )
        assertEquals(
            SettingsValidationError(
                SettingsField.FALLBACK_ENDPOINT,
                SettingsValidationReason.ENDPOINT_CREDENTIALS_OR_FRAGMENT,
            ),
            SettingsValidator.validate(
                validWithFallback.copy(fallbackEndpoint = "https://fallback.example/v1#frag"),
            ),
        )
        assertEquals(
            SettingsValidationError(SettingsField.FALLBACK_MODEL, SettingsValidationReason.INVALID_MODEL),
            SettingsValidator.validate(validWithFallback.copy(fallbackModel = "")),
        )
        assertEquals(
            SettingsValidationError(SettingsField.FALLBACK_LANGUAGE, SettingsValidationReason.INVALID_LANGUAGE),
            SettingsValidator.validate(validWithFallback.copy(fallbackLanguage = "en_US")),
        )
        assertEquals(
            SettingsValidationError(SettingsField.FALLBACK_LANGUAGE, SettingsValidationReason.ENGLISH_MODEL_ONLY),
            SettingsValidator.validate(
                validWithFallback.copy(
                    fallbackModel = AppSettings.ENGLISH_ONLY_MODEL,
                    fallbackLanguage = "es-419",
                ),
            ),
        )
        // Unused fallback fields do not block saving main settings when fallback URL and key are empty.
        assertNull(
            SettingsValidator.validate(
                validMain.copy(
                    fallbackEndpoint = "",
                    fallbackApiKey = "",
                    fallbackModel = "",
                    fallbackLanguage = "invalid_unused",
                ),
            ),
        )
    }

    @Test
    fun nonCredentialQueryParametersAreAcceptedAndCredentialQueriesAreRejected() {
        assertNull(
            SettingsValidator.validate(
                validWithFallback.copy(
                    endpoint = "https://main.example/openai/deployments/whisper/audio/transcriptions?api-version=2024-06-01",
                    fallbackEndpoint = "https://fallback.example/v1?tenant=a%20b&tenant=c",
                ),
            ),
        )
        for (parameter in listOf("api_key", "API-KEY", "token", "access_token", "%61pi_key")) {
            assertEquals(
                SettingsValidationError(
                    SettingsField.ENDPOINT,
                    SettingsValidationReason.ENDPOINT_CREDENTIAL_QUERY,
                ),
                SettingsValidator.validate(
                    validMain.copy(endpoint = "https://main.example/v1?$parameter=secret"),
                ),
            )
            assertEquals(
                SettingsValidationError(
                    SettingsField.FALLBACK_ENDPOINT,
                    SettingsValidationReason.ENDPOINT_CREDENTIAL_QUERY,
                ),
                SettingsValidator.validate(
                    validWithFallback.copy(fallbackEndpoint = "https://fallback.example/v1?$parameter=secret"),
                ),
            )
        }
    }

    @Test
    fun bcp47NumericRegionsAndEnglishModelVariantsAreSupported() {
        for (language in listOf("", "en", "EN", "en-US", "en-GB", "en-001", "en-Latn-US", "es-419", "ar-001", "zh-Hant-TW", "es-Latn-419")) {
            assertNull(
                "Expected language '$language' to be valid on main",
                SettingsValidator.validate(validMain.copy(language = language)),
            )
            assertNull(
                "Expected language '$language' to be valid on fallback",
                SettingsValidator.validate(validWithFallback.copy(fallbackLanguage = language)),
            )
        }
        for (englishLanguage in listOf("", "en", "EN", "En", "en-US", "en-us", "EN-GB", "en-001", "en-Latn-US")) {
            assertNull(
                "Expected Distil-Whisper to accept '$englishLanguage' on main",
                SettingsValidator.validate(
                    validMain.copy(model = AppSettings.ENGLISH_ONLY_MODEL, language = englishLanguage),
                ),
            )
            assertNull(
                "Expected Distil-Whisper to accept '$englishLanguage' on fallback",
                SettingsValidator.validate(
                    validWithFallback.copy(
                        fallbackModel = AppSettings.ENGLISH_ONLY_MODEL,
                        fallbackLanguage = englishLanguage,
                    ),
                ),
            )
        }
        for (nonEnglish in listOf("fr", "fr-CA", "es-419", "zh-Hant")) {
            assertEquals(
                SettingsValidationError(SettingsField.LANGUAGE, SettingsValidationReason.ENGLISH_MODEL_ONLY),
                SettingsValidator.validate(
                    validMain.copy(model = AppSettings.ENGLISH_ONLY_MODEL, language = nonEnglish),
                ),
            )
            assertEquals(
                SettingsValidationError(SettingsField.FALLBACK_LANGUAGE, SettingsValidationReason.ENGLISH_MODEL_ONLY),
                SettingsValidator.validate(
                    validWithFallback.copy(
                        fallbackModel = AppSettings.ENGLISH_ONLY_MODEL,
                        fallbackLanguage = nonEnglish,
                    ),
                ),
            )
        }
        for (malformed in listOf("e", "english", "123", "en_US", "en-", "-en", "en-12", "en-1234", "en-USA", "fr\n", " ")) {
            assertEquals(
                SettingsValidationError(SettingsField.LANGUAGE, SettingsValidationReason.INVALID_LANGUAGE),
                SettingsValidator.validate(validMain.copy(language = malformed)),
            )
            assertEquals(
                SettingsValidationError(SettingsField.FALLBACK_LANGUAGE, SettingsValidationReason.INVALID_LANGUAGE),
                SettingsValidator.validate(validWithFallback.copy(fallbackLanguage = malformed)),
            )
        }
    }

    @Test
    fun transcriptionProtocolValidateSettingsMatchesSettingsValidator() {
        val cases = listOf(
            validMain,
            validWithFallback,
            validWithFallback.copy(
                endpoint = "https://main.example/v1?api-version=2024-06-01",
                model = AppSettings.ENGLISH_ONLY_MODEL,
                language = "en-US",
            ),
            validMain.copy(endpoint = "https://main.example/v1?api_key=secret"),
            validMain.copy(language = "english"),
            validMain.copy(model = AppSettings.ENGLISH_ONLY_MODEL, language = "fr"),
            validMain.copy(fallbackEndpoint = "", fallbackApiKey = "orphaned"),
            validWithFallback.copy(fallbackApiKey = "bad key"),
            validWithFallback.copy(
                fallbackEndpoint = "http://fallback.example/v1",
                allowInsecure = true,
                fallbackApiKey = "secret",
            ),
            validWithFallback.copy(fallbackModel = AppSettings.ENGLISH_ONLY_MODEL, fallbackLanguage = "es-419"),
        )
        for (settings in cases) {
            val expectedError = SettingsValidator.validate(settings)
            if (expectedError == null) {
                TranscriptionProtocol.validateSettings(settings)
            } else {
                val thrown = assertThrows(TranscriptionException::class.java) {
                    TranscriptionProtocol.validateSettings(settings)
                }
                assertEquals(expectedError.reason.defaultMessage, thrown.message)
            }
        }
    }
}
