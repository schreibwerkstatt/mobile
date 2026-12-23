package ch.schreibwerkstatt.mobile.data.net

/** Zeitüberschreitung, Drosselung, Serverfehler: derselbe Request kann später gelingen. */
fun isTransientStatus(code: Int): Boolean = code == 408 || code == 429 || code >= 500
