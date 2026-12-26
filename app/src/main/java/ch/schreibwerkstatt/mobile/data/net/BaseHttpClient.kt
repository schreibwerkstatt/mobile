package ch.schreibwerkstatt.mobile.data.net

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Gemeinsame Basis aller HTTP-Clients (Verbindungspool, Threads, Connect-Timeout); jeder
 * leitet sich mit `newBuilder()` ab und setzt sein Read-Timeout selbst.
 *
 * Trägt absichtlich **keinen** Interceptor: Auch der Update-Pfad (GitHub) baut darauf auf,
 * und dorthin darf das Device-Token nie gehen. Den [AuthInterceptor] hängt nur an, wer mit
 * dem Schreibwerkstatt-Server spricht.
 */
val BaseHttpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .build()
}
