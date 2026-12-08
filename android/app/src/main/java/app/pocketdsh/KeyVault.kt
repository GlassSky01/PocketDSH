package app.pocketdsh

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class KeyVault(context: Context) {
    private val storage = context.getSharedPreferences("provider-keys", Context.MODE_PRIVATE)

    fun snapshot(): JSONObject = JSONObject().apply {
        for ((id, encrypted) in storage.all) {
            if (encrypted is String) runCatching { decrypt(id, encrypted) }.getOrNull()?.let { put(id, it) }
        }
    }

    @Synchronized
    fun save(id: String, value: String?) {
        require(id.matches(Regex("[A-Za-z0-9:-]{1,160}"))) { "Invalid provider key ID" }
        val edit = storage.edit()
        if (value.isNullOrEmpty()) edit.remove(id) else edit.putString(id, encrypt(id, value))
        check(edit.commit()) { "Could not save the model API key" }
    }

    private fun secret(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return keyStore.getKey(ALIAS, null) as? SecretKey ?: KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply {
                init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build())
            }.generateKey()
    }

    private fun encrypt(id: String, value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret())
        cipher.updateAAD(id.toByteArray())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value.toByteArray()), Base64.NO_WRAP)
    }

    private fun decrypt(id: String, encrypted: String): String {
        val bytes = Base64.decode(encrypted, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, bytes, 0, IV_SIZE))
        cipher.updateAAD(id.toByteArray())
        return String(cipher.doFinal(bytes, IV_SIZE, bytes.size - IV_SIZE), Charsets.UTF_8)
    }

    companion object {
        private const val ALIAS = "PocketDSH-provider-keys"
        private const val IV_SIZE = 12
    }
}
