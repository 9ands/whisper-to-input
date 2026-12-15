package com.example.whispertoinput

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.Key
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface CredentialStore {
    fun contains(): Boolean
    fun read(): String
    fun write(value: String)
    fun boundEndpoint(): String? = null
    fun writeBound(value: String, endpoint: String) = write(value)
}

/** No exportable key material, plaintext preferences, trust-all TLS, or logging. */
internal class KeystoreCredentialStore internal constructor(
    private val storage: Storage,
    private val alias: String,
    private val aad: ByteArray,
    private val keyBackend: KeyBackend,
    private val base64: Base64Codec,
    private val encryptor: (SecretKey, ByteArray, ByteArray) -> EncryptedPayload = { key, associatedData, plaintext ->
        aesGcmEncrypt(key, associatedData, plaintext)
    },
    private val decryptor: (SecretKey, ByteArray, ByteArray, ByteArray) -> ByteArray = { key, associatedData, iv, ciphertext ->
        aesGcmDecrypt(key, associatedData, iv, ciphertext)
    },
) : CredentialStore {
    constructor(context: Context, slot: String = "") : this(
        storage = SharedPreferencesStorage(
            context.getSharedPreferences("encrypted_credentials$slot", Context.MODE_PRIVATE),
        ),
        alias = "${context.packageName}.transcription.credentials.v1$slot",
        aad = "${context.packageName}.transcription.api-key.v1$slot".toByteArray(Charsets.UTF_8),
        keyBackend = AndroidKeyBackend,
        base64 = AndroidBase64Codec,
    )

    internal interface Storage {
        fun contains(key: String): Boolean
        fun getString(key: String): String?
        fun write(entry: String?, endpoint: String?): Boolean
    }

    internal interface KeyBackend {
        fun getKey(alias: String): Key?
        fun containsAlias(alias: String): Boolean
        fun generateKey(alias: String): SecretKey
        fun deleteKey(alias: String)
    }

    internal interface Base64Codec {
        fun encode(bytes: ByteArray): String
        fun decode(value: String): ByteArray
    }

    internal class EncryptedPayload(val iv: ByteArray, val ciphertext: ByteArray)

    override fun contains(): Boolean = storage.contains(ENTRY)

    override fun read(): String {
        val encoded = storage.getString(ENTRY) ?: return ""
        check(encoded.length <= 16384)
        val parts = encoded.split(':')
        check(parts.size == 3 && parts[0] == "v1")
        val iv = base64.decode(parts[1])
        val encrypted = base64.decode(parts[2])
        check(iv.size == 12 && encrypted.size >= 16)
        val key = keyBackend.getKey(alias) as? SecretKey ?: error("Missing credential key")
        return decryptor(key, aad, iv, encrypted).toString(Charsets.UTF_8)
    }

    override fun boundEndpoint(): String? = if (contains()) storage.getString(ENDPOINT_BINDING) else null

    override fun write(value: String) = persist(value, null)

    override fun writeBound(value: String, endpoint: String) = persist(value, endpoint)

    private fun persist(value: String, endpoint: String?) {
        if (value.isEmpty()) {
            check(storage.write(entry = null, endpoint = null)) { "Credential storage failed" }
            deleteAliasQuietly()
            return
        }
        val payload = encryptWithRecovery(value.toByteArray(Charsets.UTF_8))
        val iv = base64.encode(payload.iv)
        val ciphertext = base64.encode(payload.ciphertext)
        check(storage.write(entry = "v1:$iv:$ciphertext", endpoint = endpoint)) { "Credential storage failed" }
    }

    private fun encryptWithRecovery(plaintext: ByteArray): EncryptedPayload {
        var needsDelete = false
        val existingKey = try {
            keyBackend.getKey(alias)
        } catch (_: Exception) {
            needsDelete = true
            null
        }
        if (existingKey is SecretKey) {
            try {
                return encryptor(existingKey, aad, plaintext)
            } catch (_: Exception) {
                needsDelete = true
            }
        } else if (existingKey != null) {
            needsDelete = true
        } else if (!needsDelete) {
            needsDelete = try {
                keyBackend.containsAlias(alias)
            } catch (_: Exception) {
                true
            }
        }
        if (needsDelete) {
            deleteAliasQuietly()
        }
        val freshKey = keyBackend.generateKey(alias)
        return encryptor(freshKey, aad, plaintext)
    }

    private fun deleteAliasQuietly() {
        try {
            keyBackend.deleteKey(alias)
        } catch (_: Exception) {
            // Best-effort cleanup; clearing SharedPreferences already committed, and
            // recovery still attempts fresh key generation immediately after.
        }
    }

    private class SharedPreferencesStorage(private val preferences: SharedPreferences) : Storage {
        override fun contains(key: String): Boolean = preferences.contains(key)
        override fun getString(key: String): String? = preferences.getString(key, null)
        override fun write(entry: String?, endpoint: String?): Boolean {
            val editor = preferences.edit()
            if (entry == null) {
                editor.remove(ENTRY)
                editor.remove(ENDPOINT_BINDING)
            } else {
                editor.putString(ENTRY, entry)
                if (endpoint == null) editor.remove(ENDPOINT_BINDING)
                else editor.putString(ENDPOINT_BINDING, endpoint)
            }
            return editor.commit()
        }
    }

    private object AndroidKeyBackend : KeyBackend {
        private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

        override fun getKey(alias: String): Key? = keyStore().getKey(alias, null)

        override fun containsAlias(alias: String): Boolean = keyStore().containsAlias(alias)

        override fun generateKey(alias: String): SecretKey = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE,
        ).apply {
            init(KeyGenParameterSpec.Builder(
                alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            ).setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build())
        }.generateKey()

        override fun deleteKey(alias: String) {
            keyStore().deleteEntry(alias)
        }
    }

    private object AndroidBase64Codec : Base64Codec {
        override fun encode(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
        override fun decode(value: String): ByteArray = Base64.decode(value, Base64.NO_WRAP)
    }

    companion object {
        internal const val ENTRY = "api-key-ciphertext"
        internal const val ENDPOINT_BINDING = "api-key-endpoint"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"

        internal fun aesGcmEncrypt(key: SecretKey, aad: ByteArray, plaintext: ByteArray): EncryptedPayload {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            // Keystore supplies a fresh random IV for each encryption.
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(aad)
            val encrypted = cipher.doFinal(plaintext)
            val iv = cipher.iv
            check(iv != null && iv.size == 12 && encrypted.size >= 16)
            return EncryptedPayload(iv, encrypted)
        }

        internal fun aesGcmDecrypt(key: SecretKey, aad: ByteArray, iv: ByteArray, ciphertext: ByteArray): ByteArray {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            return cipher.doFinal(ciphertext)
        }
    }
}
