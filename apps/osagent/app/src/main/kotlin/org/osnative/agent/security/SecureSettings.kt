package org.osnative.agent.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecureSettings(context: Context) {
    private val preferences = context.getSharedPreferences("osnative-secure", Context.MODE_PRIVATE)
    private val key: SecretKey by lazy { loadOrCreateKey() }

    var endpoint: String
        get() = preferences.getString("endpoint", "10.0.2.2:37437") ?: "10.0.2.2:37437"
        set(value) {
            require(ENDPOINT.matches(value)) { "endpoint must be host:port" }
            val host = value.substring(0, value.lastIndexOf(':')).removePrefix("[").removeSuffix("]")
            require(host in LOCAL_RUNTIME_HOSTS) { "plain runtime links are restricted to the emulator/loopback host" }
            preferences.edit().putString("endpoint", value).apply()
        }

    /** Master activation gate. Pairing and OS permissions remain intact while disabled. */
    var agentEnabled: Boolean
        get() = preferences.getBoolean("agent_enabled", false)
        set(value) { preferences.edit().putBoolean("agent_enabled", value).commit() }

    fun credential(): String? = preferences.getString("credential", null)?.let(::decrypt)

    fun saveCredential(value: String) {
        require(value.length >= 32) { "credential is too short" }
        preferences.edit().putString("credential", encrypt(value)).commit()
    }

    fun clearCredential() {
        preferences.edit().remove("credential").commit()
    }

    fun deviceId(): String {
        val current = preferences.getString("device_id", null)
        if (current != null) return current
        val created = "device_${java.util.UUID.randomUUID()}"
        preferences.edit().putString("device_id", created).commit()
        return created
    }

    fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }

    fun decrypt(value: String): String {
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        require(bytes.size > IV_BYTES) { "encrypted value is malformed" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(0, IV_BYTES)))
        return cipher.doFinal(bytes.copyOfRange(IV_BYTES, bytes.size)).toString(Charsets.UTF_8)
    }

    private fun loadOrCreateKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
            generateKey()
        }
    }

    companion object {
        private const val KEY_ALIAS = "osnative-agent-private-v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private val ENDPOINT = Regex("^[A-Za-z0-9_.:-]{1,255}:\\d{1,5}$")
        private val LOCAL_RUNTIME_HOSTS = setOf("10.0.2.2", "127.0.0.1", "localhost", "::1")
    }
}
