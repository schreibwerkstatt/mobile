package ch.schreibwerkstatt.mobile.data.net

import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifiziert, dass [AuthInterceptor] auf jedem Request die Geräte-Label-Header
 * (`X-Client-Platform`/`X-Client-Device`) zusätzlich zu `X-Client-Version` setzt
 * und das Token nur bei vorhandenem Wert anhängt. Pure JVM — der Interceptor ist
 * über Lambdas von TokenStore/Keystore entkoppelt.
 */
class AuthInterceptorHeaderTest {

    @Test
    fun setsClientPlatformAndDeviceHeadersWithToken() {
        val captured = runInterceptor(AuthInterceptor(token = { "swd_secret" }, onUnauthorized = {}))

        assertEquals("android", captured["X-Client-Platform"])
        assertTrue("X-Client-Device sollte gesetzt sein", !captured["X-Client-Device"].isNullOrEmpty())
        assertTrue("X-Client-Version sollte weiterhin gesetzt sein", !captured["X-Client-Version"].isNullOrEmpty())
        assertEquals("Bearer swd_secret", captured["Authorization"])
    }

    @Test
    fun headersPresentEvenWithoutToken() {
        val captured = runInterceptor(AuthInterceptor(token = { null }, onUnauthorized = {}))

        assertEquals("android", captured["X-Client-Platform"])
        assertTrue(!captured["X-Client-Device"].isNullOrEmpty())
        assertNull(captured["Authorization"])
    }

    @Test
    fun clearsTokenOn401() {
        var cleared = false
        runInterceptor(AuthInterceptor(token = { "swd_x" }, onUnauthorized = { cleared = true }), responseCode = 401)
        assertTrue("onUnauthorized sollte bei 401 gefeuert haben", cleared)
    }

    @Test
    fun late401OfAnOldTokenKeepsTheNewOne() {
        val tokens = ArrayDeque(listOf("swd_old", "swd_new"))
        var cleared = false
        runInterceptor(AuthInterceptor(token = { tokens.removeFirst() }, onUnauthorized = { cleared = true }), responseCode = 401)
        assertTrue("neues Token darf nicht verworfen werden", !cleared)
    }

    @Test
    fun userAgentIsHeaderSafe() {
        assertEquals(
            "(Hersteller Modell; Android ?)",
            AuthInterceptor.userAgent("Hersteller\u4e2d", "Modell\u00e9", null).substringAfter(' '),
        )
    }

    /** Schickt eine echte Anfrage durch den Interceptor und liefert, was beim Server ankam. */
    private fun runInterceptor(interceptor: AuthInterceptor, responseCode: Int = 200): Headers {
        val server = MockWebServer()
        try {
            server.enqueue(MockResponse().setResponseCode(responseCode))
            server.start()
            OkHttpClient.Builder().addInterceptor(interceptor).build()
                .newCall(Request.Builder().url(server.url("/content/books")).build()).execute().close()
            return server.takeRequest().headers
        } finally {
            server.shutdown()
        }
    }
}
