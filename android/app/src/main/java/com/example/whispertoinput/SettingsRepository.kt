package com.example.whispertoinput

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

// The sole DataStore delegate: services and UI must not create another settings store.
val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")
val FALLBACK_MODEL = stringPreferencesKey("fallback-model")
val FALLBACK_LANGUAGE_CODE = stringPreferencesKey("fallback-language-code")
val FALLBACK_ENDPOINT = stringPreferencesKey("fallback-endpoint")
val ENDPOINT = stringPreferencesKey("endpoint")
val LANGUAGE_CODE = stringPreferencesKey("language-code")
val API_KEY = stringPreferencesKey("api-key") // Legacy migration only. Never write plaintext here.
val CREDENTIAL_RECOVERY_REQUIRED = booleanPreferencesKey("credential-recovery-required")
val MODEL = stringPreferencesKey("model")
val AUTO_RECORDING_START = booleanPreferencesKey("is-auto-recording-start")
val AUTO_SWITCH_BACK = booleanPreferencesKey("auto-switch-back")
val ADD_TRAILING_SPACE = booleanPreferencesKey("add-trailing-space")
val SHOW_SHIFT_ENTER = booleanPreferencesKey("show-shift-enter")
val SHOW_PUNCTUATION_KEYS = booleanPreferencesKey("show-punctuation-keys")
val ALLOW_INSECURE = booleanPreferencesKey("allow-insecure-http")
private val LEGACY_ALLOW_INSECURE = booleanPreferencesKey("allow-insecure-gx10")

