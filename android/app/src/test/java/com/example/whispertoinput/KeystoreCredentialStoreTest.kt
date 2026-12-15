package com.example.whispertoinput

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.Key
import java.security.KeyStoreException
import java.security.PrivateKey
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

class KeystoreCredentialStoreTest {
    private class MemoryStorage : KeystoreCredentialStore.Storage {
        val values = mutableMapOf<String, String>()
        var commitResult = true
        var writeAttempts = 0

        override fun contains(key: String): Boolean = values.containsKey(key)

        override fun getString(key: String): String? = values[key]

        override fun write(entry: String?, endpoint: String?): Boolean {
            writeAttempts++
            if (!commitResult) return false
            if (entry == null) {
                values.remove(KeystoreCredentialStore.ENTRY)
                values.remove(KeystoreCredentialStore.ENDPOINT_BINDING)
            } else {
                values[KeystoreCredentialStore.ENTRY] = entry
                if (endpoint == null) values.remove(KeystoreCredentialStore.ENDPOINT_BINDING)
                else values[KeystoreCredentialStore.ENDPOINT_BINDING] = endpoint
            }
            return true
        }
    }

    private class FakeKeyBackend : KeystoreCredentialStore.KeyBackend {
        val keys = mutableMapOf<String, Key?>()
        val events = mutableListOf<String>()
        var getKeyException: (() -> Exception)? = null
        var generateKeyException: (() -> Exception)? = null
        var deleteKeyException: (() -> Exception)? = null
        var getKeyCalls = 0
        var generateKeyCalls = 0
        var deleteKeyCalls = 0

        override fun getKey(alias: String): Key? {
            getKeyCalls++
            events += "get:$alias"
            getKeyException?.let { throw it() }
            return keys[alias]
        }

        override fun containsAlias(alias: String): Boolean = keys.containsKey(alias)

        override fun generateKey(alias: String): SecretKey {
            generateKeyCalls++
            events += "generate:$alias"
            generateKeyException?.let { throw it() }
            val key = newAesKey()
            keys[alias] = key
            return key
        }

        override fun deleteKey(alias: String) {
            deleteKeyCalls++
            events += "delete:$alias"
            deleteKeyException?.let { throw it() }
            keys.remove(alias)
            getKeyException = null
        }

        companion object {
            fun newAesKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }
    }

    private object JvmBase64Codec : KeystoreCredentialStore.Base64Codec {
        override fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
        override fun decode(value: String): ByteArray = Base64.getDecoder().decode(value)
    }

    private class MemoryDataStore(initial: Preferences = emptyPreferences()) : DataStore<Preferences> {
        val state = MutableStateFlow(initial)
        private val mutex = Mutex()
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = mutex.withLock {
            transform(state.value).also { state.value = it }
        }
    }

    private class DummyPrivateKey : PrivateKey {
        override fun getAlgorithm(): String = "RSA"
        override fun getFormat(): String? = null
        override fun getEncoded(): ByteArray? = null
    }

    private fun newStore(
        storage: MemoryStorage = MemoryStorage(),
        backend: FakeKeyBackend = FakeKeyBackend(),
        alias: String = DEFAULT_ALIAS,
        aad: String = DEFAULT_AAD,
        encryptor: (SecretKey, ByteArray, ByteArray) -> KeystoreCredentialStore.EncryptedPayload = { key, associatedData, plaintext ->
            KeystoreCredentialStore.aesGcmEncrypt(key, associatedData, plaintext)
        },
        decryptor: (SecretKey, ByteArray, ByteArray, ByteArray) -> ByteArray = { key, associatedData, iv, ciphertext ->
            KeystoreCredentialStore.aesGcmDecrypt(key, associatedData, iv, ciphertext)
        },
    ): KeystoreCredentialStore = KeystoreCredentialStore(
        storage = storage,
        alias = alias,
        aad = aad.toByteArray(Charsets.UTF_8),
        keyBackend = backend,
        base64 = JvmBase64Codec,
        encryptor = encryptor,
        decryptor = decryptor,
    )

