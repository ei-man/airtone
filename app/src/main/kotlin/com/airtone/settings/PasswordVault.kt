package com.airtone.settings

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.first

private val Context.passwordStore: DataStore<Preferences> by preferencesDataStore(
    name = "airtone-passwords",
    // A truncated store would otherwise throw on every read; wipe and prompt again cleanly.
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * Per-receiver passwords, AES/GCM-encrypted with an Android Keystore key, so
 * only ciphertext reaches the disk. GCM is authenticated, so tampering fails to
 * decrypt. Excluded from backup (`data_extraction_rules.xml`): the key can't
 * leave the device.
 */
class PasswordVault(context: Context) {

    private val store = context.applicationContext.passwordStore

    suspend fun get(receiverId: String): String? {
        val stored = store.data.first()[key(receiverId)] ?: return null
        return decrypt(stored)
    }

    suspend fun put(receiverId: String, password: String) {
        val encrypted = encrypt(password) ?: return
        store.edit { it[key(receiverId)] = encrypted }
    }

    suspend fun forget(receiverId: String) {
        store.edit { it.remove(key(receiverId)) }
    }

    /** For the streaming threads; never on the main thread. */
    fun blockingGet(receiverId: String): String? =
        kotlinx.coroutines.runBlocking { get(receiverId) }

    private fun key(receiverId: String) = stringPreferencesKey(receiverId)

    // -- crypto --------------------------------------------------------------

    private fun encrypt(value: String): String? = runCatching {
        encryptWithCurrentKey(value)
    }.recoverCatching { firstFailure ->
        // Keystore keys can be permanently invalidated by lock-screen/system updates; regenerate on write.
        Log.w(TAG, "rotating invalidated password key", firstFailure)
        deleteSecretKey()
        encryptWithCurrentKey(value)
    }.onFailure { Log.w(TAG, "could not encrypt password", it) }.getOrNull()

    private fun encryptWithCurrentKey(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val ciphertext = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        // IV first, length-prefixed in case its size ever changes.
        val iv = cipher.iv
        val packed = ByteArray(1 + iv.size + ciphertext.size)
        packed[0] = iv.size.toByte()
        iv.copyInto(packed, 1)
        ciphertext.copyInto(packed, 1 + iv.size)
        return Base64.encodeToString(packed, Base64.NO_WRAP)
    }

    private fun deleteSecretKey() {
        runCatching {
            val keyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }
            keyStore.deleteEntry(KEY_ALIAS)
        }
    }

    private fun decrypt(value: String): String? = runCatching {
        val packed = Base64.decode(value, Base64.NO_WRAP)
        val ivSize = packed[0].toInt()
        val iv = packed.copyOfRange(1, 1 + ivSize)
        val ciphertext = packed.copyOfRange(1 + ivSize, packed.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, iv))
        String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }.onFailure {
        // A key lost to a reset or data wipe: the user is asked again.
        Log.w(TAG, "could not decrypt stored password", it)
    }.getOrNull()

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                // No user authentication: reconnects happen with the phone locked.
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val TAG = "AirTone/passwords"
        const val PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "airtone.receiver.passwords"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
    }
}
