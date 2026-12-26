package ch.schreibwerkstatt.mobile.data.prefs

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID

private val Context.dataStore by preferencesDataStore(name = "sw_settings")

private val LAST_IDEA_BOOK_ID = longPreferencesKey("last_idea_book_id")

/** Nutzergewähltes Farbschema. SYSTEM folgt der System-Einstellung. */
enum class ThemeMode { SYSTEM, LIGHT, DARK }

/**
 * Nicht-geheime App-Konfiguration (DataStore/Preferences):
 *  - Server-Basis-URL (beim ersten Start abgefragt)
 *  - device_id (stabile Installations-UUID, getrennt vom Auth-Token; für
 *    Konflikt-/Presence-Zuordnung, siehe PUT /content/pages/:id { device_id }).
 *  - account_email (Konto der letzten Kopplung, nur zum Vergleich beim Neu-Koppeln).
 *  - theme_mode (Hell/Dunkel/System; rein kosmetisch).
 *
 * Das geheime Device-Token liegt NICHT hier, sondern verschlüsselt im
 * [TokenStore].
 */
class SettingsStore(private val context: Context) {

    private object Keys {
        val SERVER_URL = stringPreferencesKey("server_base_url")
        val ACCOUNT = stringPreferencesKey("account_email")
        val DEVICE_ID = stringPreferencesKey("device_id")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val BACKGROUND_SYNC = booleanPreferencesKey("background_sync")
        val SPELLCHECK = booleanPreferencesKey("spellcheck")
        val SWIPE_TO_HISTORY = booleanPreferencesKey("swipe_to_history")
    }

    /** Wischen nach links auf einer Abschnittszeile öffnet den Verlauf. Default: aktiviert. */
    val swipeToHistory: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.SWIPE_TO_HISTORY] ?: true }

    suspend fun setSwipeToHistory(enabled: Boolean) {
        context.dataStore.edit { it[Keys.SWIPE_TO_HISTORY] = enabled }
    }

    val serverBaseUrl: Flow<String?> =
        context.dataStore.data.map { it[Keys.SERVER_URL] }

    /** Gewähltes Farbschema; Default [ThemeMode.SYSTEM] bei unbekanntem/leerem Wert. */
    val themeMode: Flow<ThemeMode> =
        context.dataStore.data.map { parseThemeMode(it[Keys.THEME_MODE]) }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.dataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }

    /** Periodischer Background-Sync (WorkManager, stündlich). Default: aktiviert. */
    val backgroundSync: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.BACKGROUND_SYNC] ?: true }

    suspend fun backgroundSyncOnce(): Boolean =
        context.dataStore.data.map { it[Keys.BACKGROUND_SYNC] ?: true }.first()

    suspend fun setBackgroundSync(enabled: Boolean) {
        context.dataStore.edit { it[Keys.BACKGROUND_SYNC] = enabled }
    }

    /**
     * Rechtschreibprüfung (LanguageTool) im Editor. Default: aktiviert — greift
     * aber nur, wenn der Server das Feature auch anbietet (`/config`).
     */
    val spellcheck: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.SPELLCHECK] ?: true }

    suspend fun setSpellcheck(enabled: Boolean) {
        context.dataStore.edit { it[Keys.SPELLCHECK] = enabled }
    }

    /**
     * Buch der zuletzt erfassten Idee — Vorauswahl im Schnell-Erfassen (App-Shortcut,
     * Kachel, Teilen), damit ein spontaner Einfall ohne Buchwahl gespeichert ist.
     */
    suspend fun lastIdeaBookId(): Long? =
        context.dataStore.data.map { it[LAST_IDEA_BOOK_ID] }.first()

    suspend fun setLastIdeaBookId(bookId: Long) {
        context.dataStore.edit { it[LAST_IDEA_BOOK_ID] = bookId }
    }

    suspend fun serverBaseUrlOnce(): String? =
        context.dataStore.data.map { it[Keys.SERVER_URL] }.first()

    suspend fun setServerBaseUrl(url: String) {
        context.dataStore.edit { it[Keys.SERVER_URL] = normalizeBaseUrl(url) }
    }

    /** Konto der letzten Kopplung (Adresse aus `/config`); null = der Server nannte keines. */
    suspend fun account(): String? = context.dataStore.data.first()[Keys.ACCOUNT]

    suspend fun setAccount(email: String?) {
        context.dataStore.edit { if (email == null) it.remove(Keys.ACCOUNT) else it[Keys.ACCOUNT] = email }
    }

    /** Server-Basis-URL für einen Request; ohne Kopplung gibt es nichts abzurufen. */
    suspend fun requireServerBaseUrl(): String =
        serverBaseUrlOnce() ?: error("Keine Server-URL konfiguriert")

    /**
     * Stabile Installations-UUID; lazy erzeugt und persistiert. Geprüft und erzeugt wird im
     * selben `edit`: Zwei gleichzeitige Erstaufrufe (Save und Presence-Ping) bekämen sonst
     * verschiedene Kennungen.
     */
    suspend fun deviceId(): String {
        context.dataStore.data.first()[Keys.DEVICE_ID]?.let { return it }
        return context.dataStore.edit { prefs ->
            if (prefs[Keys.DEVICE_ID] == null) prefs[Keys.DEVICE_ID] = UUID.randomUUID().toString()
        }[Keys.DEVICE_ID]!!
    }

    companion object {
        /** Trailing-Slash entfernen; Retrofit-baseUrl bekommt ihn separat. */
        fun normalizeBaseUrl(raw: String): String =
            raw.trim().trimEnd('/')

        /** Robust gegen alte/kaputte Werte: fällt auf [ThemeMode.SYSTEM] zurück. */
        fun parseThemeMode(raw: String?): ThemeMode =
            raw?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: ThemeMode.SYSTEM
    }
}
