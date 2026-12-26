package ch.schreibwerkstatt.mobile.ui.pairing

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import ch.schreibwerkstatt.mobile.data.db.AppDatabase
import ch.schreibwerkstatt.mobile.data.net.NetworkClient
import ch.schreibwerkstatt.mobile.data.prefs.FakeTokenCipher
import ch.schreibwerkstatt.mobile.data.prefs.SettingsStore
import ch.schreibwerkstatt.mobile.data.prefs.TokenStore
import ch.schreibwerkstatt.mobile.data.repo.ContentRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Neu-Koppeln: Ungesendetes wird nie ungefragt verworfen oder unter fremdem Konto gesendet. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PairingViewModelTest {
    private val server = MockWebServer()
    private lateinit var db: AppDatabase
    private lateinit var settings: SettingsStore
    private lateinit var tokens: TokenStore
    private lateinit var repo: ContentRepository
    private lateinit var vm: PairingViewModel
    private val url get() = server.url("/").toString().trimEnd('/')

    @Before fun setUp() = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        server.start()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).allowMainThreadQueries().build()
        settings = SettingsStore(ctx).apply { setServerBaseUrl(url) }
        tokens = TokenStore(ctx, FakeTokenCipher()).apply { save("swd_alt", null); clear() }
        val net = NetworkClient(tokens, debug = false)
        repo = ContentRepository(db, net, settings, java.io.File(ctx.filesDir, "rescue"))
        repo.queueSave(10, 1, "<p>lokal</p>")
        vm = PairingViewModel(settings, tokens, net, repo, SavedStateHandle())
        vm.onServerUrlChange(url)
    }

    @After fun tearDown() {
        db.close(); server.shutdown(); Dispatchers.resetMain()
    }

    private fun couple(token: String, changes: LocalChanges? = null, account: String? = null): PairingUiState = runBlocking {
        server.enqueue(MockResponse().setBody(account?.let { """{"user":{"email":"$it"}}""" } ?: "{}"))
        vm.onTokenChange(token)
        vm.couple(changes)
        withTimeout(5_000) { vm.state.first { !it.busy } }
    }

    @Test fun `same token as before keeps the local changes without asking`() = runBlocking {
        assertTrue(couple("swd_alt").paired)
        assertEquals(1, repo.unsyncedCount())
    }

    @Test fun `another token asks first and then follows the answer`() = runBlocking {
        val asked = couple("swd_neu")
        assertEquals(PairingQuestion.OtherToken(1), asked.question)
        assertNull(tokens.token())
        assertEquals(1, repo.unsyncedCount())

        assertTrue(couple("swd_neu", LocalChanges.KEEP).paired)
        assertEquals(1, repo.unsyncedCount())
    }

    @Test fun `another token of the same account keeps the changes without asking`() = runBlocking {
        assertTrue(couple("swd_alt", account = "a@test.dev").paired)
        assertTrue(couple("swd_neu", account = "a@test.dev").paired)
        assertEquals(1, repo.unsyncedCount())

        // Anderes oder nicht genanntes Konto: weiterhin fragen.
        assertEquals(PairingQuestion.OtherToken(1), couple("swd_drei", account = "b@test.dev").question)
        assertEquals(PairingQuestion.OtherToken(1), couple("swd_drei").question)
    }

    @Test fun `another account discards the local changes`() = runBlocking {
        assertTrue(couple("swd_neu", LocalChanges.DISCARD).paired)
        assertEquals(0, repo.unsyncedCount())
    }

    @Test fun `another server never keeps the changes`() = runBlocking {
        settings.setServerBaseUrl("https://anderswo.example")
        assertEquals(PairingQuestion.OtherServer(1), couple("swd_alt").question)
        assertTrue(couple("swd_alt", LocalChanges.KEEP).paired)
        assertEquals(0, repo.unsyncedCount())
    }

    @Test fun `broken input is reported without a request`() {
        vm.onTokenChange("swd_abc\u2026"); vm.couple()
        assertEquals(PairingError.TokenInvalid, vm.state.value.error)
        vm.onTokenChange("swd_ok"); vm.onServerUrlChange("https://mein server"); vm.couple()
        assertEquals(PairingError.UrlInvalid, vm.state.value.error)
        assertEquals(0, server.requestCount)
    }
}