    @Test
    fun roundTripEncryptsWithBoundEndpointAndReusesHealthyKey() {
        val storage = MemoryStorage()
        val backend = FakeKeyBackend()
        val store = newStore(storage, backend)

        assertFalse(store.contains())
        assertEquals("", store.read())
        assertNull(store.boundEndpoint())

        store.writeBound("first-secret", "https://a.example/v1/audio/transcriptions")
        assertTrue(store.contains())
        assertEquals("https://a.example/v1/audio/transcriptions", store.boundEndpoint())
        assertEquals("first-secret", store.read())
        assertEquals(1, backend.generateKeyCalls)
        assertEquals(0, backend.deleteKeyCalls)
        val rawEntry = storage.getString(KeystoreCredentialStore.ENTRY)!!
        assertTrue(rawEntry.startsWith("v1:"))
        assertFalse(rawEntry.contains("first-secret"))

        store.writeBound("second-secret", "https://b.example/v1/audio/transcriptions")
        assertEquals("second-secret", store.read())
        assertEquals("https://b.example/v1/audio/transcriptions", store.boundEndpoint())
        assertEquals(1, backend.generateKeyCalls)
        assertEquals(0, backend.deleteKeyCalls)

        store.write("unbound-secret")
        assertEquals("unbound-secret", store.read())
        assertNull(store.boundEndpoint())
    }

    @Test
    fun readFailsClosedWhenKeyOrCiphertextIsBrokenWithoutMutatingKeystore() {
        val storage = MemoryStorage()
        val backend = FakeKeyBackend()
        val store = newStore(storage, backend)
        store.writeBound("secret-token", "https://example.test/v1/audio/transcriptions")
        val originalKey = backend.keys[DEFAULT_ALIAS]!!
        val originalEntry = storage.values[KeystoreCredentialStore.ENTRY]!!

        // Missing key must fail closed without deleting or regenerating.
        backend.keys.clear()
        try {
            store.read()
            fail("Expected failure when key is missing")
        } catch (_: IllegalStateException) { }
        assertEquals(0, backend.deleteKeyCalls)
        assertEquals(1, backend.generateKeyCalls)

        // Throwing getKey must fail closed without deleting or regenerating.
        backend.getKeyException = { UnrecoverableKeyException("invalidated") }
        try {
            store.read()
            fail("Expected failure when getKey throws")
        } catch (_: UnrecoverableKeyException) { }
        backend.getKeyException = null
        assertEquals(0, backend.deleteKeyCalls)
        assertEquals(1, backend.generateKeyCalls)

        // Non-SecretKey must fail closed without deleting or regenerating.
        backend.keys[DEFAULT_ALIAS] = DummyPrivateKey()
        try {
            store.read()
            fail("Expected failure when alias holds a non-SecretKey")
        } catch (_: IllegalStateException) { }
        assertEquals(0, backend.deleteKeyCalls)
        assertEquals(1, backend.generateKeyCalls)

        // Wrong AES key must fail AEAD verification without mutating keystore.
        backend.keys[DEFAULT_ALIAS] = FakeKeyBackend.newAesKey()
        try {
            store.read()
            fail("Expected AEAD failure with mismatched key")
        } catch (_: AEADBadTagException) { }
        assertEquals(0, backend.deleteKeyCalls)
        assertEquals(1, backend.generateKeyCalls)

        // Tampered ciphertext must fail closed.
        backend.keys[DEFAULT_ALIAS] = originalKey
        val parts = originalEntry.split(':')
        val tamperedBytes = JvmBase64Codec.decode(parts[2]).apply { this[0] = (this[0].toInt() xor 0xFF).toByte() }
        storage.values[KeystoreCredentialStore.ENTRY] = "v1:${parts[1]}:${JvmBase64Codec.encode(tamperedBytes)}"
        try {
            store.read()
            fail("Expected failure for tampered ciphertext")
        } catch (_: AEADBadTagException) { }
        assertEquals(0, backend.deleteKeyCalls)
        assertEquals(1, backend.generateKeyCalls)

        // AAD mismatch must fail closed.
        storage.values[KeystoreCredentialStore.ENTRY] = originalEntry
        val wrongAadStore = newStore(storage, backend, aad = "$DEFAULT_AAD.other")
        try {
            wrongAadStore.read()
            fail("Expected failure for mismatched AAD")
        } catch (_: AEADBadTagException) { }
        assertEquals(0, backend.deleteKeyCalls)
        assertEquals(1, backend.generateKeyCalls)
    }

