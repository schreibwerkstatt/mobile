package ch.schreibwerkstatt.mobile.data.net

import android.os.Build
import ch.schreibwerkstatt.mobile.BuildConfig
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Setzt auf jedem Request den `Authorization: Bearer swd_…`-Header (sofern ein
 * Token vorliegt) plus `X-Client-Version`, `X-Client-Platform`/`X-Client-Device`
 * (Geräte-Label im Revision-Viewer, siehe [ClientInfo]) und einen
 * aussagekräftigen `User-Agent`. Bei 401 wird das Token verworfen — die UI fällt
 * dann (über `TokenStore.isPaired`) zurück aufs Pairing.
 *
 * Entkoppelt von `TokenStore` über zwei Lambdas ([token] lesen, [onUnauthorized]
 * bei 401) — so bleibt der Interceptor ohne Keystore/Context unit-testbar.
 */
class AuthInterceptor(
    private val token: () -> String?,
    private val onUnauthorized: () -> Unit,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val builder = chain.request().newBuilder()
            .header("X-Client-Version", BuildConfig.CLIENT_VERSION)
            .header("X-Client-Platform", ClientInfo.PLATFORM)
            .header("X-Client-Device", ClientInfo.deviceName)
            .header("User-Agent", USER_AGENT)

        val sent = token()
        sent?.let { builder.header("Authorization", "Bearer $it") }

        val response = chain.proceed(builder.build())
        // Nur wenn das abgelehnte Token noch das aktuelle ist: Eine verspätete Antwort auf
        // das alte Token (langsamer Abruf, währenddessen neu gekoppelt) löschte sonst das neue.
        if (response.code == 401 && sent == token()) {
            // Token ungültig/widerrufen → lokal verwerfen. isPaired=false triggert
            // die Navigation zurück zum Pairing.
            onUnauthorized()
        }
        return response
    }

    companion object {
        /**
         * Menschenlesbares Geräte-Label für die Admin-Geräteliste des Servers
         * (`req.get('user-agent')` → `upsertDevice`). Ersetzt den OkHttp-Default
         * (`okhttp/x.y.z`), der dort sonst nichtssagend erschiene.
         */
        val USER_AGENT: String = userAgent(Build.MANUFACTURER, Build.MODEL, Build.VERSION.RELEASE)

        /**
         * Die Build-Angaben stammen vom Hersteller und sind nicht garantiert ASCII — OkHttp
         * wirft bei anderen Zeichen auf JEDEM Request (siehe [ClientInfo.sanitize]).
         */
        internal fun userAgent(manufacturer: String?, model: String?, release: String?): String {
            fun clean(raw: String?) = raw?.let(ClientInfo::sanitize) ?: "?"
            return "Schreibwerkstatt-Android/${BuildConfig.VERSION_NAME} " +
                "(${clean(manufacturer)} ${clean(model)}; Android ${clean(release)})"
        }
    }
}
