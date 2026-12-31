package com.dec.privatemusic.player

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.annotation.Keep
import java.io.IOException
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore backend for the native SecretStore. JNI owns one instance and invokes
 * these public JVM methods for *all* persistence, including refreshes and expiration.
 * Keep the original preferences name, alias, 12-byte IV and encoding for in-place upgrades.
 * A storage failure is not a successful write/logout. Never log the blob or key material.
 */
@Keep
class SessionStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized fun readBlob(): String? {
        val text = preferences.getString(ENTRY, null) ?: return null
        if (text.isEmpty() || text.length > 4 * ((MAX_PLAINTEXT_BYTES + IV_BYTES + TAG_BYTES + 2) / 3)) {
            removeBlob()
            return null
        }
        val data = try { Base64.decode(text, Base64.NO_WRAP) } catch (_: IllegalArgumentException) {
            removeBlob()
            return null
        }
        if (data.size < IV_BYTES + TAG_BYTES || data.size > MAX_PLAINTEXT_BYTES + IV_BYTES + TAG_BYTES) {
            removeBlob()
            return null
        }
        // A missing alias (e.g. data recovered from a different device) cannot decrypt this
        // ciphertext. Do not generate a replacement on a read, nor delete data for transient IO.
        val key = existingKey() ?: run { removeBlob(); return null }
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, data, 0, IV_BYTES))
            cipher.doFinal(data, IV_BYTES, data.size - IV_BYTES).let { plain ->
                try { plain.toString(Charsets.UTF_8) } finally { plain.fill(0) }
            }
        } catch (_: AEADBadTagException) {
            removeBlob()
            null
        } catch (_: KeyPermanentlyInvalidatedException) {
            resetInvalidKey()
            null
        }
    }

    @Synchronized fun writeBlob(raw: String) {
        require(raw.isNotEmpty() && raw.length <= MAX_PLAINTEXT_BYTES) { "Invalid session size" }
        val data = raw.toByteArray(Charsets.UTF_8)
        try {
            require(data.size <= MAX_PLAINTEXT_BYTES) { "Invalid session size" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            try { cipher.init(Cipher.ENCRYPT_MODE, existingKey() ?: generateKey()) }
            catch (_: KeyPermanentlyInvalidatedException) {
                resetInvalidKey()
                cipher.init(Cipher.ENCRYPT_MODE, generateKey())
            }
            val iv = cipher.iv
            check(iv.size == IV_BYTES) { "Unexpected Keystore IV size" }
            val sealed = Base64.encodeToString(iv + cipher.doFinal(data), Base64.NO_WRAP)
            if (!preferences.edit().putString(ENTRY, sealed).commit()) throw IOException("Could not save session")
        } finally { data.fill(0) }
    }

    @Synchronized fun removeBlob() {
        if (!preferences.edit().remove(ENTRY).commit()) {
            // A failed disk write must not make a logged-out/replaced account restorable
            // under its old key when the process restarts. Let the native store retry deletion.
            store().deleteEntry(ALIAS)
            throw IOException("Could not remove session")
        }
    }

    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun existingKey(): SecretKey? = store().getKey(ALIAS, null) as? SecretKey

    private fun resetInvalidKey() {
        removeBlob()
        store().deleteEntry(ALIAS)
    }

    private fun generateKey(): SecretKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
        init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build())
        generateKey()
    }

    private companion object {
        const val PREFS = "private_music_session"
        const val ENTRY = "session"
        const val ALIAS = "private_music_session_key"
        const val IV_BYTES = 12
        const val TAG_BYTES = 16
        const val MAX_PLAINTEXT_BYTES = 128 * 1024
    }
}
