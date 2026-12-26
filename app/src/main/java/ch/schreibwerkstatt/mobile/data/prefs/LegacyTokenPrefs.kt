@file:Suppress("DEPRECATION") // security-crypto ist abgekündigt; nur noch zum Übernehmen gebraucht.

package ch.schreibwerkstatt.mobile.data.prefs

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.File

/** Token-Ablage älterer App-Versionen; in Tests ersetzbar (Robolectric hat keinen Keystore). */
interface LegacyTokens {
    data class Entry(val token: String, val deviceName: String?)

    /** Alter Eintrag, oder null, wenn es keinen gibt oder er sich nicht mehr entschlüsseln lässt. */
    fun read(context: Context): Entry?

    fun delete(context: Context)
}

/**
 * Token aus `EncryptedSharedPreferences` übernehmen, der Ablage älterer App-Versionen — ohne
 * das müsste jedes Gerät nach dem Update neu gekoppelt werden. Einziger Nutzer von
 * `androidx.security:security-crypto`: fällt diese Datei weg, fällt auch die Bibliothek weg.
 */
internal object LegacyTokenPrefs : LegacyTokens {
    private const val NAME = "sw_secure_token"

    override fun read(context: Context): LegacyTokens.Entry? {
        if (!File(context.dataDir, "shared_prefs/$NAME.xml").exists()) return null
        return runCatching {
            val prefs = EncryptedSharedPreferences.create(
                context,
                NAME,
                MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
            prefs.getString("device_token", null)?.let { LegacyTokens.Entry(it, prefs.getString("device_name", null)) }
        }.getOrNull()
    }

    override fun delete(context: Context) {
        context.deleteSharedPreferences(NAME)
    }
}
