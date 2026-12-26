package ch.schreibwerkstatt.mobile.ui.pairing

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import ch.schreibwerkstatt.mobile.BuildConfig
import ch.schreibwerkstatt.mobile.ServiceLocator
import ch.schreibwerkstatt.mobile.data.net.NetworkClient
import ch.schreibwerkstatt.mobile.data.net.VerifyResult
import ch.schreibwerkstatt.mobile.data.prefs.SettingsStore
import ch.schreibwerkstatt.mobile.data.prefs.TokenStore
import ch.schreibwerkstatt.mobile.data.repo.ContentRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

const val DEFAULT_SERVER_URL = "https://schreibwerkstatt.app"
const val TOKEN_PREFIX = "swd_"

/**
 * Lokalisierbarer Pairing-Fehler. Das ViewModel emittiert nur den Typ; der
 * [PairingScreen] löst ihn über `stringResource` auf (dynamische Detailtexte wie
 * die Server-Fehlermeldung reisen als Argument mit).
 */
sealed interface PairingError {
    data object UrlScheme : PairingError
    data class TokenPrefix(val prefix: String) : PairingError
    data object Unauthorized : PairingError
    data class Unreachable(val detail: String) : PairingError
    /** Keine gültige Adresse (Leerzeichen, fehlender Host …). */
    data object UrlInvalid : PairingError
    /** Token enthält Zeichen, die in keinem Token vorkommen (Rest einer Kopie, «…»). */
    data object TokenInvalid : PairingError
}

/** Rückfrage vor dem Koppeln, weil noch [unsynced] Änderungen nur auf diesem Gerät liegen. */
sealed interface PairingQuestion {
    val unsynced: Int

    /** Anderer Server: Die Änderungen passen dort nicht (IDs sind serverlokal). */
    data class OtherServer(override val unsynced: Int) : PairingQuestion

    /**
     * Gleicher Server, neues Token, und es ist nicht als dasselbe Konto erkennbar: Nur der
     * Nutzer weiss, ob die Änderungen damit gesendet werden dürfen.
     */
    data class OtherToken(override val unsynced: Int) : PairingQuestion
}

/** Antwort auf [PairingQuestion]: lokale Änderungen behalten und senden oder verwerfen. */
enum class LocalChanges { KEEP, DISCARD }

data class PairingUiState(
    val serverUrl: String = DEFAULT_SERVER_URL,
    val token: String = "",
    val deviceName: String = "",
    val error: PairingError? = null,
    val busy: Boolean = false,
    /** Offene Rückfrage; die Antwort geht an [PairingViewModel.couple]. */
    val question: PairingQuestion? = null,
    /**
     * Einmal-Ereignis: Pairing erfolgreich. Der Screen navigiert darauf in einem
     * LaunchedEffect weiter — das ViewModel ruft keine UI-Lambdas auf (die hielten
     * sonst den alten NavController/Screen über Konfigurationswechsel fest).
     */
    val paired: Boolean = false,
)

/**
 * Manuelles Pairing wie beim Mac-Client: der Nutzer gibt die Server-Adresse ein
 * und fügt ein am Server (Einstellungen → Geräte) vorab erzeugtes Device-Token
 * (`swd_…`) ein. Das Token wird gegen `GET …/config` verifiziert und erst bei
 * Erfolg verschlüsselt im [TokenStore] abgelegt.
 */
