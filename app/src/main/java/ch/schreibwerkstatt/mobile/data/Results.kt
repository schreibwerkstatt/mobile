package ch.schreibwerkstatt.mobile.data

import kotlin.coroutines.cancellation.CancellationException

/**
 * Wie [runCatching], reicht aber [CancellationException] weiter: In suspendierendem Code
 * gälte ein Abbruch (Screen geschlossen, Worker gestoppt) sonst als gewöhnlicher Fehler,
 * und der abgebrochene Ablauf liefe mit einem `Result.failure` weiter.
 */
inline fun <T> resultOf(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

/** Aufräumen, dessen Fehlschlag niemanden interessiert (Recorder freigeben, Callback abmelden …). */
inline fun quietly(block: () -> Unit) {
    try {
        block()
    } catch (_: Exception) {
        // bewusst ignoriert
    }
}