    @Test
    fun persistRecoversWhenGetKeyThrowsAndUnblocksSettingsRepository() = runBlocking {
        val dataStore = MemoryDataStore()
        val storage = MemoryStorage()
        val backend = FakeKeyBackend()
        val credentials = newStore(storage, backend)
        val initial = AppSettings(
            endpoint = "https://example.test/v1/audio/transcriptions",
            model = "whisper-1",
            apiKey = "initial-token",
        )
        SettingsRepository(dataStore, credentials).save(initial)
        backend.events.clear()

        backend.getKeyException = { UnrecoverableKeyException("key permanently invalidated") }
        try {
            SettingsRepository(dataStore, credentials).load()
            fail("Expected load() to fail closed when getKey throws")
        } catch (_: TranscriptionException) { }
        assertEquals(0, backend.deleteKeyCalls)

        val recovered = initial.copy(apiKey = "recovered-token")
        SettingsRepository(dataStore, credentials).save(recovered)

        val deleteIndex = backend.events.indexOf("delete:$DEFAULT_ALIAS")
        val generateIndex = backend.events.indexOf("generate:$DEFAULT_ALIAS")
        assertTrue("Expected broken alias to be deleted before regenerating", deleteIndex >= 0 && generateIndex > deleteIndex)
        assertEquals(1, backend.deleteKeyCalls)
        assertEquals(2, backend.generateKeyCalls)
        assertNull(dataStore.state.value[CREDENTIAL_RECOVERY_REQUIRED])
        assertEquals(recovered, SettingsRepository(dataStore, credentials).load())
    }

    @Test
    fun persistRecoversWhenAliasHoldsNonSecretKey() = runBlocking {
        val dataStore = MemoryDataStore()
        val storage = MemoryStorage()
        val backend = FakeKeyBackend()
        val credentials = newStore(storage, backend)
        val initial = AppSettings(
            endpoint = "https://example.test/v1/audio/transcriptions",
            model = "whisper-1",
            apiKey = "initial-token",
        )
        SettingsRepository(dataStore, credentials).save(initial)
        backend.keys[DEFAULT_ALIAS] = DummyPrivateKey()
        backend.events.clear()

        try {
            SettingsRepository(dataStore, credentials).load()
            fail("Expected load() to fail closed for non-SecretKey")
        } catch (_: TranscriptionException) { }
        assertEquals(0, backend.deleteKeyCalls)

        val recovered = initial.copy(apiKey = "replacement-after-rsa")
        SettingsRepository(dataStore, credentials).save(recovered)

        val deleteIndex = backend.events.indexOf("delete:$DEFAULT_ALIAS")
        val generateIndex = backend.events.indexOf("generate:$DEFAULT_ALIAS")
        assertTrue("Expected non-SecretKey alias to be deleted before regenerating", deleteIndex >= 0 && generateIndex > deleteIndex)
        assertEquals(1, backend.deleteKeyCalls)
        assertEquals(2, backend.generateKeyCalls)
        assertEquals(recovered, SettingsRepository(dataStore, credentials).load())
    }

    @Test
    fun persistRecoversWhenAliasHoldsStrayEntryWithNullKey() {
        val storage = MemoryStorage()
        val backend = FakeKeyBackend()
        backend.keys[DEFAULT_ALIAS] = null
        val store = newStore(storage, backend)

        store.writeBound("recovered-from-null-entry", "https://example.test/v1/audio/transcriptions")

        val deleteIndex = backend.events.indexOf("delete:$DEFAULT_ALIAS")
        val generateIndex = backend.events.indexOf("generate:$DEFAULT_ALIAS")
        assertTrue("Expected stray alias to be deleted before regenerating", deleteIndex >= 0 && generateIndex > deleteIndex)
        assertEquals(1, backend.deleteKeyCalls)
        assertEquals(1, backend.generateKeyCalls)
        assertEquals("recovered-from-null-entry", store.read())
    }

