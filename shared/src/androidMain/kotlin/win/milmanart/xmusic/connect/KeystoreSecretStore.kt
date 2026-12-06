package win.milmanart.xmusic.connect

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-256-GCM key in the AndroidKeyStore (alias [ALIAS], no user authentication, so a background reconnect works).
 * The store holds the Base64 of the IV followed by the Base64 of the ciphertext in `xmusic.secure` preferences.
 */
class KeystoreSecretStore(
    c: Context,
    private val prefKey: String = KEY,
) : SecretStore {
    private val sp = c.applicationContext.getSharedPreferences("xmusic.secure", Context.MODE_PRIVATE)

    override fun get(): String? {
        val packed = sp.getString(prefKey, null) ?: return null
        return try {
            val parts = packed.split(':')
            if (parts.size != 2) null else decrypt(parts[0], parts[1])
        } catch (e: Exception) {
            null
        }
    }

    override fun put(json: String) {
        try {
            val (iv, ct) = encrypt(json)
            sp.edit().putString(prefKey, "$iv:$ct").apply()
        } catch (e: Exception) {
            // A broken Keystore entry can only be replaced by dropping it; the next pair code creates a new token.
            sp.edit().remove(prefKey).apply()
        }
    }

    override fun clear() {
        sp.edit().remove(prefKey).apply()
    }

    private fun encrypt(plain: String): Pair<String, String> {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return b64(cipher.iv) to b64(ct)
    }

    private fun decrypt(ivB64: String, ctB64: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP)))
        return cipher.doFinal(Base64.decode(ctB64, Base64.NO_WRAP)).toString(Charsets.UTF_8)
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private companion object {
        const val ALIAS = "xmusic.connect"
        const val KEY = "token"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