class SettingsRepository internal constructor(
    private val store: DataStore<Preferences>,
    private val credentials: CredentialStore,
    private val fallbackCredentials: CredentialStore? = null
) {
    constructor(context: Context) : this(
        context.applicationContext.dataStore,
        KeystoreCredentialStore(context.applicationContext),
        KeystoreCredentialStore(context.applicationContext, ".fallback")
    )

    private var cached: AppSettings? = null
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()

    suspend fun load(): AppSettings = withContext(Dispatchers.IO) {
        mutex.withLock {
            cached?.let { return@withLock it }
            try {
                val original = store.data.first()
                val preferences = if (original[LEGACY_ALLOW_INSECURE] != null) store.edit { preferences ->
                    if (preferences[ALLOW_INSECURE] == null) {
                        preferences[LEGACY_ALLOW_INSECURE]?.let { preferences[ALLOW_INSECURE] = it }
                    }
                    preferences.remove(LEGACY_ALLOW_INSECURE)
                } else original
                if (preferences[CREDENTIAL_RECOVERY_REQUIRED] == true) {
                    throw TranscriptionException(ERROR_CREDENTIAL_RECOVERY_REQUIRED)
                }
                migrateLegacyKey(preferences)
                val endpoint = preferences[ENDPOINT]?.takeIf { it.isNotBlank() } ?: DEFAULT_ENDPOINT
                // The ciphertext and its destination commit together in one preferences file.
                // A crash between that commit and DataStore must fail closed, never send a
                // newly entered server's key to a previously configured endpoint.
                val boundEndpoint = credentials.boundEndpoint()
                if (boundEndpoint != null && boundEndpoint != endpoint) {
                    throw TranscriptionException(ERROR_CREDENTIAL_ENDPOINT_MISMATCH)
                }
                val fallbackEndpoint = preferences[FALLBACK_ENDPOINT].orEmpty()
                val fallbackBinding = fallbackCredentials?.boundEndpoint()
                if (fallbackBinding != null && fallbackBinding != fallbackEndpoint) {
                    throw TranscriptionException(ERROR_FALLBACK_CREDENTIAL_ENDPOINT_MISMATCH)
                }
                AppSettings(
                    fallbackEndpoint = fallbackEndpoint,
                    fallbackModel = preferences[FALLBACK_MODEL] ?: preferences[MODEL]?.takeIf { it.isNotBlank() } ?: DEFAULT_MODEL,
                    fallbackLanguage = preferences[FALLBACK_LANGUAGE_CODE] ?: preferences[LANGUAGE_CODE] ?: DEFAULT_LANGUAGE,
                    fallbackApiKey = fallbackCredentials?.read().orEmpty(),
                    endpoint = endpoint,
                    model = preferences[MODEL]?.takeIf { it.isNotBlank() } ?: DEFAULT_MODEL,
                    language = preferences[LANGUAGE_CODE] ?: DEFAULT_LANGUAGE,
                    apiKey = credentials.read(),
                    autoRecord = preferences[AUTO_RECORDING_START] ?: false,
                    autoSwitch = preferences[AUTO_SWITCH_BACK] ?: false,
                    trailingSpace = preferences[ADD_TRAILING_SPACE] ?: false,
                    showShiftEnter = preferences[SHOW_SHIFT_ENTER] ?: false,
                    showPunctuationKeys = preferences[SHOW_PUNCTUATION_KEYS] ?: true,
                    allowInsecure = preferences[ALLOW_INSECURE] ?: false
                ).also { cached = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TranscriptionException) {
                throw e
            } catch (_: Exception) {
                // Do not silently fall back to an unauthenticated request after a restore/key failure.
                throw TranscriptionException(ERROR_SETTINGS_UNREADABLE)
            }
        }
    }

    suspend fun save(settings: AppSettings): Unit = withContext(Dispatchers.IO) {
        TranscriptionProtocol.validateSettings(settings)
        mutex.withLock {
            cached = null
            try {
                // Once persisting starts, finish both stores even if the UI is destroyed.
                withContext(NonCancellable) {
                    // Commit recovery state and remove plaintext before touching credentials.
                    // Any failure or crash must block later loads, including anonymous saves.
                    store.edit {
                        it[CREDENTIAL_RECOVERY_REQUIRED] = true
                        it.remove(API_KEY)
                    }
                    credentials.writeBound(settings.apiKey, settings.endpoint)
                    check(fallbackCredentials != null || settings.fallbackApiKey.isEmpty())
                    fallbackCredentials?.writeBound(settings.fallbackApiKey, settings.fallbackEndpoint)
                    store.edit {
                        it[ENDPOINT] = settings.endpoint
                        it[FALLBACK_ENDPOINT] = settings.fallbackEndpoint
                        it[FALLBACK_MODEL] = settings.fallbackModel
                        it[FALLBACK_LANGUAGE_CODE] = settings.fallbackLanguage
                        it[MODEL] = settings.model
                        it[LANGUAGE_CODE] = settings.language
                        it[AUTO_RECORDING_START] = settings.autoRecord
                        it[AUTO_SWITCH_BACK] = settings.autoSwitch
                        it[ADD_TRAILING_SPACE] = settings.trailingSpace
                        it[SHOW_SHIFT_ENTER] = settings.showShiftEnter
                        it[SHOW_PUNCTUATION_KEYS] = settings.showPunctuationKeys
                        it[ALLOW_INSECURE] = settings.allowInsecure
                        it.remove(LEGACY_ALLOW_INSECURE)
                        it.remove(CREDENTIAL_RECOVERY_REQUIRED)
                    }
                    cached = settings
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                throw TranscriptionException("Settings could not be saved securely. Please try again.")
            } finally {
                revision.value += 1
            }
        }
    }

    private suspend fun migrateLegacyKey(preferences: Preferences) {
        val legacy = preferences[API_KEY] ?: return
        withContext(NonCancellable) {
            store.edit {
                it[CREDENTIAL_RECOVERY_REQUIRED] = true
                it.remove(API_KEY)
            }
            // Existing encrypted credentials win; an old plaintext value must not overwrite them.
            if (!credentials.contains()) credentials.writeBound(legacy,
                preferences[ENDPOINT]?.takeIf { it.isNotBlank() } ?: DEFAULT_ENDPOINT)
            store.edit { it.remove(CREDENTIAL_RECOVERY_REQUIRED) }
        }
    }

    companion object {
        @Volatile private var shared: SettingsRepository? = null

        fun get(context: Context): SettingsRepository = shared ?: synchronized(this) {
            shared ?: SettingsRepository(context.applicationContext).also { shared = it }
        }

        const val DEFAULT_ENDPOINT = AppSettings.DEFAULT_ENDPOINT
        const val DEFAULT_MODEL = AppSettings.DEFAULT_MODEL
        const val DEFAULT_LANGUAGE = AppSettings.DEFAULT_LANGUAGE
        internal const val ERROR_CREDENTIAL_RECOVERY_REQUIRED =
            "Saved credentials require recovery. Re-enter and save your settings."
        internal const val ERROR_CREDENTIAL_ENDPOINT_MISMATCH =
            "Saved credentials do not match the endpoint. Re-enter and save your settings."
        internal const val ERROR_FALLBACK_CREDENTIAL_ENDPOINT_MISMATCH =
            "Saved fallback credentials do not match the endpoint."
        internal const val ERROR_SETTINGS_UNREADABLE =
            "Settings or the saved API key could not be read. Re-enter and save your settings."

        internal fun userFacingLoadError(error: Throwable, fallback: String): String =
            (error as? TranscriptionException)?.message?.takeIf { it.isNotBlank() } ?: fallback

        // Serializes migration/save across independently constructed UI and service repositories.
        private val mutex = Mutex()
    }
}
