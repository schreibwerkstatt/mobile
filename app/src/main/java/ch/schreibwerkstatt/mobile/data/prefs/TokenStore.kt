package ch.schreibwerkstatt.mobile.data.prefs

import android.content.Context
import android.util.Base64
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest

/**
 * Verschlüsselter Speicher für das Device-Token (`swd_…`) + Metadaten. In den Prefs liegt nur
 * das Chiffrat; der Schlüssel bleibt im Android-Keystore ([KeystoreTokenCipher]).
 *
 * Bewusst SharedPreferences statt DataStore: Der AuthInterceptor braucht das Token synchron
 * auf OkHttp-Threads. Gelesen wird einmal, danach gilt der Stand im Speicher.
 *
 * Header `Authorization: Bearer swd_…` für ALLE Requests (siehe AuthInterceptor).
 * 401 → [clear] → zurück zum Pairing.
 */
class TokenStore(
    context: Context,
    private val cipher: TokenCipher = KeystoreTokenCipher(),
    private val legacyTokens: LegacyTokens = LegacyTokenPrefs,
) {
    private val appContext = context.applicationContext
    private val prefs by lazy { appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    /**
     * Erst beim ersten Zugriff laden: So bleibt die Konstruktion krypto-frei (in Tests ohne
     * Keystore konstruierbar, solange kein Token gelesen/geschrieben wird).
     */
    private val current by lazy { MutableStateFlow(load()) }
    private val _isPaired by lazy { MutableStateFlow(current.value != null) }

    /** Reaktiv: true sobald ein Token vorliegt. Treibt die Start-Navigation. */
    val isPaired: StateFlow<Boolean> get() = _isPaired.asStateFlow()

    fun token(): String? = current.value

    fun deviceName(): String? = if (token() == null) null else prefs.getString(KEY_DEVICE_NAME, null)

    @Synchronized
    fun save(plainToken: String, deviceName: String?) {
        // Lässt sich nichts verschlüsseln (Keystore defekt), gilt das Token nur bis zum
        // Prozess-Ende — im Klartext abgelegt wird es nie.
        persist(plainToken, deviceName)
        current.value = plainToken
        _isPaired.value = true
    }

    /** Lokales Abmelden — nur den Token verwerfen (kein Server-Revoke). */
    @Synchronized
    fun clear() {
        prefs.edit {
            // Auch wenn das Token noch aus der Zeit vor dem Fingerabdruck stammt.
            token()?.let { putString(KEY_FINGERPRINT, fingerprint(it)) }
            remove(KEY_TOKEN)
            remove(KEY_DEVICE_NAME)
        }
        // Liegt noch da, wenn die Übernahme scheiterte; der nächste Start würde sonst wieder koppeln.
        legacyTokens.delete(appContext)
        current.value = null
        _isPaired.value = false
    }

    /**
     * War [candidate] das zuletzt gekoppelte Token? Sonst kann es zu einem anderen Konto
     * gehören, und die lokalen Daten dürfen nicht ungefragt damit gesendet werden.
     */
    fun wasLastToken(candidate: String): Boolean =
        candidate == token() || prefs.getString(KEY_FINGERPRINT, null) == fingerprint(candidate)

    /** Ob das Token jetzt verschlüsselt auf dem Gerät liegt. */
    private fun persist(plainToken: String, deviceName: String?): Boolean {
        val sealed = runCatching { cipher.encrypt(plainToken.toByteArray()) }.getOrNull()
        val editor = prefs.edit()
        if (sealed != null) editor.putString(KEY_TOKEN, Base64.encodeToString(sealed, Base64.NO_WRAP)) else editor.remove(KEY_TOKEN)
        editor.putString(KEY_DEVICE_NAME, deviceName)
        editor.putString(KEY_FINGERPRINT, fingerprint(plainToken))
        // commit() statt edit(commit = true): Nur so ist zu sehen, ob das Schreiben gelang.
        val written = editor.commit()
        return sealed != null && written
    }

    private fun load(): String? {
        prefs.getString(KEY_TOKEN, null)?.let { stored ->
            // Nicht entschlüsselbar (Keystore-Reset, Restore): wie nicht gekoppelt behandeln.
            return runCatching { String(cipher.decrypt(Base64.decode(stored, Base64.NO_WRAP))) }.getOrNull()
        }
        val legacy = legacyTokens.read(appContext)
        // Die alte Ablage erst löschen, wenn die neue steht.
        if (legacy == null || persist(legacy.token, legacy.deviceName)) legacyTokens.delete(appContext)
        return legacy?.token
    }

    /** Nur zum Vergleichen; aus dem SHA-256 eines zufälligen Tokens lässt es sich nicht zurückrechnen. */
    private fun fingerprint(token: String): String =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).joinToString("") { "%02x".format(it) }

    private companion object {
        const val PREFS_NAME = "sw_token"
        const val KEY_TOKEN = "device_token_sealed"
        const val KEY_DEVICE_NAME = "device_name"
        const val KEY_FINGERPRINT = "last_token_sha256"
    }
}
