package ch.schreibwerkstatt.mobile.data.net

import retrofit2.Response

/**
 * Was eine Server-Antwort für einen wartenden Queue-Eintrag heisst. Eine Regel für alle
 * drei Offline-Queues (Abschnitte, Ideen, Recherche); was die Queue daraus macht, bleibt
 * ihre Sache. Netzfehler und unlesbare Antworten kommen nicht als Status, sondern als Exception.
 */
enum class Delivery {
    /** 2xx. */
    ACCEPTED,

    /** 401: Token ungültig, der Lauf hält an, der Eintrag wartet aufs Neu-Koppeln. */
    UNAUTHORIZED,

    /** 429: Der Server drosselt, der Lauf hält an. */
    THROTTLED,

    /**
     * 408/5xx: Der Server scheitert (vielleicht nur) an diesem Eintrag. Er wartet auf den
     * nächsten Lauf und hält die übrigen nicht auf.
     */
    RETRY_LATER,

    /** Übrige Status: dauerhaft abgewiesen, der Nutzer entscheidet. */
    REJECTED;

    /** Derselbe Request kann später gelingen. */
    val transient: Boolean get() = this == THROTTLED || this == RETRY_LATER

    companion object {
        fun of(status: Int): Delivery = when {
            status in 200..299 -> ACCEPTED
            status == 401 -> UNAUTHORIZED
            status == 429 -> THROTTLED
            status == 408 || status >= 500 -> RETRY_LATER
            else -> REJECTED
        }
    }
}

/** `error_code` der Antwort, sonst `HTTP nnn`. Liest den Fehler-Body (nur einmal möglich). */
fun Response<*>.errorCodeOrStatus(): String = parseApiError(errorBody())?.code ?: "HTTP ${code()}"