    @Test
    fun persistRecoversWhenCipherInitThrowsInvalidKey() = runBlocking {
        val dataStore = MemoryDataStore()
        val storage = MemoryStorage()
        val backend = FakeKeyBackend()
        val credentials = newStore(storage, backend)
        val initial = AppSettings(
            endpoint = "https://example.test/v1/audio/transcriptions",
            model = "whisper-1",
            apiKey = "initial-token",
        )
        SettingsRepository(dataStore, credentials).save(initial)

        // SecretKey with an incompatible algorithm causes Cipher.init(ENCRYPT_MODE, key) to throw InvalidKeyException.
        backend.keys[DEFAULT_ALIAS] = SecretKeySpec(ByteArray(32) { 7 }, "HmacSHA256")
        backend.events.clear()

        try {
            SettingsRepository(dataStore, credentials).load()
            fail("Expected load() to fail closed for incompatible SecretKey")
        } catch (_: TranscriptionException) { }
        assertEquals(0, backend.deleteKeyCalls)

        val recovered = initial.copy(apiKey = "recovered-after-init-failure")
        SettingsRepository(dataStore, credentials).save(recovered)

        val deleteIndex = backend.events.indexOf("delete:$DEFAULT_ALIAS")
        val generateIndex = backend.events.indexOf("generate:$DEFAULT_ALIAS")
        assertTrue("Expected incompatible key to be deleted before regenerating", deleteIndex >= 0 && generateIndex > deleteIndex)
        assertEquals(1, backend.deleteKeyCalls)
        assertEquals(2, backend.generateKeyCalls)
        assertEquals(recovered, SettingsRepository(dataStore, credentials).load())
    }

    @Test
    fun persistRecoversWhenCipherDoFinalThrowsOnExistingKey() = runBlocking {
        val dataStore = MemoryDataStore()
        val storage = MemoryStorage()
        val backend = FakeKeyBackend()
        val brokenKey = FakeKeyBackend.newAesKey()
        backend.keys[DEFAULT_ALIAS] = brokenKey
        var brokenKeyEncryptAttempts = 0
        val credentials = newStore(
            storage = storage,
            backend = backend,
            encryptor = { key, associatedData, plaintext ->
                if (key === brokenKey) {
                    brokenKeyEncryptAttempts++
                    throw ProviderException("Keystore operation failed during doFinal")
                }
                KeystoreCredentialStore.aesGcmEncrypt(key, associatedData, plaintext)
            },
        )

        val recovered = AppSettings(
            endpoint = "https://example.test/v1/audio/transcriptions",
            model = "whisper-1",
            apiKey = "recovered-after-dofinal-failure",
        )
        SettingsRepository(dataStore, credentials).save(recovered)

        assertEquals(1, brokenKeyEncryptAttempts)
        assertEquals(1, backend.deleteKeyCalls)
        assertEquals(1, backend.generateKeyCalls)
        assertNotEquals(brokenKey, backend.keys[DEFAULT_ALIAS])
        assertEquals(recovered, SettingsRepository(dataStore, credentials).load())
    }

    @Test
    fun clearingWithEmptyValueRemovesPreferencesAndBrokenAlias() = runBlocking {
        val dataStore = MemoryDataStore()
        val storage = MemoryStorage()
        val backend = FakeKeyBackend()
        val credentials = newStore(storage, backend)
        SettingsRepository(dataStore, credentials).save(
            AppSettings(
                endpoint = "https://example.test/v1/audio/transcriptions",
                model = "whisper-1",
                apiKey = "initial-token",
            ),
        )
        backend.keys[DEFAULT_ALIAS] = SecretKeySpec(ByteArray(32) { 3 }, "HmacSHA256")
        try {
            SettingsRepository(dataStore, credentials).load()
            fail("Expected load() to fail closed before clearing")
        } catch (_: TranscriptionException) { }

        val clearedSettings = AppSettings(
            endpoint = "http://gx10:8020/v1/audio/transcriptions",
            model = "whisper-1",
            apiKey = "",
            allowInsecure = true,
        )
        SettingsRepository(dataStore, credentials).save(clearedSettings)

        assertFalse(credentials.contains())
        assertNull(credentials.boundEndpoint())
        assertFalse(backend.containsAlias(DEFAULT_ALIAS))
        assertEquals(1, backend.deleteKeyCalls)
        assertEquals(clearedSettings, SettingsRepository(dataStore, credentials).load())
    }

