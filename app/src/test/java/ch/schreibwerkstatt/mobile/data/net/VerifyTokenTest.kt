package ch.schreibwerkstatt.mobile.data.net

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import ch.schreibwerkstatt.mobile.data.prefs.FakeTokenCipher
import ch.schreibwerkstatt.mobile.data.prefs.TokenStore
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Token-Prüfung im Pairing: trägt das Formular-Token und wirft bei keiner Eingabe. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class VerifyTokenTest {
    private val server = MockWebServer()
    private lateinit var tokens: TokenStore
    private lateinit var net: NetworkClient

    @Before fun setUp() {
        server.start()
        tokens = TokenStore(ApplicationProvider.getApplicationContext<Context>(), FakeTokenCipher())
        net = NetworkClient(tokens, debug = false)
    }

    @After fun tearDown() = server.shutdown()

    private fun verify(url: String, token: String) = runBlocking { net.verifyToken(url, token) }

    @Test fun `sends the entered token with the client version`() {
        server.enqueue(MockResponse().setBody("{}"))
        assertEquals(VerifyResult.Ok(account = null), verify(server.url("/").toString(), "swd_neu"))
        val req = server.takeRequest()
        assertEquals("/config", req.path)
        assertEquals("Bearer swd_neu", req.getHeader("Authorization"))
        assertTrue(req.getHeader("X-Client-Version")!!.startsWith("android/"))
    }

    @Test fun `401 for the entered token does not sign out the current one`() {
        tokens.save("swd_aktuell", null)
        server.enqueue(MockResponse().setResponseCode(401))
        assertEquals(VerifyResult.Unauthorized, verify(server.url("/").toString(), "swd_falsch"))
        assertEquals("swd_aktuell", tokens.token())
    }

    @Test fun `unusable address or token fails without throwing`() {
        assertTrue(verify("https://mein server", "swd_x") is VerifyResult.Failed)
        assertTrue(verify("https://", "swd_x") is VerifyResult.Failed)
        assertTrue(verify(server.url("/").toString(), "swd_abc\u2026") is VerifyResult.Failed)
    }
}
