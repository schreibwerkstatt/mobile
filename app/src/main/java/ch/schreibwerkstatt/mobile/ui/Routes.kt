package ch.schreibwerkstatt.mobile.ui

import kotlinx.serialization.Serializable

/** „Keine ID" in einer Route: Navigation kennt für [Long] kein `null`. */
const val NO_ID = -1L

fun Long.orNullId(): Long? = takeIf { it > 0 }

@Serializable
data object PairingRoute

@Serializable
data object BooksRoute

@Serializable
data object SettingsRoute

@Serializable
data class TreeRoute(val bookId: Long, val title: String = "")

@Serializable
data class EditorRoute(val bookId: Long, val pageId: Long, val title: String = "")

@Serializable
data class HistoryRoute(val bookId: Long, val pageId: Long, val title: String = "")

@Serializable
data class ResearchRoute(val bookId: Long, val title: String = "")

/** Ohne [bookId] wählt der Nutzer das Buch im Formular. [share] = Id des Shares, dessen Vorbelegung es trägt. */
@Serializable
data class ResearchCaptureRoute(val bookId: Long = NO_ID, val share: String = "")

/** Mit [pageId] (aus dem Editor) auf den Abschnitt gefiltert, sonst das ganze Buch. */
@Serializable
data class IdeenRoute(val bookId: Long, val title: String = "", val pageId: Long = NO_ID, val pageName: String = "")

/**
 * Ohne [bookId] nimmt der Screen das zuletzt benutzte Buch. [pageId] belegt den Ort vor.
 * [launch] = Id des Einstiegs von aussen (Shortcut, Kachel, Teilen), dessen Text das Formular trägt.
 */
@Serializable
data class IdeeCaptureRoute(
    val bookId: Long = NO_ID,
    val pageId: Long = NO_ID,
    val pageName: String = "",
    val launch: String = "",
)
