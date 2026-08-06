package com.airtone.settings

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.first

private val Context.passwordStore: DataStore<Preferences> by preferencesDataStore(name = "airtone-passwords")

/**
 * Per-receiver passwords, encrypted with a key held in the Android Keystore.
 *
 * A receiver password is the user's, not ours, and it sits on disk for as long
 * as they keep the app. Storing it in plain DataStore would put it in a file
 * readable by anything that gets at the app's data — a rooted device, a
 * careless backup, an ADB-enabled handset. The Keystore key never leaves
 * hardware-backed storage on devices that have it, so what lands on disk is
 * ciphertext and the key to it is not in the file.
 *
 * AES/GCM: authenticated, so a tampered record fails to decrypt rather than
 * yielding a wrong password that would look like a rejected login. The IV is
 * stored alongside the ciphertext — it is not a secret, and GCM needs a fresh
 * one per encryption, which the platform generates for us.
 *
 * `allowBackup` is true for this app, so the store is excluded from backup by
 * `data_extraction_rules.xml`: the Keystore key cannot leave the device, so a
 * restored ciphertext would be undecryptable anyway — better to not carry it.
 */
class PasswordVault(context: Context) {

    private val store = context.applicationContext.passwordStore

    /** Returns the stored password for [receiverId], or null. */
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

    /**
     * Reads from a non-coroutine thread, for the streaming path.
     *
     * Same rule as [AirToneSettings.blockingRead]: never from the main thread.
     */
    fun blockingGet(receiverId: String): String? =
        kotlinx.coroutines.runBlocking { get(receiverId) }

    private fun key(receiverId: String) = stringPreferencesKey(receiverId)

    // -- crypto --------------------------------------------------------------

    private fun encrypt(value: String): String? = runCatching {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val ciphertext = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        // IV first, length-prefixed by convention: GCM's is 12 bytes here, but
        // reading it from the record rather than assuming keeps this readable
        // if the platform ever hands back a different size.
        val iv = cipher.iv
        val packed = ByteArray(1 + iv.size + ciphertext.size)
        packed[0] = iv.size.toByte()
        iv.copyInto(packed, 1)
        ciphertext.copyInto(packed, 1 + iv.size)
        Base64.encodeToString(packed, Base64.NO_WRAP)
    }.onFailure { Log.w(TAG, "could not encrypt password", it) }.getOrNull()

    private fun decrypt(value: String): String? = runCatching {
        val packed = Base64.decode(value, Base64.NO_WRAP)
        val ivSize = packed[0].toInt()
        val iv = packed.copyOfRange(1, 1 + ivSize)
        val ciphertext = packed.copyOfRange(1 + ivSize, packed.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, iv))
        String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }.onFailure {
        // A key lost to a factory reset or an app-data wipe lands here. The
        // password is simply gone; the user is asked again.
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
                // Deliberately not setUserAuthenticationRequired: streaming has
                // to survive a reconnect with the phone locked in a pocket, and
                // a key that needs an unlock would break exactly that.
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
