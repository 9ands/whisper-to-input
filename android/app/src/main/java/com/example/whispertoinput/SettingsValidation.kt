package com.example.whispertoinput

internal enum class SettingsField {
    ENDPOINT,
    MODEL,
    LANGUAGE,
    API_KEY,
    FALLBACK_ENDPOINT,
    FALLBACK_MODEL,
    FALLBACK_LANGUAGE,
    FALLBACK_API_KEY,
}

internal enum class SettingsValidationReason(val defaultMessage: String) {
    INVALID_ENDPOINT(EndpointUrlError.INVALID_URL.message),
    ENDPOINT_CREDENTIALS_OR_FRAGMENT(EndpointUrlError.CREDENTIALS_OR_FRAGMENT.message),
    ENDPOINT_CREDENTIAL_QUERY(EndpointUrlError.CREDENTIAL_QUERY_PARAMETER.message),
    HTTP_NOT_ALLOWED("HTTPS is required unless Allow unsecure HTTP is enabled."),
    HTTP_KEY_NOT_ALLOWED("API keys cannot be sent over HTTP. Use HTTPS or remove the key."),
    INVALID_MODEL("Enter a non-empty transcription model."),
    INVALID_LANGUAGE("Enter a valid language code, or leave language blank for detection."),
    ENGLISH_MODEL_ONLY("This Distil-Whisper model supports English only. Use en or leave language blank."),
    INVALID_API_KEY("The API key contains unsupported characters."),
    FALLBACK_API_KEY_WITHOUT_ENDPOINT("Enter a fallback endpoint or remove its API key."),
}

internal data class SettingsValidationError(
    val field: SettingsField,
    val reason: SettingsValidationReason,
)

/**
 * Single source of truth for validating [AppSettings] in UI visual order:
 * main server fields top-to-bottom, then optional fallback server fields top-to-bottom.
 */
internal object SettingsValidator {
    fun validate(settings: AppSettings): SettingsValidationError? {
        validateServer(
            endpoint = settings.endpoint,
            model = settings.model,
            language = settings.language,
            apiKey = settings.apiKey,
            allowInsecure = settings.allowInsecure,
            endpointField = SettingsField.ENDPOINT,
            modelField = SettingsField.MODEL,
            languageField = SettingsField.LANGUAGE,
            apiKeyField = SettingsField.API_KEY,
        )?.let { return it }

        if (settings.fallbackEndpoint.isNotBlank()) {
            return validateServer(
                endpoint = settings.fallbackEndpoint,
                model = settings.fallbackModel,
                language = settings.fallbackLanguage,
                apiKey = settings.fallbackApiKey,
                allowInsecure = settings.allowInsecure,
                endpointField = SettingsField.FALLBACK_ENDPOINT,
                modelField = SettingsField.FALLBACK_MODEL,
                languageField = SettingsField.FALLBACK_LANGUAGE,
                apiKeyField = SettingsField.FALLBACK_API_KEY,
            )
        }
        if (settings.fallbackApiKey.isNotEmpty()) {
            return SettingsValidationError(
                field = SettingsField.FALLBACK_API_KEY,
                reason = SettingsValidationReason.FALLBACK_API_KEY_WITHOUT_ENDPOINT,
            )
        }
        return null
    }

    private fun validateServer(
        endpoint: String,
        model: String,
        language: String,
        apiKey: String,
        allowInsecure: Boolean,
        endpointField: SettingsField,
        modelField: SettingsField,
        languageField: SettingsField,
        apiKeyField: SettingsField,
    ): SettingsValidationError? {
        val url = when (val check = EndpointPolicy.inspectUrl(endpoint)) {
            is EndpointUrlCheck.Valid -> check.url
            is EndpointUrlCheck.Invalid -> {
                val reason = when (check.error) {
                    EndpointUrlError.INVALID_URL -> SettingsValidationReason.INVALID_ENDPOINT
                    EndpointUrlError.CREDENTIALS_OR_FRAGMENT -> SettingsValidationReason.ENDPOINT_CREDENTIALS_OR_FRAGMENT
                    EndpointUrlError.CREDENTIAL_QUERY_PARAMETER -> SettingsValidationReason.ENDPOINT_CREDENTIAL_QUERY
                }
                return SettingsValidationError(endpointField, reason)
            }
        }
        if (!url.isHttps && !allowInsecure) {
            return SettingsValidationError(endpointField, SettingsValidationReason.HTTP_NOT_ALLOWED)
        }
        if (!TranscriptionProtocol.isValidModel(model)) {
            return SettingsValidationError(modelField, SettingsValidationReason.INVALID_MODEL)
        }
        if (!TranscriptionProtocol.isValidOptionalLanguage(language)) {
            return SettingsValidationError(languageField, SettingsValidationReason.INVALID_LANGUAGE)
        }
        if (!TranscriptionProtocol.isSupportedModelLanguage(model, language)) {
            return SettingsValidationError(languageField, SettingsValidationReason.ENGLISH_MODEL_ONLY)
        }
        if (!url.isHttps && apiKey.isNotEmpty()) {
            return SettingsValidationError(apiKeyField, SettingsValidationReason.HTTP_KEY_NOT_ALLOWED)
        }
        if (!EndpointPolicy.isValidApiKey(apiKey)) {
            return SettingsValidationError(apiKeyField, SettingsValidationReason.INVALID_API_KEY)
        }
        return null
    }
}
