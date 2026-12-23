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
