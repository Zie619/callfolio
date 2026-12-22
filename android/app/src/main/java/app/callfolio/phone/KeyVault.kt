package app.callfolio.phone

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import app.callfolio.core.Keys
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * API keys, encrypted with a key that Android keeps in the phone's secure hardware and never hands out. What is on
 * disk is useless on another phone.
 */
class KeyVault(context: Context) : Keys {
    private val prefs = context.getSharedPreferences("keys", Context.MODE_PRIVATE)

    private fun master(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
    }

    override fun get(name: String): String? {
        val (iv, data) = prefs.getString(name, null)?.split(':')?.map { Base64.decode(it, Base64.NO_WRAP) } ?: return null
        return runCatching {
            val cipher = Cipher.getInstance(MODE).apply { init(Cipher.DECRYPT_MODE, master(), GCMParameterSpec(128, iv)) }
            cipher.doFinal(data).decodeToString()
        }.getOrNull()
    }

    @Synchronized
    override fun set(name: String, value: String?): Boolean {
        val clean = value?.trim().orEmpty()
        if (clean.isEmpty()) return prefs.edit().remove(name).commit()
        return runCatching {
            val cipher = Cipher.getInstance(MODE).apply { init(Cipher.ENCRYPT_MODE, master()) }
            val stored = listOf(cipher.iv, cipher.doFinal(clean.encodeToByteArray())).joinToString(":") { Base64.encodeToString(it, Base64.NO_WRAP) }
            prefs.edit().putString(name, stored).commit()
        }.getOrDefault(false)
    }

    private companion object {
        const val ALIAS = "callfolio.keys"
        const val MODE = "AES/GCM/NoPadding"
    }
}
