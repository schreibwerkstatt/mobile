package ch.schreibwerkstatt.mobile.editor

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import ch.schreibwerkstatt.mobile.data.db.AppDatabase
import ch.schreibwerkstatt.mobile.data.db.PageEntity
import ch.schreibwerkstatt.mobile.data.net.dto.PageDto
import ch.schreibwerkstatt.mobile.data.prefs.SettingsStore
import ch.schreibwerkstatt.mobile.data.repo.ContentRepository
import ch.schreibwerkstatt.mobile.data.repo.FakeContentApi
import ch.schreibwerkstatt.mobile.data.repo.FakeNetworkClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Response
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Save-Quittung und Schliess-Save der [EditorBridge]: Der Editor bekommt sein OK, sobald
 * der Text lokal liegt, und die WebView darf erst weg, wenn host.html „gesichert" meldet.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class EditorBridgeSaveTest {

    private lateinit var db: AppDatabase
    private lateinit var api: FakeContentApi
    private lateinit var bridge: EditorBridge
    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private val js = LinkedBlockingQueue<String>()
    private val events = LinkedBlockingQueue<EditorEvent>()

    @Before fun setUp() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).allowMainThreadQueries().build()
        api = FakeContentApi()
        val settings = SettingsStore(ctx).apply { setServerBaseUrl("http://test") }
        db.pageDao().upsert(PageEntity(id = 10, bookId = 1, name = "S", html = "<p>old</p>", updatedAt = "t0", dirty = false))
        bridge = EditorBridge(
            repo = ContentRepository(db, FakeNetworkClient(ctx, api), settings, java.io.File(ctx.filesDir, "rescue")),
            scope = scope, saveScope = scope, pageId = 10, bookId = 1,
            evalJs = { js.put(it) }, onEvent = { events.put(it) }, darkTheme = false,
        )
    }

    @After fun tearDown() {
        // Abwarten: Ein noch laufender DB-Zugriff scheiterte sonst an der geschlossenen Datenbank.
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
        db.close()
    }

    private fun nextJs() = js.poll(5, TimeUnit.SECONDS) ?: error("kein JS-Aufruf")

    @Test fun `save is acknowledged while the server is still answering`() {
        val gate = CompletableDeferred<Unit>()
        api.savePageResponder = { req ->
            runBlocking { gate.await() }
            Response.success(PageDto(id = 10, html = req.html, updated_at = "t1"))
        }

        bridge.savePage("r1", """{"id":10,"html":"<p>neu</p>"}""")

        assertTrue(nextJs().contains("resolve('r1'"))
        assertFalse(gate.isCompleted)
        runBlocking { assertEquals("<p>neu</p>", db.pageDao().byId(10)!!.html) }
        gate.complete(Unit)
    }

    @Test fun `rejection reaches the user instead of saved offline`() {
        api.savePageResponder = { FakeContentApi.error(403, """{"error_code":"INSUFFICIENT_ROLE"}""") }
        bridge.savePage("r1", """{"html":"<p>neu</p>"}""")
        assertEquals(EditorEvent.Rejected("INSUFFICIENT_ROLE"), events.poll(5, TimeUnit.SECONDS))
    }

    @Test fun `closing waits for the editor to report that everything is saved`() = runBlocking {
        val closing = scope.async { bridge.saveBeforeClose() }
        val token = Regex("""saveAndSettle\('([^']+)'\)""").find(nextJs())!!.groupValues[1]

        bridge.saveSettled("fremd")
        assertFalse(closing.isCompleted)
        bridge.saveSettled(token)

        withTimeout(2_000) { closing.await() }
    }

    @Test fun `successful save is reported so an old conflict can be cleared`() {
        api.savePageResponder = { req -> Response.success(PageDto(id = 10, html = req.html, updated_at = "t1")) }
        bridge.savePage("r1", """{"html":"<p>neu</p>"}""")
        assertEquals(EditorEvent.Saved, events.poll(5, TimeUnit.SECONDS))
    }
}
