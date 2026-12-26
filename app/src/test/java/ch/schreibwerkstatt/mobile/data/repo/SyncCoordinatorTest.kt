package ch.schreibwerkstatt.mobile.data.repo

import ch.schreibwerkstatt.mobile.data.quietly
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import ch.schreibwerkstatt.mobile.data.db.AppDatabase
import ch.schreibwerkstatt.mobile.data.net.ConnectivityObserver
import ch.schreibwerkstatt.mobile.data.net.dto.PageDto
import ch.schreibwerkstatt.mobile.data.prefs.FakeTokenCipher
import ch.schreibwerkstatt.mobile.data.prefs.SettingsStore
import ch.schreibwerkstatt.mobile.data.prefs.TokenStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import retrofit2.Response
import java.util.concurrent.atomic.AtomicInteger

/** Auslöser des [SyncCoordinator]: Was ohne Token liegen blieb, geht nach dem Koppeln raus. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SyncCoordinatorTest {
    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private val captures = AtomicInteger()
    private lateinit var db: AppDatabase
    private lateinit var api: FakeContentApi
    private lateinit var repo: ContentRepository
    private lateinit var tokens: TokenStore
    private lateinit var coordinator: SyncCoordinator

    @Before fun setUp() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        quietly { WorkManager.initialize(ctx, Configuration.Builder().build()) }
        // Robolectrics Standardnetz hat keine Internet-Fähigkeit und gälte als offline.
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        shadowOf(cm).setNetworkCapabilities(
            cm.activeNetwork,
            ShadowNetworkCapabilities.newInstance().also {
                shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            },
        )
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).allowMainThreadQueries().build()
        api = FakeContentApi()
        api.savePageResponder = { req -> Response.success(PageDto(id = 10, html = req.html, updated_at = "t1")) }
        val settings = SettingsStore(ctx).apply { setServerBaseUrl("http://test") }
        repo = ContentRepository(db, FakeNetworkClient(ctx, api), settings, java.io.File(ctx.filesDir, "rescue"))
        tokens = TokenStore(ctx, FakeTokenCipher())
        coordinator = SyncCoordinator(ctx, repo, ConnectivityObserver(ctx), tokens, settings, scope) {
            captures.incrementAndGet()
        }
        repo.queueSave(10, 1, "<p>lokal</p>")
        Unit
    }

    @After fun tearDown() {
        // Abwarten: Ein noch laufender DB-Zugriff scheiterte sonst an der geschlossenen Datenbank.
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
        db.close()
    }

    @Test fun `pairing sends what was waiting`() = runBlocking {
        coordinator.start()
        delay(300)
        assertNull(api.lastSaveRequest)
        assertEquals(1, repo.unsyncedCount())

        tokens.save("swd_neu", null)

        withTimeout(5_000) { repo.observeUnsynced().first { it == 0 } }
        withTimeout(5_000) { while (captures.get() == 0) delay(20) }
    }

    @Test fun `failed full sync is reported and also sends captures`() = runBlocking {
        tokens.save("swd_neu", null)
        api.savePageResponder = { throw IllegalStateException("kaputt") }
        db.bookDao().upsertAll(listOf(ch.schreibwerkstatt.mobile.data.db.BookEntity(id = 1, name = "B")))
        api.syncFailure = IllegalStateException("kaputt")

        coordinator.syncAllNow()

        withTimeout(5_000) { coordinator.syncError.first { it != null } }
        assertEquals(1, captures.get())
        coordinator.consumeSyncError()
        assertNull(coordinator.syncError.value)
    }
}
