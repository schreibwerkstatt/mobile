package ch.schreibwerkstatt.mobile.data.prefs

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Ver-/Entschlüsselung des Device-Tokens; in Tests ersetzbar (Robolectric hat keinen Keystore). */
interface TokenCipher {
    fun encrypt(plain: ByteArray): ByteArray

    /** Wirft, wenn der Schlüssel fehlt oder die Daten nicht zu ihm passen. */
    fun decrypt(sealed: ByteArray): ByteArray
}

/**
 * AES-256-GCM mit einem Schlüssel, der den Android-Keystore nie verlässt. Format: Länge der
 * IV (1 Byte), IV, Chiffrat samt Tag. Die IV erzeugt der Keystore bei jedem Verschlüsseln neu.
 */
class KeystoreTokenCipher(private val alias: String = "sw_device_token") : TokenCipher {

    override fun encrypt(plain: ByteArray): ByteArray = try {
        seal(plain)
    } catch (e: Exception) {
        // Schlüssel da, aber unbrauchbar (Keystore-Reset): einmal mit frischem Schlüssel.
        keyStore().deleteEntry(alias)
        seal(plain)
    }

    override fun decrypt(sealed: ByteArray): ByteArray {
        val key = keyStore().getKey(alias, null) as? SecretKey ?: error("Keystore-Schlüssel fehlt")
        val ivLength = sealed[0].toInt()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, sealed, 1, ivLength))
        return cipher.doFinal(sealed, 1 + ivLength, sealed.size - 1 - ivLength)
    }

    private fun seal(plain: ByteArray): ByteArray {
        val key = keyStore().getKey(alias, null) as? SecretKey ?: createKey()
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
        return byteArrayOf(cipher.iv.size.toByte()) + cipher.iv + cipher.doFinal(plain)
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun createKey(): SecretKey =
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
        }.generateKey()

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
    }
}