    @Test
    fun clearingIgnoresKeystoreDeleteFailureButStillVerifiesPreferenceCommit() {
        val storage = MemoryStorage()
        val backend = FakeKeyBackend()
        val store = newStore(storage, backend)
        store.writeBound("initial-token", "https://example.test/v1/audio/transcriptions")

        backend.deleteKeyException = { KeyStoreException("keystore unavailable") }
        store.writeBound("", "http://gx10:8020/v1/audio/transcriptions")
        assertFalse(store.contains())
        assertNull(store.boundEndpoint())
        assertEquals("", store.read())
        assertEquals(1, backend.deleteKeyCalls)

        backend.deleteKeyException = null
        store.writeBound("restored-token", "https://example.test/v1/audio/transcriptions")
        storage.commitResult = false
        try {
            store.writeBound("", "http://gx10:8020/v1/audio/transcriptions")
            fail("Expected failed preference commit to throw when clearing")
        } catch (_: IllegalStateException) { }
        assertTrue(store.contains())
        assertEquals("https://example.test/v1/audio/transcriptions", store.boundEndpoint())
    }

    @Test
    fun freshKeyEncryptionFailureRemainsFailClosedAndDoesNotCommitPreferences() = runBlocking {
        val dataStore = MemoryDataStore()
        val storage = MemoryStorage()
        val backend = FakeKeyBackend()
        val initialStore = newStore(storage, backend)
        val initial = AppSettings(
            endpoint = "https://old.example/v1/audio/transcriptions",
            model = "whisper-1",
            apiKey = "original-secret",
        )
        SettingsRepository(dataStore, initialStore).save(initial)
        val originalEntry = storage.getString(KeystoreCredentialStore.ENTRY)
        val originalBinding = storage.getString(KeystoreCredentialStore.ENDPOINT_BINDING)
        val writesBefore = storage.writeAttempts

        // Case 1: Fresh key generation fails after existing key fails.
        backend.getKeyException = { UnrecoverableKeyException("broken existing key") }
        backend.generateKeyException = { ProviderException("keystore hardware unavailable") }
        try {
            SettingsRepository(dataStore, initialStore).save(
                initial.copy(endpoint = "https://new.example/v1/audio/transcriptions", apiKey = "new-secret"),
            )
            fail("Expected save() to fail closed when fresh key generation fails")
        } catch (_: TranscriptionException) { }
        assertEquals(writesBefore, storage.writeAttempts)
        assertEquals(originalEntry, storage.getString(KeystoreCredentialStore.ENTRY))
        assertEquals(originalBinding, storage.getString(KeystoreCredentialStore.ENDPOINT_BINDING))
        assertEquals(true, dataStore.state.value[CREDENTIAL_RECOVERY_REQUIRED])

        // Case 2: Fresh key generates, but fresh key encryption still fails.
        backend.generateKeyException = null
        val alwaysFailingStore = newStore(
            storage = storage,
            backend = backend,
            encryptor = { _, _, _ -> throw ProviderException("fresh key encrypt failed") },
        )
        try {
            SettingsRepository(dataStore, alwaysFailingStore).save(
                initial.copy(endpoint = "https://new.example/v1/audio/transcriptions", apiKey = "new-secret"),
            )
            fail("Expected save() to fail closed when fresh key encryption fails")
        } catch (_: TranscriptionException) { }
        assertEquals(writesBefore, storage.writeAttempts)
        assertEquals(originalEntry, storage.getString(KeystoreCredentialStore.ENTRY))
        assertEquals(originalBinding, storage.getString(KeystoreCredentialStore.ENDPOINT_BINDING))
        assertEquals(true, dataStore.state.value[CREDENTIAL_RECOVERY_REQUIRED])
    }

    companion object {
        private const val DEFAULT_ALIAS = "com.jackthelobster.whispertoinput.transcription.credentials.v1"
        private const val DEFAULT_AAD = "com.jackthelobster.whispertoinput.transcription.api-key.v1"
    }
}
