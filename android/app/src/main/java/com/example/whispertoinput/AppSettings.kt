package com.example.whispertoinput

/** Only OpenAI-compatible multipart transcription endpoints are supported. */
data class AppSettings(
    val endpoint: String = DEFAULT_ENDPOINT,
    val model: String = DEFAULT_MODEL,
    val language: String = DEFAULT_LANGUAGE,
    val apiKey: String = "",
    val autoRecord: Boolean = false,
    val autoSwitch: Boolean = false,
    val trailingSpace: Boolean = false,
    val showShiftEnter: Boolean = false,
    val showPunctuationKeys: Boolean = true,
    val allowInsecure: Boolean = false,
    val fallbackEndpoint: String = "",
    val fallbackApiKey: String = "",
    val fallbackModel: String = model,
    val fallbackLanguage: String = language
) {
    internal fun fallbackSettingsOrNull(): AppSettings? =
        takeIf { fallbackEndpoint.isNotBlank() }?.copy(
            endpoint = fallbackEndpoint,
            apiKey = fallbackApiKey,
            model = fallbackModel,
            language = fallbackLanguage,
            fallbackEndpoint = "",
            fallbackApiKey = "",
        )

    // Never let incidental logging of the settings object disclose a credential or URL query.
    override fun toString(): String = "AppSettings(credentials and endpoint redacted)"

    companion object {
        const val DEFAULT_ENDPOINT = ""
        const val DEFAULT_MODEL = ""
        const val DEFAULT_LANGUAGE = ""
        const val ENGLISH_ONLY_MODEL = "distil-whisper/distil-large-v3"
    }
}
