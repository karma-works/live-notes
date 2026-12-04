package works.karma.livenotes.companion.pairing

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Server address and token. The token is encrypted with an AES key that lives in the Android
 * Keystore and never leaves it; only the ciphertext is in shared preferences.
 */
class PairingStore(context: Context) {
    private val prefs = context.getSharedPreferences("pairing", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(load())
    val pairing: StateFlow<Pairing?> = state

    fun save(pairing: Pairing) {
        val (iv, data) = encrypt(pairing.token)
        prefs.edit()
            .putString(KEY_URL, pairing.baseUrl)
            .putString(KEY_IV, iv)
            .putString(KEY_TOKEN, data)
            .apply()
        state.value = pairing
    }

    fun clear() {
        prefs.edit().remove(KEY_URL).remove(KEY_IV).remove(KEY_TOKEN).apply()
        state.value = null
    }

    private fun load(): Pairing? {
        val url = prefs.getString(KEY_URL, null) ?: return null
        val iv = prefs.getString(KEY_IV, null) ?: return null
        val data = prefs.getString(KEY_TOKEN, null) ?: return null
        val token = try {
            decrypt(iv, data)
        } catch (_: GeneralSecurityException) {
            return null // key lost (e.g. restored backup): pair again
        } catch (_: IllegalArgumentException) {
            return null
        }
        return Pairing(url, token)
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): Pair<String, String> {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val data = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return b64(cipher.iv) to b64(data)
    }

    private fun decrypt(iv: String, data: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
        return String(cipher.doFinal(Base64.decode(data, Base64.NO_WRAP)), Charsets.UTF_8)
    }

    private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "livenotes-token"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_URL = "url"
        const val KEY_IV = "token_iv"
        const val KEY_TOKEN = "token"
    }
}