class PairingViewModel(
    private val settings: SettingsStore,
    private val tokenStore: TokenStore,
    private val network: NetworkClient,
    private val repo: ContentRepository,
    private val handle: SavedStateHandle,
) : ViewModel() {

    // Die getippte Server-Adresse überlebt Process Death (SavedStateHandle) — das Token
    // bewusst NICHT: ein Geheimnis gehört nicht in den Instance-State (Bundle).
    private val _state = MutableStateFlow(
        PairingUiState(
            serverUrl = handle.get<String>(KEY_SERVER_URL) ?: DEFAULT_SERVER_URL,
            deviceName = android.os.Build.MODEL ?: "Android",
        )
    )
    val state: StateFlow<PairingUiState> = _state.asStateFlow()

    init {
        if (handle.get<String>(KEY_SERVER_URL) == null) {
            viewModelScope.launch {
                settings.serverBaseUrlOnce()?.let { url ->
                    // Nicht überschreiben, falls der Nutzer schon getippt hat.
                    if (handle.get<String>(KEY_SERVER_URL) == null) setServerUrl(url)
                }
            }
        }
    }

    private fun setServerUrl(url: String) {
        handle[KEY_SERVER_URL] = url
        _state.value = _state.value.copy(serverUrl = url)
    }

    /**
     * Ist ein Demo-Zugang einkompiliert (`demo.properties` beim Build vorhanden)?
     * Nur dann zeigt der [PairingScreen] den Demo-Button.
     */
    val demoAvailable: Boolean =
        BuildConfig.DEMO_SERVER_URL.isNotBlank() && BuildConfig.DEMO_DEVICE_TOKEN.isNotBlank()

    /**
     * Koppelt gegen die Demo-Instanz: füllt Adresse + Token sichtbar in die Felder
     * und läuft danach durch denselben [couple]-Pfad wie die manuelle Eingabe
     * (Verifikation gegen `GET …/config`, Speichern erst bei Erfolg).
     */
    fun useDemo() {
        if (!demoAvailable) return
        setServerUrl(BuildConfig.DEMO_SERVER_URL)
        _state.value = _state.value.copy(token = BuildConfig.DEMO_DEVICE_TOKEN, error = null)
        couple()
    }

    fun dismissQuestion() { _state.value = _state.value.copy(question = null) }

    fun onServerUrlChange(v: String) {
        handle[KEY_SERVER_URL] = v
        _state.value = _state.value.copy(serverUrl = v, error = null)
    }

    /** Vom Screen nach der Navigation aufgerufen: [PairingUiState.paired] ist verarbeitet. */
    fun consumePaired() { _state.value = _state.value.copy(paired = false) }
    fun onTokenChange(v: String) { _state.value = _state.value.copy(token = v, error = null) }
    fun onDeviceNameChange(v: String) { _state.value = _state.value.copy(deviceName = v) }

    /**
     * URL + Token prüfen, Token gegen den Server verifizieren und bei Erfolg
     * speichern. Nur bei Erfolg wird [PairingUiState.paired] gesetzt.
     *
     * Die Server-URL wird erst nach erfolgreicher Verifikation übernommen. Bei einem
     * anderen Server oder einem anderen Token als zuletzt wird der lokale Cache samt Queues
     * geleert: IDs sind serverlokal, und die Daten könnten einem anderen Konto gehören. Nennt
     * der Server für das neue Token dasselbe Konto wie bei der letzten Kopplung, bleibt alles.
     * Liegen noch ungesendete Änderungen da, entscheidet zuerst der Nutzer
     * ([PairingUiState.question] → [localChanges]).
     */
    fun couple(localChanges: LocalChanges? = null) {
        val rawUrl = _state.value.serverUrl.trim()
        // Beim Kopieren umbrochene Token wieder zusammensetzen.
        val token = _state.value.token.filterNot(Char::isWhitespace)

        if (!rawUrl.startsWith("http://") && !rawUrl.startsWith("https://")) {
            _state.value = _state.value.copy(error = PairingError.UrlScheme)
            return
        }
        if (!token.startsWith(TOKEN_PREFIX)) {
            _state.value = _state.value.copy(error = PairingError.TokenPrefix(TOKEN_PREFIX))
            return
        }

        if (token.any { it !in '!'..'~' }) {
            _state.value = _state.value.copy(error = PairingError.TokenInvalid)
            return
        }

        val normalized = SettingsStore.normalizeBaseUrl(rawUrl)
        if (normalized.toHttpUrlOrNull() == null) {
            _state.value = _state.value.copy(error = PairingError.UrlInvalid)
            return
        }
        handle[KEY_SERVER_URL] = normalized
        _state.value = _state.value.copy(serverUrl = normalized, busy = true, error = null, question = null)

        viewModelScope.launch {
            when (val r = network.verifyToken(normalized, token)) {
                is VerifyResult.Ok -> {
                    val previous = settings.serverBaseUrlOnce()
                    val otherServer = previous != null && previous != normalized
                    val sameAccount = r.account != null && r.account == settings.account()
                    val otherToken = previous != null && !tokenStore.wasLastToken(token) && !sameAccount
                    if (otherServer || otherToken) {
                        val unsynced = repo.unsyncedCount()
                        if (unsynced > 0 && localChanges == null) {
                            val question = if (otherServer) PairingQuestion.OtherServer(unsynced)
                            else PairingQuestion.OtherToken(unsynced)
                            _state.value = _state.value.copy(busy = false, question = question)
                            return@launch
                        }
                        // Behalten geht nur am selben Server.
                        if (otherServer || localChanges != LocalChanges.KEEP) repo.clearLocalData()
                    }
                    settings.setServerBaseUrl(normalized)
                    settings.setAccount(r.account)
                    val label = _state.value.deviceName.ifBlank { "Android" }
                    tokenStore.save(token, label)
                    _state.value = _state.value.copy(busy = false, paired = true)
                }
                is VerifyResult.Unauthorized ->
                    _state.value = _state.value.copy(busy = false, error = PairingError.Unauthorized)
                is VerifyResult.Failed ->
                    _state.value = _state.value.copy(busy = false, error = PairingError.Unreachable(r.message))
            }
        }
    }

    companion object {
        private const val KEY_SERVER_URL = "pairing_server_url"

        fun factory(locator: ServiceLocator): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                PairingViewModel(
                    locator.settings, locator.tokenStore, locator.network, locator.repository,
                    createSavedStateHandle(),
                )
            }
        }
    }
}
