package ch.schreibwerkstatt.mobile.ui.components

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import ch.schreibwerkstatt.mobile.R
import ch.schreibwerkstatt.mobile.audio.SttError
import ch.schreibwerkstatt.mobile.audio.SttException
import ch.schreibwerkstatt.mobile.data.net.ApiException
import kotlinx.serialization.SerializationException
import retrofit2.HttpException
import java.io.IOException

/**
 * Nutzertaugliche Fehlerkategorie statt roher Exception-Texte
 * («Unable to resolve host …», «restore HTTP 423») im UI. ViewModels halten ein
 * [UiError] im State, Screens lösen es per [text] / [message] in einen
 * lokalisierten String auf.
 */
sealed interface UiError {
    data object Offline : UiError
    data object Locked : UiError
    data object NotFound : UiError
    data object Unauthorized : UiError
    /** Nur Leserechte auf dem Buch (`403 INSUFFICIENT_ROLE`). */
    data object ReadOnly : UiError
    data object BadResponse : UiError
    data class Server(val code: Int) : UiError
    /** Transkription eines Diktats gescheitert. */
    data class Dictation(val reason: SttError) : UiError
    /** Unbekannter Fehler; [detail] nur als technischer Zusatz (Klassenname, wenn keine Message). */
    data class Unknown(val detail: String) : UiError
}

private val HTTP_IN_MESSAGE = Regex("""\bHTTP (\d{3})\b""")

fun Throwable.toUiError(): UiError = when (this) {
    is ApiException -> when (code) {
        "INSUFFICIENT_ROLE" -> UiError.ReadOnly
        "SHUTTING_DOWN" -> UiError.Offline
        else -> httpError(status)
    }
    is SttException -> reason?.let { UiError.Dictation(it) } ?: httpError(status)
    is HttpException -> httpError(code())
    is IOException -> UiError.Offline
    is SerializationException -> UiError.BadResponse
    else -> HTTP_IN_MESSAGE.find(message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
        ?.let(::httpError)
        ?: UiError.Unknown(message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName)
}

private fun httpError(code: Int): UiError = when (code) {
    401, 403 -> UiError.Unauthorized
    404 -> UiError.NotFound
    423 -> UiError.Locked
    else -> UiError.Server(code)
}

fun UiError.message(res: Resources): String = when (this) {
    UiError.Offline -> res.getString(R.string.error_offline)
    UiError.Locked -> res.getString(R.string.error_locked)
    UiError.NotFound -> res.getString(R.string.error_not_found)
    UiError.Unauthorized -> res.getString(R.string.error_unauthorized)
    UiError.ReadOnly -> res.getString(R.string.error_read_only)
    UiError.BadResponse -> res.getString(R.string.error_bad_response)
    is UiError.Server -> res.getString(R.string.error_server, code)
    is UiError.Dictation -> res.getString(
        when (reason) {
            SttError.DISABLED -> R.string.stt_error_disabled
            SttError.AUDIO_TOO_LARGE -> R.string.stt_error_too_large
            SttError.UNSUPPORTED_AUDIO -> R.string.stt_error_unsupported
            SttError.TIMEOUT -> R.string.stt_error_timeout
            SttError.UPSTREAM -> R.string.stt_error_upstream
            SttError.NO_ACCESS -> R.string.stt_error_no_access
        }
    )
    is UiError.Unknown -> res.getString(R.string.error_unknown, detail)
}

/** Warum der Server eine Abschnitts-Änderung dauerhaft ablehnt, als Satz. */
fun saveRejectionText(res: Resources, code: String?): String = when (code) {
    "INSUFFICIENT_ROLE" -> res.getString(R.string.error_read_only)
    "NO_BOOK_ACCESS", "HTTP 403" -> res.getString(R.string.error_unauthorized)
    "PAGE_NOT_FOUND", "NOT_FOUND", "HTTP 404", "HTTP 410" -> res.getString(R.string.error_not_found)
    else -> res.getString(R.string.error_rejected, code ?: "?")
}

@Composable
fun UiError.text(): String = message(LocalContext.current.resources)
